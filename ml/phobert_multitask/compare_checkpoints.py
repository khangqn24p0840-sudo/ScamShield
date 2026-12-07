#!/usr/bin/env python3
"""Compare multiple ScamShield PhoBERT checkpoints on one identical JSONL split."""
from __future__ import annotations

import argparse
import json
from pathlib import Path
from typing import Any

import numpy as np
import torch
from sklearn.metrics import (
    accuracy_score,
    classification_report,
    confusion_matrix,
    f1_score,
    precision_score,
    recall_score,
)
from torch.utils.data import DataLoader
from transformers import AutoTokenizer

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


def parse_model_spec(value: str) -> tuple[str, Path]:
    if "=" not in value:
        raise argparse.ArgumentTypeError("Model must be NAME=/path/to/checkpoint")
    name, raw_path = value.split("=", 1)
    name = name.strip()
    path = Path(raw_path).expanduser()
    if not name or not raw_path.strip():
        raise argparse.ArgumentTypeError("Model name and directory must be non-empty")
    return name, path


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--input-jsonl", type=Path, required=True)
    parser.add_argument("--segmenter-dir", type=Path, required=True)
    parser.add_argument("--output-json", type=Path, required=True)
    parser.add_argument(
        "--model", action="append", type=parse_model_spec, required=True,
        help="Repeat as NAME=/path/to/model_dir. First model is the reference.",
    )
    parser.add_argument("--batch-size", type=int, default=2)
    parser.add_argument("--device", choices=("auto", "cpu", "cuda"), default="auto")
    parser.add_argument("--flag-threshold", type=float, default=0.5)
    return parser.parse_args()


