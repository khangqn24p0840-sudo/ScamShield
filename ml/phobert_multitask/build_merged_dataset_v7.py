#!/usr/bin/env python3
"""Build a separate V1/V2/V3/V4/V5/V7 PhoBERT experiment after V7 human review."""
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
from .build_merged_dataset import _class_weight_report, _split_stats, validate_conversation
from .build_merged_dataset_v3 import HEADERS
from .build_merged_dataset_v5 import build_payloads as build_v5_payloads
from .labels import CONVERSATION_LABELS, CONVERSATION_RISKS, MESSAGE_INTENTS, TARGET_ACTIONS
from .validate_supplemental import find_groups, read_jsonl

ROOT = Path(__file__).resolve().parents[2]
V7 = Path("ml/phobert_multitask/supplemental_v7_reporting_safety")
OUTPUT = Path("ml/phobert_multitask/merged_v1v2v3v4v5v7")
SPLITS = ("train", "val", "test")
EXPECTED_SIZES = {"train": 944, "val": 240, "test": 187}


def parse_jsonl(content: str) -> list[dict[str, Any]]:
    return [json.loads(line) for line in content.splitlines() if line.strip()]


def jsonl(rows: list[dict[str, Any]]) -> str:
    return "".join(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n" for row in rows)


def parse_csv(content: str) -> list[dict[str, str]]:
    return list(csv.DictReader(StringIO(content)))


def csv_text(rows: list[dict[str, str]]) -> str:
    stream = StringIO()
    writer = csv.DictWriter(stream, fieldnames=HEADERS, lineterminator="\n", extrasaction="ignore")
    writer.writeheader()
    writer.writerows(rows)
    return stream.getvalue()


def training_plan() -> str:
    return """# PhoBERT merged V1/V2/V3/V4/V5/V7 training plan

V7 adds retrospective scam reports, quoted scammer instructions, public safety
advice, benign direct requests, and current malicious requests. It is a separate
experiment and never overwrites the 1,307-row V5 data or the NEW_1307 V5 checkpoint.

## Validate and build

Run these after the 64 V7 rows have been independently reviewed and the review
ledger records the reviewer, date, and rationale:

~~~bash
python -m ml.phobert_multitask.validate_supplemental_v7 --repo-root . --require-approved
python -m ml.phobert_multitask.build_merged_dataset_v7 --repo-root .
python -m ml.phobert_multitask.build_merged_dataset_v7 --repo-root . --check
~~~

## Colab GPU training

Use a new output directory; do not write to NEW_1307 V5 or earlier checkpoints.

~~~bash
python -m ml.phobert_multitask.train \\
  --repo-root . \\
  --data-dir ml/phobert_multitask/merged_v1v2v3v4v5v7/splits \\
  --groups-file ml/phobert_multitask/merged_v1v2v3v4v5v7/template_groups.csv \\
  --model-id vinai/phobert-base-v2 \\
  --output-dir /content/drive/MyDrive/ScamShield/PhoBERT_Merged_1371_V7_ReportingSafety_Run1 \\
  --segmenter-dir /content/drive/MyDrive/ScamShield/VnCoreNLP \\
  --epochs 6 --batch-size 2 --gradient-accumulation 8 \\
  --max-length 128 --max-messages 16 --seed 42
~~~

## Evaluation rules

- Train only on the train split; select checkpoints using validation only.
- Keep the existing 187-row and 75-row V5 comparison files byte-for-byte unchanged.
- Those comparison sets are already-used diagnostic sets, not new untouched tests.
- Report results separately for REPORT_ONLY, SAFETY_DISCUSSION, active-request
  and benign direct-request cases; include false positives on slang and quoted speech.
- Do not claim V7 improves accuracy until a new checkpoint is trained and evaluated.
- All V7 rows begin as synthetic drafts. Never mark a row approved without
  independent review of the message-level and conversation-level labels.
"""


def build_payloads(root: Path) -> tuple[dict[str, str], dict[str, Any]]:
    subprocess.run(
        [sys.executable, "-m", "ml.phobert_multitask.validate_supplemental_v7",
         "--repo-root", str(root), "--require-approved"],
        cwd=root, check=True,
    )
    base_payloads, base_report = build_v5_payloads(root)
    split_rows = {split: parse_jsonl(base_payloads[f"splits/{split}.jsonl"]) for split in SPLITS}
    manifest_rows = parse_csv(base_payloads["template_groups.csv"])

    group_by_id = {row["conversation_id"]: row["template_group_id"] for row in manifest_rows}
    source_by_id = {row["conversation_id"]: row["dataset_source"] for row in manifest_rows}
    split_by_id: dict[str, str] = {}
    existing_ids = set()
    for split, rows in split_rows.items():
        for row in rows:
            cid = row["conversation_id"]
            if cid in existing_ids:
                raise ValueError("Duplicate base conversation ID: " + cid)
            existing_ids.add(cid)
            split_by_id[cid] = split

    source_counts = {
        split: Counter(base_report["source_counts_by_split"][split])
        for split in SPLITS
    }
    v7_dir = root / V7
    review = {
        row["conversation_id"]: row
        for row in parse_csv((v7_dir / "human_review.csv").read_text(encoding="utf-8-sig"))
    }
    v7_groups = {
        split: read_jsonl(v7_dir / "splits" / f"{split}.jsonl")
        for split in ("train", "val")
    }

    for split in ("train", "val"):
        for source_row in v7_groups[split]:
            cid = source_row["conversation_id"]
            if cid in existing_ids:
                raise ValueError("V7 conversation ID collision: " + cid)
            validate_conversation(source_row, "supplemental_v7_reporting_safety")
            reviewer = review.get(cid)
            if reviewer is None or reviewer["review_status"] != "approved":
                raise ValueError(cid + ": V7 row is not independently approved")
            if not reviewer["reviewer"].strip() or not reviewer["review_notes"].strip():
                raise ValueError(cid + ": approved review record is incomplete")

            row = dict(source_row)
            row["review_status"] = "human_reviewed_approved"
            row["reviewer"] = reviewer["reviewer"]
            row["reviewed_at"] = reviewer["reviewed_at"]
            row["review_notes"] = reviewer["review_notes"]
            split_rows[split].append(row)
            existing_ids.add(cid)
            split_by_id[cid] = split
            group = "v7:" + source_row["scenario_domain_id"]
            group_by_id[cid] = group
            source_by_id[cid] = "supplemental_v7_reporting_safety"
            source_counts[split]["supplemental_v7_reporting_safety"] += 1
            manifest_rows.append({
                "conversation_id": cid,
                "dataset_source": "supplemental_v7_reporting_safety",
                "source_type": "synthetic_assistant_draft_human_reviewed",
                "original_template_group_id": "v7-domain-" + source_row["scenario_domain_id"],
                "template_group_id": group,
                "scenario_domain_id": source_row["scenario_domain_id"],
                "cleaned_split": split,
                "conversation_label": source_row["conversation_label"],
                "conversation_risk": source_row["conversation_risk"],
                "message_count": str(len(source_row["messages"])),
            })

    actual_sizes = {split: len(rows) for split, rows in split_rows.items()}
    if actual_sizes != EXPECTED_SIZES:
        raise ValueError(f"Unexpected V7 merged split sizes: {actual_sizes}")
    if len(existing_ids) != 1371:
        raise ValueError(f"Expected 1,371 conversations, got {len(existing_ids)}")
    if len(split_rows["test"]) != 187:
        raise ValueError("The pre-existing diagnostic test must remain at 187 rows.")

    grouped_splits: dict[str, set[str]] = defaultdict(set)
    for cid, group in group_by_id.items():
        grouped_splits[group].add(split_by_id[cid])
    if any(len(splits) != 1 for splits in grouped_splits.values()):
        raise ValueError("A template/domain group crossed train, validation or test.")

    all_rows = [row for split in SPLITS for row in split_rows[split]]
    lexical_groups = find_groups(all_rows)
    for group in lexical_groups:
        if len({split_by_id[cid] for cid in group}) > 1:
            raise ValueError("Cross-split near-duplicate group: " + ", ".join(sorted(group)))

    for split, rows in split_rows.items():
        if {row["conversation_label"] for row in rows} != set(CONVERSATION_LABELS):
            raise ValueError(split + ": missing conversation-label support")
        if {row["conversation_risk"] for row in rows} != set(CONVERSATION_RISKS):
            raise ValueError(split + ": missing conversation-risk support")
        intents = {message["intent"] for row in rows for message in row["messages"]}
        actions = {message["target_action"] for row in rows for message in row["messages"]}
        if intents != set(MESSAGE_INTENTS):
            raise ValueError(split + ": missing message-intent support")
        if actions != set(TARGET_ACTIONS):
            raise ValueError(split + ": missing target-action support")

    report = dict(base_report)
    report["title"] = "ScamShield merged PhoBERT corpus with V7 retrospective and safety contrasts"
    report["status"] = "PASS"
    report["dataset_version"] = "merged_base_v1_v2_v3_v4_v5_v7"
    report["sources"] = dict(report["sources"])
    report["sources"]["supplemental_v7_reporting_safety"] = {
        "conversations": 64,
        "source_type": "synthetic_assistant_draft_human_reviewed",
    }
    report["source_counts_by_split"] = {
        split: dict(source_counts[split]) for split in SPLITS
    }
    report["total_conversations"] = len(existing_ids)
    report["total_messages"] = sum(len(row["messages"]) for row in all_rows)
    report["grouping_units"] = len(grouped_splits)
    report["grouping_units_by_split"] = {
        split: len({group_by_id[row["conversation_id"]] for row in split_rows[split]})
        for split in SPLITS
    }
    report["lexical_near_duplicate_groups"] = len(lexical_groups)
    report["cross_split_group_leakage"] = 0
    report["cross_split_lexical_near_duplicate_leakage"] = 0
    report["split_stats"] = {
        split: _split_stats(split_rows[split], group_by_id, source_by_id)
        for split in SPLITS
    }
    report["training_class_balance"] = _class_weight_report(split_rows["train"])
    report["conversation_label_to_risk_baseline"] = audit_conversation_risk_coupling(split_rows)
    report["v7_policy"] = {
        "new_train_conversations": 48,
        "new_validation_conversations": 16,
        "new_test_conversations": 0,
        "all_rows_human_reviewed": True,
        "conversation_label_risk_variation_added": True,
        "v5_test_187_unchanged": True,
        "v5_common_comparison_75_unchanged": True,
    }
    report["limitations"] = list(report.get("limitations", [])) + [
        "V7 adds synthetic report/safety/current-request contrasts; its rows require human review before this build can run.",
        "V7 does not add examples to the existing diagnostic test sets.",
        "The existing 187-row and 75-row comparison sets are reused diagnostics, not fresh untouched benchmarks.",
    ]

    payloads = dict(base_payloads)
    payloads["splits/train.jsonl"] = jsonl(split_rows["train"])
    payloads["splits/val.jsonl"] = jsonl(split_rows["val"])
    # Do not rewrite or alter either pre-existing test payload.
    payloads["template_groups.csv"] = csv_text(manifest_rows)
    payloads["dataset_report.json"] = json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    payloads["TRAINING_PLAN.md"] = training_plan()
    return payloads, report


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
        raise ValueError("V7 merged reproducibility check failed: " + ", ".join(mismatches))
    print("Merged V7 build: " + ("CHECK PASS" if args.check else "PASS"))
    print(json.dumps({
        "total_conversations": report["total_conversations"],
        "total_messages": report["total_messages"],
        "split_sizes": {
            split: stats["conversations"]
            for split, stats in report["split_stats"].items()
        },
        "new_v7_train": 48,
        "new_v7_validation": 16,
        "new_v7_test": 0,
    }, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
