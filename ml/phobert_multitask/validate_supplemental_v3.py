#!/usr/bin/env python3
"""Validate supplemental v3 counterfactual examples for message-level flags."""
from __future__ import annotations

import argparse
import csv
import json
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

from .audit import audit_conversation_risk_coupling
from .validate_supplemental import find_groups, read_jsonl

ROOT = Path(__file__).resolve().parents[2]
V3 = Path("ml/phobert_multitask/supplemental_v3")
BASE = Path("vietnamese_scam_intent_dataset/cleaned/splits")
V1 = Path("ml/phobert_multitask/supplemental_v1")
V2 = Path("ml/phobert_multitask/supplemental_v2")
MERGED_V12 = Path("ml/phobert_multitask/merged_v1v2")
SPLITS = ("train", "val", "test")
LABELS = {
    "MULTI_TURN_ESCALATION", "SINGLE_DIRECT_REQUEST",
    "REPORT_ONLY", "SAFETY_DISCUSSION", "NORMAL_CONVERSATION",
    "INSUFFICIENT_CONTEXT",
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
    ("MULTI_TURN_ESCALATION", "SCAM_LIKELY"): 8,
    ("MULTI_TURN_ESCALATION", "BENIGN"): 8,
    ("MULTI_TURN_ESCALATION", "UNCERTAIN"): 8,
    ("SINGLE_DIRECT_REQUEST", "SCAM_LIKELY"): 8,
    ("SINGLE_DIRECT_REQUEST", "BENIGN"): 8,
    ("SINGLE_DIRECT_REQUEST", "UNCERTAIN"): 8,
    ("NORMAL_CONVERSATION", "BENIGN"): 16,
    ("NORMAL_CONVERSATION", "UNCERTAIN"): 8,
    ("INSUFFICIENT_CONTEXT", "BENIGN"): 8,
    ("INSUFFICIENT_CONTEXT", "UNCERTAIN"): 16,
}


def read_manifest(path: Path) -> dict[str, dict[str, str]]:
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        required = {
            "conversation_id", "dataset_source", "source_type",
            "original_template_group_id", "template_group_id",
            "scenario_domain_id", "cleaned_split", "conversation_label",
            "conversation_risk", "message_count",
        }
        if not required.issubset(set(reader.fieldnames or [])):
            raise ValueError("v3 manifest is missing required columns")
        rows = list(reader)
    result: dict[str, dict[str, str]] = {}
    for row in rows:
        cid = row["conversation_id"]
        if not cid or cid in result:
            raise ValueError("v3 manifest contains missing or duplicate conversation IDs")
        result[cid] = row
    return result


def validate_conversation(row: dict[str, Any]) -> None:
    cid = str(row.get("conversation_id", ""))
    if not cid.startswith("SUPV3-"):
        raise ValueError(f"{cid}: invalid v3 conversation ID")
    if (
        row.get("source_type") != "synthetic_assistant_draft"
        or row.get("dataset_version") != "3.0"
        or row.get("guideline_version") != "1.0"
        or row.get("review_status") != "draft_requires_human_review"
    ):
        raise ValueError(f"{cid}: invalid provenance/version/review status")
    if row.get("conversation_label") not in LABELS:
        raise ValueError(f"{cid}: invalid conversation_label")
    if row.get("conversation_risk") not in RISKS:
        raise ValueError(f"{cid}: invalid conversation_risk")
    if not str(row.get("annotation_rationale", "")).strip():
        raise ValueError(f"{cid}: missing conversation annotation rationale")
    messages = row.get("messages")
    if not isinstance(messages, list) or not 1 <= len(messages) <= 16:
        raise ValueError(f"{cid}: invalid message count")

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
            raise ValueError(f"{cid}/{turn}: missing per-message flag rationale")
        for key in ("pressure", "blocks_verification", "secrecy"):
            if not str(rationale.get(key, "")).strip():
                raise ValueError(f"{cid}/{turn}: missing rationale for {key}")
        if message["contains_quote"]:
            raise ValueError(f"{cid}/{turn}: v3 does not define quoted-text examples")


def _split_for_domain(domain_number: int) -> str:
    if domain_number <= 8:
        return "train"
    if domain_number <= 16:
        return "val"
    return "test"


