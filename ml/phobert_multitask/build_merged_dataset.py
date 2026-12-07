#!/usr/bin/env python3
"""Build and validate the isolated 1,115-conversation PhoBERT experiment corpus.

The source datasets are read-only. This script writes derived files only under
ml/phobert_multitask/merged_v1v2/ and can verify committed outputs with --check.
"""
from __future__ import annotations

import argparse
import csv
import json
import math
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

from .audit import audit_conversation_risk_coupling
from .labels import (
    CONVERSATION_LABELS,
    CONVERSATION_RISKS,
    MESSAGE_FLAGS,
    MESSAGE_INTENTS,
    TARGET_ACTIONS,
)
from .validate_supplemental import find_groups, read_jsonl

ROOT_DEFAULT = Path(__file__).resolve().parents[2]
OUTPUT_REL = Path("ml/phobert_multitask/merged_v1v2")
SPLITS = ("train", "val", "test")
SOURCES = {
    "base": {
        "split_dir": Path("vietnamese_scam_intent_dataset/cleaned/splits"),
        "manifest": Path("vietnamese_scam_intent_dataset/cleaned/template_groups.csv"),
        "expected_total": 795,
        "prefix": "base",
        "source_type": "cleaned_base_dataset",
    },
    "supplemental_v1": {
        "split_dir": Path("ml/phobert_multitask/supplemental_v1/splits"),
        "manifest": Path("ml/phobert_multitask/supplemental_v1/template_groups.csv"),
        "expected_total": 64,
        "prefix": "v1",
        "source_type": "synthetic_assistant_draft",
    },
    "supplemental_v2": {
        "split_dir": Path("ml/phobert_multitask/supplemental_v2/splits"),
        "manifest": Path("ml/phobert_multitask/supplemental_v2/template_groups.csv"),
        "expected_total": 256,
        "prefix": "v2",
        "source_type": "synthetic_assistant_draft",
    },
}


def read_manifest(path: Path) -> dict[str, dict[str, str]]:
    if not path.is_file():
        raise FileNotFoundError("Missing source manifest: " + str(path))
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        required = {
            "conversation_id", "template_group_id", "cleaned_split",
            "conversation_label", "conversation_risk",
        }
        if not required.issubset(set(reader.fieldnames or [])):
            raise ValueError("Manifest " + str(path) + " is missing required columns")
        result: dict[str, dict[str, str]] = {}
        for row in reader:
            cid = row["conversation_id"]
            if not cid or cid in result:
                raise ValueError("Missing or duplicate ID in " + str(path) + ": " + repr(cid))
            result[cid] = row
    return result


def validate_conversation(row: dict[str, Any], source: str) -> None:
    cid = str(row.get("conversation_id", ""))
    if not cid:
        raise ValueError(source + ": conversation without ID")
    if row.get("conversation_label") not in CONVERSATION_LABELS:
        raise ValueError(cid + ": invalid conversation_label")
    if row.get("conversation_risk") not in CONVERSATION_RISKS:
        raise ValueError(cid + ": invalid conversation_risk")
    messages = row.get("messages")
    if not isinstance(messages, list) or not messages:
        raise ValueError(cid + ": messages must be a non-empty list")
    previous_time: float | None = None
    for index, message in enumerate(messages, 1):
        if not isinstance(message, dict):
            raise ValueError(cid + ": message " + str(index) + " is not an object")
        if message.get("turn_id") != index:
            raise ValueError(cid + ": non-contiguous turn_id at message " + str(index))
        if message.get("speaker") not in {"USER", "CONTACT"}:
            raise ValueError(cid + ": unsupported speaker at message " + str(index))
        if not str(message.get("text", "")).strip():
            raise ValueError(cid + ": empty message text at message " + str(index))
        if message.get("intent") not in MESSAGE_INTENTS:
            raise ValueError(cid + ": unknown message intent at message " + str(index))
        if message.get("target_action") not in TARGET_ACTIONS:
            raise ValueError(cid + ": unknown target_action at message " + str(index))
        for flag in MESSAGE_FLAGS:
            if not isinstance(message.get(flag), bool):
                raise ValueError(cid + ": flag " + flag + " must be boolean")
        timestamp = message.get("time_seconds")
        if timestamp is not None:
            try:
                numeric_time = float(timestamp)
            except (TypeError, ValueError) as exc:
                raise ValueError(cid + ": invalid time_seconds at message " + str(index)) from exc
            if previous_time is not None and numeric_time < previous_time:
                raise ValueError(cid + ": message times are not monotonic")
            previous_time = numeric_time


