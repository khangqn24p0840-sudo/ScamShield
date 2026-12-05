#!/usr/bin/env python3
"""Audit the upstream four-class dataset and evaluate ScamShield's binary TFLite baseline.

This script does not copy upstream datasets into the repository. It reports
data quality, provenance, split overlap, label consistency, and binary metrics.
"""
from __future__ import annotations

import argparse
import csv
import json
import re
import unicodedata
from collections import Counter
from pathlib import Path

import numpy as np
from flatbuffers import encode, number_types as N, table

from features import DIM, featurize_many

LABELS = ("legitimate", "phishing", "scam_loan", "promotion")


def load_rows(path: Path) -> tuple[list[dict[str, str]], list[str]]:
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        fields = list(reader.fieldnames or [])
        rows = list(reader)
    if "message" not in fields or "label" not in fields:
        raise ValueError(f"{path}: expected message,label columns; got {fields}")
    if not rows:
        raise ValueError(f"{path}: empty CSV")
    for index, row in enumerate(rows, start=2):
        message = (row.get("message") or "").strip()
        label = (row.get("label") or "").strip()
        if not message:
            raise ValueError(f"{path}: empty message at row {index}")
        if label not in LABELS:
            raise ValueError(f"{path}: unknown label {label!r} at row {index}")
        row["message"] = message
        row["label"] = label
    return rows, fields


def normalized(text: str) -> str:
    value = unicodedata.normalize("NFD", text.casefold())
    value = "".join(ch for ch in value if unicodedata.category(ch) != "Mn")
    value = value.replace("đ", "d")
    return " ".join(re.findall(r"[a-z0-9]+", value))


def duplicate_count(rows: list[dict[str, str]], key: str = "message") -> int:
    values = [normalized(row.get(key, "")) for row in rows]
    values = [value for value in values if value]
    return len(values) - len(set(values))


def cross_overlap(left: list[dict[str, str]], right: list[dict[str, str]]) -> int:
    a = {normalized(row["message"]) for row in left}
    b = {normalized(row["message"]) for row in right}
    return len(a & b)


def count_by_label(rows: list[dict[str, str]]) -> dict[str, int]:
    counts = Counter(row["label"] for row in rows)
    return {label: counts.get(label, 0) for label in LABELS}


def vector(t: table.Table, slot: int) -> tuple[int, int]:
    off = t.Offset(4 + 2 * slot)
    if not off:
        return 0, 0
    return t.Vector(off), t.VectorLen(off)


def table_at(blob: bytes, t: table.Table, slot: int, index: int) -> table.Table:
    start, length = vector(t, slot)
    if index < 0 or index >= length:
        raise ValueError(f"FlatBuffer vector index {index} outside length {length}")
    return table.Table(blob, t.Indirect(start + 4 * index))


def get_buffer_bytes(blob: bytes, root: table.Table, index: int) -> bytes:
    item = table_at(blob, root, 4, index)
    start, length = vector(item, 0)
    return blob[start:start + length] if length else b""


def read_binary_logistic_tflite(path: Path) -> tuple[np.ndarray, float]:
    blob = path.read_bytes()
    if len(blob) < 8 or blob[4:8] != b"TFL3":
        raise ValueError(f"{path}: not a TFLite model (missing TFL3 header)")
    root = table.Table(blob, encode.Get(N.UOffsetTFlags.packer_type, blob, 0))
    weights = np.frombuffer(get_buffer_bytes(blob, root, 1), dtype="<f4").copy()
    bias = np.frombuffer(get_buffer_bytes(blob, root, 2), dtype="<f4").copy()
    if weights.size != DIM or bias.size != 1:
        raise ValueError(
            f"Expected binary logistic model with {DIM} weights and 1 bias; "
            f"found {weights.size} weights and {bias.size} biases."
        )
    return weights, float(bias[0])


def binary_metrics(y_true: np.ndarray, y_pred: np.ndarray) -> dict:
    tp = int(np.sum((y_true == 1) & (y_pred == 1)))
    fp = int(np.sum((y_true == 0) & (y_pred == 1)))
    fn = int(np.sum((y_true == 1) & (y_pred == 0)))
    tn = int(np.sum((y_true == 0) & (y_pred == 0)))
    precision = tp / (tp + fp) if tp + fp else 0.0
    recall = tp / (tp + fn) if tp + fn else 0.0
    f1 = 2 * precision * recall / (precision + recall) if precision + recall else 0.0
    total = tp + fp + fn + tn
    return {
        "n": total,
        "tp": tp,
        "fp": fp,
        "fn": fn,
        "tn": tn,
        "accuracy": round((tp + tn) / total, 4) if total else 0.0,
        "precision": round(precision, 4),
        "recall": round(recall, 4),
        "f1": round(f1, 4),
        "fpr": round(fp / (fp + tn), 4) if fp + tn else 0.0,
    }


