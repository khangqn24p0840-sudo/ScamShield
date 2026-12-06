#!/usr/bin/env python3
"""Validate the cleaned ScamShield multi-turn corpus without ML dependencies."""

from __future__ import annotations

import argparse
import csv
import json
from collections import Counter, defaultdict
from pathlib import Path


INTENTS = {
    "DIRECT_REQUEST",
    "INDIRECT_REQUEST",
    "REPORTING",
    "SAFETY_ADVICE",
    "QUESTION",
    "NEUTRAL",
    "FRAGMENT_CONTEXT",
}
ACTIONS = {
    "OTP",
    "TRANSFER_MONEY",
    "PASSWORD",
    "IDENTITY",
    "INSTALL_APP",
    "CLICK_LINK",
    "SHARE_SCREEN",
    "NONE",
    "OTHER",
}
FLAGS = {
    "contains_quote",
    "trust_building",
    "secrecy",
    "pressure",
    "blocks_verification",
}
CONVERSATION_LABELS = {
    "MULTI_TURN_ESCALATION",
    "SINGLE_DIRECT_REQUEST",
    "REPORT_ONLY",
    "SAFETY_DISCUSSION",
    "NORMAL_CONVERSATION",
    "INSUFFICIENT_CONTEXT",
}
RISKS = {"SCAM_LIKELY", "BENIGN", "UNCERTAIN"}
SPLITS = ("train", "val", "test")


def read_jsonl(path: Path) -> list[dict]:
    rows = []
    with path.open("r", encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, start=1):
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError as exc:
                raise ValueError(f"Invalid JSON in {path}:{line_number}: {exc}") from exc
            if not isinstance(row, dict):
                raise ValueError(f"Expected a JSON object in {path}:{line_number}")
            rows.append(row)
    return rows


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[2])
    args = parser.parse_args()

    root = args.repo_root.resolve()
    split_dir = root / "vietnamese_scam_intent_dataset" / "cleaned" / "splits"
    group_file = root / "vietnamese_scam_intent_dataset" / "cleaned" / "template_groups.csv"

    if not group_file.is_file():
        raise FileNotFoundError(f"Missing template group map: {group_file}")

    group_map: dict[str, dict] = {}
    group_splits: dict[str, set[str]] = defaultdict(set)
    with group_file.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        required = {
            "conversation_id",
            "template_group_id",
            "conversation_label",
            "conversation_risk",
            "cleaned_split",
        }
        if not required.issubset(set(reader.fieldnames or [])):
            raise ValueError(f"template_groups.csv must contain columns {sorted(required)}")
        for row in reader:
            conversation_id = row["conversation_id"]
            if conversation_id in group_map:
                raise ValueError(f"Duplicate conversation_id in template map: {conversation_id}")
            group_map[conversation_id] = row
            group_splits[row["template_group_id"]].add(row["cleaned_split"])

    leaked_groups = {
        group_id: sorted(split_names)
        for group_id, split_names in group_splits.items()
        if len(split_names) != 1
    }
    if leaked_groups:
        raise ValueError(f"Template-group leakage found: {list(leaked_groups.items())[:10]}")

    all_ids: dict[str, str] = {}
    stats = {}
    global_group_ids: dict[str, str] = {}
    for split in SPLITS:
        path = split_dir / f"{split}.jsonl"
        rows = read_jsonl(path)
        if not rows:
            raise ValueError(f"{split}.jsonl is empty")

        message_count = 0
        intent_counts: Counter[str] = Counter()
        action_counts: Counter[str] = Counter()
        label_counts: Counter[str] = Counter()
        risk_counts: Counter[str] = Counter()
        split_group_ids: set[str] = set()

        for conversation in rows:
            conversation_id = str(conversation.get("conversation_id", ""))
            if not conversation_id:
                raise ValueError(f"Conversation without conversation_id in {path}")
            if conversation_id in all_ids:
                raise ValueError(
                    f"Conversation {conversation_id} appears in both "
                    f"{all_ids[conversation_id]} and {split}"
                )
            all_ids[conversation_id] = split

            group_row = group_map.get(conversation_id)
            if group_row is None:
                raise ValueError(f"{conversation_id} is absent from template_groups.csv")
            if group_row["cleaned_split"] != split:
                raise ValueError(
                    f"{conversation_id}: JSONL says {split}, group map says "
                    f"{group_row['cleaned_split']}"
                )
            if group_row["conversation_label"] != conversation.get("conversation_label"):
                raise ValueError(f"{conversation_id}: conversation_label mismatch")
            if group_row["conversation_risk"] != conversation.get("conversation_risk"):
                raise ValueError(f"{conversation_id}: conversation_risk mismatch")

            group_id = group_row["template_group_id"]
            split_group_ids.add(group_id)
            previous_split = global_group_ids.setdefault(group_id, split)
            if previous_split != split:
                raise ValueError(f"Template group {group_id} leaks into {previous_split} and {split}")

            label = conversation.get("conversation_label")
            risk = conversation.get("conversation_risk")
            if label not in CONVERSATION_LABELS:
                raise ValueError(f"{conversation_id}: unknown conversation_label {label!r}")
            if risk not in RISKS:
                raise ValueError(f"{conversation_id}: unknown conversation_risk {risk!r}")
            label_counts[label] += 1
            risk_counts[risk] += 1

            messages = conversation.get("messages")
            if not isinstance(messages, list) or not messages:
                raise ValueError(f"{conversation_id}: messages must be a non-empty list")
            message_count += len(messages)

            for index, message in enumerate(messages, start=1):
                if not isinstance(message, dict):
                    raise ValueError(f"{conversation_id}: message {index} is not an object")
                if not str(message.get("text", "")).strip():
                    raise ValueError(f"{conversation_id}: message {index} has empty text")
                if message.get("intent") not in INTENTS:
                    raise ValueError(
                        f"{conversation_id}: invalid intent at message {index}: "
                        f"{message.get('intent')!r}"
                    )
                if message.get("target_action") not in ACTIONS:
                    raise ValueError(
                        f"{conversation_id}: invalid target_action at message {index}: "
                        f"{message.get('target_action')!r}"
                    )
                for flag in FLAGS:
                    if not isinstance(message.get(flag), bool):
                        raise ValueError(
                            f"{conversation_id}: {flag} at message {index} is not boolean"
                        )
                if message.get("speaker") not in {"USER", "CONTACT"}:
                    raise ValueError(
                        f"{conversation_id}: unsupported speaker at message {index}: "
                        f"{message.get('speaker')!r}"
                    )
                intent_counts[message["intent"]] += 1
                action_counts[message["target_action"]] += 1

        stats[split] = {
            "conversations": len(rows),
            "messages": message_count,
            "template_groups": len(split_group_ids),
            "conversation_labels": dict(sorted(label_counts.items())),
            "conversation_risks": dict(sorted(risk_counts.items())),
            "message_intents": dict(sorted(intent_counts.items())),
            "target_actions": dict(sorted(action_counts.items())),
        }

    if set(all_ids) != set(group_map):
        missing = sorted(set(group_map) - set(all_ids))
        extra = sorted(set(all_ids) - set(group_map))
        raise ValueError(
            "JSONL files and template_groups.csv do not cover the same conversations. "
            f"Missing from splits: {missing[:10]}; not in group map: {extra[:10]}"
        )

    print("PhoBERT conversation dataset validation: PASS")
    print(json.dumps(stats, ensure_ascii=False, indent=2))
    print(
        "Important: the source corpus is template-generated. "
        "Report conversation counts and independent template-group counts separately."
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
