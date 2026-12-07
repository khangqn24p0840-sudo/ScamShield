"""Audit whether conversation risk can be trivially inferred from conversation labels.

This is a dataset diagnostic, not a model metric. A perfect label->risk baseline
means the current corpus does not independently test the conversation-risk head.
"""

from __future__ import annotations

import json
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

CONVERSATION_LABELS = (
    "MULTI_TURN_ESCALATION",
    "SINGLE_DIRECT_REQUEST",
    "REPORT_ONLY",
    "SAFETY_DISCUSSION",
    "NORMAL_CONVERSATION",
    "INSUFFICIENT_CONTEXT",
)
CONVERSATION_RISKS = ("SCAM_LIKELY", "BENIGN", "UNCERTAIN")


def _read_jsonl(path: Path) -> list[dict[str, Any]]:
    if not path.is_file():
        raise FileNotFoundError(f"Missing split file: {path}")
    rows: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, start=1):
            if not line.strip():
                continue
            try:
                item = json.loads(line)
            except json.JSONDecodeError as exc:
                raise ValueError(f"Invalid JSON at {path}:{line_number}: {exc}") from exc
            if not isinstance(item, dict):
                raise ValueError(f"Expected an object at {path}:{line_number}")
            rows.append(item)
    if not rows:
        raise ValueError(f"Split is empty: {path}")
    return rows


def _macro_f1(
    truth: list[str],
    predicted: list[str],
    labels: tuple[str, ...] = CONVERSATION_RISKS,
) -> float:
    scores = []
    for label in labels:
        tp = sum(t == label and p == label for t, p in zip(truth, predicted))
        fp = sum(t != label and p == label for t, p in zip(truth, predicted))
        fn = sum(t == label and p != label for t, p in zip(truth, predicted))
        denominator = 2 * tp + fp + fn
        scores.append((2 * tp / denominator) if denominator else 0.0)
    return sum(scores) / len(scores)


def _score_baseline(
    rows: list[dict[str, Any]],
    mapping: dict[str, str],
    fallback: str,
) -> dict[str, Any]:
    truth = [str(row["conversation_risk"]) for row in rows]
    predicted = [
        mapping.get(str(row["conversation_label"]), fallback)
        for row in rows
    ]
    correct = sum(t == p for t, p in zip(truth, predicted))
    return {
        "count": len(rows),
        "accuracy": correct / len(rows),
        "macro_f1": _macro_f1(truth, predicted),
        "correct": correct,
        "incorrect": len(rows) - correct,
    }


def audit_conversation_risk_coupling(
    splits: dict[str, list[dict[str, Any]]],
) -> dict[str, Any]:
    """Fit a majority-risk-per-label baseline on train and report held-out scores."""
    if not all(name in splits and splits[name] for name in ("train", "val", "test")):
        raise ValueError("train, val and test splits must all be non-empty.")

    counts: dict[str, Counter[str]] = defaultdict(Counter)
    split_tables: dict[str, dict[str, dict[str, int]]] = {}

    for split_name in ("train", "val", "test"):
        table: dict[str, dict[str, int]] = {}
        for row in splits[split_name]:
            label = str(row.get("conversation_label", ""))
            risk = str(row.get("conversation_risk", ""))
            if label not in CONVERSATION_LABELS:
                raise ValueError(f"Unknown conversation_label: {label!r}")
            if risk not in CONVERSATION_RISKS:
                raise ValueError(f"Unknown conversation_risk: {risk!r}")
            table.setdefault(label, {name: 0 for name in CONVERSATION_RISKS})
            table[label][risk] += 1
            if split_name == "train":
                counts[label][risk] += 1
        split_tables[split_name] = table

    mapping: dict[str, str] = {}
    train_purity_correct = 0
    train_total = 0
    labels_with_multiple_train_risks = []
    for label in CONVERSATION_LABELS:
        label_counts = counts.get(label, Counter())
        total = sum(label_counts.values())
        if not total:
            continue
        winner, winner_count = label_counts.most_common(1)[0]
        mapping[label] = winner
        train_purity_correct += winner_count
        train_total += total
        if sum(value > 0 for value in label_counts.values()) > 1:
            labels_with_multiple_train_risks.append(label)

    if not mapping:
        raise ValueError("No valid conversation labels were found in the train split.")
    global_risk_counts = Counter(
        str(row["conversation_risk"]) for row in splits["train"]
    )
    fallback = global_risk_counts.most_common(1)[0][0]

    scores = {
        split_name: _score_baseline(splits[split_name], mapping, fallback)
        for split_name in ("train", "val", "test")
    }

    risk_deterministic_in_all_splits = True
    for split_name in ("train", "val", "test"):
        for label, risk_counts in split_tables[split_name].items():
            if sum(value > 0 for value in risk_counts.values()) > 1:
                risk_deterministic_in_all_splits = False

    train_purity = train_purity_correct / max(1, train_total)
    heldout_perfect = (
        scores["val"]["accuracy"] == 1.0
        and scores["test"]["accuracy"] == 1.0
    )
    shortcut_detected = (
        train_purity == 1.0
        and not labels_with_multiple_train_risks
        and heldout_perfect
        and risk_deterministic_in_all_splits
    )

    return {
        "title": "Conversation-label to conversation-risk shortcut audit",
        "method": (
            "Choose the most frequent conversation_risk for each conversation_label "
            "using only train; evaluate that lookup rule on train, val and test."
        ),
        "train_label_to_risk_mapping": mapping,
        "fallback_risk_for_unseen_label": fallback,
        "cross_tab_by_split": split_tables,
        "majority_by_label_baseline": scores,
        "train_mapping_purity": train_purity,
        "train_labels_with_multiple_risks": labels_with_multiple_train_risks,
        "risk_deterministic_within_each_label_in_all_splits": risk_deterministic_in_all_splits,
        "shortcut_detected": shortcut_detected,
        "interpretation": (
            "The risk head is not independently evaluated: a lookup table based only "
            "on conversation_label reproduces every held-out risk label. Rebuild the "
            "corpus with independently reviewed risk variation before using risk-head "
            "metrics as evidence of contextual risk understanding."
            if shortcut_detected
            else
            "The audit did not find a perfect deterministic label-to-risk shortcut. "
            "This does not prove the dataset is free from leakage or template shortcuts."
        ),
    }


def audit_split_directory(data_dir: Path) -> dict[str, Any]:
    splits = {
        name: _read_jsonl(data_dir / f"{name}.jsonl")
        for name in ("train", "val", "test")
    }
    return audit_conversation_risk_coupling(splits)
