#!/usr/bin/env python3
"""Validate supplemental v5 message-local pressure/secrecy/verification contrasts."""
from __future__ import annotations

import argparse
import csv
import json
import re
import unicodedata
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

from .validate_supplemental import find_groups, read_jsonl

ROOT = Path(__file__).resolve().parents[2]
V5 = Path("ml/phobert_multitask/supplemental_v5_message_local")
BASE = Path("vietnamese_scam_intent_dataset/cleaned/splits")
V1 = Path("ml/phobert_multitask/supplemental_v1/splits")
V2 = Path("ml/phobert_multitask/supplemental_v2/splits")
V3 = Path("ml/phobert_multitask/supplemental_v3/splits")
V4 = Path("ml/phobert_multitask/supplemental_v4_pairs")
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
PAIR_CATEGORIES = {
    "ACTION_PRESSURE", "SECRECY_VERIFICATION", "MESSAGE_LOCAL_CARRYOVER",
}


def normalized_text(value: str) -> str:
    value = unicodedata.normalize("NFKC", str(value)).casefold()
    return re.sub(r"\s+", " ", value).strip()


def read_manifest(path: Path) -> dict[str, dict[str, str]]:
    if not path.is_file():
        raise FileNotFoundError(path)
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        required = {
            "conversation_id", "dataset_source", "source_type",
            "original_template_group_id", "template_group_id",
            "scenario_domain_id", "cleaned_split", "conversation_label",
            "conversation_risk", "message_count", "scenario_pair_id",
            "scenario_variant", "scenario_category",
        }
        if not required.issubset(set(reader.fieldnames or [])):
            raise ValueError("v5 manifest is missing required columns")
        rows = list(reader)
    result: dict[str, dict[str, str]] = {}
    for row in rows:
        cid = row["conversation_id"]
        if not cid or cid in result:
            raise ValueError("v5 manifest contains missing or duplicate IDs")
        result[cid] = row
    return result


def validate_row(row: dict[str, Any]) -> None:
    cid = str(row.get("conversation_id", ""))
    if not cid.startswith("SUPV5-"):
        raise ValueError(f"{cid}: invalid v5 conversation ID")
    if (
        row.get("source_type") != "synthetic_assistant_draft"
        or row.get("dataset_version") != "5.0"
        or row.get("guideline_version") != "1.0-v5-message-local-clarification-draft"
        or row.get("review_status") != "draft_requires_human_review"
    ):
        raise ValueError(f"{cid}: provenance/version/review metadata invalid")
    if row.get("conversation_label") not in LABELS:
        raise ValueError(f"{cid}: invalid conversation_label")
    if row.get("conversation_risk") not in RISKS:
        raise ValueError(f"{cid}: invalid conversation_risk")
    if row.get("scenario_category") not in PAIR_CATEGORIES:
        raise ValueError(f"{cid}: invalid scenario_category")
    if not str(row.get("scenario_pair_id", "")).strip():
        raise ValueError(f"{cid}: missing scenario_pair_id")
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
            raise ValueError(f"{cid}/{turn}: v5 does not use quoted-text samples")


def load_existing_test_texts(root: Path) -> set[str]:
    texts: set[str] = set()
    for split_dir in (BASE, V1, V2, V3):
        rows = read_jsonl(root / split_dir / "test.jsonl")
        for row in rows:
            for message in row["messages"]:
                texts.add(normalized_text(message["text"]))
    return texts