def report_multiclass(y_true: list[int], y_pred: list[int], labels: list[str]) -> dict[str, Any]:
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
def evaluate_model(
    model_name: str,
    model_dir: Path,
    conversations: list[dict[str, Any]],
    segmenter: VnCoreNLPWordSegmenter,
    device: torch.device,
    batch_size: int,
    flag_threshold: float,
) -> dict[str, Any]:
    model_dir = model_dir.resolve()
    config_path = model_dir / "model_config.json"
    weights_path = model_dir / "best_model.pt"
    if not config_path.is_file() or not weights_path.is_file():
        raise FileNotFoundError(
            f"{model_name}: model_dir must contain model_config.json and best_model.pt: {model_dir}"
        )
    with config_path.open("r", encoding="utf-8") as handle:
        config = json.load(handle)

    tokenizer = AutoTokenizer.from_pretrained(model_dir, use_fast=False)
    if tokenizer.pad_token_id is None:
        raise RuntimeError(f"{model_name}: tokenizer has no pad_token_id")

    examples = prepare_examples(
        conversations,
        tokenizer=tokenizer,
        segmenter=segmenter,
        max_length=int(config["max_length"]),
        max_messages=int(config["max_messages"]),
    )
    loader = DataLoader(
        ConversationDataset(examples),
        batch_size=batch_size,
        shuffle=False,
        num_workers=0,
        collate_fn=ConversationCollator(tokenizer.pad_token_id),
        pin_memory=(device.type == "cuda"),
    )

    model = PhoBERTConversationMultiTask(
        model_name=config["model_id"],
        max_messages=int(config["max_messages"]),
        pretrained=False,
        config_source=str(model_dir),
        dropout=float(config.get("dropout", 0.1)),
        context_layers=int(config.get("context_layers", 2)),
        context_heads=int(config.get("context_heads", 8)),
        flag_head_mode=config.get("flag_head_mode", "contextual"),
    )
    state = torch.load(weights_path, map_location=device, weights_only=True)
    model.load_state_dict(state)
    model.to(device)
    model.eval()

    truths: dict[str, list[int]] = {
        "intent": [], "action": [], "conversation_label": [], "conversation_risk": [],
    }
    predictions: dict[str, list[int]] = {key: [] for key in truths}
    flag_truth: list[list[int]] = []
    flag_predictions: list[list[int]] = []
    per_message: list[dict[str, Any]] = []
    processed_conversations = 0

    for batch in loader:
        batch = {
            key: value.to(device, non_blocking=True)
            for key, value in batch.items()
        }
        outputs = model(
            input_ids=batch["input_ids"],
            attention_mask=batch["attention_mask"],
            message_mask=batch["message_mask"],
            speaker_ids=batch["speaker_ids"],
            gap_buckets=batch["gap_buckets"],
        )

        intent_pred = outputs["intent_logits"].argmax(-1).cpu().tolist()
        action_pred = outputs["action_logits"].argmax(-1).cpu().tolist()
        flags_pred = (
            torch.sigmoid(outputs["flags_logits"]) >= flag_threshold
        ).to(torch.int64).cpu().tolist()
        label_pred = outputs["conversation_label_logits"].argmax(-1).cpu().tolist()
        risk_pred = outputs["conversation_risk_logits"].argmax(-1).cpu().tolist()

        intent_true = batch["intent_labels"].cpu().tolist()
        action_true = batch["action_labels"].cpu().tolist()
        flags_true = batch["flag_labels"].to(torch.int64).cpu().tolist()
        mask = batch["message_mask"].cpu().tolist()
        label_true = batch["conversation_label"].cpu().tolist()
        risk_true = batch["conversation_risk"].cpu().tolist()

        for row_index, valid_mask in enumerate(mask):
            conversation = conversations[processed_conversations]
            example = examples[processed_conversations]
            cid = str(conversation.get("conversation_id", ""))
            valid_count = sum(bool(value) for value in valid_mask)

            for key, actual_row, predicted_row in (
                ("intent", intent_true[row_index], intent_pred[row_index]),
                ("action", action_true[row_index], action_pred[row_index]),
            ):
                truths[key].extend(actual_row[:valid_count])
                predictions[key].extend(predicted_row[:valid_count])

            for message_index in range(valid_count):
                actual_flags = flags_true[row_index][message_index]
                predicted_flags = flags_pred[row_index][message_index]
                flag_truth.append(actual_flags)
                flag_predictions.append(predicted_flags)
                source_message = conversation["messages"][message_index]
                predicted_message = {
                    "conversation_id": cid,
                    "turn_id": source_message.get("turn_id", message_index + 1),
                    "speaker": source_message.get("speaker"),
                    "text": source_message.get("text"),
                    "flags": {},
                }
                for flag_index, flag_name in enumerate(MESSAGE_FLAGS):
                    predicted_message["flags"][flag_name] = {
                        "gold": int(actual_flags[flag_index]),
                        "predicted": int(predicted_flags[flag_index]),
                    }
                per_message.append(predicted_message)

            truths["conversation_label"].append(label_true[row_index])
            predictions["conversation_label"].append(label_pred[row_index])
            truths["conversation_risk"].append(risk_true[row_index])
            predictions["conversation_risk"].append(risk_pred[row_index])
            processed_conversations += 1

    if processed_conversations != len(conversations):
        raise RuntimeError(
            f"{model_name}: processed {processed_conversations} conversations, "
            f"expected {len(conversations)}"
        )

    message_flag_truth = np.asarray(flag_truth, dtype=np.int64)
    message_flag_pred = np.asarray(flag_predictions, dtype=np.int64)
    flag_reports: dict[str, Any] = {}
    for flag_index, flag_name in enumerate(MESSAGE_FLAGS):
        y_true = message_flag_truth[:, flag_index].tolist()
        y_pred = message_flag_pred[:, flag_index].tolist()
        tn, fp, fn, tp = confusion_matrix(y_true, y_pred, labels=[0, 1]).ravel()
        false_positive_rows = []
        false_negative_rows = []
        for item in per_message:
            pair = item["flags"][flag_name]
            if pair["gold"] == 0 and pair["predicted"] == 1:
                false_positive_rows.append({
                    "conversation_id": item["conversation_id"],
                    "turn_id": item["turn_id"],
                    "speaker": item["speaker"],
                    "text": item["text"],
                })
            elif pair["gold"] == 1 and pair["predicted"] == 0:
                false_negative_rows.append({
                    "conversation_id": item["conversation_id"],
                    "turn_id": item["turn_id"],
                    "speaker": item["speaker"],
                    "text": item["text"],
                })
        flag_reports[flag_name] = {
            "accuracy": float(accuracy_score(y_true, y_pred)),
            "macro_f1": float(f1_score(y_true, y_pred, average="macro", zero_division=0)),
            "positive_precision": float(precision_score(y_true, y_pred, zero_division=0)),
            "positive_recall": float(recall_score(y_true, y_pred, zero_division=0)),
            "positive_f1": float(f1_score(y_true, y_pred, zero_division=0)),
            "support_positive": int(sum(y_true)),
            "predicted_positive": int(sum(y_pred)),
            "confusion_matrix": {
                "true_negative": int(tn),
                "false_positive": int(fp),
                "false_negative": int(fn),
                "true_positive": int(tp),
            },
            "false_positive_examples": false_positive_rows,
            "false_negative_examples": false_negative_rows,
        }

    metrics = {
        "message_intent": report_multiclass(
            truths["intent"], predictions["intent"], MESSAGE_INTENTS
        ),
        "target_action": report_multiclass(
            truths["action"], predictions["action"], TARGET_ACTIONS
        ),
        "conversation_label": report_multiclass(
            truths["conversation_label"], predictions["conversation_label"], CONVERSATION_LABELS
        ),
        "conversation_risk": report_multiclass(
            truths["conversation_risk"], predictions["conversation_risk"], CONVERSATION_RISKS
        ),
        "message_flags": flag_reports,
    }

    return {
        "model_name": model_name,
        "model_dir": str(model_dir),
        "best_epoch": config.get("best_epoch"),
        "conversation_count": len(conversations),
        "message_count": len(per_message),
        "metrics": metrics,
    }


