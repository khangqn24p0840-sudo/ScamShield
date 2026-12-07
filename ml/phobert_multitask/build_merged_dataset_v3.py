#!/usr/bin/env python3
"""Build a separate 1,211-conversation experiment corpus with supplemental v3."""
from __future__ import annotations

import argparse
import csv
import json
import subprocess
import sys
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

from .audit import audit_conversation_risk_coupling
from .build_merged_dataset import (
    _class_weight_report,
    _csv_text,
    _split_stats,
    read_manifest,
    validate_conversation,
)
from .validate_supplemental import find_groups, read_jsonl

ROOT = Path(__file__).resolve().parents[2]
V12 = Path("ml/phobert_multitask/merged_v1v2")
V3 = Path("ml/phobert_multitask/supplemental_v3")
OUTPUT = Path("ml/phobert_multitask/merged_v1v2v3")
SPLITS = ("train", "val", "test")
EXPECTED = {"train": 848, "val": 184, "test": 179}
EXPECTED_SOURCE = {
    "train": {"base": 640, "supplemental_v1": 32, "supplemental_v2": 128, "supplemental_v3": 48},
    "val": {"base": 80, "supplemental_v1": 16, "supplemental_v2": 64, "supplemental_v3": 32},
    "test": {"base": 75, "supplemental_v1": 16, "supplemental_v2": 64, "supplemental_v3": 32},
}
HEADERS = [
    "conversation_id", "dataset_source", "source_type",
    "original_template_group_id", "template_group_id", "scenario_domain_id",
    "cleaned_split", "conversation_label", "conversation_risk", "message_count",
]


def read_csv_rows(path: Path) -> list[dict[str, str]]:
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        return list(csv.DictReader(handle))


def training_plan() -> str:
    return """# PhoBERT merged v1/v2/v3 retraining plan

This is a separately built experiment corpus. It does not overwrite the 1,115-row
v1/v2 corpus and does not replace either saved checkpoint.

## Validate and build

~~~bash
python -m ml.phobert_multitask.validate_supplemental_v3 --repo-root .
python -m ml.phobert_multitask.build_merged_dataset_v3 --repo-root .
python -m ml.phobert_multitask.build_merged_dataset_v3 --repo-root . --check
~~~

## Colab training command

Mount Google Drive and use a GPU runtime. Use a fresh output directory so the
old and 1,115-row checkpoints remain unchanged.

~~~bash
python -m ml.phobert_multitask.train \\
  --repo-root . \\
  --data-dir ml/phobert_multitask/merged_v1v2v3/splits \\
  --groups-file ml/phobert_multitask/merged_v1v2v3/template_groups.csv \\
  --model-id vinai/phobert-base-v2 \\
  --output-dir /content/drive/MyDrive/ScamShield/PhoBERT_Merged_1211_Run1 \\
  --segmenter-dir /content/drive/MyDrive/ScamShield/VnCoreNLP \\
  --epochs 6 --batch-size 2 --gradient-accumulation 8 \\
  --max-length 128 --max-messages 16 --seed 42
~~~

If CUDA memory is insufficient, use batch size 1 and gradient accumulation 16.
Do not use --allow-cpu for a real fine-tuning run. Do not reuse or overwrite
PhoBERT_Multitask_Run1 or PhoBERT_Merged_1115_Retry1.

## Split policy

- Train: 848 conversations.
- Validation: 184 conversations.
- Test: 179 conversations.
- The source split memberships are preserved; all four v3 variants from each
  scenario domain are kept together.
- The 75-conversation \`comparison/base_test.jsonl\` is copied byte-for-byte
  from the v1/v2 bundle and remains a separate common comparison holdout.
- Weights are computed from train only; validation selects the best checkpoint;
  test is held out from training and selection.

## Evaluation after training

Run the comparison utility in a fresh Python process (not after Java has already
started in the notebook):

~~~bash
python -m ml.phobert_multitask.compare_checkpoints \\
  --input-jsonl ml/phobert_multitask/merged_v1v2v3/comparison/base_test.jsonl \\
  --segmenter-dir /content/drive/MyDrive/ScamShield/VnCoreNLP \\
  --output-json /content/drive/MyDrive/ScamShield/compare_base_test_75.json \\
  --model OLD_EPOCH5=/path/to/PhoBERT_Multitask_Run1 \\
  --model NEW_1115=/content/drive/MyDrive/ScamShield/PhoBERT_Merged_1115_Retry1 \\
  --model NEW_1211=/content/drive/MyDrive/ScamShield/PhoBERT_Merged_1211_Run1
~~~

Also run the same comparison on the new 179-row merged test split, but report it
separately from the common 75-row base holdout. Never tune thresholds on either
test file. The v3 data is assistant-authored synthetic draft material requiring
independent human review; neither test set establishes real-world performance.
"""


