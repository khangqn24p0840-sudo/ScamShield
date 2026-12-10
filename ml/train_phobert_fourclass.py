#!/usr/bin/env python3
"""Research-only, server-side four-class PhoBERT training.

The upstream processed train/validation data mixes collected and generated
messages but does not retain a per-row synthetic marker. Training therefore
requires an explicit provenance acknowledgement.
"""
from __future__ import annotations

import argparse
import json
import re
import unicodedata
from collections import Counter
from pathlib import Path

import numpy as np
import pandas as pd
import torch
import torch.nn.functional as F
from datasets import Dataset
from sklearn.metrics import accuracy_score, classification_report, confusion_matrix, f1_score
from transformers import (
    AutoModelForSequenceClassification,
    AutoTokenizer,
    DataCollatorWithPadding,
    Trainer,
    TrainingArguments,
)

LABELS = ["legitimate", "phishing", "scam_loan", "promotion"]
LABEL_TO_ID = {label: index for index, label in enumerate(LABELS)}


def norm(text: str) -> str:
    value = unicodedata.normalize("NFD", str(text).casefold())
    value = "".join(ch for ch in value if unicodedata.category(ch) != "Mn")
    value = value.replace("đ", "d")
    return " ".join(re.findall(r"[a-z0-9]+", value))


def load_split(path: Path) -> pd.DataFrame:
    frame = pd.read_csv(path, keep_default_na=False)
    if not {"message", "label"}.issubset(frame.columns):
        raise ValueError(f"{path}: expected message,label columns")
    frame["message"] = frame["message"].astype(str).str.strip()
    frame["label"] = frame["label"].astype(str).str.strip()
    if (frame["message"] == "").any():
        raise ValueError(f"{path}: contains empty messages")
    invalid = sorted(set(frame["label"]) - set(LABELS))
    if invalid:
        raise ValueError(f"{path}: unknown labels: {invalid}")
    return frame


def unique_keys(frame: pd.DataFrame) -> set[str]:
    return {norm(value) for value in frame["message"] if norm(value)}


def near_duplicate_overlap_count(left_df: pd.DataFrame, right_df: pd.DataFrame, threshold: float = 0.90) -> int:
    """Count cross-split token-set near-duplicate pairs without quadratic all-pairs scans."""
    right_sets = [
        set(norm(text).split())
        for text in right_df["message"].astype(str).tolist()
    ]
    inverted: dict[str, list[int]] = {}
    for index, tokens in enumerate(right_sets):
        for token in tokens:
            inverted.setdefault(token, []).append(index)

    overlap_pairs = 0
    for text in left_df["message"].astype(str).tolist():
        tokens = set(norm(text).split())
        if not tokens:
            continue
        candidates: set[int] = set()
        for token in tokens:
            candidates.update(inverted.get(token, []))
        for index in candidates:
            other = right_sets[index]
            if not other or min(len(tokens), len(other)) / max(len(tokens), len(other)) < threshold:
                continue
            if len(tokens & other) / len(tokens | other) >= threshold:
                overlap_pairs += 1
    return overlap_pairs


