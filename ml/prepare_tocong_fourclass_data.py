#!/usr/bin/env python3
"""Create leakage-reduced four-class splits from upstream processed CSV files.

Raw upstream CSVs are read locally and are not copied into the ScamShield repo.
Rows overlapping the clean test set are excluded from train/validation. Text is
normalized conservatively (case, Vietnamese accents, punctuation, whitespace).
"""
from __future__ import annotations

import argparse
import csv
import json
import re
import unicodedata
from collections import Counter, defaultdict
from pathlib import Path

from sklearn.model_selection import train_test_split

LABELS = ("legitimate", "phishing", "scam_loan", "promotion")


def normalize(text: str) -> str:
    value = unicodedata.normalize("NFD", text.casefold())
    value = "".join(ch for ch in value if unicodedata.category(ch) != "Mn")
    value = value.replace("đ", "d")
    return " ".join(re.findall(r"[a-z0-9]+", value))


def load_csv(path: Path) -> tuple[list[dict[str, str]], list[str]]:
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        fields = list(reader.fieldnames or [])
        rows = list(reader)
    if not {"message", "label"}.issubset(fields):
        raise ValueError(f"{path}: expected message,label columns; got {fields}")
    for index, row in enumerate(rows, start=2):
        row["message"] = (row.get("message") or "").strip()
        row["label"] = (row.get("label") or "").strip()
        if not row["message"]:
            raise ValueError(f"{path}: empty message at row {index}")
        if row["label"] not in LABELS:
            raise ValueError(f"{path}: invalid label {row['label']!r} at row {index}")
    return rows, fields


def group_rows(rows: list[dict[str, str]]) -> dict[str, list[dict[str, str]]]:
    grouped: dict[str, list[dict[str, str]]] = defaultdict(list)
    for row in rows:
        key = normalize(row["message"])
        if key:
            grouped[key].append(row)
    return grouped


def near_duplicate_groups(rows: list[dict[str, str]], threshold: float = 0.90) -> list[int]:
    """Connect highly similar token sets so near-duplicate templates stay together."""
    token_sets = [
        set(re.findall(r"[a-z0-9]+", normalize(row["message"])))
        for row in rows
    ]
    parent = list(range(len(token_sets)))
    rank = [0] * len(token_sets)

    def find(index: int) -> int:
        while parent[index] != index:
            parent[index] = parent[parent[index]]
            index = parent[index]
        return index

    def union(left: int, right: int) -> None:
        a, b = find(left), find(right)
        if a == b:
            return
        if rank[a] < rank[b]:
            a, b = b, a
        parent[b] = a
        if rank[a] == rank[b]:
            rank[a] += 1

    inverted: dict[str, list[int]] = defaultdict(list)
    for index, tokens in enumerate(token_sets):
        if not tokens:
            continue
        candidates: set[int] = set()
        for token in tokens:
            candidates.update(inverted.get(token, []))
        for other_index in candidates:
            other = token_sets[other_index]
            if not other:
                continue
            if min(len(tokens), len(other)) / max(len(tokens), len(other)) < threshold:
                continue
            similarity = len(tokens & other) / len(tokens | other)
            if similarity >= threshold:
                union(index, other_index)
        for token in tokens:
            inverted[token].append(index)

    roots: dict[int, int] = {}
    group_ids = []
    for index in range(len(token_sets)):
        root = find(index)
        if root not in roots:
            roots[root] = len(roots)
        group_ids.append(roots[root])
    return group_ids


def counts(rows: list[dict[str, str]]) -> dict[str, int]:
    found = Counter(row["label"] for row in rows)
    return {label: int(found.get(label, 0)) for label in LABELS}


def near_duplicate_cross_overlap_count(
    left_rows: list[dict[str, str]],
    right_rows: list[dict[str, str]],
    threshold: float = 0.90,
) -> int:
    combined = left_rows + right_rows
    if not left_rows or not right_rows:
        return 0
    group_ids = near_duplicate_groups(combined, threshold=threshold)
    left_groups = set(group_ids[:len(left_rows)])
    right_groups = set(group_ids[len(left_rows):])
    return len(left_groups & right_groups)


