#!/usr/bin/env python3
"""Audit and gate the V6 2x2x2 message-flag factorial review dataset."""
from __future__ import annotations

import argparse
import csv
import json
import re
import unicodedata
from collections import Counter, defaultdict
from datetime import date
from pathlib import Path
from typing import Any

from .validate_supplemental import find_groups, read_jsonl

ROOT = Path(__file__).resolve().parents[2]
V6 = Path("ml/phobert_multitask/supplemental_v6_factorial")
EXPECTED_ACTIONS = {
    "OTP", "IDENTITY", "TRANSFER_MONEY", "PASSWORD",
    "INSTALL_APP", "CLICK_LINK", "SHARE_SCREEN", "OTHER",
}
EXPECTED_DOMAINS = {f"V6_DOMAIN_{i:02d}" for i in range(1, 9)}
EXPECTED_COMBOS = {
    (pressure, secrecy, blocks)
    for pressure in (False, True)
    for secrecy in (False, True)
    for blocks in (False, True)
}
FLAGS = ("pressure", "secrecy", "blocks_verification")
REVIEW_FIELDS = {
    "conversation_id", "scenario_domain_id", "split", "conversation_risk", "scenario_variant",
    "pressure", "secrecy", "blocks_verification", "review_status",
    "reviewer", "reviewed_at", "review_notes",
}


def normalized_text(value: str) -> str:
    value = unicodedata.normalize("NFKC", str(value)).casefold()
    return re.sub(r"\s+", " ", value).strip()


def read_manifest(path: Path) -> dict[str, dict[str, str]]:
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        rows = list(reader)
    result: dict[str, dict[str, str]] = {}
    for row in rows:
        cid = row["conversation_id"]
        if not cid or cid in result:
            raise ValueError("Manifest contains missing or duplicate conversation IDs")
        result[cid] = row
    return result


def read_review(path: Path) -> dict[str, dict[str, str]]:
    if not path.is_file():
        raise FileNotFoundError(path)
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        headers = set(reader.fieldnames or [])
        if not REVIEW_FIELDS.issubset(headers):
            raise ValueError("human_review.csv is missing required columns")
        rows = list(reader)
    result: dict[str, dict[str, str]] = {}
    for row in rows:
        cid = row["conversation_id"]
        if not cid or cid in result:
            raise ValueError("human_review.csv has missing or duplicate IDs")
        result[cid] = row
    return result


def validate_conversation(row: dict[str, Any]) -> None:
    cid = str(row.get("conversation_id", ""))
    if not cid.startswith("SUPV6-"):
        raise ValueError(f"{cid}: invalid V6 ID")
    if row.get("source_type") != "synthetic_assistant_draft":
        raise ValueError(f"{cid}: source_type must remain synthetic_assistant_draft")
    if row.get("dataset_version") != "6.0":
        raise ValueError(f"{cid}: incorrect dataset_version")
    if row.get("guideline_version") != "1.1-v6-orthogonal-message-flags-draft":
        raise ValueError(f"{cid}: incorrect guideline_version")
    if row.get("review_status") != "draft_requires_human_review":
        raise ValueError(f"{cid}: source rows must remain drafts until separately reviewed")
    if row.get("scenario_category") != "FLAG_FACTORIAL":
        raise ValueError(f"{cid}: unexpected scenario_category")
    if row.get("scenario_domain_id") not in EXPECTED_DOMAINS:
        raise ValueError(f"{cid}: unknown scenario domain")
    if row.get("conversation_label") != "SINGLE_DIRECT_REQUEST":
        raise ValueError(f"{cid}: unexpected conversation_label")
    if row.get("conversation_risk") not in {"SCAM_LIKELY", "BENIGN", "UNCERTAIN"}:
        raise ValueError(f"{cid}: invalid conversation_risk")

    factors = row.get("factorial_flags")
    if not isinstance(factors, dict) or any(not isinstance(factors.get(flag), bool) for flag in FLAGS):
        raise ValueError(f"{cid}: factorial_flags must contain three booleans")
    expected_variant = "P{}_S{}_B{}".format(
        int(factors["pressure"]), int(factors["secrecy"]), int(factors["blocks_verification"])
    )
    if row.get("scenario_variant") != expected_variant:
        raise ValueError(f"{cid}: scenario_variant differs from factorial_flags")

    messages = row.get("messages")
    if not isinstance(messages, list) or len(messages) != 5:
        raise ValueError(f"{cid}: expected five messages")
    previous_time = -1
    for index, message in enumerate(messages, start=1):
        if message.get("turn_id") != index:
            raise ValueError(f"{cid}/{index}: turn IDs must be contiguous")
        if message.get("speaker") not in {"USER", "CONTACT"}:
            raise ValueError(f"{cid}/{index}: invalid speaker")
        timestamp = message.get("time_seconds")
        if not isinstance(timestamp, (int, float)) or timestamp < previous_time:
            raise ValueError(f"{cid}/{index}: invalid timestamp")
        previous_time = timestamp
        if not str(message.get("text", "")).strip():
            raise ValueError(f"{cid}/{index}: empty message text")
        if not isinstance(message.get("contains_quote"), bool) or not isinstance(message.get("trust_building"), bool):
            raise ValueError(f"{cid}/{index}: non-boolean auxiliary flag")
        for flag in FLAGS:
            if not isinstance(message.get(flag), bool):
                raise ValueError(f"{cid}/{index}: {flag} must be boolean")
        rationale = message.get("flag_rationale")
        if not isinstance(rationale, dict):
            raise ValueError(f"{cid}/{index}: missing flag_rationale")
        for flag in FLAGS:
            if not str(rationale.get(flag, "")).strip():
                raise ValueError(f"{cid}/{index}: missing rationale for {flag}")
        if index < 5 and any(message[flag] for flag in FLAGS):
            raise ValueError(f"{cid}/{index}: earlier turns must not inherit final-turn factorial labels")

    final = messages[-1]
    for flag in FLAGS:
        if final[flag] != factors[flag]:
            raise ValueError(f"{cid}: final-turn {flag} differs from factorial assignment")
    if final["target_action"] not in EXPECTED_ACTIONS:
        raise ValueError(f"{cid}: invalid target action")
    if final["intent"] != "DIRECT_REQUEST":
        raise ValueError(f"{cid}: final turn must be a direct request")
    if any(m["contains_quote"] for m in messages):
        raise ValueError(f"{cid}: quoted-speech examples are outside V6 scope")


