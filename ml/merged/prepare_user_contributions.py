#!/usr/bin/env python3
"""Prepare and import privacy-reviewed user-contributed scam examples.

Default:
  Read user_contributed_scam_submissions.csv and create
  user_contribution_review_queue.csv. All rows remain pending_review.

After a human reviewer fills final_* and sets review_status=confirmed:
  python ml/merged/prepare_user_contributions.py --merge-confirmed

Only explicit consent + PII redaction + confirmed labels can be merged into
hierarchical_label_review_autolabeled.csv.
"""
from __future__ import annotations

import argparse
import re
from pathlib import Path

import pandas as pd

ROOT = Path(__file__).resolve().parents[2]
DATA_DIR = Path(__file__).resolve().parent
SUBMISSIONS = DATA_DIR / "user_contributed_scam_submissions.csv"
QUEUE = DATA_DIR / "user_contribution_review_queue.csv"
TRAIN_FILE = DATA_DIR / "hierarchical_label_review_autolabeled.csv"

STAGE1 = {"legitimate", "spam", "scam"}
STAGE2 = {"phishing", "financial_scam", "job_scam", "impersonation_scam", "other_scam"}
SUSPECTED = STAGE2 | {"unsure"}

REQUIRED_SUBMISSION_COLUMNS = {
    "submission_id", "content_redacted", "suspected_category", "why_suspicious",
    "context_without_personal_data", "consent_to_use_for_training", "pii_removed",
}
REVIEW_COLUMNS = [
    "review_id", "content", "source", "source_category", "current_binary_label",
    "proposed_stage1_label", "proposed_stage2_label", "final_stage1_label",
    "final_stage2_label", "review_priority", "review_status", "review_reason",
    "review_notes", "consent_to_use_for_training", "pii_removed",
    "submitter_suspected_category", "submitter_reason",
]


def clean_text(value: object) -> str:
    text = str(value or "").strip()
    text = re.sub(r"(?i)\bhttps?://\S+|\bwww\.\S+", "[URL]", text)
    text = re.sub(r"(?i)\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b", "[EMAIL]", text)
    text = re.sub(r"(?<!\d)(?:\+?84|0)(?:[\s.-]?\d){8,10}(?!\d)", "[PHONE]", text)
    # Long digit sequences may contain account/card/identity numbers.
    text = re.sub(r"(?<!\d)\d{9,20}(?!\d)", "[NUMBER]", text)
    # 5–8 digit codes are not needed as literal training values.
    text = re.sub(r"(?<!\d)\d{5,8}(?!\d)", "[CODE]", text)
    return text[:2000]


def normalized_key(value: str) -> str:
    value = value.lower().strip()
    value = re.sub(r"\s+", " ", value)
    return value


def load_submissions() -> pd.DataFrame:
    if not SUBMISSIONS.exists():
        raise FileNotFoundError(
            f"Missing {SUBMISSIONS}. Copy user_contributed_scam_template.csv "
            "to user_contributed_scam_submissions.csv and fill it with consented, redacted samples."
        )
    df = pd.read_csv(SUBMISSIONS, dtype=str, keep_default_na=False, encoding="utf-8-sig")
    missing = REQUIRED_SUBMISSION_COLUMNS - set(df.columns)
    if missing:
        raise ValueError(f"Submission file missing columns: {sorted(missing)}")
    if df["submission_id"].duplicated().any():
        raise ValueError("submission_id values must be unique.")
    if df["content_redacted"].str.strip().eq("").any():
        raise ValueError("content_redacted cannot be empty.")
    cats = set(df["suspected_category"].str.strip().str.lower())
    invalid = cats - SUSPECTED
    if invalid:
        raise ValueError(f"Unsupported suspected_category values: {sorted(invalid)}")
    consent = df["consent_to_use_for_training"].str.strip().str.lower()
    redacted = df["pii_removed"].str.strip().str.lower()
    if not consent.eq("yes").all():
        raise ValueError("Every submission must have explicit consent_to_use_for_training=yes.")
    if not redacted.eq("yes").all():
        raise ValueError("Every submission must have pii_removed=yes before import.")
    return df


def prepare_queue() -> None:
    source = load_submissions()
    if QUEUE.exists():
        raise FileExistsError(
            f"{QUEUE} already exists. Move/rename the old queue before generating a new one."
        )
    rows = []
    for _, item in source.iterrows():
        content = clean_text(item["content_redacted"])
        if not content:
            raise ValueError(f"Submission {item['submission_id']} became empty after redaction.")
        suspected = item["suspected_category"].strip().lower()
        proposed_stage2 = "" if suspected == "unsure" else suspected
        reason = (
            "Người dùng đóng góp mẫu và tự chọn nhóm nghi ngờ; đây chỉ là gợi ý, "
            "cần người rà soát xác minh độc lập trước khi gắn nhãn cuối."
        )
        rows.append({
            "review_id": "USER-" + item["submission_id"].strip(),
            "content": content,
            "source": "community_user_submission",
            "source_category": "user_reported_candidate",
            "current_binary_label": "",
            "proposed_stage1_label": "scam",
            "proposed_stage2_label": proposed_stage2,
            "final_stage1_label": "",
            "final_stage2_label": "",
            "review_priority": "P1",
            "review_status": "pending_review",
            "review_reason": reason,
            "review_notes": clean_text(item["context_without_personal_data"]),
            "consent_to_use_for_training": "yes",
            "pii_removed": "yes",
            "submitter_suspected_category": suspected,
            "submitter_reason": clean_text(item["why_suspicious"]),
        })
    out = pd.DataFrame(rows, columns=REVIEW_COLUMNS)
    out.to_csv(QUEUE, index=False, encoding="utf-8-sig")
    print(f"Created {QUEUE} with {len(out)} pending user submissions.")
    print("No user submission was automatically marked confirmed.")


