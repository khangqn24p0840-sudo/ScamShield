#!/usr/bin/env python3
"""Fine-tune pretrained PhoBERT for ScamShield message + conversation classification."""

from __future__ import annotations

import argparse
import json
import math
import random
import subprocess
import sys
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path

import numpy as np
import torch
import torch.nn.functional as F
from sklearn.metrics import accuracy_score, classification_report, f1_score
from torch.utils.data import DataLoader
from transformers import AutoTokenizer, get_linear_schedule_with_warmup

from .audit import audit_conversation_risk_coupling
from .data import (
    ConversationCollator,
    ConversationDataset,
    VnCoreNLPWordSegmenter,
    load_jsonl,
    prepare_examples,
)
from .labels import (
    CONVERSATION_LABELS,
    CONVERSATION_RISKS,
    MESSAGE_FLAGS,
    MESSAGE_INTENTS,
    TARGET_ACTIONS,
)
from .model import PhoBERTConversationMultiTask


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Fine-tune pretrained PhoBERT on ScamShield's cleaned conversation corpus."
    )
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument(
        "--data-dir",
        type=Path,
        default=Path("vietnamese_scam_intent_dataset/cleaned/splits"),
    )
    parser.add_argument(
        "--groups-file",
        type=Path,
        default=Path("vietnamese_scam_intent_dataset/cleaned/template_groups.csv"),
    )
    parser.add_argument("--model-id", default="vinai/phobert-base-v2")
    parser.add_argument("--output-dir", type=Path, default=None)
    parser.add_argument(
        "--segmenter-dir",
        type=Path,
        default=Path("~/.cache/scamshield/vncorenlp"),
    )
    parser.add_argument("--epochs", type=int, default=6)
    parser.add_argument("--batch-size", type=int, default=2)
    parser.add_argument("--gradient-accumulation", type=int, default=8)
    parser.add_argument("--max-length", type=int, default=128)
    parser.add_argument("--max-messages", type=int, default=16)
    parser.add_argument("--encoder-lr", type=float, default=2e-5)
    parser.add_argument("--head-lr", type=float, default=1e-4)
    parser.add_argument("--weight-decay", type=float, default=0.01)
    parser.add_argument("--warmup-ratio", type=float, default=0.1)
    parser.add_argument("--early-stopping-patience", type=int, default=2)
    parser.add_argument("--seed", type=int, default=42)
    parser.add_argument(
        "--flag-head-mode",
        choices=("contextual", "local_blocks_verification", "local_all_flags"),
        default="contextual",
        help=(
            "Use conversation context for all flags (default), or predict only "
            "blocks_verification from the current message representation."
        ),
    )
    parser.add_argument(
        "--allow-label-risk-shortcut",
        action="store_true",
        help=(
            "Run a diagnostic-only training despite a perfect label-to-risk shortcut. "
            "Do not use its conversation-risk metrics as evidence of generalisation."
        ),
    )
    parser.add_argument("--num-workers", type=int, default=0)
    parser.add_argument("--allow-cpu", action="store_true")
    parser.add_argument("--no-gradient-checkpointing", action="store_true")
    parser.add_argument("--no-amp", action="store_true")
    parser.add_argument("--overwrite", action="store_true")
    return parser.parse_args()


def set_seed(seed: int) -> None:
    random.seed(seed)
    np.random.seed(seed)
    torch.manual_seed(seed)
    if torch.cuda.is_available():
        torch.cuda.manual_seed_all(seed)
    if hasattr(torch.backends, "cudnn"):
        torch.backends.cudnn.deterministic = True
        torch.backends.cudnn.benchmark = False


def resolve_path(root: Path, path: Path) -> Path:
    return path if path.is_absolute() else root / path


def class_weights(values: list[int], classes: int, device: torch.device) -> torch.Tensor:
    counts = np.bincount(np.asarray(values, dtype=np.int64), minlength=classes)
    total = max(1, int(counts.sum()))
    weights = np.sqrt(total / (classes * np.maximum(counts, 1)))
    weights = np.clip(weights, 0.5, 3.0)
    return torch.tensor(weights, dtype=torch.float, device=device)


def flag_positive_weights(examples: list[dict], device: torch.device) -> torch.Tensor:
    values = np.asarray(
        [row for example in examples for row in example["flag_labels"]],
        dtype=np.float32,
    )
    positive = values.sum(axis=0)
    negative = values.shape[0] - positive
    weights = np.clip(negative / np.maximum(positive, 1.0), 0.5, 10.0)
    return torch.tensor(weights, dtype=torch.float, device=device)


