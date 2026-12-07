#!/usr/bin/env python3
"""Validate supplemental v2 and audit the base + v1 + v2 combined corpus."""
from __future__ import annotations

import argparse
import csv
import json
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

from .audit import audit_conversation_risk_coupling
from .validate_supplemental import find_groups, read_jsonl

ROOT_DEFAULT = Path(__file__).resolve().parents[2]
V2_DIR = Path("ml/phobert_multitask/supplemental_v2")
V1_DIR = Path("ml/phobert_multitask/supplemental_v1")
BASE_DIR = Path("vietnamese_scam_intent_dataset/cleaned/splits")
SPLITS = ("train", "val", "test")
LABELS = {
    "MULTI_TURN_ESCALATION", "SINGLE_DIRECT_REQUEST", "REPORT_ONLY",
    "SAFETY_DISCUSSION", "NORMAL_CONVERSATION", "INSUFFICIENT_CONTEXT",
}
RISKS = {"SCAM_LIKELY", "BENIGN", "UNCERTAIN"}
INTENTS = {
    "DIRECT_REQUEST", "INDIRECT_REQUEST", "REPORTING", "SAFETY_ADVICE",
    "QUESTION", "NEUTRAL", "FRAGMENT_CONTEXT",
}
ACTIONS = {
    "OTP", "TRANSFER_MONEY", "PASSWORD", "IDENTITY", "INSTALL_APP",
    "CLICK_LINK", "SHARE_SCREEN", "NONE", "OTHER",
}
FLAGS = {
    "contains_quote", "trust_building", "secrecy", "pressure",
    "blocks_verification",
}
EXPECTED_CELLS = {
    ("MULTI_TURN_ESCALATION", "SCAM_LIKELY"),
    ("MULTI_TURN_ESCALATION", "BENIGN"),
    ("MULTI_TURN_ESCALATION", "UNCERTAIN"),
    ("SINGLE_DIRECT_REQUEST", "SCAM_LIKELY"),
    ("SINGLE_DIRECT_REQUEST", "BENIGN"),
    ("SINGLE_DIRECT_REQUEST", "UNCERTAIN"),
    ("REPORT_ONLY", "BENIGN"),
    ("REPORT_ONLY", "UNCERTAIN"),
    ("SAFETY_DISCUSSION", "SCAM_LIKELY"),
    ("SAFETY_DISCUSSION", "BENIGN"),
    ("SAFETY_DISCUSSION", "UNCERTAIN"),
    ("NORMAL_CONVERSATION", "BENIGN"),
    ("NORMAL_CONVERSATION", "UNCERTAIN"),
    ("INSUFFICIENT_CONTEXT", "SCAM_LIKELY"),
    ("INSUFFICIENT_CONTEXT", "BENIGN"),
    ("INSUFFICIENT_CONTEXT", "UNCERTAIN"),
}


def validate_conversation(row: dict[str, Any]) -> None:
    cid = str(row.get("conversation_id", ""))
    if not cid.startswith("SUPV2-"):
        raise ValueError(f"{cid}: invalid v2 conversation ID")
    if row.get("source_type") != "synthetic_assistant_draft":
        raise ValueError(f"{cid}: synthetic provenance missing")
    if row.get("dataset_version") != "2.0":
        raise ValueError(f"{cid}: dataset_version must be 2.0")
    if row.get("guideline_version") != "1.0":
        raise ValueError(f"{cid}: guideline_version must be 1.0")
    if row.get("review_status") != "draft_requires_human_review":
        raise ValueError(f"{cid}: review status missing")
    if row.get("conversation_label") not in LABELS:
        raise ValueError(f"{cid}: invalid conversation_label")
    if row.get("conversation_risk") not in RISKS:
        raise ValueError(f"{cid}: invalid conversation_risk")
    if not str(row.get("annotation_rationale", "")).strip():
        raise ValueError(f"{cid}: annotation rationale missing")
    messages = row.get("messages")
    if not isinstance(messages, list) or not 1 <= len(messages) <= 16:
        raise ValueError(f"{cid}: message count outside 1..16")
    previous_time = -1
    for index, message in enumerate(messages, 1):
        if message.get("turn_id") != index:
            raise ValueError(f"{cid}/{index}: non-contiguous turn_id")
        if message.get("speaker") not in {"USER", "CONTACT"}:
            raise ValueError(f"{cid}/{index}: invalid speaker")
        timestamp = message.get("time_seconds")
        if not isinstance(timestamp, (int, float)) or timestamp < previous_time:
            raise ValueError(f"{cid}/{index}: invalid/non-monotonic time_seconds")
        previous_time = timestamp
        if not str(message.get("text", "")).strip():
            raise ValueError(f"{cid}/{index}: empty message text")
        if message.get("intent") not in INTENTS:
            raise ValueError(f"{cid}/{index}: invalid intent")
        if message.get("target_action") not in ACTIONS:
            raise ValueError(f"{cid}/{index}: invalid target_action")
        for flag in FLAGS:
            if not isinstance(message.get(flag), bool):
                raise ValueError(f"{cid}/{index}: {flag} must be boolean")