def merge_confirmed() -> None:
    if not QUEUE.exists():
        raise FileNotFoundError(f"Missing review queue: {QUEUE}")
    if not TRAIN_FILE.exists():
        raise FileNotFoundError(f"Missing training label file: {TRAIN_FILE}")
    queue = pd.read_csv(QUEUE, dtype=str, keep_default_na=False, encoding="utf-8-sig")
    train = pd.read_csv(TRAIN_FILE, dtype=str, keep_default_na=False, encoding="utf-8-sig")

    required = set(REVIEW_COLUMNS)
    missing = required - set(queue.columns)
    if missing:
        raise ValueError(f"Review queue missing columns: {sorted(missing)}")

    confirmed = queue.loc[queue["review_status"].str.strip().str.lower().eq("confirmed")].copy()
    if confirmed.empty:
        raise ValueError("No user submissions marked confirmed. Nothing was merged.")

    if not confirmed["consent_to_use_for_training"].str.lower().eq("yes").all():
        raise ValueError("Refusing merge: every confirmed row must have explicit training consent.")
    if not confirmed["pii_removed"].str.lower().eq("yes").all():
        raise ValueError("Refusing merge: every confirmed row must have pii_removed=yes.")
    if confirmed["content"].str.strip().eq("").any():
        raise ValueError("Confirmed user submission has empty content.")

    confirmed["final_stage1_label"] = confirmed["final_stage1_label"].str.strip().str.lower()
    confirmed["final_stage2_label"] = confirmed["final_stage2_label"].str.strip().str.lower()
    invalid1 = set(confirmed["final_stage1_label"]) - STAGE1
    if invalid1:
        raise ValueError(f"Invalid final_stage1_label values: {sorted(invalid1)}")
    scams = confirmed["final_stage1_label"].eq("scam")
    invalid2 = set(confirmed.loc[scams, "final_stage2_label"]) - STAGE2
    if invalid2 or confirmed.loc[scams, "final_stage2_label"].eq("").any():
        raise ValueError("Every confirmed scam needs a valid final_stage2_label.")
    if confirmed.loc[~scams, "final_stage2_label"].ne("").any():
        raise ValueError("legitimate/spam rows must have a blank final_stage2_label.")

    def label_pair(item) -> tuple[str, str]:
        return (str(item["final_stage1_label"]), str(item["final_stage2_label"]))

    existing_labels: dict[str, tuple[str, str]] = {}
    for _, item in train.iterrows():
        key = normalized_key(item["content"])
        if not key:
            continue
        pair = label_pair(item)
        if key in existing_labels and existing_labels[key] != pair:
            raise ValueError("The existing training file already has an exact-text label conflict.")
        existing_labels[key] = pair

    new_labels: dict[str, tuple[str, str]] = {}
    keep = []
    for _, item in confirmed.iterrows():
        key = normalized_key(item["content"])
        pair = label_pair(item)
        if key in existing_labels:
            if existing_labels[key] != pair:
                raise ValueError(
                    f"Label conflict for duplicate content in {item['review_id']}: "
                    f"existing={existing_labels[key]}, submitted={pair}. Resolve manually."
                )
            print(f"Skip exact duplicate: {item['review_id']}")
            continue
        if key in new_labels:
            if new_labels[key] != pair:
                raise ValueError(
                    f"Conflicting user submissions contain the same text: {item['review_id']}."
                )
            print(f"Skip duplicate user submission: {item['review_id']}")
            continue
        new_labels[key] = pair
        keep.append(item)

    if not keep:
        raise ValueError("All confirmed user contributions are duplicates; no rows merged.")

    new_rows = pd.DataFrame(keep)
    for column in train.columns:
        if column not in new_rows.columns:
            new_rows[column] = ""
    for column in new_rows.columns:
        if column not in train.columns:
            train[column] = ""
    new_rows = new_rows[train.columns]
    merged = pd.concat([train, new_rows], ignore_index=True)
    backup = TRAIN_FILE.with_name("hierarchical_label_review_autolabeled_before_user_merge.csv")
    if not backup.exists():
        train.to_csv(backup, index=False, encoding="utf-8-sig")
        print(f"Backup created: {backup}")
    merged.to_csv(TRAIN_FILE, index=False, encoding="utf-8-sig")
    print(f"Merged {len(new_rows)} confirmed user submissions into {TRAIN_FILE}.")
    print(f"Total training-review rows: {len(merged)}.")
    print("Only exact duplicates were removed. Near-duplicate grouping is checked by the trainer.")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--merge-confirmed",
        action="store_true",
        help="Merge only moderator-confirmed, consented, PII-redacted rows into the training review CSV.",
    )
    args = parser.parse_args()
    if args.merge_confirmed:
        merge_confirmed()
    else:
        prepare_queue()


if __name__ == "__main__":
    main()