def class_weights_from_counts(counts: dict[str, int], labels: list[str]) -> dict[str, float]:
    total = sum(counts.values())
    if total <= 0:
        raise ValueError("Cannot calculate class weights from an empty training target")
    result = {}
    for label in labels:
        weight = math.sqrt(total / (len(labels) * max(1, counts.get(label, 0))))
        result[label] = round(min(3.0, max(0.5, weight)), 8)
    return result


def _counts(rows: list[dict[str, Any]], key) -> dict[str, int]:
    values = Counter(key(row) for row in rows)
    return {str(name): int(values[name]) for name in sorted(values)}


def _split_stats(
    rows: list[dict[str, Any]],
    group_by_id: dict[str, str],
    source_by_id: dict[str, str],
) -> dict[str, Any]:
    messages = [message for row in rows for message in row["messages"]]
    flags = {}
    for flag in MESSAGE_FLAGS:
        flags[flag] = {
            "positive": sum(bool(message[flag]) for message in messages),
            "negative": sum(not bool(message[flag]) for message in messages),
        }
    return {
        "conversations": len(rows),
        "messages": len(messages),
        "grouping_units": len({group_by_id[row["conversation_id"]] for row in rows}),
        "source_conversations": _counts(rows, lambda row: source_by_id[row["conversation_id"]]),
        "conversation_labels": _counts(rows, lambda row: row["conversation_label"]),
        "conversation_risks": _counts(rows, lambda row: row["conversation_risk"]),
        "message_intents": _counts(messages, lambda row: row["intent"]),
        "target_actions": _counts(messages, lambda row: row["target_action"]),
        "message_flag_support": flags,
    }


def _class_weight_report(train_rows: list[dict[str, Any]]) -> dict[str, Any]:
    messages = [message for row in train_rows for message in row["messages"]]
    intent_counts = Counter(message["intent"] for message in messages)
    action_counts = Counter(message["target_action"] for message in messages)
    label_counts = Counter(row["conversation_label"] for row in train_rows)
    risk_counts = Counter(row["conversation_risk"] for row in train_rows)

    flag_weights = {}
    flag_support = {}
    for flag in MESSAGE_FLAGS:
        positive = sum(bool(message[flag]) for message in messages)
        negative = len(messages) - positive
        flag_weights[flag] = round(min(10.0, max(0.5, negative / max(positive, 1.0))), 8)
        flag_support[flag] = {"positive": positive, "negative": negative}

    return {
        "method": (
            "Same formulas as train.py: sqrt inverse-frequency class weights "
            "clipped to [0.5, 3.0]; binary flag pos_weight clipped to [0.5, 10.0]. "
            "All weights are calculated from train only."
        ),
        "conversation_label_counts": dict(label_counts),
        "conversation_label_weights": class_weights_from_counts(dict(label_counts), CONVERSATION_LABELS),
        "conversation_risk_counts": dict(risk_counts),
        "conversation_risk_weights": class_weights_from_counts(dict(risk_counts), CONVERSATION_RISKS),
        "message_intent_counts": dict(intent_counts),
        "message_intent_weights": class_weights_from_counts(dict(intent_counts), MESSAGE_INTENTS),
        "target_action_counts": dict(action_counts),
        "target_action_weights": class_weights_from_counts(dict(action_counts), TARGET_ACTIONS),
        "message_flag_support": flag_support,
        "message_flag_positive_weights": flag_weights,
    }


def _csv_text(headers: list[str], rows: list[dict[str, str]]) -> str:
    from io import StringIO
    stream = StringIO()
    writer = csv.DictWriter(stream, fieldnames=headers, lineterminator="\n")
    writer.writeheader()
    writer.writerows(rows)
    return stream.getvalue()


