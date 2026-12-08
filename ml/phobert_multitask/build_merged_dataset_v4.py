#!/usr/bin/env python3
"""Build a separate merged v1/v2/v3/v4 corpus without adding any v4 test rows."""
from __future__ import annotations

import argparse
import csv
import json
import subprocess
import sys
from collections import Counter, defaultdict
from io import StringIO
from pathlib import Path
from typing import Any

from .audit import audit_conversation_risk_coupling
from .build_merged_dataset import (
    _class_weight_report,
    _split_stats,
    read_manifest,
    validate_conversation,
)
from .build_merged_dataset_v3 import HEADERS as MERGED_HEADERS
from .labels import CONVERSATION_LABELS, CONVERSATION_RISKS, MESSAGE_INTENTS, TARGET_ACTIONS
from .validate_supplemental import find_groups, read_jsonl

ROOT = Path(__file__).resolve().parents[2]
V123 = Path("ml/phobert_multitask/merged_v1v2v3")
V4 = Path("ml/phobert_multitask/supplemental_v4_pairs")
OUTPUT = Path("ml/phobert_multitask/merged_v1v2v3v4")
SPLITS = ("train", "val", "test")
EXPECTED_SIZES = {"train": 864, "val": 208, "test": 187}
EXPECTED_SOURCE_COUNTS = {
    "train": {"base": 640, "supplemental_v1": 32, "supplemental_v2": 128, "supplemental_v3": 32, "supplemental_v4_pressure_verification_pairs": 32},
    "val": {"base": 80, "supplemental_v1": 16, "supplemental_v2": 64, "supplemental_v3": 32, "supplemental_v4_pressure_verification_pairs": 16},
    "test": {"base": 75, "supplemental_v1": 16, "supplemental_v2": 64, "supplemental_v3": 32, "supplemental_v4_pressure_verification_pairs": 0},
}


def _jsonl(rows: list[dict[str, Any]]) -> str:
    return "".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows)


def _csv(rows: list[dict[str, str]]) -> str:
    stream = StringIO()
    writer = csv.DictWriter(stream, fieldnames=MERGED_HEADERS, lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)
    return stream.getvalue()


def _read_csv(path: Path) -> list[dict[str, str]]:
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        return list(csv.DictReader(handle))