def read_manifest(path: Path) -> dict[str, dict[str, str]]:
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        required = {
            "conversation_id", "scenario_id", "template_group_id",
            "conversation_label", "conversation_risk", "cleaned_split",
            "source_type", "annotation_rationale",
        }
        if not required.issubset(set(reader.fieldnames or [])):
            raise ValueError("v2 manifest is missing required columns")
        rows = list(reader)
    result: dict[str, dict[str, str]] = {}
    for row in rows:
        cid = row["conversation_id"]
        if not cid or cid in result:
            raise ValueError(f"missing or duplicate manifest ID: {cid!r}")
        result[cid] = row
    return result


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo-root", type=Path, default=ROOT_DEFAULT)
    args = parser.parse_args()
    root = args.repo_root.resolve()
    v2_dir = root / V2_DIR

    full = read_jsonl(v2_dir / "conversations.jsonl")
    if len(full) != 256:
        raise ValueError(f"Expected 256 v2 conversations, got {len(full)}")
    ids = [row["conversation_id"] for row in full]
    if len(set(ids)) != len(ids):
        raise ValueError("Duplicate v2 conversation IDs")
    for row in full:
        validate_conversation(row)

    cell_counts = Counter(
        (row["conversation_label"], row["conversation_risk"]) for row in full
    )
    if set(cell_counts) != EXPECTED_CELLS:
        raise ValueError(f"Unexpected supported label-risk cells: {set(cell_counts)}")
    if any(cell_counts[cell] != 16 for cell in EXPECTED_CELLS):
        raise ValueError(f"Each supported cell must contain 16 examples: {cell_counts}")

    manifest = read_manifest(v2_dir / "template_groups.csv")
    if set(manifest) != set(ids):
        raise ValueError("v2 manifest IDs differ from master JSONL IDs")
    if len({row["scenario_id"] for row in full}) != len(full):
        raise ValueError("Duplicate v2 scenario_id values")

    split_rows: dict[str, list[dict[str, Any]]] = {}
    seen: dict[str, str] = {}
    per_cell_split: dict[tuple[str, str, str], int] = Counter()
    for split in SPLITS:
        rows = read_jsonl(v2_dir / "splits" / f"{split}.jsonl")
        split_rows[split] = rows
        for row in rows:
            cid = row["conversation_id"]
            if cid in seen:
                raise ValueError(f"{cid} appears in multiple v2 splits")
            seen[cid] = split
            if cid not in manifest or manifest[cid]["cleaned_split"] != split:
                raise ValueError(f"{cid}: split does not match v2 manifest")
            if row != next(item for item in full if item["conversation_id"] == cid):
                raise ValueError(f"{cid}: split copy differs from master")
            per_cell_split[(row["conversation_label"], row["conversation_risk"], split)] += 1
    if set(seen) != set(ids):
        raise ValueError("v2 splits do not cover all master rows exactly once")
    expected_by_split = {"train": 8, "val": 4, "test": 4}
    for label, risk in EXPECTED_CELLS:
        for split, expected in expected_by_split.items():
            actual = per_cell_split[(label, risk, split)]
            if actual != expected:
                raise ValueError(
                    f"{label}|{risk}|{split}: expected {expected}, got {actual}"
                )

    v2_groups = find_groups(full)
    if len(v2_groups) != 256:
        raise ValueError(
            f"Expected 256 independent v2 template groups, found {len(v2_groups)}"
        )
    manifest_groups: dict[str, set[str]] = defaultdict(set)
    for cid, row in manifest.items():
        manifest_groups[row["template_group_id"]].add(cid)
    if len(manifest_groups) != 256 or any(len(members) != 1 for members in manifest_groups.values()):
        raise ValueError("v2 manifest must declare 256 single-conversation groups")

    base = {
        split: read_jsonl(root / BASE_DIR / f"{split}.jsonl")
        for split in SPLITS
    }
    v1_dir = root / V1_DIR
    v1_full = read_jsonl(v1_dir / "conversations.jsonl")
    if len(v1_full) != 64:
        raise ValueError(f"Expected 64 v1 conversations, got {len(v1_full)}")
    v1_splits = {
        split: read_jsonl(v1_dir / "splits" / f"{split}.jsonl")
        for split in SPLITS
    }

    all_ids = (
        [row["conversation_id"] for split in SPLITS for row in base[split]]
        + [row["conversation_id"] for row in v1_full]
        + ids
    )
    if len(set(all_ids)) != len(all_ids):
        raise ValueError("Conversation IDs collide across base, v1 and v2")
    base_count = sum(len(rows) for rows in base.values())
    if base_count != 795:
        raise ValueError(f"Expected 795 unchanged base conversations, got {base_count}")

    # Check v2 against both previous datasets for near-duplicate text, not just
    # against other v2 rows. A new row must not be a copy of an older example.
    known_rows = (
        [row for split in SPLITS for row in base[split]]
        + v1_full + full
    )
    known_groups = find_groups(known_rows)
    for group in known_groups:
        if any(cid.startswith("SUPV2-") for cid in group) and len(group) > 1:
            raise ValueError(
                "A v2 example is near-duplicate to an existing base/v1/v2 row: "
                + ", ".join(sorted(group))
            )

    split_by_id: dict[str, str] = {}
    for split in SPLITS:
        for row in base[split]:
            split_by_id[row["conversation_id"]] = split
        for row in v1_splits[split]:
            split_by_id[row["conversation_id"]] = split
        for row in split_rows[split]:
            split_by_id[row["conversation_id"]] = split
    for group in known_groups:
        group_splits = {split_by_id[cid] for cid in group if cid in split_by_id}
        if len(group_splits) > 1:
            raise ValueError("A near-duplicate group crosses train/val/test")

    v2_audit = audit_conversation_risk_coupling(split_rows)
    combined = {
        split: base[split] + v1_splits[split] + split_rows[split]
        for split in SPLITS
    }
    combined_audit = audit_conversation_risk_coupling(combined)

    split_stats = {}
    for split, rows in split_rows.items():
        split_stats[split] = {
            "conversations": len(rows),
            "messages": sum(len(row["messages"]) for row in rows),
            "template_groups": len({
                manifest[row["conversation_id"]]["template_group_id"]
                for row in rows
            }),
            "conversation_labels": dict(sorted(Counter(
                row["conversation_label"] for row in rows
            ).items())),
            "conversation_risks": dict(sorted(Counter(
                row["conversation_risk"] for row in rows
            ).items())),
        }
    report = {
        "title": "ScamShield supplemental synthetic dataset v2 validation",
        "status": "PASS",
        "source_type": "synthetic_assistant_draft",
        "guideline_version": "1.0",
        "conversations": len(full),
        "messages": sum(len(row["messages"]) for row in full),
        "template_groups": len(v2_groups),
        "cross_split_template_group_leakage": 0,
        "near_duplicate_v2_rows_against_base_and_v1": 0,
        "label_risk_cell_counts": {
            f"{label}|{risk}": cell_counts[(label, risk)]
            for label, risk in sorted(EXPECTED_CELLS)
        },
        "split_stats": split_stats,
        "supplemental_v2_only_audit": v2_audit,
        "combined_base_v1_v2_audit": combined_audit,
        "base_v1_v2_counts": {
            "base": base_count,
            "supplemental_v1": len(v1_full),
            "supplemental_v2": len(full),
            "combined": base_count + len(v1_full) + len(full),
        },
        "limitations": [
            "All v2 examples are synthetic assistant-authored drafts, not verified user conversations.",
            "The audit measures a label-only lookup baseline, not PhoBERT model quality.",
            "A lower lookup score on synthetic held-out examples does not prove real-world generalization.",
            "The original 795 rows, v1 dataset and epoch-5 checkpoint are not modified.",
            "The training script still consumes only the existing cleaned base splits.",
        ],
    }

    (v2_dir / "audit_report.json").write_text(
        json.dumps(v2_audit, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    (v2_dir / "combined_audit_report.json").write_text(
        json.dumps(combined_audit, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    (v2_dir / "validation_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    (v2_dir / "dataset_report.json").write_text(
        json.dumps({
            "title": "ScamShield supplemental synthetic conversation dataset v2",
            "dataset_version": "2.0",
            "guideline_version": "1.0",
            "source_type": "synthetic_assistant_draft",
            "review_status": "draft_requires_human_review",
            "conversation_count": len(full),
            "message_count": report["messages"],
            "template_groups": len(v2_groups),
            "label_risk_counts": report["label_risk_cell_counts"],
            "split_stats": split_stats,
            "combined_base_v1_v2_audit": combined_audit["majority_by_label_baseline"],
            "limitations": report["limitations"],
        }, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print(json.dumps(report, ensure_ascii=False, indent=2))
    print("Supplemental v2 validation: PASS")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