def _training_plan(report: dict[str, Any]) -> str:
    return """# PhoBERT merged-data retraining plan

This is an experiment-only data build. It does not start training or replace
the epoch-5 checkpoint.

## Validate the merged input

~~~bash
python -m ml.phobert_multitask.build_merged_dataset --repo-root .
python -m ml.phobert_multitask.build_merged_dataset --repo-root . --check
~~~

## Google Colab command

Use a GPU runtime. Mount Drive before training so the resulting checkpoint is
saved outside the temporary Colab VM.

~~~python
from google.colab import drive
drive.mount('/content/drive')
~~~

~~~bash
python -m ml.phobert_multitask.train \\
  --repo-root . \\
  --data-dir ml/phobert_multitask/merged_v1v2/splits \\
  --groups-file ml/phobert_multitask/merged_v1v2/template_groups.csv \\
  --model-id vinai/phobert-base-v2 \\
  --output-dir /content/drive/MyDrive/ScamShield/PhoBERT_Merged_1115_Run1 \\
  --segmenter-dir /content/drive/MyDrive/ScamShield/VnCoreNLP \\
  --epochs 6 --batch-size 2 --gradient-accumulation 8 \\
  --max-length 128 --max-messages 16 --seed 42
~~~

If CUDA memory is insufficient, use batch size 1 and gradient accumulation 16.
Do not use --allow-cpu for the real fine-tuning run.

## Data policy

- Train contains 800 conversations; validation 160; test 155.
- Do not move rows between splits or use test labels for tuning.
- The trainer computes class weights from the train split only.
- No oversampling is applied. The source contribution and class support are
  reported in dataset_report.json.
- Validation selects the best checkpoint. The full 155-row test is evaluated
  once after selection.

## Comparison with epoch 5

The merged experiment also includes comparison/base_test.jsonl, the original
75-conversation test subset. After training:

1. Evaluate the new checkpoint on this same 75-row file.
2. Evaluate the saved epoch-5 checkpoint on the exact same 75-row file using
   the same tokenizer, VnCoreNLP version, label order, and preprocessing.
3. Report those 75-row metrics separately from the new model's full 155-row
   test metrics. Do not compare scores from different test populations.
4. Do not overwrite the epoch-5 checkpoint.

This step only prepares and validates data. It does not access a Drive
checkpoint, run GPU fine-tuning, or integrate a model into Android.
"""


