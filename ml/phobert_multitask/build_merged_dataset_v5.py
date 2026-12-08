#!/usr/bin/env python3
"""Build a separate v1/v2/v3/v4/v5 corpus with unchanged held-out test files."""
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
from .build_merged_dataset_v3 import HEADERS
from .labels import CONVERSATION_LABELS, CONVERSATION_RISKS, MESSAGE_INTENTS, TARGET_ACTIONS
from .validate_supplemental import find_groups, read_jsonl

ROOT = Path(__file__).resolve().parents[2]
V1234 = Path("ml/phobert_multitask/merged_v1v2v3v4")
V5 = Path("ml/phobert_multitask/supplemental_v5_message_local")
OUTPUT = Path("ml/phobert_multitask/merged_v1v2v3v4v5")
SPLITS = ("train", "val", "test")
EXPECTED_SIZES = {"train": 896, "val": 224, "test": 187}
EXPECTED_SOURCE_COUNTS = {
    "train": {
        "base": 640,
        "supplemental_v1": 32,
        "supplemental_v2": 128,
        "supplemental_v3": 32,
        "supplemental_v4_pressure_verification_pairs": 32,
        "supplemental_v5_message_local_contrasts": 32,
    },
    "val": {
        "base": 80,
        "supplemental_v1": 16,
        "supplemental_v2": 64,
        "supplemental_v3": 32,
        "supplemental_v4_pressure_verification_pairs": 16,
        "supplemental_v5_message_local_contrasts": 16,
    },
    "test": {
        "base": 75,
        "supplemental_v1": 16,
        "supplemental_v2": 64,
        "supplemental_v3": 32,
        "supplemental_v4_pressure_verification_pairs": 0,
        "supplemental_v5_message_local_contrasts": 0,
    },
}


def jsonl(rows: list[dict[str, Any]]) -> str:
    return "".join(
        json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n"
        for row in rows
    )


def manifest_csv(rows: list[dict[str, str]]) -> str:
    stream = StringIO()
    writer = csv.DictWriter(
        stream, fieldnames=HEADERS, lineterminator="\n", extrasaction="ignore"
    )
    writer.writeheader()
    writer.writerows(rows)
    return stream.getvalue()


