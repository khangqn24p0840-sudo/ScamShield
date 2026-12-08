#!/usr/bin/env python3
"""Validate supplemental v4 matched pressure/verification counterfactual pairs."""
from __future__ import annotations

import argparse
import json
import re
import unicodedata
from collections import defaultdict
from pathlib import Path
from typing import Any

from .validate_supplemental import find_groups, read_jsonl

ROOT = Path(__file__).resolve().parents[2]
V4 = Path("ml/phobert_multitask/supplemental_v4_pairs")
BASE = Path("vietnamese_scam_intent_dataset/cleaned/splits")
V1 = Path("ml/phobert_multitask/supplemental_v1/splits")
V2 = Path("ml/phobert_multitask/supplemental_v2/splits")
V3 = Path("ml/phobert_multitask/supplemental_v3/splits")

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
SPLITS = ("train", "val")


def normalized_text(value: str) -> str:
    value = unicodedata.normalize("NFKC", str(value)).casefold()
    return re.sub(r"\s+", " ", value).strip()


def read_manifest(path: Path) -> dict[str, dict[str, str]]:
    if not path.is_file():
        raise FileNotFoundError(path)
    import csv

    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        required = {
            "conversation_id", "dataset_source", "source_type",
            "original_template_group_id", "template_group_id",
            "scenario_domain_id", "cleaned_split", "conversation_label",
            "conversation_risk", "message_count", "scenario_pair_id",
            "scenario_variant",
        }
        if not required.issubset(set(reader.fieldnames or [])):
            raise ValueError("v4 manifest is missing required columns")
        rows = list(reader)

    result: dict[str, dict[str, str]] = {}
    for row in rows:
        cid = row["conversation_id"]
        if not cid or cid in result:
            raise ValueError("v4 manifest contains missing or duplicate IDs")
        result[cid] = row
    return result


def validate_row(row: dict[str, Any]) -> None:
    cid = str(row.get("conversation_id", ""))
    if not cid.startswith("SUPV4-"):
        raise ValueError(f"{cid}: invalid v4 conversation ID")
    if (
        row.get("source_type") != "synthetic_assistant_draft"
        or row.get("dataset_version") != "4.0"
        or row.get("guideline_version") != "1.0-v4-operational-clarification-draft"
        or row.get("review_status") != "draft_requires_human_review"
    ):
        raise ValueError(f"{cid}: provenance/version/review metadata invalid")
    if row.get("conversation_label") not in LABELS:
        raise ValueError(f"{cid}: invalid conversation_label")
    if row.get("conversation_risk") not in RISKS:
        raise ValueError(f"{cid}: invalid conversation_risk")
    if not str(row.get("scenario_pair_id", "")).strip():
        raise ValueError(f"{cid}: missing scenario_pair_id")
    if row.get("scenario_variant") not in {
        "ALLOW_INDEPENDENT_CHECK", "BLOCK_INDEPENDENT_CHECK"
    }:
        raise ValueError(f"{cid}: invalid scenario_variant")
    if not str(row.get("annotation_rationale", "")).strip():
        raise ValueError(f"{cid}: missing annotation_rationale")

    messages = row.get("messages")
    if not isinstance(messages, list) or len(messages) != 5:
        raise ValueError(f"{cid}: expected exactly five messages")

    previous_time = -1
    for turn, message in enumerate(messages, start=1):
        if message.get("turn_id") != turn:
            raise ValueError(f"{cid}/{turn}: turn IDs must be contiguous")
        if message.get("speaker") not in {"USER", "CONTACT"}:
            raise ValueError(f"{cid}/{turn}: invalid speaker")
        timestamp = message.get("time_seconds")
        if not isinstance(timestamp, (int, float)) or timestamp < previous_time:
            raise ValueError(f"{cid}/{turn}: invalid or non-monotonic timestamp")
        previous_time = timestamp
        if not str(message.get("text", "")).strip():
            raise ValueError(f"{cid}/{turn}: empty text")
        if message.get("intent") not in INTENTS:
            raise ValueError(f"{cid}/{turn}: invalid intent")
        if message.get("target_action") not in ACTIONS:
            raise ValueError(f"{cid}/{turn}: invalid target_action")
        for flag in FLAGS:
            if not isinstance(message.get(flag), bool):
                raise ValueError(f"{cid}/{turn}: {flag} must be boolean")
        rationale = message.get("flag_rationale")
        if not isinstance(rationale, dict):
            raise ValueError(f"{cid}/{turn}: missing flag_rationale")
        for flag in ("pressure", "secrecy", "blocks_verification"):
            if not str(rationale.get(flag, "")).strip():
                raise ValueError(f"{cid}/{turn}: missing rationale for {flag}")
        if message["contains_quote"]:
            raise ValueError(f"{cid}/{turn}: v4 does not use quoted-text samples")