def evaluate(rows: list[dict[str, str]], weights: np.ndarray, bias: float) -> dict:
    texts = [row["message"] for row in rows]
    y = np.asarray([0 if row["label"] == "legitimate" else 1 for row in rows], dtype=np.int32)
    x = featurize_many(texts)
    logits = np.clip(x @ weights + bias, -60.0, 60.0)
    probabilities = 1.0 / (1.0 + np.exp(-logits))
    predictions = (probabilities >= 0.5).astype(np.int32)
    result = binary_metrics(y, predictions)
    result["subtype_detection_rate"] = {}
    for label in LABELS[1:]:
        indexes = [i for i, row in enumerate(rows) if row["label"] == label]
        caught = int(sum(predictions[i] == 1 for i in indexes))
        result["subtype_detection_rate"][label] = {
            "caught": caught,
            "total": len(indexes),
            "recall": round(caught / len(indexes), 4) if indexes else None,
        }
    return result


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--train-csv", required=True, type=Path)
    parser.add_argument("--val-csv", required=True, type=Path)
    parser.add_argument("--test-csv", required=True, type=Path)
    parser.add_argument("--adversarial-csv", required=True, type=Path)
    parser.add_argument("--model", required=True, type=Path)
    parser.add_argument("--output", required=True, type=Path)
    args = parser.parse_args()

    train, train_fields = load_rows(args.train_csv)
    val, val_fields = load_rows(args.val_csv)
    test, test_fields = load_rows(args.test_csv)
    adversarial, adversarial_fields = load_rows(args.adversarial_csv)

    original_label_mismatches = None
    if "original_label" in test_fields:
        mismatches = 0
        for row in test:
            expected = "0" if row.get("label") == "legitimate" else "1"
            if str(row.get("original_label", "")).strip() != expected:
                mismatches += 1
        original_label_mismatches = mismatches

    adversarial_linkage = None
    if "original_message" in adversarial_fields:
        originals = {normalized(row["message"]): row["label"] for row in test}
        matched = 0
        wrong_labels = 0
        for row in adversarial:
            key = normalized(row.get("original_message", ""))
            if key in originals:
                matched += 1
                if originals[key] != row["label"]:
                    wrong_labels += 1
        adversarial_linkage = {
            "matched_to_clean_test": matched,
            "adversarial_rows": len(adversarial),
            "label_mismatches": wrong_labels,
        }

    weights, bias = read_binary_logistic_tflite(args.model)
    report = {
        "dataset": {
            "source": "tocong282/vietnamese-fraud-detection",
            "source_url": "https://github.com/tocong282/vietnamese-fraud-detection",
            "train_rows": len(train),
            "validation_rows": len(val),
            "clean_test_rows": len(test),
            "adversarial_test_rows": len(adversarial),
            "train_label_counts": count_by_label(train),
            "validation_label_counts": count_by_label(val),
            "clean_test_label_counts": count_by_label(test),
            "adversarial_test_label_counts": count_by_label(adversarial),
            "training_has_synthetic_provenance_column": any(
                name in train_fields for name in ("is_synthetic", "synthetic", "source_type")
            ),
            "original_label_mismatches_after_binary_collapse": original_label_mismatches,
            "adversarial_linkage": adversarial_linkage,
        },
        "duplicate_audit_normalized_text": {
            "train_internal": duplicate_count(train),
            "validation_internal": duplicate_count(val),
            "clean_test_internal": duplicate_count(test),
            "adversarial_internal": duplicate_count(adversarial),
            "train_validation_overlap": cross_overlap(train, val),
            "train_clean_test_overlap": cross_overlap(train, test),
            "validation_clean_test_overlap": cross_overlap(val, test),
        },
        "baseline_model": {
            "description": "ScamShield's existing binary TFLite logistic-regression model",
            "model_path": str(args.model),
            "threshold": 0.5,
            "clean_test_binary_metrics": evaluate(test, weights, bias),
            "adversarial_test_binary_metrics": evaluate(adversarial, weights, bias),
        },
        "interpretation": [
            "The current TFLite model is binary; it cannot identify which of the three non-legitimate subtypes is present.",
            "The upstream training CSV does not expose a per-row synthetic-data marker, so the synthetic share cannot be audited precisely.",
            "Four-class labels are heuristic derivatives of an original binary label, not independently human-verified ground truth.",
            "Published PhoBERT metrics in the upstream README were not reproduced by this audit.",
        ],
    }
    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
