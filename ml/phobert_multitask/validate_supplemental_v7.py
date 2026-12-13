#!/usr/bin/env python3
"""Audit the V7 retrospective-report and public-safety contrast dataset."""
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

from .labels import CONVERSATION_LABELS, CONVERSATION_RISKS, MESSAGE_INTENTS, MESSAGE_FLAGS, TARGET_ACTIONS
from .validate_supplemental import find_groups, read_jsonl

ROOT = Path(__file__).resolve().parents[2]
V7 = Path("ml/phobert_multitask/supplemental_v7_reporting_safety")
VARIANTS = {
    "REPORT_SLANG": "REPORT_ONLY",
    "REPORT_FORMAL": "REPORT_ONLY",
    "REPORT_QUOTED": "REPORT_ONLY",
    "SAFETY_OFFICIAL": "SAFETY_DISCUSSION",
    "SAFETY_GENERIC": "SAFETY_DISCUSSION",
    "ACTIVE_DIRECT": "SINGLE_DIRECT_REQUEST",
    "ACTIVE_AFTER_STORY": "MULTI_TURN_ESCALATION",
    "AUTHORITY_IMPERSONATION": "MULTI_TURN_ESCALATION",
}
REVIEW_FIELDS = {
    "conversation_id", "scenario_domain_id", "split", "conversation_label",
    "conversation_risk", "scenario_variant", "review_status", "reviewer",
    "reviewed_at", "review_notes",
}


def norm_text(value: str) -> str:
    value = unicodedata.normalize("NFKC", str(value)).casefold()
    return re.sub(r"\s+", " ", value).strip()


def read_csv(path: Path, required: set[str]) -> dict[str, dict[str, str]]:
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        headers = set(reader.fieldnames or [])
        if not required.issubset(headers):
            raise ValueError(f"{path.name} missing fields: {sorted(required - headers)}")
        rows = list(reader)
    result = {}
    for row in rows:
        key = row["conversation_id"]
        if not key or key in result:
            raise ValueError(f"{path.name}: missing or duplicate conversation_id")
        result[key] = row
    return result