def load_test_texts(root: Path) -> set[str]:
    result: set[str] = set()
    for split_dir in (BASE, V1, V2, V3):
        rows = read_jsonl(root / split_dir / "test.jsonl")
        for row in rows:
            for message in row["messages"]:
                result.add(normalized_text(message["text"]))
    return result


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=ROOT)
    args = parser.parse_args()
    root = args.repo_root.resolve()
    data_dir = root / V4

    if (data_dir / "splits" / "test.jsonl").exists():
        raise ValueError("v4 must not contain a test split; only train and val are allowed")

    full = read_jsonl(data_dir / "conversations.jsonl")
    if len(full) != 48:
        raise ValueError(f"Expected 48 v4 conversations, found {len(full)}")
    ids = [row.get("conversation_id") for row in full]
    if len(set(ids)) != 48:
        raise ValueError("v4 contains duplicate or missing conversation IDs")
    for row in full:
        validate_row(row)

    manifest = read_manifest(data_dir / "template_groups.csv")
    if set(manifest) != set(ids):
        raise ValueError("v4 manifest/master IDs differ")

    split_rows: dict[str, list[dict[str, Any]]] = {}
    split_by_id: dict[str, str] = {}
    for split, expected_count in (("train", 32), ("val", 16)):
        rows = read_jsonl(data_dir / "splits" / f"{split}.jsonl")
        if len(rows) != expected_count:
            raise ValueError(f"{split}: expected {expected_count}, found {len(rows)}")
        split_rows[split] = rows
        for row in rows:
            cid = row["conversation_id"]
            if cid in split_by_id:
                raise ValueError(f"{cid}: appears in more than one split")
            split_by_id[cid] = split
            if cid not in manifest or manifest[cid]["cleaned_split"] != split:
                raise ValueError(f"{cid}: manifest split mismatch")
            if int(manifest[cid]["message_count"]) != len(row["messages"]):
                raise ValueError(f"{cid}: manifest message_count mismatch")
            if manifest[cid]["scenario_pair_id"] != row["scenario_pair_id"]:
                raise ValueError(f"{cid}: manifest scenario_pair_id mismatch")
            if manifest[cid]["scenario_variant"] != row["scenario_variant"]:
                raise ValueError(f"{cid}: manifest variant mismatch")
    if set(split_by_id) != set(ids):
        raise ValueError("train and val do not cover the master file exactly once")

    pairs: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for row in full:
        pairs[row["scenario_pair_id"]].append(row)
    if len(pairs) != 24:
        raise ValueError(f"Expected 24 scenario pairs, found {len(pairs)}")

    secrecy_pairs = 0
    for pair_id, members in pairs.items():
        if len(members) != 2:
            raise ValueError(f"{pair_id}: expected exactly two variants")
        allow = next((r for r in members if r["scenario_variant"] == "ALLOW_INDEPENDENT_CHECK"), None)
        block = next((r for r in members if r["scenario_variant"] == "BLOCK_INDEPENDENT_CHECK"), None)
        if allow is None or block is None:
            raise ValueError(f"{pair_id}: missing allow/block variant")
        if split_by_id[allow["conversation_id"]] != split_by_id[block["conversation_id"]]:
            raise ValueError(f"{pair_id}: counterfactual variants cross splits")
        if (
            allow["conversation_label"] != block["conversation_label"]
            or allow["conversation_risk"] != block["conversation_risk"]
        ):
            raise ValueError(f"{pair_id}: pair label/risk mismatch")

        for turn_index in range(4):
            if allow["messages"][turn_index] != block["messages"][turn_index]:
                raise ValueError(f"{pair_id}: first four messages must be identical")

        pressure_turn_allow = allow["messages"][3]
        pressure_turn_block = block["messages"][3]
        if (
            pressure_turn_allow["text"] != pressure_turn_block["text"]
            or not pressure_turn_allow["pressure"]
            or not pressure_turn_block["pressure"]
            or pressure_turn_allow["blocks_verification"]
            or pressure_turn_block["blocks_verification"]
        ):
            raise ValueError(f"{pair_id}: shared turn 4 must be pressure-only")

        allow_final = allow["messages"][4]
        block_final = block["messages"][4]
        if allow_final["blocks_verification"] or not block_final["blocks_verification"]:
            raise ValueError(f"{pair_id}: final verification labels are not contrasted")
        if allow_final["pressure"] or block_final["pressure"]:
            raise ValueError(f"{pair_id}: final turn must not inherit the earlier pressure flag")
        if allow_final["secrecy"] or block_final["secrecy"]:
            raise ValueError(f"{pair_id}: final turn must not inherit the earlier secrecy flag")

        if allow["messages"][2]["secrecy"] != block["messages"][2]["secrecy"]:
            raise ValueError(f"{pair_id}: secrecy context must be matched within a pair")
        if allow["messages"][2]["secrecy"]:
            secrecy_pairs += 1

    if secrecy_pairs != 8:
        raise ValueError(f"Expected 8 secrecy counterfactual pairs, found {secrecy_pairs}")

    # Keep any lexical near-duplicate group within one split.
    lexical_groups = find_groups(full)
    for group in lexical_groups:
        observed_splits = {split_by_id[cid] for cid in group}
        if len(observed_splits) > 1:
            raise ValueError("v4 near-duplicate group crosses train/validation: " + ", ".join(sorted(group)))

    # Guard against copying held-out message text into v4 train/validation.
    test_texts = load_test_texts(root)
    overlaps = []
    for row in full:
        for message in row["messages"]:
            if normalized_text(message["text"]) in test_texts:
                overlaps.append((row["conversation_id"], message["turn_id"]))
    if overlaps:
        raise ValueError("v4 includes exact normalized text from existing test data: " + repr(overlaps[:10]))

    # The review-only audit is deliberately excluded from JSONL inputs.
    audit_path = data_dir / "annotation_audit.json"
    if audit_path.is_file():
        audit = json.loads(audit_path.read_text(encoding="utf-8"))
        if audit.get("status") != "REVIEW_ONLY_NOT_TRAINING_DATA":
            raise ValueError("annotation_audit.json must remain review-only")

    report = {
        "title": "ScamShield supplemental v4 paired pressure/verification validation",
        "status": "PASS",
        "dataset_version": "4.0",
        "source_type": "synthetic_assistant_draft",
        "review_status": "draft_requires_human_review",
        "conversations": len(full),
        "messages": sum(len(row["messages"]) for row in full),
        "scenario_pairs": len(pairs),
        "split_stats": {
            split: {
                "conversations": len(rows),
                "messages": sum(len(row["messages"]) for row in rows),
                "pairs": len({row["scenario_pair_id"] for row in rows}),
            }
            for split, rows in split_rows.items()
        },
        "secrecy_counterfactual_pairs": secrecy_pairs,
        "pressure_only_turns": 48,
        "allow_verification_final_turns": 24,
        "block_verification_final_turns": 24,
        "v4_test_conversations": 0,
        "exact_normalized_overlap_with_existing_test_messages": 0,
        "cross_split_v4_near_duplicate_leakage": 0,
        "limitations": [
            "All rows are synthetic assistant-authored drafts requiring independent human review.",
            "The 24 pairs are controlled counterfactuals, not a representative sample of real conversations.",
            "No v4 examples are assigned to test.",
            "Prior test sets have been used in earlier comparisons and are diagnostic, not a new untouched benchmark.",
        ],
    }
    (data_dir / "validation_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print("Supplemental v4 validation: PASS")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
