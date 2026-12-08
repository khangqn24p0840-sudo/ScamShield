#!/usr/bin/env python3
"""Build a separate v1/v2/v3/v6 experiment; V4/V5 drafts are deliberately excluded."""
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
from .build_merged_dataset import _class_weight_report, _split_stats, read_manifest, validate_conversation
from .build_merged_dataset_v3 import HEADERS
from .labels import CONVERSATION_LABELS, CONVERSATION_RISKS, MESSAGE_INTENTS, TARGET_ACTIONS
from .validate_supplemental import find_groups, read_jsonl

ROOT = Path(__file__).resolve().parents[2]
V123 = Path("ml/phobert_multitask/merged_v1v2v3")
V6 = Path("ml/phobert_multitask/supplemental_v6_factorial")
OUTPUT = Path("ml/phobert_multitask/merged_v1v2v3v6")
SPLITS = ("train", "val", "test")
EXPECTED_SIZES = {"train": 880, "val": 208, "test": 187}
EXPECTED_SOURCES = {
    "train": {"base": 640, "supplemental_v1": 32, "supplemental_v2": 128, "supplemental_v3": 32, "supplemental_v6_factorial_flags": 48},
    "val": {"base": 80, "supplemental_v1": 16, "supplemental_v2": 64, "supplemental_v3": 32, "supplemental_v6_factorial_flags": 16},
    "test": {"base": 75, "supplemental_v1": 16, "supplemental_v2": 64, "supplemental_v3": 32, "supplemental_v6_factorial_flags": 0},
}