def load_previous_supplemental_texts(root: Path) -> set[str]:
    texts: set[str] = set()
    for split_dir in (V4 / "splits",):
        for split in ("train", "val"):
            path = root / split_dir / f"{split}.jsonl"
            if path.is_file():
                for row in read_jsonl(path):
                    for message in row["messages"]:
                        texts.add(normalized_text(message["text"]))
    return texts


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=ROOT)
    args = parser.parse_args()
    root = args.repo_root.resolve()
    data_dir = root / V5

    if (data_dir / "splits" / "test.jsonl").exists():
        raise ValueError("v5 must not contain a test split")

    full = read_jsonl(data_dir / "conversations.jsonl")
    if len(full) != 48:
        raise ValueError(f"Expected 48 v5 conversations, found {len(full)}")
    ids = [row.get("conversation_id") for row in full]
    if len(set(ids)) != 48:
        raise ValueError("v5 contains duplicate or missing IDs")
    for row in full:
        validate_row(row)

    manifest = read_manifest(data_dir / "template_groups.csv")
    if set(manifest) != set(ids):
        raise ValueError("v5 manifest/master IDs differ")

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
            if manifest[cid]["scenario_category"] != row["scenario_category"]:
                raise ValueError(f"{cid}: manifest category mismatch")
    if set(split_by_id) != set(ids):
        raise ValueError("train and val do not cover the master file exactly once")

    pairs: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for row in full:
        pairs[row["scenario_pair_id"]].append(row)
    if len(pairs) != 24:
        raise ValueError(f"Expected 24 scenario pairs, found {len(pairs)}")

    category_counts = Counter()
    for pair_id, members in pairs.items():
        if len(members) != 2:
            raise ValueError(f"{pair_id}: expected exactly two variants")
        a, b = members
        if split_by_id[a["conversation_id"]] != split_by_id[b["conversation_id"]]:
            raise ValueError(f"{pair_id}: variants cross train/validation")
        for key in ("conversation_label", "conversation_risk", "scenario_category", "scenario_domain_id"):
            if a[key] != b[key]:
                raise ValueError(f"{pair_id}: pair mismatch in {key}")
        if a["messages"][:4] != b["messages"][:4]:
            raise ValueError(f"{pair_id}: first four messages must be identical")
        if a["messages"][2]["target_action"] != b["messages"][2]["target_action"]:
            raise ValueError(f"{pair_id}: pair target action mismatch")

        category = a["scenario_category"]
        category_counts[category] += 1
        variants = {a["scenario_variant"]: a, b["scenario_variant"]: b}

        if category == "ACTION_PRESSURE":
            if set(variants) != {"NO_PRESSURE", "PRESSURE"}:
                raise ValueError(f"{pair_id}: invalid ACTION_PRESSURE variants")
            no_p, yes_p = variants["NO_PRESSURE"]["messages"][4], variants["PRESSURE"]["messages"][4]
            if no_p["pressure"] or not yes_p["pressure"]:
                raise ValueError(f"{pair_id}: final pressure contrast missing")
            for final in (no_p, yes_p):
                if final["secrecy"] or final["blocks_verification"]:
                    raise ValueError(f"{pair_id}: pressure pair final turn must not carry secrecy/verification")
                if final["target_action"] != variants["NO_PRESSURE"]["messages"][2]["target_action"]:
                    raise ValueError(f"{pair_id}: final action must match the sensitive request")
                if final["intent"] != "INDIRECT_REQUEST":
                    raise ValueError(f"{pair_id}: final action follow-up must be INDIRECT_REQUEST")
            if variants["NO_PRESSURE"]["messages"][2]["pressure"] or variants["PRESSURE"]["messages"][2]["pressure"]:
                raise ValueError(f"{pair_id}: sensitive request turn must not be pressure by itself")

        elif category == "SECRECY_VERIFICATION":
            if set(variants) != {"ALLOW_INDEPENDENT_CHECK", "BLOCK_INDEPENDENT_CHECK"}:
                raise ValueError(f"{pair_id}: invalid SECRECY_VERIFICATION variants")
            allow = variants["ALLOW_INDEPENDENT_CHECK"]["messages"]
            block = variants["BLOCK_INDEPENDENT_CHECK"]["messages"]
            if not allow[2]["secrecy"] or not block[2]["secrecy"]:
                raise ValueError(f"{pair_id}: shared privacy request must be secrecy-positive")
            if allow[2]["blocks_verification"] or block[2]["blocks_verification"]:
                raise ValueError(f"{pair_id}: privacy request alone must not block verification")
            if not allow[4]["secrecy"] or not block[4]["secrecy"]:
                raise ValueError(f"{pair_id}: both final variants must retain privacy/secrecy")
            if allow[4]["blocks_verification"] or not block[4]["blocks_verification"]:
                raise ValueError(f"{pair_id}: independent-verification contrast missing")
            if any(m["pressure"] for m in allow + block):
                raise ValueError(f"{pair_id}: secrecy/verification pair must not imply pressure")

        elif category == "MESSAGE_LOCAL_CARRYOVER":
            if set(variants) != {"LOCAL_NEUTRAL", "PRESSURE_CONTINUES"}:
                raise ValueError(f"{pair_id}: invalid MESSAGE_LOCAL_CARRYOVER variants")
            neutral = variants["LOCAL_NEUTRAL"]["messages"]
            continued = variants["PRESSURE_CONTINUES"]["messages"]
            if not neutral[2]["pressure"] or not continued[2]["pressure"]:
                raise ValueError(f"{pair_id}: shared earlier turn must be pressure-positive")
            if neutral[3]["pressure"] or continued[3]["pressure"]:
                raise ValueError(f"{pair_id}: turn 4 must not inherit earlier pressure")
            if neutral[4]["pressure"] or not continued[4]["pressure"]:
                raise ValueError(f"{pair_id}: final local-pressure contrast missing")
            if neutral[4]["target_action"] != neutral[2]["target_action"] or continued[4]["target_action"] != continued[2]["target_action"]:
                raise ValueError(f"{pair_id}: final action must match the earlier requested action")
            if neutral[4]["intent"] != "INDIRECT_REQUEST" or continued[4]["intent"] != "INDIRECT_REQUEST":
                raise ValueError(f"{pair_id}: final action follow-up must be INDIRECT_REQUEST")
            if any(m["secrecy"] or m["blocks_verification"] for m in neutral + continued):
                raise ValueError(f"{pair_id}: carryover pair must isolate pressure")
        else:
            raise ValueError(f"{pair_id}: unknown category {category}")

    if category_counts != Counter({
        "ACTION_PRESSURE": 8,
        "SECRECY_VERIFICATION": 8,
        "MESSAGE_LOCAL_CARRYOVER": 8,
    }):
        raise ValueError(f"Unexpected category distribution: {category_counts}")

    # Keep all lexical near-duplicate groups inside a single split.
    lexical_groups = find_groups(full)
    for group in lexical_groups:
        observed = {split_by_id[cid] for cid in group}
        if len(observed) > 1:
            raise ValueError("v5 near-duplicate group crosses train/validation: " + ", ".join(sorted(group)))

    # Guard against exact normalized message reuse from old test sets or v4 additions.
    held_out = load_existing_test_texts(root)
    prior_v4 = load_previous_supplemental_texts(root)
    forbidden = held_out | prior_v4
    overlaps = []
    for row in full:
        for message in row["messages"]:
            text = normalized_text(message["text"])
            if text in forbidden:
                overlaps.append((row["conversation_id"], message["turn_id"]))
    if overlaps:
        raise ValueError("v5 contains exact normalized text from an existing test/v4 message: " + repr(overlaps[:10]))

    audit_path = data_dir / "annotation_audit.json"
    audit = json.loads(audit_path.read_text(encoding="utf-8"))
    if audit.get("status") != "REVIEW_ONLY_NOT_TRAINING_DATA":
        raise ValueError("annotation_audit.json must remain review-only")
    if audit.get("source_policy", {}).get("copied_test_rows") != 0:
        raise ValueError("v5 audit must confirm zero test rows copied")

    report = {
        "title": "ScamShield supplemental v5 message-local contrast validation",
        "status": "PASS",
        "dataset_version": "5.0",
        "source_type": "synthetic_assistant_draft",
        "review_status": "draft_requires_human_review",
        "conversations": len(full),
        "messages": sum(len(row["messages"]) for row in full),
        "scenario_pairs": len(pairs),
        "category_pairs": dict(sorted(category_counts.items())),
        "split_stats": {
            split: {
                "conversations": len(rows),
                "messages": sum(len(row["messages"]) for row in rows),
                "pairs": len({row["scenario_pair_id"] for row in rows}),
            }
            for split, rows in split_rows.items()
        },
        "pressure_sensitive_request_no_pressure_pairs": 8,
        "secrecy_without_verification_block_pairs": 8,
        "local_pressure_carryover_pairs": 8,
        "later_neutral_turns_after_pressure": 24,
        "v5_test_conversations": 0,
        "exact_overlap_with_existing_test_and_v4_messages": 0,
        "cross_split_near_duplicate_leakage": 0,
        "limitations": [
            "All examples are synthetic drafts requiring independent human review.",
            "Matched pairs are controlled contrasts, not a representative sample of natural conversations.",
            "The v4 and earlier source corpora are not modified.",
            "The existing test sets remain diagnostic and are not a fresh untouched benchmark.",
        ],
    }
    (data_dir / "validation_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print("Supplemental v5 validation: PASS")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