def move_batch(batch: dict[str, torch.Tensor], device: torch.device):
    return {key: value.to(device, non_blocking=True) for key, value in batch.items()}


def calculate_loss(
    outputs: dict[str, torch.Tensor],
    batch: dict[str, torch.Tensor],
    weights: dict[str, torch.Tensor],
    flag_pos_weight: torch.Tensor,
) -> torch.Tensor:
    valid_messages = batch["message_mask"]
    intent_loss = F.cross_entropy(
        outputs["intent_logits"][valid_messages],
        batch["intent_labels"][valid_messages],
        weight=weights["intent"],
    )
    action_loss = F.cross_entropy(
        outputs["action_logits"][valid_messages],
        batch["action_labels"][valid_messages],
        weight=weights["action"],
    )
    flags_raw = F.binary_cross_entropy_with_logits(
        outputs["flags_logits"],
        batch["flag_labels"],
        pos_weight=flag_pos_weight,
        reduction="none",
    )
    flags_mask = valid_messages.unsqueeze(-1).to(flags_raw.dtype)
    flags_loss = (flags_raw * flags_mask).sum() / (
        flags_mask.sum().clamp_min(1.0) * len(MESSAGE_FLAGS)
    )
    label_loss = F.cross_entropy(
        outputs["conversation_label_logits"],
        batch["conversation_label"],
        weight=weights["conversation_label"],
    )
    risk_loss = F.cross_entropy(
        outputs["conversation_risk_logits"],
        batch["conversation_risk"],
        weight=weights["conversation_risk"],
    )
    return (
        intent_loss
        + 0.8 * action_loss
        + 0.5 * flags_loss
        + label_loss
        + risk_loss
    )


def _report(y_true, y_pred, labels: list[str]) -> dict:
    ids = list(range(len(labels)))
    return {
        "accuracy": float(accuracy_score(y_true, y_pred)),
        "macro_f1": float(
            f1_score(y_true, y_pred, labels=ids, average="macro", zero_division=0)
        ),
        "per_class": classification_report(
            y_true,
            y_pred,
            labels=ids,
            target_names=labels,
            output_dict=True,
            zero_division=0,
        ),
    }


@torch.no_grad()
def evaluate(
    model: PhoBERTConversationMultiTask,
    loader: DataLoader,
    device: torch.device,
) -> dict:
    model.eval()
    y = {
        "intent": [],
        "action": [],
        "flags": [],
        "conversation_label": [],
        "conversation_risk": [],
    }
    pred = {key: [] for key in y}

    for cpu_batch in loader:
        batch = move_batch(cpu_batch, device)
        outputs = model(
            input_ids=batch["input_ids"],
            attention_mask=batch["attention_mask"],
            message_mask=batch["message_mask"],
            speaker_ids=batch["speaker_ids"],
            gap_buckets=batch["gap_buckets"],
        )
        mask = batch["message_mask"]
        y["intent"].extend(batch["intent_labels"][mask].cpu().tolist())
        y["action"].extend(batch["action_labels"][mask].cpu().tolist())
        y["flags"].extend(batch["flag_labels"][mask].cpu().numpy().astype(int).tolist())
        pred["intent"].extend(outputs["intent_logits"][mask].argmax(-1).cpu().tolist())
        pred["action"].extend(outputs["action_logits"][mask].argmax(-1).cpu().tolist())
        pred["flags"].extend(
            (torch.sigmoid(outputs["flags_logits"][mask]) >= 0.5)
            .cpu()
            .numpy()
            .astype(int)
            .tolist()
        )

        y["conversation_label"].extend(batch["conversation_label"].cpu().tolist())
        y["conversation_risk"].extend(batch["conversation_risk"].cpu().tolist())
        pred["conversation_label"].extend(
            outputs["conversation_label_logits"].argmax(-1).cpu().tolist()
        )
        pred["conversation_risk"].extend(
            outputs["conversation_risk_logits"].argmax(-1).cpu().tolist()
        )

    intent_report = _report(y["intent"], pred["intent"], MESSAGE_INTENTS)
    action_report = _report(y["action"], pred["action"], TARGET_ACTIONS)
    label_report = _report(
        y["conversation_label"], pred["conversation_label"], CONVERSATION_LABELS
    )
    risk_report = _report(
        y["conversation_risk"], pred["conversation_risk"], CONVERSATION_RISKS
    )

    flag_reports = {}
    flag_f1_scores = []
    for index, flag_name in enumerate(MESSAGE_FLAGS):
        truth = [row[index] for row in y["flags"]]
        guesses = [row[index] for row in pred["flags"]]
        result = {
            "accuracy": float(accuracy_score(truth, guesses)),
            "macro_f1": float(
                f1_score(truth, guesses, average="macro", zero_division=0)
            ),
            "positive_support": int(sum(truth)),
            "predicted_positive": int(sum(guesses)),
        }
        flag_reports[flag_name] = result
        flag_f1_scores.append(result["macro_f1"])

    metrics = {
        "message_intent": intent_report,
        "target_action": action_report,
        "message_flags": {
            "per_flag": flag_reports,
            "macro_f1": float(np.mean(flag_f1_scores)),
        },
        "conversation_label": label_report,
        "conversation_risk": risk_report,
    }
    metrics["selection_score"] = float(
        np.mean(
            [
                intent_report["macro_f1"],
                action_report["macro_f1"],
                metrics["message_flags"]["macro_f1"],
                label_report["macro_f1"],
                risk_report["macro_f1"],
            ]
        )
    )
    return metrics