def jsonl(rows: list[dict[str, Any]]) -> str:
    return "".join(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n" for row in rows)


def csv_text(rows: list[dict[str, str]]) -> str:
    stream = StringIO()
    writer = csv.DictWriter(stream, fieldnames=HEADERS, lineterminator="\n", extrasaction="ignore")
    writer.writeheader()
    writer.writerows(rows)
    return stream.getvalue()


def read_review(path: Path) -> dict[str, dict[str, str]]:
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        return {row["conversation_id"]: row for row in csv.DictReader(handle)}


def build_payloads(root: Path) -> tuple[dict[str, str], dict[str, Any]]:
    prior_dir = root / V123
    if not (prior_dir / "splits" / "test.jsonl").is_file():
        raise FileNotFoundError("Build merged v1/v2/v3 first.")
    subprocess.run(
        [sys.executable, "-m", "ml.phobert_multitask.build_merged_dataset_v3", "--repo-root", str(root), "--check"],
        cwd=root, check=True,
    )
    subprocess.run(
        [sys.executable, "-m", "ml.phobert_multitask.validate_supplemental_v6", "--repo-root", str(root), "--require-approved"],
        cwd=root, check=True,
    )

    prior_splits = {
        split: read_jsonl(prior_dir / "splits" / f"{split}.jsonl")
        for split in SPLITS
    }
    prior_manifest = read_manifest(prior_dir / "template_groups.csv")
    v6_splits = {
        split: read_jsonl(root / V6 / "splits" / f"{split}.jsonl")
        for split in ("train", "val")
    }
    v6_manifest = read_manifest(root / V6 / "template_groups.csv")
    review = read_review(root / V6 / "human_review.csv")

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
                raise ValueError("Duplicate prior v1/v2/v3 ID: " + cid)
            all_ids.add(cid)
            meta = prior_manifest.get(cid)
            if meta is None or meta["cleaned_split"] != split:
                raise ValueError(cid + ": prior manifest mismatch")
            group_by_id[cid] = meta["template_group_id"]
            source_by_id[cid] = meta["dataset_source"]
            split_by_id[cid] = split
            source_counts[split][meta["dataset_source"]] += 1

        if split in v6_splits:
            for source_row in v6_splits[split]:
                cid = source_row["conversation_id"]
                if cid in all_ids:
                    raise ValueError("V6 ID collision: " + cid)
                meta = v6_manifest.get(cid)
                if meta is None or meta["cleaned_split"] != split:
                    raise ValueError(cid + ": V6 manifest split mismatch")
                validate_conversation(source_row, "supplemental_v6_factorial_flags")
                if meta["conversation_label"] != source_row["conversation_label"]:
                    raise ValueError(cid + ": V6 manifest conversation_label mismatch")
                if meta["conversation_risk"] != source_row["conversation_risk"]:
                    raise ValueError(cid + ": V6 manifest conversation_risk mismatch")
                reviewer = review[cid]
                if reviewer["review_status"] != "approved":
                    raise ValueError(cid + ": V6 row was not independently approved")
                if reviewer["conversation_risk"] != source_row["conversation_risk"]:
                    raise ValueError(cid + ": review ledger conversation_risk mismatch")
                row = dict(source_row)
                row["review_status"] = "human_reviewed_approved"
                row["reviewer"] = reviewer["reviewer"]
                row["reviewed_at"] = reviewer["reviewed_at"]
                row["review_notes"] = reviewer["review_notes"]
                all_ids.add(cid)
                group = "v6:" + meta["scenario_domain_id"]
                group_by_id[cid] = group
                source_by_id[cid] = "supplemental_v6_factorial_flags"
                split_by_id[cid] = split
                source_counts[split]["supplemental_v6_factorial_flags"] += 1
                group_rows.append({
                    "conversation_id": cid,
                    "dataset_source": "supplemental_v6_factorial_flags",
                    "source_type": "synthetic_assistant_draft_human_reviewed",
                    "original_template_group_id": meta["original_template_group_id"],
                    "template_group_id": group,
                    "scenario_domain_id": meta["scenario_domain_id"],
                    "cleaned_split": split,
                    "conversation_label": row["conversation_label"],
                    "conversation_risk": row["conversation_risk"],
                    "message_count": str(len(row["messages"])),
                })
                split_rows[split].append(row)

    if len(all_ids) != 1275:
        raise ValueError(f"Expected 1,275 conversations, got {len(all_ids)}")
    actual_sizes = {split: len(rows) for split, rows in split_rows.items()}
    if actual_sizes != EXPECTED_SIZES:
        raise ValueError(f"Unexpected split sizes: {actual_sizes}")
    actual_sources = {
        split: {name: int(source_counts[split][name]) for name in EXPECTED_SOURCES[split]}
        for split in SPLITS
    }
    if actual_sources != EXPECTED_SOURCES:
        raise ValueError(f"Unexpected source counts: {actual_sources}")

    groups: dict[str, set[str]] = defaultdict(set)
    for cid, group in group_by_id.items():
        groups[group].add(split_by_id[cid])
    if any(len(splits) != 1 for splits in groups.values()):
        raise ValueError("Grouping unit crossed train/validation/test splits")

    all_rows = [row for split in SPLITS for row in split_rows[split]]
    lexical_groups = find_groups(all_rows)
    for group in lexical_groups:
        if len({split_by_id[cid] for cid in group}) > 1:
            raise ValueError("Cross-split near-duplicate group: " + ", ".join(sorted(group)))

    for split, rows in split_rows.items():
        if {row["conversation_label"] for row in rows} != set(CONVERSATION_LABELS):
            raise ValueError(split + ": missing conversation label support")
        if {row["conversation_risk"] for row in rows} != set(CONVERSATION_RISKS):
            raise ValueError(split + ": missing risk support")
        intents = {message["intent"] for row in rows for message in row["messages"]}
        actions = {message["target_action"] for row in rows for message in row["messages"]}
        if intents != set(MESSAGE_INTENTS):
            raise ValueError(split + ": missing intent support")
        if actions != set(TARGET_ACTIONS):
            raise ValueError(split + ": missing action support")

    test_bytes = (prior_dir / "splits" / "test.jsonl").read_bytes()
    common_test_bytes = (prior_dir / "comparison" / "base_test.jsonl").read_bytes()
    if len(prior_splits["test"]) != 187 or len(read_jsonl(prior_dir / "comparison" / "base_test.jsonl")) != 75:
        raise ValueError("Expected prior 187-row and 75-row diagnostic tests")

    audit = audit_conversation_risk_coupling(split_rows)
    report = {
        "title": "ScamShield merged V1/V2/V3 plus approved V6 factorial flag data",
        "status": "PASS",
        "dataset_version": "merged_base_v1_v2_v3_v6",
        "sources": {
            source: {"conversations": sum(source_counts[s][source] for s in SPLITS)}
            for source in EXPECTED_SOURCES["train"]
        },
        "source_counts_by_split": {
            split: {name: int(source_counts[split][name]) for name in EXPECTED_SOURCES[split]}
            for split in SPLITS
        },
        "total_conversations": len(all_ids),
        "total_messages": sum(len(row["messages"]) for row in all_rows),
        "split_stats": {
            split: _split_stats(split_rows[split], group_by_id, source_by_id)
            for split in SPLITS
        },
        "training_class_balance": _class_weight_report(split_rows["train"]),
        "conversation_label_to_risk_baseline": audit,
        "v6_policy": {
            "new_train_conversations": 48,
            "new_validation_conversations": 16,
            "new_test_conversations": 0,
            "human_review_gate": "PASS",
            "approved_review_rows": 64,
            "v4_rows_excluded": True,
            "v5_rows_excluded": True,
            "test_187_unchanged": True,
            "base_test_75_unchanged": True,
            "all_factorial_domains_kept_within_one_split": True,
        },
        "legacy_provenance_caveat": (
            "V1/V2/V3 are inherited unchanged and include earlier synthetic drafts. "
            "V6 approval does not retroactively make those older supplemental rows human-reviewed gold labels."
        ),
        "training_policy": {
            "updates": "train only",
            "checkpoint_selection": "validation only",
            "test": "unchanged repeated diagnostic set; not a fresh benchmark",
            "threshold_tuning": "not allowed on either test file",
        },
    }

    payloads = {
        "splits/train.jsonl": jsonl(split_rows["train"]),
        "splits/val.jsonl": jsonl(split_rows["val"]),
        "splits/test.jsonl": test_bytes.decode("utf-8"),
        "template_groups.csv": csv_text(group_rows),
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
    mismatches = []
    for relative, content in payloads.items():
        target = output_dir / relative
        if args.check:
            if not target.is_file() or target.read_bytes() != content.encode("utf-8"):
                mismatches.append(relative)
        else:
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content, encoding="utf-8", newline="")
    if mismatches:
        raise ValueError("V6 merged reproducibility check failed: " + ", ".join(mismatches))
    print("Merged V1/V2/V3/V6 build:", "CHECK PASS" if args.check else "PASS")
    print(json.dumps({
        "total_conversations": report["total_conversations"],
        "total_messages": report["total_messages"],
        "split_sizes": {k: v["conversations"] for k, v in report["split_stats"].items()},
        "v6_review_gate": report["v6_policy"]["human_review_gate"],
        "v4_excluded": report["v6_policy"]["v4_rows_excluded"],
        "v5_excluded": report["v6_policy"]["v5_rows_excluded"],
        "test_187_unchanged": True,
        "base_test_75_unchanged": True,
    }, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