def build_payloads(root: Path) -> tuple[dict[str, str], dict[str, Any]]:
    split_rows: dict[str, list[dict[str, Any]]] = {name: [] for name in SPLITS}
    group_rows: list[dict[str, str]] = []
    source_by_id: dict[str, str] = {}
    group_by_id: dict[str, str] = {}
    split_by_id: dict[str, str] = {}
    all_ids: set[str] = set()
    source_totals: Counter[str] = Counter()
    source_split_totals: dict[str, Counter[str]] = {source: Counter() for source in SOURCES}

    for source_name, spec in SOURCES.items():
        source_root = root / spec["split_dir"]
        manifest = read_manifest(root / spec["manifest"])
        seen_source: set[str] = set()
        for split in SPLITS:
            rows = read_jsonl(source_root / (split + ".jsonl"))
            if not rows:
                raise ValueError(source_name + "/" + split + " is empty")
            for row in rows:
                validate_conversation(row, source_name)
                cid = row["conversation_id"]
                if cid in all_ids:
                    raise ValueError("Conversation ID collision across sources: " + cid)
                all_ids.add(cid)
                seen_source.add(cid)
                metadata = manifest.get(cid)
                if metadata is None:
                    raise ValueError(cid + " is missing from " + source_name + " manifest")
                if metadata["cleaned_split"] != split:
                    raise ValueError(cid + ": split and source manifest do not match")
                if metadata["conversation_label"] != row["conversation_label"]:
                    raise ValueError(cid + ": conversation_label differs from manifest")
                if metadata["conversation_risk"] != row["conversation_risk"]:
                    raise ValueError(cid + ": conversation_risk differs from manifest")

                original_group = metadata["template_group_id"]
                if not original_group:
                    raise ValueError(cid + ": empty source grouping ID")
                merged_group = spec["prefix"] + ":" + original_group
                scenario_domain = metadata.get("scenario_domain_id", "")
                group_by_id[cid] = merged_group
                source_by_id[cid] = source_name
                split_by_id[cid] = split
                source_totals[source_name] += 1
                source_split_totals[source_name][split] += 1

                group_rows.append({
                    "conversation_id": cid,
                    "dataset_source": source_name,
                    "source_type": str(row.get("source_type", spec["source_type"])),
                    "original_template_group_id": original_group,
                    "template_group_id": merged_group,
                    "scenario_domain_id": scenario_domain,
                    "cleaned_split": split,
                    "conversation_label": row["conversation_label"],
                    "conversation_risk": row["conversation_risk"],
                    "message_count": str(len(row["messages"])),
                })
                split_rows[split].append(row)

        if seen_source != set(manifest):
            missing = sorted(set(manifest) - seen_source)
            extra = sorted(seen_source - set(manifest))
            raise ValueError(
                source_name + ": split/manifest coverage mismatch; missing="
                + repr(missing[:5]) + "; extra=" + repr(extra[:5])
            )
        if len(seen_source) != spec["expected_total"]:
            raise ValueError(
                source_name + ": expected " + str(spec["expected_total"])
                + " conversations, found " + str(len(seen_source))
            )

    if len(all_ids) != 1115:
        raise ValueError("Expected 1,115 unique conversations, found " + str(len(all_ids)))
    expected_split_sizes = {"train": 800, "val": 160, "test": 155}
    actual_split_sizes = {name: len(rows) for name, rows in split_rows.items()}
    if actual_split_sizes != expected_split_sizes:
        raise ValueError("Unexpected merged split sizes: " + repr(actual_split_sizes))
    expected_source_counts = {
        "train": {"base": 640, "supplemental_v1": 32, "supplemental_v2": 128},
        "val": {"base": 80, "supplemental_v1": 16, "supplemental_v2": 64},
        "test": {"base": 75, "supplemental_v1": 16, "supplemental_v2": 64},
    }
    actual_source_counts = {
        split: {source: int(source_split_totals[source][split]) for source in SOURCES}
        for split in SPLITS
    }
    if actual_source_counts != expected_source_counts:
        raise ValueError("Unexpected source counts by split: " + repr(actual_source_counts))

    grouped_splits: dict[str, set[str]] = defaultdict(set)
    for cid, group_id in group_by_id.items():
        grouped_splits[group_id].add(split_by_id[cid])
    leaking = {key: sorted(value) for key, value in grouped_splits.items() if len(value) != 1}
    if leaking:
        raise ValueError("Grouping-unit leakage: " + repr(list(leaking.items())[:10]))

    all_rows = [row for split in SPLITS for row in split_rows[split]]
    lexical_groups = find_groups(all_rows)
    for group in lexical_groups:
        observed_splits = {split_by_id[cid] for cid in group}
        if len(observed_splits) > 1:
            raise ValueError(
                "Lexical near-duplicate group crosses merged splits: "
                + ", ".join(sorted(group))
            )

    for split in SPLITS:
        rows = split_rows[split]
        if {row["conversation_label"] for row in rows} != set(CONVERSATION_LABELS):
            raise ValueError(split + ": missing conversation-label support")
        if {row["conversation_risk"] for row in rows} != set(CONVERSATION_RISKS):
            raise ValueError(split + ": missing conversation-risk support")
        intents = {m["intent"] for row in rows for m in row["messages"]}
        actions = {m["target_action"] for row in rows for m in row["messages"]}
        if intents != set(MESSAGE_INTENTS):
            raise ValueError(split + ": missing message-intent support")
        if actions != set(TARGET_ACTIONS):
            raise ValueError(split + ": missing target-action support")

    audit = audit_conversation_risk_coupling(split_rows)
    stats = {
        split: _split_stats(split_rows[split], group_by_id, source_by_id)
        for split in SPLITS
    }
    source_counts_by_split = {
        split: {source: int(source_split_totals[source][split]) for source in SOURCES}
        for split in SPLITS
    }
    group_counts_by_split = {
        split: len({group_by_id[row["conversation_id"]] for row in split_rows[split]})
        for split in SPLITS
    }
    base_test = [
        row for row in split_rows["test"]
        if source_by_id[row["conversation_id"]] == "base"
    ]
    if len(base_test) != 75:
        raise ValueError("Expected 75 original base conversations in comparison holdout")

    group_headers = [
        "conversation_id", "dataset_source", "source_type",
        "original_template_group_id", "template_group_id", "scenario_domain_id",
        "cleaned_split", "conversation_label", "conversation_risk", "message_count",
    ]
    output: dict[str, str] = {}
    for split in SPLITS:
        output[str(OUTPUT_REL / "splits" / (split + ".jsonl"))] = "".join(
            json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n"
            for row in split_rows[split]
        )
    output[str(OUTPUT_REL / "template_groups.csv")] = _csv_text(group_headers, group_rows)
    output[str(OUTPUT_REL / "comparison" / "base_test.jsonl")] = "".join(
        json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n"
        for row in base_test
    )

    class_weights = _class_weight_report(split_rows["train"])
    report = {
        "title": "ScamShield merged PhoBERT experiment dataset",
        "status": "PASS",
        "dataset_version": "merged_base_v1_v2",
        "sources": {
            "base": {"conversations": int(source_totals["base"]), "source_type": "cleaned_base_dataset"},
            "supplemental_v1": {"conversations": int(source_totals["supplemental_v1"]), "source_type": "synthetic_assistant_draft"},
            "supplemental_v2": {"conversations": int(source_totals["supplemental_v2"]), "source_type": "synthetic_assistant_draft"},
        },
        "source_counts_by_split": source_counts_by_split,
        "total_conversations": len(all_ids),
        "total_messages": sum(len(row["messages"]) for row in all_rows),
        "grouping_units": len(grouped_splits),
        "grouping_units_by_split": group_counts_by_split,
        "lexical_near_duplicate_groups": len(lexical_groups),
        "cross_split_group_leakage": 0,
        "cross_split_lexical_near_duplicate_leakage": 0,
        "split_stats": stats,
        "training_class_balance": class_weights,
        "conversation_label_to_risk_baseline": audit,
        "comparison_holdout": {
            "file": "comparison/base_test.jsonl",
            "conversations": len(base_test),
            "purpose": (
                "Same original 75-row base test set for a like-for-like comparison "
                "against epoch 5. Keep the full 155-row test result separate."
            ),
        },
        "training_policy": {
            "training_uses": "train only",
            "checkpoint_selection_uses": "validation only",
            "held_out_test_evaluation": "once after checkpoint selection",
            "resampling": "none; preserve original split membership and group isolation",
            "class_weights": "computed from train only using the existing train.py formula",
            "source_weighting": "none; source contributions are reported explicitly",
        },
        "limitations": [
            "v1 and v2 are assistant-authored synthetic drafts, not verified user conversations.",
            "The original 795-row corpus is template-generated, not a representative natural sample.",
            "v2 semantic scenario groups are kept intact by split; lexical grouping is checked separately.",
            "No model has been retrained and no checkpoint has been replaced by this build step.",
            "The epoch-5 checkpoint must be evaluated on comparison/base_test.jsonl for a like-for-like comparison.",
        ],
    }
    output[str(OUTPUT_REL / "dataset_report.json")] = json.dumps(
        report, ensure_ascii=False, indent=2
    ) + "\n"
    output[str(OUTPUT_REL / "TRAINING_PLAN.md")] = _training_plan(report)
    return output, report


def main() -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=ROOT_DEFAULT)
    parser.add_argument(
        "--check",
        action="store_true",
        help="Rebuild in memory and verify committed outputs without changing files.",
    )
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
        raise ValueError("Merged dataset outputs differ: " + ", ".join(mismatches))
    print("Merged PhoBERT dataset validation: PASS")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    if args.check:
        print("Committed merged files match the current source splits.")
    else:
        print("Wrote derived files under " + str(root / OUTPUT_REL))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