def build_payloads(root: Path) -> tuple[dict[str, str], dict[str, Any]]:
    prior_dir = root / V1234
    if not (prior_dir / "splits" / "test.jsonl").is_file():
        raise FileNotFoundError(
            "Build merged_v1v2v3v4 first with build_merged_dataset_v4.py"
        )

    subprocess.run(
        [sys.executable, "-m", "ml.phobert_multitask.build_merged_dataset_v4",
         "--repo-root", str(root), "--check"],
        cwd=root, check=True,
    )
    subprocess.run(
        [sys.executable, "-m", "ml.phobert_multitask.validate_supplemental_v5",
         "--repo-root", str(root)],
        cwd=root, check=True,
    )

    prior_splits = {
        split: read_jsonl(prior_dir / "splits" / f"{split}.jsonl")
        for split in SPLITS
    }
    prior_manifest = read_manifest(prior_dir / "template_groups.csv")
    v5_splits = {
        split: read_jsonl(root / V5 / "splits" / f"{split}.jsonl")
        for split in ("train", "val")
    }
    v5_manifest = read_manifest(root / V5 / "template_groups.csv")

    split_rows = {split: list(prior_splits[split]) for split in SPLITS}
    group_rows = [
        {header: str(meta.get(header, "")) for header in HEADERS}
        for meta in prior_manifest.values()
    ]
    group_by_id: dict[str, str] = {}
    source_by_id: dict[str, str] = {}
    split_by_id: dict[str, str] = {}
    source_counts: dict[str, Counter[str]] = defaultdict(Counter)
    all_ids: set[str] = set()

    for split in SPLITS:
        for row in prior_splits[split]:
            cid = row["conversation_id"]
            if cid in all_ids:
                raise ValueError("Duplicate prior v1/v2/v3/v4 ID: " + cid)
            all_ids.add(cid)
            meta = prior_manifest.get(cid)
            if meta is None or meta["cleaned_split"] != split:
                raise ValueError(cid + ": prior v1/v2/v3/v4 manifest mismatch")
            group_by_id[cid] = meta["template_group_id"]
            source_by_id[cid] = meta["dataset_source"]
            split_by_id[cid] = split
            source_counts[split][meta["dataset_source"]] += 1

        if split in v5_splits:
            for row in v5_splits[split]:
                cid = row["conversation_id"]
                if cid in all_ids:
                    raise ValueError("v5 conversation ID collision: " + cid)
                all_ids.add(cid)
                meta = v5_manifest.get(cid)
                if meta is None or meta["cleaned_split"] != split:
                    raise ValueError(cid + ": v5 manifest mismatch")
                validate_conversation(row, "supplemental_v5_message_local_contrasts")
                if meta["conversation_label"] != row["conversation_label"]:
                    raise ValueError(cid + ": v5 label differs from manifest")
                if meta["conversation_risk"] != row["conversation_risk"]:
                    raise ValueError(cid + ": v5 risk differs from manifest")
                group = meta["template_group_id"]
                if not group.startswith("v5:"):
                    raise ValueError(cid + ": v5 group must be namespaced")
                group_by_id[cid] = group
                source_by_id[cid] = "supplemental_v5_message_local_contrasts"
                split_by_id[cid] = split
                source_counts[split]["supplemental_v5_message_local_contrasts"] += 1
                group_rows.append({
                    "conversation_id": cid,
                    "dataset_source": "supplemental_v5_message_local_contrasts",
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

    if len(all_ids) != 1307:
        raise ValueError(f"Expected 1,307 conversations, found {len(all_ids)}")
    actual_sizes = {split: len(rows) for split, rows in split_rows.items()}
    if actual_sizes != EXPECTED_SIZES:
        raise ValueError(f"Unexpected merged v5 split sizes: {actual_sizes}")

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
    leaking = {
        group: sorted(splits)
        for group, splits in grouped_splits.items()
        if len(splits) != 1
    }
    if leaking:
        raise ValueError("Grouping-unit leakage: " + repr(list(leaking.items())[:10]))

    all_rows = [row for split in SPLITS for row in split_rows[split]]
    lexical_groups = find_groups(all_rows)
    for group in lexical_groups:
        observed = {split_by_id[cid] for cid in group}
        if len(observed) > 1:
            raise ValueError(
                "Cross-split lexical near-duplicate group: " + ", ".join(sorted(group))
            )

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

    prior_test_path = prior_dir / "splits" / "test.jsonl"
    prior_test_bytes = prior_test_path.read_bytes()
    prior_common_path = prior_dir / "comparison" / "base_test.jsonl"
    prior_common_bytes = prior_common_path.read_bytes()
    if len(prior_splits["test"]) != 187:
        raise ValueError("Prior merged test must contain exactly 187 rows")
    if len(read_jsonl(prior_common_path)) != 75:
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
        "title": "ScamShield merged PhoBERT corpus with supplemental v5 message-local contrasts",
        "status": "PASS",
        "dataset_version": "merged_base_v1_v2_v3_v4_v5",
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
        "v5_policy": {
            "new_train_conversations": 32,
            "new_validation_conversations": 16,
            "new_test_conversations": 0,
            "base_v1_v2_v3_v4_test_187_unchanged": True,
            "common_comparison_test_75_unchanged": True,
            "all_pairs_kept_within_one_split": True,
        },
        "training_policy": {
            "training_uses": "train only",
            "checkpoint_selection_uses": "validation only",
            "test_policy": "test is unchanged from v1/v2/v3/v4 and is a repeated diagnostic set, not a new untouched benchmark",
            "threshold_tuning": "not allowed on either test file",
            "class_weights": "computed from train only using existing train.py formulas",
            "resampling": "none",
        },
        "limitations": [
            "Supplemental v1/v2/v3/v4/v5 include synthetic assistant-authored drafts requiring independent human review.",
            "V5 adds 24 matched pairs to train and validation only; no v5 example is added to test.",
            "The 187-row diagnostic test and 75-row common comparison set have already been used in previous comparisons.",
            "The v5 pairs are controlled contrasts and do not establish real-world prevalence or generalisation.",
            "NEW_1115 remains the reference checkpoint; NEW_1259 remains an immutable comparison artifact; LocalBlocks is not the primary architecture.",
        ],
    }

    payloads = {
        "splits/train.jsonl": jsonl(split_rows["train"]),
        "splits/val.jsonl": jsonl(split_rows["val"]),
        "splits/test.jsonl": prior_test_bytes.decode("utf-8"),
        "template_groups.csv": manifest_csv(group_rows),
        "comparison/base_test.jsonl": prior_common_bytes.decode("utf-8"),
        "dataset_report.json": json.dumps(report, ensure_ascii=False, indent=2) + "\n",
        "TRAINING_PLAN.md": training_plan(),
    }
    return payloads, report


def training_plan() -> str:
    return """# PhoBERT merged v1/v2/v3/v4/v5 training plan

This is a separate experiment. It does not overwrite original datasets or any
saved checkpoint. V5 remains a synthetic draft until independently reviewed.

## Validate and build

~~~bash
python -m ml.phobert_multitask.build_merged_dataset_v3 --repo-root .
python -m ml.phobert_multitask.build_merged_dataset_v4 --repo-root .
python -m ml.phobert_multitask.validate_supplemental_v5 --repo-root .
python -m ml.phobert_multitask.build_merged_dataset_v5 --repo-root .
python -m ml.phobert_multitask.build_merged_dataset_v5 --repo-root . --check
~~~

## Colab training

Use a fresh output directory, a GPU runtime, and the ordinary contextual flag
head. Do not pass LocalBlocks-specific options. Keep NEW_1115 and NEW_1259
read-only as comparison references.

~~~bash
python -m ml.phobert_multitask.train \\
  --repo-root . \\
  --data-dir ml/phobert_multitask/merged_v1v2v3v4v5/splits \\
  --groups-file ml/phobert_multitask/merged_v1v2v3v4v5/template_groups.csv \\
  --model-id vinai/phobert-base-v2 \\
  --output-dir /content/drive/MyDrive/ScamShield/PhoBERT_Merged_1307_V5_MessageLocal_Run1 \\
  --segmenter-dir /content/drive/MyDrive/ScamShield/VnCoreNLP \\
  --epochs 6 --batch-size 2 --gradient-accumulation 8 \\
  --max-length 128 --max-messages 16 --seed 42
~~~

If CUDA memory is insufficient, use batch size 1 and gradient accumulation 16.
Do not use --allow-cpu for the intended GPU fine-tuning run.

## Evaluation discipline

- Use train for parameter updates and validation for checkpoint selection.
- Compare NEW_1115, NEW_1259, and NEW_1307_V5 on the same pre-existing 75-row
  comparison file and the same 187-row diagnostic test after checkpoint
  selection, reporting both separately.
- Do not tune thresholds on either test file.
- The 75- and 187-row files are repeated diagnostic sets, not fresh untouched
  benchmarks; report that limitation explicitly.
- Review false positives and false negatives by message, and inspect whether a
  pressure-positive earlier turn changes predictions on later neutral turns.
- Never copy raw test messages into v5 train or validation.
"""


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=ROOT)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    root = args.repo_root.resolve()
    payloads, report = build_payloads(root)
    output_dir = root / OUTPUT
    mismatches = []
    for relative, content in payloads.items():
        target = output_dir / relative
        if args.check:
            if not target.is_file():
                mismatches.append(relative + " (missing)")
            elif target.read_bytes() != content.encode("utf-8"):
                mismatches.append(relative + " (out of date)")
        else:
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content, encoding="utf-8", newline="")
    if mismatches:
        raise ValueError(
            "Merged v1/v2/v3/v4/v5 reproducibility check failed: "
            + ", ".join(mismatches)
        )
    print(
        "Merged v1/v2/v3/v4/v5 build: "
        + ("CHECK PASS" if args.check else "PASS")
    )
    print(json.dumps({
        "total_conversations": report["total_conversations"],
        "total_messages": report["total_messages"],
        "split_sizes": {
            split: stats["conversations"]
            for split, stats in report["split_stats"].items()
        },
        "source_counts_by_split": report["source_counts_by_split"],
        "v5_train_rows": 32,
        "v5_validation_rows": 16,
        "v5_test_rows": 0,
        "test_187_unchanged": True,
        "base_test_75_unchanged": True,
    }, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