def main() -> int:
    args = parse_args()
    if args.batch_size < 1:
        raise ValueError("--batch-size must be positive")
    if not 0.0 < args.flag_threshold < 1.0:
        raise ValueError("--flag-threshold must be between 0 and 1")
    names = [name for name, _ in args.model]
    if len(set(names)) != len(names):
        raise ValueError("Model names must be unique")

    input_path = args.input_jsonl.expanduser().resolve()
    segmenter_dir = args.segmenter_dir.expanduser().resolve()
    conversations = load_jsonl(input_path)
    if not conversations:
        raise ValueError("Input JSONL is empty")

    device_name = args.device
    if device_name == "auto":
        device_name = "cuda" if torch.cuda.is_available() else "cpu"
    if device_name == "cuda" and not torch.cuda.is_available():
        raise RuntimeError("CUDA was requested but no CUDA device is available")
    device = torch.device(device_name)

    print(f"Input: {input_path}")
    print(f"Conversations: {len(conversations)}")
    print(f"Device: {device}")
    print("Starting VnCoreNLP once for all checkpoints...")
    segmenter = VnCoreNLPWordSegmenter(segmenter_dir)
    print("VnCoreNLP ready.")

    reports = {}
    for name, model_dir in args.model:
        print(f"Evaluating {name}: {model_dir}")
        reports[name] = evaluate_model(
            name, model_dir, conversations, segmenter, device,
            args.batch_size, args.flag_threshold,
        )

    reference_name = args.model[0][0]
    reference = reports[reference_name]["metrics"]
    deltas: dict[str, Any] = {}
    for name, _ in args.model[1:]:
        current = reports[name]["metrics"]
        tasks: dict[str, Any] = {}
        for task in (
            "message_intent", "target_action", "conversation_label", "conversation_risk",
        ):
            tasks[task] = {
                metric: round(
                    current[task][metric] - reference[task][metric], 8
                )
                for metric in ("accuracy", "macro_f1")
            }
        flag_deltas = {}
        for flag in MESSAGE_FLAGS:
            flag_deltas[flag] = {
                metric: round(
                    current["message_flags"][flag][metric]
                    - reference["message_flags"][flag][metric],
                    8,
                )
                for metric in ("macro_f1", "positive_precision", "positive_recall", "positive_f1")
            }
        tasks["message_flags"] = flag_deltas
        deltas[name] = {"reference_model": reference_name, "deltas": tasks}

    output = {
        "title": "ScamShield PhoBERT same-split checkpoint comparison",
        "input_jsonl": str(input_path),
        "conversation_count": len(conversations),
        "device": str(device),
        "flag_threshold": args.flag_threshold,
        "reference_model": reference_name,
        "model_reports": reports,
        "deltas_vs_reference": deltas,
        "limitations": [
            "All compared models are evaluated on the exact same input JSONL in this run.",
            "Do not tune the flag threshold on a held-out test set.",
            "Synthetic corpus metrics do not establish real-world generalisation.",
            "False-positive and false-negative examples are review aids; verify their gold labels before drawing conclusions.",
        ],
    }
    output_path = args.output_json.expanduser().resolve()
    output_path.parent.mkdir(parents=True, exist_ok=True)
    output_path.write_text(
        json.dumps(output, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print("Saved comparison:", output_path)
    print("Comparison completed successfully.")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