def build_payloads(root: Path) -> tuple[dict[str, str], dict[str, Any]]:
    v123_dir = root / V123
    if not (v123_dir / "splits" / "test.jsonl").is_file():
        raise FileNotFoundError(
            "Build merged_v1v2v3 first with build_merged_dataset_v3.py"
        )

    subprocess.run(
        [sys.executable, "-m", "ml.phobert_multitask.build_merged_dataset_v3",
         "--repo-root", str(root), "--check"],
        cwd=root, check=True,
    )
    subprocess.run(
        [sys.executable, "-m", "ml.phobert_multitask.validate_supplemental_v4_pairs",
         "--repo-root", str(root)],
        cwd=root, check=True,
    )

    v123_splits = {
        split: read_jsonl(v123_dir / "splits" / f"{split}.jsonl")
        for split in SPLITS
    }
    v123_manifest = read_manifest(v123_dir / "template_groups.csv")
    v4_splits = {
        split: read_jsonl(root / V4 / "splits" / f"{split}.jsonl")
        for split in ("train", "val")
    }
    v4_manifest = read_manifest(root / V4 / "template_groups.csv")

    split_rows = {split: list(v123_splits[split]) for split in SPLITS}
    group_rows = [
        {header: str(meta.get(header, "")) for header in MERGED_HEADERS}
        for meta in v123_manifest.values()
    ]
    group_by_id: dict[str, str] = {}
    source_by_id: dict[str, str] = {}
    split_by_id: dict[str, str] = {}
    source_counts: dict[str, Counter[str]] = defaultdict(Counter)
    all_ids: set[str] = set()

    for split in SPLITS:
        for row in v123_splits[split]:
            cid = row["conversation_id"]
            if cid in all_ids:
                raise ValueError("Duplicate v1/v2/v3 conversation ID: " + cid)
            all_ids.add(cid)
            meta = v123_manifest.get(cid)
            if meta is None or meta["cleaned_split"] != split:
                raise ValueError(cid + ": v1/v2/v3 manifest mismatch")
            group_by_id[cid] = meta["template_group_id"]
            source_by_id[cid] = meta["dataset_source"]
            split_by_id[cid] = split
            source_counts[split][meta["dataset_source"]] += 1

        if split in v4_splits:
            for row in v4_splits[split]:
                cid = row["conversation_id"]
                if cid in all_ids:
                    raise ValueError("v4 ID collision: " + cid)
                all_ids.add(cid)
                meta = v4_manifest.get(cid)
                if meta is None or meta["cleaned_split"] != split:
                    raise ValueError(cid + ": v4 manifest mismatch")
                validate_conversation(row, "supplemental_v4_pressure_verification_pairs")
                if meta["conversation_label"] != row["conversation_label"]:
                    raise ValueError(cid + ": v4 label differs from manifest")
                if meta["conversation_risk"] != row["conversation_risk"]:
                    raise ValueError(cid + ": v4 risk differs from manifest")
                group = meta["template_group_id"]
                if not group.startswith("v4:"):
                    raise ValueError(cid + ": v4 group must be namespaced")
                group_by_id[cid] = group
                source_by_id[cid] = "supplemental_v4_pressure_verification_pairs"
                split_by_id[cid] = split
                source_counts[split]["supplemental_v4_pressure_verification_pairs"] += 1
                group_rows.append({
                    "conversation_id": cid,
                    "dataset_source": "supplemental_v4_pressure_verification_pairs",
                    "source_type": "synthetic_assistant_draft",
                    "original_template_group_id": meta["original_template_group_id"],
                    "template_group_id": group,
                    "scenario_domain_id": meta["scenario_domain_id"],
                    "cleaned_split": split,
                    "conversation_label": row["conversation_label"],
                    "conversation_risk": row["conversation_risk"],
                    "message_count": str(len(row["messages"])),
                })
                split_rows[split].append(row)

    if len(all_ids) != 1259:
        raise ValueError(f"Expected 1,259 conversations, found {len(all_ids)}")
    sizes = {split: len(rows) for split, rows in split_rows.items()}
    if sizes != EXPECTED_SIZES:
        raise ValueError(f"Unexpected split sizes: {sizes}")

    actual_sources = {
        split: {
            source: int(source_counts[split][source])
            for source in EXPECTED_SOURCE_COUNTS[split]
        }
        for split in SPLITS
    }
    if actual_sources != EXPECTED_SOURCE_COUNTS:
        raise ValueError(f"Unexpected source split counts: {actual_sources}")

    grouped_splits: dict[str, set[str]] = defaultdict(set)
    for cid, group in group_by_id.items():
        grouped_splits[group].add(split_by_id[cid])
    leaking = {group: sorted(splits) for group, splits in grouped_splits.items() if len(splits) != 1}
    if leaking:
        raise ValueError("Grouping-unit leakage: " + repr(list(leaking.items())[:10]))

    all_rows = [row for split in SPLITS for row in split_rows[split]]
    lexical_groups = find_groups(all_rows)
    for group in lexical_groups:
        observed = {split_by_id[cid] for cid in group}
        if len(observed) > 1:
            raise ValueError("Cross-split lexical near-duplicate group: " + ", ".join(sorted(group)))

    # Every split retains the full task-label support from the existing merged corpus.
    for split, rows in split_rows.items():
        if {row["conversation_label"] for row in rows} != set(CONVERSATION_LABELS):
            raise ValueError(split + ": missing conversation label support")
        if {row["conversation_risk"] for row in rows} != set(CONVERSATION_RISKS):
            raise ValueError(split + ": missing conversation risk support")
        intents = {message["intent"] for row in rows for message in row["messages"]}
        actions = {message["target_action"] for row in rows for message in row["messages"]}
        if intents != set(MESSAGE_INTENTS):
            raise ValueError(split + ": missing message intent support")
        if actions != set(TARGET_ACTIONS):
            raise ValueError(split + ": missing target action support")

    # Test artifacts must be byte-for-byte identical to the prior v1/v2/v3 bundle.
    source_test_path = v123_dir / "splits" / "test.jsonl"
    source_test_bytes = source_test_path.read_bytes()
    source_common_test_path = v123_dir / "comparison" / "base_test.jsonl"
    common_test_bytes = source_common_test_path.read_bytes()
    if len(v123_splits["test"]) != 187:
        raise ValueError("Prior merged test must contain exactly 187 rows")
    if len(read_jsonl(source_common_test_path)) != 75:
        raise ValueError("Prior common comparison file must contain exactly 75 rows")

    audit = audit_conversation_risk_coupling(split_rows)
    stats = {
        split: _split_stats(split_rows[split], group_by_id, source_by_id)
        for split in SPLITS
    }
    source_totals = {
        source: sum(source_counts[split][source] for split in SPLITS)
        for source in EXPECTED_SOURCE_COUNTS["train"]
    }
    group_counts = {
        split: len({group_by_id[row["conversation_id"]] for row in split_rows[split]})
        for split in SPLITS
    }
    report = {
        "title": "ScamShield merged PhoBERT corpus with supplemental v4 matched pressure/verification pairs",
        "status": "PASS",
        "dataset_version": "merged_base_v1_v2_v3_v4",
        "sources": {
            source: {
                "conversations": source_totals[source],
                "source_type": "cleaned_base_dataset" if source == "base" else "synthetic_assistant_draft",
            }
            for source in source_totals
        },
        "source_counts_by_split": actual_sources,
        "total_conversations": len(all_ids),
        "total_messages": sum(len(row["messages"]) for row in all_rows),
        "grouping_units": len(grouped_splits),
        "grouping_units_by_split": group_counts,
        "lexical_near_duplicate_groups": len(lexical_groups),
        "cross_split_group_leakage": 0,
        "cross_split_lexical_near_duplicate_leakage": 0,
        "split_stats": stats,
        "training_class_balance": _class_weight_report(split_rows["train"]),
        "conversation_label_to_risk_baseline": audit,
        "v4_policy": {
            "new_train_conversations": 32,
            "new_validation_conversations": 16,
            "new_test_conversations": 0,
            "base_v1_v2_v3_test_187_unchanged": True,
            "common_comparison_test_75_unchanged": True,
        },
        "training_policy": {
            "training_uses": "train only",
            "checkpoint_selection_uses": "validation only",
            "test_policy": "test is unchanged from v1/v2/v3 and is a repeated diagnostic set, not a new untouched benchmark",
            "threshold_tuning": "not allowed on either test file",
            "class_weights": "computed from train only using existing train.py formulas",
            "resampling": "none",
        },
        "limitations": [
            "Supplemental v1/v2/v3/v4 data contain synthetic assistant-authored drafts and require human review.",
            "V4 adds counterfactual pairs only to train and validation; no v4 example is added to test.",
            "The 187-row diagnostic test and 75-row common comparison set have already been used in previous comparisons.",
            "The v4 pairs are designed controls and do not establish real-world prevalence or generalisation.",
            "NEW_1115 remains the reference checkpoint; LocalBlocks is not the primary architecture.",
        ],
    }

    payloads = {
        "splits/train.jsonl": _jsonl(split_rows["train"]),
        "splits/val.jsonl": _jsonl(split_rows["val"]),
        "splits/test.jsonl": source_test_bytes.decode("utf-8"),
        "template_groups.csv": _csv(group_rows),
        "comparison/base_test.jsonl": common_test_bytes.decode("utf-8"),
        "dataset_report.json": json.dumps(report, ensure_ascii=False, indent=2) + "\n",
    }
    return payloads, report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=ROOT)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    root = args.repo_root.resolve()

    payloads, report = build_payloads(root)
    output_dir = root / OUTPUT
    if args.check:
        missing = []
        different = []
        for relative, content in payloads.items():
            path = output_dir / relative
            if not path.is_file():
                missing.append(relative)
            elif path.read_bytes() != content.encode("utf-8"):
                different.append(relative)
        if missing or different:
            raise ValueError(f"Merged v4 check failed; missing={missing}, different={different}")
        print("Merged v1/v2/v3/v4 reproducibility check: PASS")
    else:
        for relative, content in payloads.items():
            path = output_dir / relative
            path.parent.mkdir(parents=True, exist_ok=True)
            path.write_text(content, encoding="utf-8", newline="")
        print("Merged v1/v2/v3/v4 build: PASS")

    print(json.dumps({
        "total_conversations": report["total_conversations"],
        "total_messages": report["total_messages"],
        "split_sizes": {split: stats["conversations"] for split, stats in report["split_stats"].items()},
        "source_counts_by_split": report["source_counts_by_split"],
        "v4_test_rows": 0,
        "test_187_unchanged": True,
        "base_test_75_unchanged": True,
    }, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