def assert_no_holdout_overlap(train_df, val_df, test_df, adversarial_df=None) -> None:
    """Keep clean splits independent and verify adversarial rows belong only to test cases."""
    frames = {
        "train": train_df,
        "validation": val_df,
        "test": test_df,
    }
    keys = {name: unique_keys(frame) for name, frame in frames.items()}
    internal_duplicates = {
        name: len(frame) - len(keys[name])
        for name, frame in frames.items()
    }
    if any(internal_duplicates.values()):
        raise ValueError(
            "Duplicate normalized messages remain inside a clean split: "
            f"{internal_duplicates}"
        )

    overlaps = {
        "train_validation": len(keys["train"] & keys["validation"]),
        "train_test": len(keys["train"] & keys["test"]),
        "validation_test": len(keys["validation"] & keys["test"]),
    }
    if any(overlaps.values()):
        raise ValueError(
            "Found normalized duplicate messages across clean train/validation/test. "
            f"Rebuild the splits before training: {overlaps}"
        )

    clean_pairs = (
        ("train", train_df, "validation", val_df),
        ("train", train_df, "test", test_df),
        ("validation", val_df, "test", test_df),
    )
    near_overlaps = {
        f"{left_name}_{right_name}": near_duplicate_overlap_count(left, right)
        for left_name, left, right_name, right in clean_pairs
    }
    if any(near_overlaps.values()):
        raise ValueError(
            "Near-duplicate message templates cross clean splits (token-set Jaccard >= 0.90): "
            f"{near_overlaps}. Rebuild grouped splits before training."
        )

    if adversarial_df is None:
        return
    if "original_message" not in adversarial_df.columns:
        raise ValueError(
            "Adversarial CSV must retain original_message so each transformed row "
            "can be traced to the clean held-out test set."
        )

    adv_keys = unique_keys(adversarial_df)
    if len(adversarial_df) != len(adv_keys):
        raise ValueError("Duplicate normalized messages remain inside adversarial test.")
    adv_train_overlap = len(adv_keys & keys["train"])
    adv_val_overlap = len(adv_keys & keys["validation"])
    adv_train_near = near_duplicate_overlap_count(adversarial_df, train_df)
    adv_val_near = near_duplicate_overlap_count(adversarial_df, val_df)
    if adv_train_overlap or adv_val_overlap or adv_train_near or adv_val_near:
        raise ValueError(
            "Adversarial test overlaps training/validation data: "
            f"exact_train={adv_train_overlap}, exact_validation={adv_val_overlap}, "
            f"near_train={adv_train_near}, near_validation={adv_val_near}"
        )

    test_labels = {
        norm(message): label
        for message, label in zip(test_df["message"], test_df["label"])
    }
    seen_originals = set()
    invalid_links = []
    label_mismatches = []
    for row_number, row in enumerate(adversarial_df.itertuples(index=False), start=2):
        original_key = norm(str(getattr(row, "original_message", "")))
        if not original_key or original_key not in test_labels:
            invalid_links.append(row_number)
            continue
        if original_key in seen_originals:
            raise ValueError(
                f"More than one adversarial row points to the same clean test message: {original_key[:80]}"
            )
        seen_originals.add(original_key)
        if str(row.label) != str(test_labels[original_key]):
            label_mismatches.append(row_number)

    if invalid_links or label_mismatches:
        raise ValueError(
            "Adversarial linkage is invalid: "
            f"unmatched originals={invalid_links[:10]}, "
            f"label mismatches={label_mismatches[:10]}"
        )
    if len(adversarial_df) < 0.90 * len(test_df):
        raise ValueError(
            f"Adversarial test covers only {len(adversarial_df)}/{len(test_df)} clean test rows."
        )


def to_dataset(frame: pd.DataFrame, tokenizer, max_length: int) -> Dataset:
    texts = frame["message"].tolist()
    labels = [LABEL_TO_ID[label] for label in frame["label"]]
    dataset = Dataset.from_dict({"text": texts, "labels": labels})
    return dataset.map(
        lambda batch: tokenizer(batch["text"], truncation=True, max_length=max_length),
        batched=True,
        remove_columns=["text"],
    )


class WeightedTrainer(Trainer):
    def __init__(self, *args, class_weights: torch.Tensor, **kwargs):
        self.class_weights = class_weights
        super().__init__(*args, **kwargs)

    def compute_loss(self, model, inputs, return_outputs=False, num_items_in_batch=None):
        labels = inputs["labels"]
        model_inputs = {key: value for key, value in inputs.items() if key != "labels"}
        outputs = model(**model_inputs)
        loss = F.cross_entropy(
            outputs.logits,
            labels,
            weight=self.class_weights.to(outputs.logits.device),
        )
        return (loss, outputs) if return_outputs else loss


