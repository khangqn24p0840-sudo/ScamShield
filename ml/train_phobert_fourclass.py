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


def assert_no_holdout_overlap(train_df, val_df, test_df) -> None:
    train_keys = unique_keys(train_df)
    val_keys = unique_keys(val_df)
    test_keys = unique_keys(test_df)
    overlaps = {
        "train_validation": len(train_keys & val_keys),
        "train_test": len(train_keys & test_keys),
        "validation_test": len(val_keys & test_keys),
    }
    if any(overlaps.values()):
        raise ValueError(
            "Found normalized duplicate messages across train/validation/test. "
            f"Clean the splits before training: {overlaps}"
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
        "macro_f1": float(f1_score(y_true, y_pred, average="macro")),
        "weighted_f1": float(f1_score(y_true, y_pred, average="weighted")),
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
    assert_no_holdout_overlap(train_df, val_df, test_df)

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
            "f1_macro": f1_score(labels, predictions, average="macro"),
            "f1_weighted": f1_score(labels, predictions, average="weighted"),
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