def load_forbidden_texts(root: Path) -> set[str]:
    forbidden: set[str] = set()
    paths = [
        root / "vietnamese_scam_intent_dataset/cleaned/splits/test.jsonl",
        root / "ml/phobert_multitask/supplemental_v1/splits/test.jsonl",
        root / "ml/phobert_multitask/supplemental_v2/splits/test.jsonl",
        root / "ml/phobert_multitask/supplemental_v3/splits/test.jsonl",
    ]
    # Avoid exact reuse from previous supplemental train/validation examples too.
    for directory in (
        root / "ml/phobert_multitask/supplemental_v1/splits",
        root / "ml/phobert_multitask/supplemental_v2/splits",
        root / "ml/phobert_multitask/supplemental_v3/splits",
        root / "ml/phobert_multitask/supplemental_v4_pairs/splits",
        root / "ml/phobert_multitask/supplemental_v5_message_local/splits",
    ):
        paths.extend(directory / f"{split}.jsonl" for split in ("train", "val", "test"))
    for path in paths:
        if not path.is_file():
            continue
        for conversation in read_jsonl(path):
            for message in conversation.get("messages", []):
                text = normalized_text(message.get("text", ""))
                if text:
                    forbidden.add(text)
    return forbidden


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=ROOT)
    parser.add_argument(
        "--require-approved",
        action="store_true",
        help="Fail unless every conversation has a completed independent review record.",
    )
    args = parser.parse_args()
    root = args.repo_root.resolve()
    data_dir = root / V6
    if (data_dir / "splits" / "test.jsonl").exists():
        raise ValueError("V6 must not contain a test split")

    full = read_jsonl(data_dir / "conversations.jsonl")
    if len(full) != 64:
        raise ValueError(f"Expected 64 V6 conversations, found {len(full)}")
    ids = [row.get("conversation_id") for row in full]
    if len(set(ids)) != 64:
        raise ValueError("V6 has duplicate or missing conversation IDs")
    for row in full:
        validate_conversation(row)

    manifest = read_manifest(data_dir / "template_groups.csv")
    review = read_review(data_dir / "human_review.csv")
    if set(manifest) != set(ids) or set(review) != set(ids):
        raise ValueError("master, manifest and human review IDs must match exactly")

    split_rows: dict[str, list[dict[str, Any]]] = {}
    split_by_id: dict[str, str] = {}
    for split, expected_count in (("train", 48), ("val", 16)):
        path = data_dir / "splits" / f"{split}.jsonl"
        rows = read_jsonl(path)
        if len(rows) != expected_count:
            raise ValueError(f"{split}: expected {expected_count} conversations, found {len(rows)}")
        split_rows[split] = rows
        for row in rows:
            cid = row["conversation_id"]
            if cid in split_by_id:
                raise ValueError(f"{cid}: appears in more than one split")
            split_by_id[cid] = split
            if cid not in manifest or manifest[cid]["cleaned_split"] != split:
                raise ValueError(f"{cid}: manifest split mismatch")
            if review[cid]["split"] != split:
                raise ValueError(f"{cid}: review ledger split mismatch")
            if manifest[cid]["scenario_domain_id"] != row["scenario_domain_id"]:
                raise ValueError(f"{cid}: manifest domain mismatch")
            if manifest[cid]["conversation_label"] != row["conversation_label"]:
                raise ValueError(f"{cid}: manifest conversation_label mismatch")
            if manifest[cid]["conversation_risk"] != row["conversation_risk"]:
                raise ValueError(f"{cid}: manifest conversation_risk mismatch")
    if set(split_by_id) != set(ids):
        raise ValueError("train and validation do not cover the master file exactly once")

    # Full 2x2x2 factorial coverage in every domain.
    by_domain: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for row in full:
        by_domain[row["scenario_domain_id"]].append(row)
    if set(by_domain) != EXPECTED_DOMAINS:
        raise ValueError("V6 must contain exactly eight distinct domains")
    domain_split_counts = Counter()
    for domain, members in by_domain.items():
        if len(members) != 8:
            raise ValueError(f"{domain}: expected eight factorial variants")
        observed = {
            (
                row["factorial_flags"]["pressure"],
                row["factorial_flags"]["secrecy"],
                row["factorial_flags"]["blocks_verification"],
            )
            for row in members
        }
        if observed != EXPECTED_COMBOS:
            raise ValueError(f"{domain}: incomplete or duplicated 2x2x2 flag combinations")
        splits = {split_by_id[row["conversation_id"]] for row in members}
        if len(splits) != 1:
            raise ValueError(f"{domain}: factorial variants must stay in one split")
        split = next(iter(splits))
        domain_split_counts[split] += 1
        for row in members:
            if row["messages"][:4] != members[0]["messages"][:4]:
                raise ValueError(f"{domain}: first four context turns must match across variants")
    if domain_split_counts != Counter({"train": 6, "val": 2}):
        raise ValueError(f"Unexpected domain split: {domain_split_counts}")

    # Exact text isolation from test sources and previous supplemental drafts.
    forbidden = load_forbidden_texts(root)
    overlaps = []
    for row in full:
        for message in row["messages"]:
            if normalized_text(message["text"]) in forbidden:
                overlaps.append(f'{row["conversation_id"]}/{message["turn_id"]}')
    if overlaps:
        raise ValueError("V6 exact-text overlap with earlier data: " + ", ".join(overlaps[:20]))

    # The domain groups may be internally similar but may not cross train/validation.
    lexical_groups = find_groups(full)
    for group in lexical_groups:
        if len({split_by_id[cid] for cid in group}) > 1:
            raise ValueError("V6 near-duplicate group crosses train/validation")

    # Review ledger labels must match the candidate source labels.
    pending = []
    for row in full:
        cid = row["conversation_id"]
        item = review[cid]
        factors = row["factorial_flags"]
        for flag in FLAGS:
            if item[flag] not in {"0", "1"} or bool(int(item[flag])) != factors[flag]:
                raise ValueError(f"{cid}: human_review.csv {flag} differs from JSONL label")
        if item["scenario_domain_id"] != row["scenario_domain_id"]:
            raise ValueError(f"{cid}: review domain differs from JSONL")
        if item["scenario_variant"] != row["scenario_variant"]:
            raise ValueError(f"{cid}: review variant differs from JSONL")
        if item["conversation_risk"] != row["conversation_risk"]:
            raise ValueError(f"{cid}: review conversation_risk differs from JSONL")
        if item["review_status"] != "approved":
            pending.append(cid)
            continue
        if not item["reviewer"].strip():
            raise ValueError(f"{cid}: approved row has no reviewer")
        try:
            date.fromisoformat(item["reviewed_at"].strip())
        except ValueError as exc:
            raise ValueError(f"{cid}: reviewed_at must be YYYY-MM-DD") from exc
        if not item["review_notes"].strip():
            raise ValueError(f"{cid}: approved row has no review_notes")

    if args.require_approved and pending:
        raise ValueError(
            f"V6 training gate BLOCKED: {len(pending)} of 64 rows are not approved. "
            "Review human_review.csv first; do not mark rows approved without checking them."
        )

    report = {
        "title": "ScamShield supplemental V6 full-factorial flag audit",
        "status": "PASS" if not args.require_approved or not pending else "BLOCKED",
        "dataset_version": "6.0",
        "conversations": 64,
        "messages": sum(len(row["messages"]) for row in full),
        "domains": 8,
        "factorial_combinations_per_domain": 8,
        "train_conversations": 48,
        "validation_conversations": 16,
        "test_conversations": 0,
        "domain_split_counts": dict(domain_split_counts),
        "approved_conversations": 64 - len(pending),
        "pending_conversations": len(pending),
        "training_ready": len(pending) == 0,
        "exact_overlap_with_previous_supplemental_and_test_text": 0,
        "cross_split_near_duplicate_leakage": 0,
        "limitations": [
            "All rows are synthetic and require independent human approval.",
            "The 75-row and 187-row comparison sets are repeated diagnostic sets, not fresh benchmarks.",
            "V6 approval does not retroactively approve legacy V1-V3 synthetic examples.",
        ],
    }
    (data_dir / "validation_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    print("Supplemental V6 structural audit: PASS")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    if args.require_approved and pending:
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