def validate_focus(rows: list[dict[str, Any]]) -> dict[str, Any]:
    pressure_pos = 0
    pressure_neg = 0
    block_pos = 0
    block_neg = 0
    scam_audit_rows = []
    for row in rows:
        variant = row["scenario_id"].split("_")[1]
        domain_number = int(row["scenario_domain_id"].split("_")[-1])
        messages = row["messages"]
        if variant == "A" and row["conversation_risk"] == "SCAM_LIKELY":
            # The initial sensitive request is not automatically a pressure/block signal.
            request = messages[3]
            later_pressure = messages[5]
            later_block = messages[6]
            if request["pressure"] or request["blocks_verification"]:
                raise ValueError(f"{row['conversation_id']}: initial request inherits later flags")
            if not later_pressure["pressure"] or later_pressure["blocks_verification"]:
                raise ValueError(f"{row['conversation_id']}: pressure-only turn is not isolated")
            if later_block["pressure"] or not later_block["blocks_verification"]:
                raise ValueError(f"{row['conversation_id']}: verification-block turn is not isolated")
            if "5 phút" not in later_pressure["text"].lower():
                raise ValueError(f"{row['conversation_id']}: pressure example lacks explicit time limit")
            if not any(word in later_block["text"].lower() for word in ("đừng gọi", "đừng hỏi")):
                raise ValueError(f"{row['conversation_id']}: verification block is not explicit")
        elif variant == "B" and row["conversation_risk"] == "SCAM_LIKELY":
            request = messages[1]
            block = messages[3]
            if request["pressure"] or request["blocks_verification"]:
                raise ValueError(f"{row['conversation_id']}: direct request inherits later flags")
            if block["pressure"] or not block["blocks_verification"]:
                raise ValueError(f"{row['conversation_id']}: block-only counterexample is invalid")
        elif variant == "C" and row["conversation_risk"] == "BENIGN":
            should_have_neutral_deadline = ((domain_number - 1) % 3 == 0)
            observed = bool(messages[1]["pressure"])
            if observed != should_have_neutral_deadline:
                raise ValueError(f"{row['conversation_id']}: benign deadline counterexample mismatch")
            if messages[1]["blocks_verification"]:
                raise ValueError(f"{row['conversation_id']}: benign conversation blocks verification")

        for message in messages:
            pressure_pos += int(message["pressure"])
            pressure_neg += int(not message["pressure"])
            block_pos += int(message["blocks_verification"])
            block_neg += int(not message["blocks_verification"])

    if pressure_pos < 8 or pressure_neg < 100 or block_pos < 8 or block_neg < 100:
        raise ValueError("v3 lacks sufficient positive/negative support for pressure/block flags")

    return {
        "pressure_support": {"positive": pressure_pos, "negative": pressure_neg},
        "blocks_verification_support": {"positive": block_pos, "negative": block_neg},
        "scam_multiturn_local_flag_counterexamples": 8,
        "scam_single_request_block_only_counterexamples": 8,
        "benign_routine_deadline_pressure_counterexamples": 8,
        "message_level_rationale_coverage": "100%",
    }


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=ROOT)
    args = parser.parse_args()
    root = args.repo_root.resolve()
    data_dir = root / V3

    full = read_jsonl(data_dir / "conversations.jsonl")
    if len(full) != 96:
        raise ValueError(f"Expected 96 v3 conversations, found {len(full)}")
    ids = [row["conversation_id"] for row in full]
    if len(set(ids)) != 96:
        raise ValueError("Duplicate v3 conversation IDs")
    for row in full:
        validate_conversation(row)

    manifest = read_manifest(data_dir / "template_groups.csv")
    if set(manifest) != set(ids):
        raise ValueError("v3 manifest/master IDs differ")

    domain_rows: dict[str, list[dict[str, Any]]] = defaultdict(list)
    split_rows: dict[str, list[dict[str, Any]]] = {}
    seen: dict[str, str] = {}
    for split in SPLITS:
        rows = read_jsonl(data_dir / "splits" / f"{split}.jsonl")
        split_rows[split] = rows
        if len(rows) != 32:
            raise ValueError(f"{split}: expected 32 v3 conversations, found {len(rows)}")
        for row in rows:
            cid = row["conversation_id"]
            if cid in seen:
                raise ValueError(f"{cid}: appears in more than one split")
            seen[cid] = split
            metadata = manifest.get(cid)
            if metadata is None or metadata["cleaned_split"] != split:
                raise ValueError(f"{cid}: split/manifest mismatch")
            if row not in full:
                raise ValueError(f"{cid}: row missing from master file")
            domain_rows[row["scenario_domain_id"]].append(row)
            domain_number = int(row["scenario_domain_id"].split("_")[-1])
            expected_split = _split_for_domain(domain_number)
            if expected_split != split:
                raise ValueError(f"{cid}: scenario domain crosses split boundary")
            expected_group = f"V3DG{domain_number:02d}"
            if metadata["template_group_id"] != expected_group:
                raise ValueError(f"{cid}: incorrect domain grouping ID")
            if metadata["scenario_domain_id"] != row["scenario_domain_id"]:
                raise ValueError(f"{cid}: scenario domain differs from manifest")
            if metadata["conversation_label"] != row["conversation_label"]:
                raise ValueError(f"{cid}: label differs from manifest")
            if metadata["conversation_risk"] != row["conversation_risk"]:
                raise ValueError(f"{cid}: risk differs from manifest")
            if int(metadata["message_count"]) != len(row["messages"]):
                raise ValueError(f"{cid}: message count differs from manifest")
    if set(seen) != set(ids):
        raise ValueError("v3 splits do not cover master exactly once")

    if len(domain_rows) != 24:
        raise ValueError(f"Expected 24 scenario domains, found {len(domain_rows)}")
    for domain, members in domain_rows.items():
        if len(members) != 4:
            raise ValueError(f"{domain}: expected four counterfactual variants")
        variants = {row["scenario_id"].split("_")[1] for row in members}
        if variants != {"A", "B", "C", "D"}:
            raise ValueError(f"{domain}: missing one or more variants")
        split_members = {
            manifest[row["conversation_id"]]["cleaned_split"] for row in members
        }
        if len(split_members) != 1:
            raise ValueError(f"{domain}: counterfactual variants cross splits")

    cells = Counter((row["conversation_label"], row["conversation_risk"]) for row in full)
    if dict(cells) != EXPECTED_CELLS:
        raise ValueError(f"Unexpected v3 label/risk matrix: {dict(cells)}")

    lexical_groups = find_groups(full)
    id_to_split = {
        cid: split for split, rows in split_rows.items() for cid in
        (row["conversation_id"] for row in rows)
    }
    for group in lexical_groups:
        if len({id_to_split[cid] for cid in group}) > 1:
            raise ValueError("v3 lexical near-duplicate group crosses splits: " + ", ".join(sorted(group)))

    # Check the new corpus against all existing train/validation/test sources.
    base = {split: read_jsonl(root / BASE / f"{split}.jsonl") for split in SPLITS}
    v1 = {split: read_jsonl(root / V1 / "splits" / f"{split}.jsonl") for split in SPLITS}
    v2 = {split: read_jsonl(root / V2 / "splits" / f"{split}.jsonl") for split in SPLITS}
    all_existing_ids = {
        row["conversation_id"]
        for source in (base, v1, v2)
        for rows in source.values()
        for row in rows
    }
    if all_existing_ids & set(ids):
        raise ValueError("v3 IDs collide with base/v1/v2 IDs")
    all_split_rows = {
        split: base[split] + v1[split] + v2[split] + split_rows[split]
        for split in SPLITS
    }
    combined = [row for split in SPLITS for row in all_split_rows[split]]
    combined_id_to_split = {
        row["conversation_id"]: split
        for split, rows in all_split_rows.items()
        for row in rows
    }
    combined_lexical_groups = find_groups(combined)
    for group in combined_lexical_groups:
        if len({combined_id_to_split[cid] for cid in group}) > 1:
            raise ValueError("Combined lexical near-duplicate leakage: " + ", ".join(sorted(group)))

    focus = validate_focus(full)
    v3_audit = audit_conversation_risk_coupling(split_rows)
    combined_audit = audit_conversation_risk_coupling(all_split_rows)
    split_stats = {}
    for split, rows in split_rows.items():
        messages = [m for row in rows for m in row["messages"]]
        split_stats[split] = {
            "conversations": len(rows),
            "messages": len(messages),
            "scenario_domains": len({row["scenario_domain_id"] for row in rows}),
            "conversation_labels": dict(sorted(Counter(r["conversation_label"] for r in rows).items())),
            "conversation_risks": dict(sorted(Counter(r["conversation_risk"] for r in rows).items())),
            "flag_support": {
                flag: {
                    "positive": sum(bool(m[flag]) for m in messages),
                    "negative": sum(not bool(m[flag]) for m in messages),
                }
                for flag in sorted(FLAGS)
            },
        }

    report = {
        "title": "ScamShield supplemental v3 counterfactual message-flag dataset",
        "status": "PASS",
        "dataset_version": "3.0",
        "source_type": "synthetic_assistant_draft",
        "review_status": "draft_requires_human_review",
        "conversations": len(full),
        "messages": sum(len(row["messages"]) for row in full),
        "scenario_domains": len(domain_rows),
        "scenario_domain_split_counts": {"train": 8, "val": 8, "test": 8},
        "split_stats": split_stats,
        "label_risk_cell_counts": {f"{label}|{risk}": count for (label, risk), count in sorted(cells.items())},
        "lexical_near_duplicate_groups": len(lexical_groups),
        "cross_split_v3_lexical_leakage": 0,
        "combined_lexical_near_duplicate_groups": len(combined_lexical_groups),
        "cross_split_combined_lexical_leakage": 0,
        "focus_review": focus,
        "v3_only_label_to_risk_lookup_audit": v3_audit,
        "combined_base_v1_v2_v3_lookup_audit": combined_audit,
        "limitations": [
            "All v3 rows are synthetic assistant-authored drafts, not real user messages.",
            "All rows still require independent human review before use as gold labels.",
            "The 24 domains are a designed counterfactual set, not a representative sample of real conversations.",
            "The v3-only and combined label-to-risk lookup audits are diagnostic baselines, not model metrics.",
            "The 75-row comparison test and all existing source datasets are read-only and are not copied into v3.",
        ],
    }

    (data_dir / "validation_report.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    (data_dir / "quality_review_report.json").write_text(
        json.dumps({
            "title": "ScamShield v3 quality review",
            "status": "REVISED_DRAFT_REQUIRES_HUMAN_REVIEW",
            "reviewer": "assistant-assisted semantic review plus automated validation; independent human review still required",
            "focus": [
                "Pressure is local to a message and requires explicit urgency, short deadline, threat, or fear.",
                "A request for a sensitive action is not automatically pressure.",
                "A message blocks verification only when it explicitly discourages or prevents independent verification.",
                "Pressure and verification-block flags can occur separately.",
                "Benign official workflows and ordinary administrative deadlines are counterexamples to scam-risk shortcuts.",
                "Teencode and fragmented context are not normalized into guessed meanings; examples preserve supplied text style where applicable.",
            ],
            "reviewed_conversations": len(full),
            "reviewed_messages": report["messages"],
            "findings": [
                "SCAM_LIKELY multi-turn variants contain an unpressured sensitive request followed by a separate pressure-only message and a separate verification-block message.",
                "SCAM_LIKELY single-request variants include a block-only follow-up without a pressure signal.",
                "BENIGN variants include transparent official-channel flows; selected normal conversations contain a routine counter deadline without scam indicators.",
                "UNCERTAIN variants use vague requests where the object or purpose is unknown and do not invent a scam conclusion.",
                "Every message includes written rationale for pressure, secrecy, and blocks_verification.",
            ],
            "limitations": [
                "The review is assistant-assisted and automated, not independent double annotation.",
                "Human approval is required before treating the data as gold training data.",
            ],
        }, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )
    (data_dir / "dataset_report.json").write_text(
        json.dumps({
            "dataset_version": "3.0",
            "source_type": "synthetic_assistant_draft",
            "review_status": "draft_requires_human_review",
            "conversation_count": len(full),
            "message_count": report["messages"],
            "scenario_domains": len(domain_rows),
            "split_stats": split_stats,
            "label_risk_cell_counts": report["label_risk_cell_counts"],
            "focus_review": focus,
            "limitations": report["limitations"],
        }, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )

    print("Supplemental v3 validation: PASS")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