def score_predictions(trainer, dataset, frame: pd.DataFrame, name: str) -> dict:
    result = trainer.predict(dataset)
    y_true = np.asarray([LABEL_TO_ID[label] for label in frame["label"]], dtype=np.int64)
    y_pred = np.argmax(result.predictions, axis=-1)
    return {
        "name": name,
        "samples": int(len(y_true)),
        "accuracy": float(accuracy_score(y_true, y_pred)),
        "macro_f1": float(f1_score(
            y_true, y_pred, labels=list(range(len(LABELS))),
            average="macro", zero_division=0
        )),
        "weighted_f1": float(f1_score(y_true, y_pred, average="weighted", zero_division=0)),
        "confusion_matrix": confusion_matrix(y_true, y_pred, labels=list(range(len(LABELS)))).tolist(),
        "classification_report": classification_report(
            y_true,
            y_pred,
            labels=list(range(len(LABELS))),
            target_names=LABELS,
            output_dict=True,
            zero_division=0,
        ),
    }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--train-csv", required=True, type=Path)
    parser.add_argument("--val-csv", required=True, type=Path)
    parser.add_argument("--test-csv", required=True, type=Path)
    parser.add_argument("--adversarial-csv", type=Path)
    parser.add_argument("--output-dir", type=Path, default=Path("phobert-fourclass-server"))
    parser.add_argument("--model-id", default="vinai/phobert-base-v2")
    parser.add_argument("--epochs", type=int, default=5)
    parser.add_argument("--batch-size", type=int, default=16)
    parser.add_argument("--max-length", type=int, default=256)
    parser.add_argument("--learning-rate", type=float, default=2e-5)
    parser.add_argument(
        "--acknowledge-unmarked-synthetic",
        action="store_true",
        help="Acknowledge that upstream train/validation CSVs mix generated and collected messages.",
    )
    args = parser.parse_args()

    if not args.acknowledge_unmarked_synthetic:
        parser.error(
            "Upstream training CSVs lack a per-row synthetic marker. "
            "Read ml/README_PHOBERT_4CLASS.md and pass "
            "--acknowledge-unmarked-synthetic to continue."
        )

    train_df = load_split(args.train_csv)
    val_df = load_split(args.val_csv)
    test_df = load_split(args.test_csv)
    adv_df = load_split(args.adversarial_csv) if args.adversarial_csv else None
    assert_no_holdout_overlap(train_df, val_df, test_df, adv_df)

    train_counts = Counter(train_df["label"])
    if set(train_counts) != set(LABELS):
        raise ValueError(f"Training split must contain all four labels; found {dict(train_counts)}")

    device = "cuda" if torch.cuda.is_available() else "cpu"
    tokenizer = AutoTokenizer.from_pretrained(args.model_id)
    label2id = {label: index for index, label in enumerate(LABELS)}
    id2label = {index: label for label, index in label2id.items()}
    model = AutoModelForSequenceClassification.from_pretrained(
        args.model_id,
        num_labels=len(LABELS),
        label2id=label2id,
        id2label=id2label,
    )

    train_dataset = to_dataset(train_df, tokenizer, args.max_length)
    val_dataset = to_dataset(val_df, tokenizer, args.max_length)
    test_dataset = to_dataset(test_df, tokenizer, args.max_length)
    adv_dataset = to_dataset(adv_df, tokenizer, args.max_length) if adv_df is not None else None

    counts = np.asarray([train_counts[label] for label in LABELS], dtype=np.float32)
    weights = torch.tensor(len(train_df) / (len(LABELS) * counts), dtype=torch.float32)

    args.output_dir.mkdir(parents=True, exist_ok=True)
    training_args = TrainingArguments(
        output_dir=str(args.output_dir / "checkpoints"),
        learning_rate=args.learning_rate,
        per_device_train_batch_size=args.batch_size,
        per_device_eval_batch_size=args.batch_size,
        num_train_epochs=args.epochs,
        weight_decay=0.01,
        eval_strategy="epoch",
        save_strategy="epoch",
        load_best_model_at_end=True,
        metric_for_best_model="f1_macro",
        greater_is_better=True,
        save_total_limit=2,
        fp16=(device == "cuda"),
        report_to="none",
        seed=42,
    )

    def compute_metrics(eval_pred):
        logits, labels = eval_pred
        predictions = np.argmax(logits, axis=-1)
        return {
            "accuracy": accuracy_score(labels, predictions),
            "f1_macro": f1_score(
                labels, predictions, labels=list(range(len(LABELS))),
                average="macro", zero_division=0
            ),
            "f1_weighted": f1_score(labels, predictions, average="weighted", zero_division=0),
        }

    trainer = WeightedTrainer(
        model=model,
        args=training_args,
        train_dataset=train_dataset,
        eval_dataset=val_dataset,
        processing_class=tokenizer,
        data_collator=DataCollatorWithPadding(tokenizer=tokenizer),
        compute_metrics=compute_metrics,
        class_weights=weights,
    )
    trainer.train()

    # The clean/adversarial test sets are evaluated only after training and model selection.
    clean_metrics = score_predictions(trainer, test_dataset, test_df, "clean_test")
    adversarial_metrics = (
        score_predictions(trainer, adv_dataset, adv_df, "adversarial_test")
        if adv_dataset is not None else None
    )

    model_dir = args.output_dir / "model"
    trainer.save_model(str(model_dir))
    tokenizer.save_pretrained(str(model_dir))
    report = {
        "model_id": args.model_id,
        "labels": LABELS,
        "device": device,
        "train_samples": int(len(train_df)),
        "validation_samples": int(len(val_df)),
        "test_samples": int(len(test_df)),
        "train_label_counts": {label: int(train_counts[label]) for label in LABELS},
        "class_weights": {label: float(weights[i]) for i, label in enumerate(LABELS)},
        "clean_test": clean_metrics,
        "adversarial_test": adversarial_metrics,
        "limitations": [
            "Four-class labels are heuristic derivatives of an original binary label.",
            "Upstream training data mixes collected and generated examples without a per-row provenance marker.",
            "Adversarial transformations are simulated and do not represent every evasion tactic.",
            "This checkpoint is a server-side research model; it is not wired into the Android app.",
        ],
    }
    (args.output_dir / "metrics.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    print(json.dumps(report, ensure_ascii=False, indent=2))
    print(f"Model saved to: {model_dir}")


if __name__ == "__main__":
    main()