def load_group_counts(path: Path) -> dict[str, int]:
    import csv

    groups_by_split: dict[str, set[str]] = {}
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        for row in csv.DictReader(handle):
            groups_by_split.setdefault(row["cleaned_split"], set()).add(
                row["template_group_id"]
            )
    return {
        split: len(groups)
        for split, groups in sorted(groups_by_split.items())
    }


def main() -> int:
    args = parse_args()
    set_seed(args.seed)
    print(f"Random seed: {args.seed}")
    if args.epochs < 1 or args.batch_size < 1 or args.gradient_accumulation < 1:
        raise ValueError("epochs, batch-size and gradient-accumulation must be positive.")
    if not 2 <= args.max_length <= 256:
        raise ValueError("--max-length must be between 2 and PhoBERT's 256-token limit.")
    if args.max_messages < 1:
        raise ValueError("--max-messages must be positive.")

    root = args.repo_root.resolve()
    data_dir = resolve_path(root, args.data_dir)
    groups_file = resolve_path(root, args.groups_file)
    segmenter_dir = args.segmenter_dir.expanduser()
    if not segmenter_dir.is_absolute():
        segmenter_dir = root / segmenter_dir

    device = torch.device("cuda" if torch.cuda.is_available() else "cpu")
    if device.type != "cuda" and not args.allow_cpu:
        raise RuntimeError(
            "No CUDA GPU was detected. This project should be fine-tuned in a GPU "
            "runtime such as Colab; CPU training is disabled by default. Use "
            "--allow-cpu only for a deliberate small diagnostic run."
        )

    if device.type == "cuda":
        print(f"GPU: {torch.cuda.get_device_name(0)}")
    else:
        print("WARNING: CPU diagnostic training selected.")

    output_dir = args.output_dir
    if output_dir is None:
        timestamp = datetime.now(timezone.utc).strftime("%Y%m%d_%H%M%S")
        output_dir = Path("runs") / "phobert_multitask" / f"run_{timestamp}"
    if not output_dir.is_absolute():
        output_dir = root / output_dir
    if output_dir.exists() and any(output_dir.iterdir()) and not args.overwrite:
        raise FileExistsError(
            f"Output directory is not empty: {output_dir}. Choose a new directory "
            "or pass --overwrite to replace its contents."
        )
    output_dir.mkdir(parents=True, exist_ok=True)

    merged_v1v2_splits_dir = (
        root / "ml" / "phobert_multitask" / "merged_v1v2" / "splits"
    ).resolve()
    merged_v1v2v3_splits_dir = (
        root / "ml" / "phobert_multitask" / "merged_v1v2v3" / "splits"
    ).resolve()
    if data_dir.resolve() == merged_v1v2v3_splits_dir:
        # Validate the isolated v1/v2/v3 bundle before tokenization.
        subprocess.run(
            [
                sys.executable,
                "-m",
                "ml.phobert_multitask.build_merged_dataset_v3",
                "--repo-root",
                str(root),
                "--check",
            ],
            cwd=root,
            check=True,
        )
    elif data_dir.resolve() == merged_v1v2_splits_dir:
        # Keep the existing 1,115-row experiment path unchanged.
        subprocess.run(
            [
                sys.executable,
                "-m",
                "ml.phobert_multitask.build_merged_dataset",
                "--repo-root",
                str(root),
                "--check",
            ],
            cwd=root,
            check=True,
        )
    else:
        subprocess.run(
            [
                sys.executable,
                "-m",
                "ml.phobert_multitask.validate_dataset",
                "--repo-root",
                str(root),
            ],
            cwd=root,
            check=True,
        )

    split_conversations = {
        split: load_jsonl(data_dir / f"{split}.jsonl")
        for split in ("train", "val", "test")
    }
    for split, conversations in split_conversations.items():
        if not conversations:
            raise ValueError(f"{split} split is empty.")

    risk_audit = audit_conversation_risk_coupling(split_conversations)
    print("Conversation label/risk shortcut audit:")
    print(json.dumps(risk_audit, ensure_ascii=False, indent=2))
    if risk_audit["shortcut_detected"] and not args.allow_label_risk_shortcut:
        raise RuntimeError(
            "Training stopped: conversation_risk is perfectly recoverable from "
            "conversation_label in train, validation and test. Add independently "
            "reviewed examples with legitimate label/risk variation, then rerun. "
            "Use --allow-label-risk-shortcut only for a diagnostic ablation; "
            "the resulting risk-head metrics are not deployment evidence."
        )

    if not groups_file.is_file():
        raise FileNotFoundError(
            f"Missing {groups_file}. Run validate_dataset.py and keep "
            "cleaned/template_groups.csv with the split files."
        )
    group_counts = load_group_counts(groups_file)
    print(
        "Dataset conversations:",
        {name: len(rows) for name, rows in split_conversations.items()},
    )
    print("Independent template groups:", group_counts)
    dataset_report_path = groups_file.parent / "dataset_report.json"
    dataset_report = None
    if dataset_report_path.is_file():
        with dataset_report_path.open("r", encoding="utf-8") as handle:
            dataset_report = json.load(handle)
        print("Dataset source counts:", dataset_report.get("source_counts_by_split", {}))
        print(
            "Dataset provenance warning: includes generated/synthetic examples; "
            "do not interpret validation/test metrics as real-world deployment evidence."
        )
    else:
        print(
            "Dataset warning: template-generated corpus; not verified real-world "
            "conversations. Report conversation counts and grouping-unit counts separately."
        )

    print(f"Loading tokenizer: {args.model_id}")
    tokenizer = AutoTokenizer.from_pretrained(args.model_id, use_fast=False)
    if tokenizer.pad_token_id is None:
        raise RuntimeError("PhoBERT tokenizer has no pad_token_id.")

    segmenter = VnCoreNLPWordSegmenter(segmenter_dir)
    prepared = {}
    for split, conversations in split_conversations.items():
        print(f"Segmenting/tokenizing {split}: {len(conversations)} conversations")
        prepared[split] = prepare_examples(
            conversations,
            tokenizer=tokenizer,
            segmenter=segmenter,
            max_length=args.max_length,
            max_messages=args.max_messages,
        )

    collator = ConversationCollator(tokenizer.pad_token_id)
    train_loader = DataLoader(
        ConversationDataset(prepared["train"]),
        batch_size=args.batch_size,
        shuffle=True,
        num_workers=args.num_workers,
        collate_fn=collator,
        pin_memory=(device.type == "cuda"),
    )
    val_loader = DataLoader(
        ConversationDataset(prepared["val"]),
        batch_size=args.batch_size,
        shuffle=False,
        num_workers=0,
        collate_fn=collator,
        pin_memory=(device.type == "cuda"),
    )
    test_loader = DataLoader(
        ConversationDataset(prepared["test"]),
        batch_size=args.batch_size,
        shuffle=False,
        num_workers=0,
        collate_fn=collator,
        pin_memory=(device.type == "cuda"),
    )

    print("Loading pretrained PhoBERT encoder and adding task-specific heads.")
    model = PhoBERTConversationMultiTask(
        model_name=args.model_id,
        max_messages=args.max_messages,
        pretrained=True,
        flag_head_mode=args.flag_head_mode,
    )
    if not args.no_gradient_checkpointing and hasattr(
        model.encoder, "gradient_checkpointing_enable"
    ):
        model.encoder.gradient_checkpointing_enable()
        if hasattr(model.encoder.config, "use_cache"):
            model.encoder.config.use_cache = False
    model.to(device)

    train_examples = prepared["train"]
    weights = {
        "intent": class_weights(
            [value for row in train_examples for value in row["intent_labels"]],
            len(MESSAGE_INTENTS),
            device,
        ),
        "action": class_weights(
            [value for row in train_examples for value in row["action_labels"]],
            len(TARGET_ACTIONS),
            device,
        ),
        "conversation_label": class_weights(
            [row["conversation_label"] for row in train_examples],
            len(CONVERSATION_LABELS),
            device,
        ),
        "conversation_risk": class_weights(
            [row["conversation_risk"] for row in train_examples],
            len(CONVERSATION_RISKS),
            device,
        ),
    }
    flag_pos_weight = flag_positive_weights(train_examples, device)

    encoder_parameters = list(model.encoder.parameters())
    encoder_parameter_ids = {id(parameter) for parameter in encoder_parameters}
    head_parameters = [
        parameter
        for parameter in model.parameters()
        if id(parameter) not in encoder_parameter_ids
    ]
    optimizer = torch.optim.AdamW(
        [
            {"params": encoder_parameters, "lr": args.encoder_lr},
            {"params": head_parameters, "lr": args.head_lr},
        ],
        weight_decay=args.weight_decay,
    )

    updates_per_epoch = math.ceil(len(train_loader) / args.gradient_accumulation)
    total_updates = updates_per_epoch * args.epochs
    warmup_steps = int(total_updates * args.warmup_ratio)
    scheduler = get_linear_schedule_with_warmup(
        optimizer,
        num_warmup_steps=warmup_steps,
        num_training_steps=total_updates,
    )

    amp_enabled = device.type == "cuda" and not args.no_amp
    use_bf16 = bool(
        amp_enabled
        and hasattr(torch.cuda, "is_bf16_supported")
        and torch.cuda.is_bf16_supported()
    )
    amp_dtype = torch.bfloat16 if use_bf16 else torch.float16
    scaler = torch.cuda.amp.GradScaler(
        enabled=(amp_enabled and not use_bf16)
    )

    history = []
    best_score = -1.0
    best_epoch = 0
    epochs_without_improvement = 0
    best_model_path = output_dir / "best_model.pt"

    for epoch in range(1, args.epochs + 1):
        model.train()
        total_loss = 0.0
        optimizer.zero_grad(set_to_none=True)

        for step, cpu_batch in enumerate(train_loader):
            batch = move_batch(cpu_batch, device)
            if amp_enabled:
                autocast_context = torch.autocast(
                    device_type="cuda",
                    dtype=amp_dtype,
                    enabled=True,
                )
            else:
                from contextlib import nullcontext
                autocast_context = nullcontext()

            with autocast_context:
                outputs = model(
                    input_ids=batch["input_ids"],
                    attention_mask=batch["attention_mask"],
                    message_mask=batch["message_mask"],
                    speaker_ids=batch["speaker_ids"],
                    gap_buckets=batch["gap_buckets"],
                )
                loss = calculate_loss(outputs, batch, weights, flag_pos_weight)

            total_loss += float(loss.detach().cpu())
            group_start = (step // args.gradient_accumulation) * args.gradient_accumulation
            group_size = min(
                args.gradient_accumulation,
                len(train_loader) - group_start,
            )
            scaled_loss = loss / group_size
            if scaler.is_enabled():
                scaler.scale(scaled_loss).backward()
            else:
                scaled_loss.backward()

            update_now = (
                (step + 1) % args.gradient_accumulation == 0
                or step + 1 == len(train_loader)
            )
            if update_now:
                if scaler.is_enabled():
                    scaler.unscale_(optimizer)
                torch.nn.utils.clip_grad_norm_(model.parameters(), max_norm=1.0)
                if scaler.is_enabled():
                    scaler.step(optimizer)
                    scaler.update()
                else:
                    optimizer.step()
                scheduler.step()
                optimizer.zero_grad(set_to_none=True)

            if (step + 1) % 25 == 0 or step + 1 == len(train_loader):
                print(
                    f"epoch={epoch}/{args.epochs} "
                    f"step={step + 1}/{len(train_loader)} "
                    f"loss={float(loss.detach().cpu()):.4f}"
                )

        val_metrics = evaluate(model, val_loader, device)
        mean_train_loss = total_loss / max(1, len(train_loader))
        epoch_row = {
            "epoch": epoch,
            "train_loss": mean_train_loss,
            "validation": val_metrics,
        }
        history.append(epoch_row)
        print(
            f"Epoch {epoch}: train_loss={mean_train_loss:.4f}, "
            f"validation_macro_f1_selection_score={val_metrics['selection_score']:.4f}"
        )

        if val_metrics["selection_score"] > best_score:
            best_score = val_metrics["selection_score"]
            best_epoch = epoch
            epochs_without_improvement = 0
            torch.save(
                {
                    key: value.detach().cpu()
                    for key, value in model.state_dict().items()
                },
                best_model_path,
            )
            print(f"Saved new best checkpoint: {best_model_path}")
        else:
            epochs_without_improvement += 1

        with (output_dir / "training_history.json").open("w", encoding="utf-8") as handle:
            json.dump(history, handle, ensure_ascii=False, indent=2)

        if epochs_without_improvement >= args.early_stopping_patience:
            print("Early stopping: validation score did not improve.")
            break

    if not best_model_path.is_file():
        raise RuntimeError("No checkpoint was saved; training did not produce a valid model.")

    state = torch.load(best_model_path, map_location=device, weights_only=True)
    model.load_state_dict(state)
    model.to(device)

    # The held-out test split is evaluated exactly once, after validation-based selection.
    test_metrics = evaluate(model, test_loader, device)
    print(
        f"Best epoch={best_epoch}; validation score={best_score:.4f}; "
        f"held-out test selection score={test_metrics['selection_score']:.4f}"
    )

    tokenizer.save_pretrained(output_dir)
    model.encoder.config.save_pretrained(output_dir)
    model_config = {
        "architecture": "phobert_message_encoder_plus_transformer_conversation_pooling",
        "flag_head_mode": args.flag_head_mode,
        "model_id": args.model_id,
        "max_messages": args.max_messages,
        "max_length": args.max_length,
        "context_layers": 2,
        "context_heads": 8,
        "dropout": 0.1,
        "message_intents": MESSAGE_INTENTS,
        "target_actions": TARGET_ACTIONS,
        "message_flags": MESSAGE_FLAGS,
        "conversation_labels": CONVERSATION_LABELS,
        "conversation_risks": CONVERSATION_RISKS,
        "best_epoch": best_epoch,
        "best_validation_selection_score": best_score,
        "word_segmenter": "VnCoreNLP RDRSegmenter (wseg)",
    }
    with (output_dir / "model_config.json").open("w", encoding="utf-8") as handle:
        json.dump(model_config, handle, ensure_ascii=False, indent=2)
    with (output_dir / "test_metrics.json").open("w", encoding="utf-8") as handle:
        json.dump(test_metrics, handle, ensure_ascii=False, indent=2)
    with (output_dir / "dataset_audit.json").open("w", encoding="utf-8") as handle:
        json.dump(risk_audit, handle, ensure_ascii=False, indent=2)
    run_metadata = {
        "created_utc": datetime.now(timezone.utc).isoformat(),
        "device": str(device),
        "gpu": torch.cuda.get_device_name(0) if device.type == "cuda" else None,
        "torch_version": torch.__version__,
        "best_epoch": best_epoch,
        "training_seed": args.seed,
        "dataset_audit": risk_audit,
        "diagnostic_only": bool(
            risk_audit["shortcut_detected"] and args.allow_label_risk_shortcut
        ),
        "dataset_conversations": {
            split: len(rows) for split, rows in split_conversations.items()
        },
        "dataset_template_groups": group_counts,
        "dataset_report": str(dataset_report_path) if dataset_report_path.is_file() else None,
        "dataset_source_counts": (
            dataset_report.get("source_counts_by_split", {}) if dataset_report else {}
        ),
        "dataset_provenance_warning": (
            "The corpus contains generated/synthetic examples and is not a verified "
            "sample of naturally occurring user conversations."
        ),
        "training_arguments": vars(args) | {
            "repo_root": str(root),
            "output_dir": str(output_dir),
            "segmenter_dir": str(segmenter_dir),
            "data_dir": str(data_dir),
            "groups_file": str(groups_file),
        },
    }
    run_metadata["training_arguments"] = {
        key: str(value) if isinstance(value, Path) else value
        for key, value in run_metadata["training_arguments"].items()
    }
    with (output_dir / "run_metadata.json").open("w", encoding="utf-8") as handle:
        json.dump(run_metadata, handle, ensure_ascii=False, indent=2)

    print(f"Training complete. Model and reports saved to: {output_dir}")
    print(f"Test metrics: {output_dir / 'test_metrics.json'}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