def validate_conversation(row: dict[str, Any]) -> None:
    cid = str(row.get("conversation_id", ""))
    if not cid.startswith("SUPV7-"):
        raise ValueError(f"{cid}: invalid V7 ID")
    if row.get("source_type") != "synthetic_assistant_draft":
        raise ValueError(f"{cid}: incorrect source_type")
    if row.get("dataset_version") != "7.0":
        raise ValueError(f"{cid}: incorrect dataset_version")
    if row.get("guideline_version") != "1.2-v7-reporting-safety-contrast-draft":
        raise ValueError(f"{cid}: incorrect guideline_version")
    if row.get("review_status") != "draft_requires_human_review":
        raise ValueError(f"{cid}: source rows must remain drafts")
    variant = row.get("scenario_variant")
    if variant not in VARIANTS:
        raise ValueError(f"{cid}: unexpected variant {variant!r}")
    if row.get("conversation_label") != VARIANTS[variant]:
        raise ValueError(f"{cid}: conversation_label does not match variant")
    if row.get("conversation_risk") not in CONVERSATION_RISKS:
        raise ValueError(f"{cid}: invalid conversation_risk")
    if variant.startswith("REPORT_") and row["conversation_risk"] not in {"BENIGN", "UNCERTAIN"}:
        raise ValueError(f"{cid}: report-only content cannot be labeled SCAM_LIKELY without a new active request")
    if variant.startswith("SAFETY_") and row["conversation_risk"] not in {"BENIGN", "UNCERTAIN"}:
        raise ValueError(f"{cid}: safety discussion cannot be SCAM_LIKELY without a malicious current demand")
    if variant in {"ACTIVE_AFTER_STORY", "AUTHORITY_IMPERSONATION"} and row["conversation_risk"] != "SCAM_LIKELY":
        raise ValueError(f"{cid}: coercive current-request variant must be SCAM_LIKELY")
    if variant == "ACTIVE_DIRECT" and row["conversation_risk"] not in {"SCAM_LIKELY", "BENIGN"}:
        raise ValueError(f"{cid}: direct request contrast must be BENIGN or SCAM_LIKELY")
    if not str(row.get("annotation_rationale", "")).strip():
        raise ValueError(f"{cid}: missing annotation rationale")

    messages = row.get("messages")
    if not isinstance(messages, list) or not 4 <= len(messages) <= 5:
        raise ValueError(f"{cid}: expected 4-5 messages")
    previous_time = -1
    for turn, message in enumerate(messages, start=1):
        if message.get("turn_id") != turn:
            raise ValueError(f"{cid}/{turn}: turn IDs must be contiguous")
        if message.get("speaker") not in {"USER", "CONTACT"}:
            raise ValueError(f"{cid}/{turn}: invalid speaker")
        timestamp = message.get("time_seconds")
        if not isinstance(timestamp, (int, float)) or timestamp < previous_time:
            raise ValueError(f"{cid}/{turn}: invalid timestamp")
        previous_time = timestamp
        if not str(message.get("text", "")).strip():
            raise ValueError(f"{cid}/{turn}: empty text")
        if message.get("intent") not in MESSAGE_INTENTS:
            raise ValueError(f"{cid}/{turn}: invalid message intent")
        if message.get("target_action") not in TARGET_ACTIONS:
            raise ValueError(f"{cid}/{turn}: invalid target action")
        for flag in MESSAGE_FLAGS:
            if not isinstance(message.get(flag), bool):
                raise ValueError(f"{cid}/{turn}: {flag} must be boolean")
        rationale = message.get("flag_rationale")
        if not isinstance(rationale, dict):
            raise ValueError(f"{cid}/{turn}: missing flag rationale")
        for flag in ("pressure", "secrecy", "blocks_verification"):
            if not str(rationale.get(flag, "")).strip():
                raise ValueError(f"{cid}/{turn}: missing rationale for {flag}")


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=ROOT)
    parser.add_argument("--require-approved", action="store_true")
    args = parser.parse_args()
    root = args.repo_root.resolve()
    data_dir = root / V7
    if (data_dir / "splits" / "test.jsonl").exists():
        raise ValueError("V7 must not create a test split")

    full = read_jsonl(data_dir / "conversations.jsonl")
    if len(full) != 64:
        raise ValueError(f"Expected 64 V7 conversations, found {len(full)}")
    ids = [row.get("conversation_id") for row in full]
    if len(set(ids)) != 64:
        raise ValueError("V7 contains missing or duplicate IDs")
    for row in full:
        validate_conversation(row)

    manifest = read_csv(data_dir / "template_groups.csv", {
        "conversation_id", "dataset_source", "source_type",
        "original_template_group_id", "template_group_id", "scenario_domain_id",
        "cleaned_split", "conversation_label", "conversation_risk", "message_count",
    })
    review = read_csv(data_dir / "human_review.csv", REVIEW_FIELDS)
    if set(manifest) != set(ids) or set(review) != set(ids):
        raise ValueError("master, manifest and human_review IDs must match exactly")

    split_by_id = {}
    expected = {"train": 48, "val": 16}
    split_rows = {}
    for split, count in expected.items():
        rows = read_jsonl(data_dir / "splits" / f"{split}.jsonl")
        if len(rows) != count:
            raise ValueError(f"{split}: expected {count}, found {len(rows)}")
        split_rows[split] = rows
        for row in rows:
            cid = row["conversation_id"]
            if cid in split_by_id:
                raise ValueError(f"{cid}: appears in more than one split")
            split_by_id[cid] = split
            if manifest[cid]["cleaned_split"] != split:
                raise ValueError(f"{cid}: manifest split mismatch")
            if manifest[cid]["template_group_id"] != "v7:" + row["scenario_domain_id"]:
                raise ValueError(f"{cid}: incorrect domain template group")
            if manifest[cid]["conversation_label"] != row["conversation_label"]:
                raise ValueError(f"{cid}: manifest label mismatch")
            if manifest[cid]["conversation_risk"] != row["conversation_risk"]:
                raise ValueError(f"{cid}: manifest risk mismatch")
            if int(manifest[cid]["message_count"]) != len(row["messages"]):
                raise ValueError(f"{cid}: manifest message count mismatch")
    if set(split_by_id) != set(ids):
        raise ValueError("train and validation do not cover the master exactly once")

    domains = defaultdict(list)
    for row in full:
        domains[row["scenario_domain_id"]].append(row)
    if len(domains) != 8:
        raise ValueError("Expected eight V7 domains")
    variant_names = set(VARIANTS)
    for domain, members in domains.items():
        if len(members) != 8 or {row["scenario_variant"] for row in members} != variant_names:
            raise ValueError(f"{domain}: expected one of each eight variants")
        splits = {split_by_id[row["conversation_id"]] for row in members}
        if len(splits) != 1:
            raise ValueError(f"{domain}: domain group crosses train/validation")
    if Counter({split: len({r["scenario_domain_id"] for r in rows}) for split, rows in split_rows.items()}) != Counter({"train": 6, "val": 2}):
        raise ValueError("Expected six complete training domains and two validation domains")

    # Ensure risk is not a fixed lookup from the conversation label in train.
    train_risk_by_label = defaultdict(set)
    for row in split_rows["train"]:
        train_risk_by_label[row["conversation_label"]].add(row["conversation_risk"])
    labels_with_risk_variation = sorted(label for label, risks in train_risk_by_label.items() if len(risks) > 1)
    if not labels_with_risk_variation:
        raise ValueError("V7 must include at least one conversation label with independent risk variation")

    # Exact-text isolation from previously used test data.
    forbidden = set()
    old_test_paths = [
        root / "vietnamese_scam_intent_dataset/cleaned/splits/test.jsonl",
        root / "ml/phobert_multitask/supplemental_v1/splits/test.jsonl",
        root / "ml/phobert_multitask/supplemental_v2/splits/test.jsonl",
        root / "ml/phobert_multitask/supplemental_v3/splits/test.jsonl",
    ]
    for path in old_test_paths:
        if path.is_file():
            for conversation in read_jsonl(path):
                forbidden.update(norm_text(m.get("text", "")) for m in conversation.get("messages", []))
    overlaps = [
        f'{row["conversation_id"]}/{message["turn_id"]}'
        for row in full for message in row["messages"]
        if norm_text(message["text"]) in forbidden
    ]
    if overlaps:
        raise ValueError("V7 exact text overlap with an earlier test: " + ", ".join(overlaps[:20]))

    # A human review is mandatory before any V7 row enters a training corpus.
    pending = []
    for row in full:
        cid = row["conversation_id"]
        item = review[cid]
        split = split_by_id[cid]
        for key, expected_value in (
            ("scenario_domain_id", row["scenario_domain_id"]),
            ("split", split),
            ("conversation_label", row["conversation_label"]),
            ("conversation_risk", row["conversation_risk"]),
            ("scenario_variant", row["scenario_variant"]),
        ):
            if item[key] != str(expected_value):
                raise ValueError(f"{cid}: human review {key} mismatch")
        if item["review_status"] != "approved":
            pending.append(cid)
            continue
        if not item["reviewer"].strip() or not item["review_notes"].strip():
            raise ValueError(f"{cid}: approved rows need reviewer and review_notes")
        try:
            date.fromisoformat(item["reviewed_at"])
        except ValueError as exc:
            raise ValueError(f"{cid}: reviewed_at must be YYYY-MM-DD") from exc

    report = {
        "title": "ScamShield PhoBERT V7 retrospective-report and safety-advice audit",
        "dataset_version": "7.0",
        "status": "BLOCKED" if pending else "PASS",
        "conversations": len(full),
        "messages": sum(len(row["messages"]) for row in full),
        "domains": len(domains),
        "train_conversations": len(split_rows["train"]),
        "validation_conversations": len(split_rows["val"]),
        "test_conversations": 0,
        "risk_variation_labels_in_train": labels_with_risk_variation,
        "approved_conversations": len(full) - len(pending),
        "pending_conversations": len(pending),
        "training_ready": len(pending) == 0,
        "limitations": [
            "All V7 examples are synthetic drafts and require independent human review.",
            "The existing 187-row and 75-row V5 diagnostic comparisons are repeated tests, not fresh untouched benchmarks.",
            "No V7 example is added to any test split.",
        ],
    }
    (data_dir / "validation_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    print("V7 structural audit: PASS")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    if args.require_approved and pending:
        print(f"TRAINING GATE BLOCKED: {len(pending)} of 64 rows are pending independent review.")
        return 2
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