def build_payloads(root: Path) -> tuple[dict[str, str], dict[str, Any]]:
    # Check the previous bundle is reproducible before extending it.
    subprocess.run(
        [sys.executable, "-m", "ml.phobert_multitask.build_merged_dataset",
         "--repo-root", str(root), "--check"],
        cwd=root, check=True,
    )
    subprocess.run(
        [sys.executable, "-m", "ml.phobert_multitask.validate_supplemental_v3",
         "--repo-root", str(root)],
        cwd=root, check=True,
    )

    v12_splits = {
        split: read_jsonl(root / V12 / "splits" / f"{split}.jsonl")
        for split in SPLITS
    }
    v12_manifest = read_manifest(root / V12 / "template_groups.csv")
    v3_splits = {
        split: read_jsonl(root / V3 / "splits" / f"{split}.jsonl")
        for split in SPLITS
    }
    v3_manifest = read_manifest(root / V3 / "template_groups.csv")

    split_rows: dict[str, list[dict[str, Any]]] = {split: [] for split in SPLITS}
    group_rows: list[dict[str, str]] = []
    group_by_id: dict[str, str] = {}
    source_by_id: dict[str, str] = {}
    split_by_id: dict[str, str] = {}
    source_counts: dict[str, Counter[str]] = defaultdict(Counter)
    all_ids: set[str] = set()

    for split in SPLITS:
        for row in v12_splits[split]:
            cid = row["conversation_id"]
            if cid in all_ids:
                raise ValueError("Duplicate ID in v1/v2 bundle: " + cid)
            all_ids.add(cid)
            meta = v12_manifest.get(cid)
            if meta is None or meta["cleaned_split"] != split:
                raise ValueError(cid + ": v1/v2 manifest mismatch")
            validate_conversation(row, "merged_v1v2")
            source = meta["dataset_source"]
            group_id = meta["template_group_id"]
            group_by_id[cid] = group_id
            source_by_id[cid] = source
            split_by_id[cid] = split
            source_counts[split][source] += 1
            group_rows.append({header: str(meta.get(header, "")) for header in HEADERS})
            split_rows[split].append(row)

        for row in v3_splits[split]:
            cid = row["conversation_id"]
            if cid in all_ids:
                raise ValueError("Conversation ID collision with v3: " + cid)
            all_ids.add(cid)
            meta = v3_manifest.get(cid)
            if meta is None or meta["cleaned_split"] != split:
                raise ValueError(cid + ": v3 manifest mismatch")
            validate_conversation(row, "supplemental_v3")
            original_group = meta["template_group_id"]
            merged_group = "v3:" + original_group
            group_by_id[cid] = merged_group
            source_by_id[cid] = "supplemental_v3"
            split_by_id[cid] = split
            source_counts[split]["supplemental_v3"] += 1
            group_rows.append({
                "conversation_id": cid,
                "dataset_source": "supplemental_v3",
                "source_type": str(row.get("source_type", "synthetic_assistant_draft")),
                "original_template_group_id": original_group,
                "template_group_id": merged_group,
                "scenario_domain_id": meta["scenario_domain_id"],
                "cleaned_split": split,
                "conversation_label": row["conversation_label"],
                "conversation_risk": row["conversation_risk"],
                "message_count": str(len(row["messages"])),
            })
            split_rows[split].append(row)

    if len(all_ids) != 1211:
        raise ValueError(f"Expected 1,211 unique conversations, found {len(all_ids)}")
    actual_sizes = {split: len(rows) for split, rows in split_rows.items()}
    if actual_sizes != EXPECTED:
        raise ValueError(f"Unexpected merged v1/v2/v3 split sizes: {actual_sizes}")
    actual_sources = {
        split: {name: int(source_counts[split][name]) for name in
                ("base", "supplemental_v1", "supplemental_v2", "supplemental_v3")}
        for split in SPLITS
    }
    if actual_sources != EXPECTED_SOURCE:
        raise ValueError(f"Unexpected source split counts: {actual_sources}")

    grouped_splits: dict[str, set[str]] = defaultdict(set)
    for cid, group in group_by_id.items():
        grouped_splits[group].add(split_by_id[cid])
    leaking = {group: sorted(splits) for group, splits in grouped_splits.items() if len(splits) != 1}
    if leaking:
        raise ValueError("Grouping-unit leakage: " + repr(list(leaking.items())[:8]))

    all_rows = [row for split in SPLITS for row in split_rows[split]]
    lexical_groups = find_groups(all_rows)
    for group in lexical_groups:
        observed = {split_by_id[cid] for cid in group}
        if len(observed) > 1:
            raise ValueError("Cross-split near-duplicate group: " + ", ".join(sorted(group)))

    base_test_v12 = root / V12 / "comparison" / "base_test.jsonl"
    base_test = read_jsonl(base_test_v12)
    if len(base_test) != 75:
        raise ValueError("Expected exactly 75 original base comparison conversations")

    # Keep label/action support present in each split.
    from .labels import (
        CONVERSATION_LABELS, CONVERSATION_RISKS, MESSAGE_INTENTS, TARGET_ACTIONS,
    )
    for split, rows in split_rows.items():
        if {row["conversation_label"] for row in rows} != set(CONVERSATION_LABELS):
            raise ValueError(split + ": missing conversation label support")
        if {row["conversation_risk"] for row in rows} != set(CONVERSATION_RISKS):
            raise ValueError(split + ": missing conversation risk support")
        intents = {m["intent"] for row in rows for m in row["messages"]}
        actions = {m["target_action"] for row in rows for m in row["messages"]}
        if intents != set(MESSAGE_INTENTS):
            raise ValueError(split + ": missing message intent support")
        if actions != set(TARGET_ACTIONS):
            raise ValueError(split + ": missing target action support")

    audit = audit_conversation_risk_coupling(split_rows)
    stats = {
        split: _split_stats(split_rows[split], group_by_id, source_by_id)
        for split in SPLITS
    }
    source_totals = {
        source: sum(source_counts[split][source] for split in SPLITS)
        for source in ("base", "supplemental_v1", "supplemental_v2", "supplemental_v3")
    }
    grouping_counts = {
        split: len({group_by_id[row["conversation_id"]] for row in split_rows[split]})
        for split in SPLITS
    }
    report = {
        "title": "ScamShield merged PhoBERT experiment dataset with supplemental v3",
        "status": "PASS",
        "dataset_version": "merged_base_v1_v2_v3",
        "sources": {
            "base": {"conversations": source_totals["base"], "source_type": "cleaned_base_dataset"},
            "supplemental_v1": {"conversations": source_totals["supplemental_v1"], "source_type": "synthetic_assistant_draft"},
            "supplemental_v2": {"conversations": source_totals["supplemental_v2"], "source_type": "synthetic_assistant_draft"},
            "supplemental_v3": {"conversations": source_totals["supplemental_v3"], "source_type": "synthetic_assistant_draft"},
        },
        "source_counts_by_split": actual_sources,
        "total_conversations": len(all_ids),
        "total_messages": sum(len(row["messages"]) for row in all_rows),
        "grouping_units": len(grouped_splits),
        "grouping_units_by_split": grouping_counts,
        "lexical_near_duplicate_groups": len(lexical_groups),
        "cross_split_group_leakage": 0,
        "cross_split_lexical_near_duplicate_leakage": 0,
        "split_stats": stats,
        "training_class_balance": _class_weight_report(split_rows["train"]),
        "conversation_label_to_risk_baseline": audit,
        "comparison_holdout": {
            "file": "comparison/base_test.jsonl",
            "conversations": 75,
            "identical_to": "merged_v1v2/comparison/base_test.jsonl",
            "purpose": "Common base-only test set for like-for-like comparison with epoch-5 and 1,115-row checkpoints.",
        },
        "training_policy": {
            "training_uses": "train only",
            "checkpoint_selection_uses": "validation only",
            "held_out_test_evaluation": "once after checkpoint selection",
            "resampling": "none",
            "class_weights": "computed from train only using existing train.py formulas",
            "source_weighting": "none; source contributions are reported explicitly",
        },
        "limitations": [
            "v1, v2 and v3 are synthetic assistant-authored drafts, not verified user conversations.",
            "v3 requires independent human review before it is treated as gold training data.",
            "The common 75-row comparison set remains synthetic and cannot prove real-world generalisation.",
            "The 1,115-row bundle, original 795 rows and prior checkpoints are not overwritten.",
        ],
    }

    output: dict[str, str] = {}
    for split in SPLITS:
        output[str(OUTPUT / "splits" / (split + ".jsonl"))] = "".join(
            json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n"
            for row in split_rows[split]
        )
    output[str(OUTPUT / "template_groups.csv")] = _csv_text(HEADERS, group_rows)
    output[str(OUTPUT / "comparison" / "base_test.jsonl")] = "".join(
        json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n"
        for row in base_test
    )
    output[str(OUTPUT / "dataset_report.json")] = json.dumps(
        report, ensure_ascii=False, indent=2
    ) + "\n"
    output[str(OUTPUT / "TRAINING_PLAN.md")] = training_plan()
    return output, report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=ROOT)
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    root = args.repo_root.resolve()
    payloads, report = build_payloads(root)
    mismatches = []
    for relative, content in payloads.items():
        target = root / relative
        if args.check:
            if not target.is_file():
                mismatches.append(relative + " (missing)")
            elif target.read_text(encoding="utf-8") != content:
                mismatches.append(relative + " (out of date)")
        else:
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content, encoding="utf-8")
    if mismatches:
        raise ValueError("Merged v1/v2/v3 outputs differ: " + ", ".join(mismatches))
    print("Merged v1/v2/v3 dataset validation: PASS")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    if args.check:
        print("Committed merged v1/v2/v3 files match the source splits.")
    else:
        print("Wrote derived files under " + str(root / OUTPUT))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