def write_csv(path: Path, rows: list[dict[str, str]], fields: list[str]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=fields, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(rows)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--train-csv", required=True, type=Path)
    parser.add_argument("--val-csv", required=True, type=Path)
    parser.add_argument("--test-csv", required=True, type=Path)
    parser.add_argument("--adversarial-csv", required=True, type=Path)
    parser.add_argument("--output-dir", required=True, type=Path)
    parser.add_argument("--report", required=True, type=Path)
    args = parser.parse_args()

    train, train_fields = load_csv(args.train_csv)
    val, _ = load_csv(args.val_csv)
    test, test_fields = load_csv(args.test_csv)
    adversarial, adversarial_fields = load_csv(args.adversarial_csv)

    # Group exact and near-duplicate templates across candidate and clean-test rows.
    # A candidate that resembles any clean-test row is excluded from training.
    candidate_rows = train + val
    combined_rows = candidate_rows + test
    combined_group_ids = near_duplicate_groups(combined_rows, threshold=0.90)
    candidate_count = len(candidate_rows)
    grouped: dict[int, list[int]] = defaultdict(list)
    for row_index, group_id in enumerate(combined_group_ids):
        grouped[group_id].append(row_index)

    clean_test: list[dict[str, str]] = []
    clean_candidates: list[dict[str, str]] = []
    test_conflict_keys = set()
    test_duplicate_rows_collapsed = 0
    test_overlap_candidate_keys = 0
    candidate_duplicate_rows_collapsed = 0
    candidate_conflict_keys = 0
    near_duplicate_test_groups_collapsed = 0
    near_duplicate_candidate_groups_collapsed = 0

    for group_indices in grouped.values():
        candidate_members = [i for i in group_indices if i < candidate_count]
        test_members = [i for i in group_indices if i >= candidate_count]

        if test_members:
            test_rows = [combined_rows[i] for i in test_members]
            test_labels = {row["label"] for row in test_rows}
            if len(test_labels) != 1:
                test_conflict_keys.add(normalize(test_rows[0]["message"]))
            else:
                clean_test.append(test_rows[0])
                test_duplicate_rows_collapsed += len(test_rows) - 1
                near_duplicate_test_groups_collapsed += len(test_rows) - 1

            if candidate_members:
                test_overlap_candidate_keys += 1
            continue

        if not candidate_members:
            continue
        candidate_group = [combined_rows[i] for i in candidate_members]
        candidate_labels = {row["label"] for row in candidate_group}
        if len(candidate_labels) != 1:
            candidate_conflict_keys += 1
            continue

        # Keep one representative per near-duplicate group to avoid over-weighting
        # machine-generated template variants in training.
        clean_candidates.append(candidate_group[0])
        candidate_duplicate_rows_collapsed += len(candidate_group) - 1
        near_duplicate_candidate_groups_collapsed += len(candidate_group) - 1

    if len(clean_candidates) < 20 or len(clean_test) < 20:
        raise ValueError("Too few independent rows remain after near-duplicate leakage removal.")

    y = [row["label"] for row in clean_candidates]
    if set(y) != set(LABELS):
        raise ValueError(
            "Near-duplicate cleaning left a missing class in candidate data: "
            f"{dict(Counter(y))}"
        )
    train_rows, val_rows = train_test_split(
        clean_candidates,
        test_size=0.15,
        random_state=42,
        stratify=y,
    )

    # Keep one adversarial version per retained clean-test message, and exclude
    # rows whose inherited label disagrees with the clean test label.
    adversarial_by_original: dict[str, list[dict[str, str]]] = defaultdict(list)
    for row in adversarial:
        original = row.get("original_message", "").strip()
        key = normalize(original)
        if key:
            adversarial_by_original[key].append(row)

    clean_test_labels = {normalize(row["message"]): row["label"] for row in clean_test}
    clean_adversarial: list[dict[str, str]] = []
    adversarial_label_mismatches = 0
    adversarial_missing = 0
    adversarial_duplicates_collapsed = 0
    for key, expected_label in clean_test_labels.items():
        group = adversarial_by_original.get(key, [])
        if not group:
            adversarial_missing += 1
            continue
        matching = [row for row in group if row["label"] == expected_label]
        if not matching:
            adversarial_label_mismatches += 1
            continue
        clean_adversarial.append(matching[0])
        adversarial_duplicates_collapsed += len(group) - 1

    if len(clean_adversarial) < len(clean_test) * 0.9:
        raise ValueError(
            f"Only {len(clean_adversarial)}/{len(clean_test)} adversarial rows link cleanly; "
            "inspect adversarial generation before training."
        )

    output = args.output_dir
    write_csv(output / "train_clean.csv", train_rows, train_fields)
    write_csv(output / "val_clean.csv", val_rows, train_fields)
    write_csv(output / "test_clean.csv", clean_test, test_fields)
    write_csv(output / "test_adversarial_clean.csv", clean_adversarial, adversarial_fields)

    report = {
        "method": "normalized exact/near-duplicate grouping and test-overlap exclusion",
        "normalization": "case-fold, remove Vietnamese combining marks, convert đ to d, keep alphanumeric tokens; token-set Jaccard >= 0.90 joins near-duplicates",
        "before": {
            "train_rows": len(train),
            "validation_rows": len(val),
            "clean_test_rows": len(test),
            "adversarial_rows": len(adversarial),
        },
        "removed_or_collapsed": {
            "test_duplicate_rows_collapsed": test_duplicate_rows_collapsed,
            "test_conflicting_label_groups_removed": len(test_conflict_keys),
            "candidate_keys_overlapping_clean_test_removed": test_overlap_candidate_keys,
            "candidate_duplicate_rows_collapsed": candidate_duplicate_rows_collapsed,
            "candidate_conflicting_label_groups_removed": candidate_conflict_keys,
            "near_duplicate_test_rows_collapsed": near_duplicate_test_groups_collapsed,
            "near_duplicate_candidate_rows_collapsed": near_duplicate_candidate_groups_collapsed,
            "adversarial_label_mismatch_groups_removed": adversarial_label_mismatches,
            "adversarial_rows_without_clean_test_match": adversarial_missing,
            "adversarial_duplicate_rows_collapsed": adversarial_duplicates_collapsed,
        },
        "after": {
            "train_rows": len(train_rows),
            "validation_rows": len(val_rows),
            "clean_test_rows": len(clean_test),
            "adversarial_test_rows": len(clean_adversarial),
            "train_label_counts": counts(train_rows),
            "validation_label_counts": counts(val_rows),
            "clean_test_label_counts": counts(clean_test),
            "adversarial_label_counts": counts(clean_adversarial),
            "train_test_overlap_keys": len(
                {normalize(row["message"]) for row in train_rows}
                & {normalize(row["message"]) for row in clean_test}
            ),
            "validation_test_overlap_keys": len(
                {normalize(row["message"]) for row in val_rows}
                & {normalize(row["message"]) for row in clean_test}
            ),
            "train_validation_overlap_keys": len(
                {normalize(row["message"]) for row in train_rows}
                & {normalize(row["message"]) for row in val_rows}
            ),
        },
        "provenance_warning": (
            "The upstream train/validation CSVs do not mark synthetic rows individually; "
            "this cleaning step cannot separate generated examples from collected examples."
        ),
        "output_dir": str(output),
    }
    report["after"]["near_duplicate_cross_split_groups"] = {
        "train_validation": near_duplicate_cross_overlap_count(train_rows, val_rows),
        "train_test": near_duplicate_cross_overlap_count(train_rows, clean_test),
        "validation_test": near_duplicate_cross_overlap_count(val_rows, clean_test),
    }
    if any(report["after"][key] for key in (
        "train_test_overlap_keys", "validation_test_overlap_keys", "train_validation_overlap_keys"
    )):
        raise AssertionError("Exact leakage remains after cleaning; do not use these splits.")
    if any(report["after"]["near_duplicate_cross_split_groups"].values()):
        raise AssertionError(
            "Near-duplicate leakage remains after grouped cleaning; do not train PhoBERT."
        )
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
