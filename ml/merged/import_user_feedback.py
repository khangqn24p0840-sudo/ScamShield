#!/usr/bin/env python3
"""Import an app-exported CSV into the separate human-review queue.

Nothing imported here is marked confirmed. A reviewer must independently check it,
fill final_stage1_label/final_stage2_label, and change review_status to confirmed.
"""
from __future__ import annotations
import argparse
import hashlib
from pathlib import Path
import pandas as pd

ROOT = Path(__file__).resolve().parents[2]
DATA = Path(__file__).resolve().parent
OUTPUT = DATA / "hierarchical_label_review_user_feedback.csv"
VALID_STAGE1 = {"legitimate", "spam", "scam"}
VALID_STAGE2 = {"phishing", "financial_scam", "job_scam", "impersonation_scam"}
COLUMNS = [
    "review_id", "content", "source", "source_category", "current_binary_label",
    "proposed_stage1_label", "proposed_stage2_label", "final_stage1_label",
    "final_stage2_label", "review_priority", "review_status", "review_reason", "review_notes"
]

def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("input_csv", type=Path, help="CSV exported from ScamShield Android")
    parser.add_argument("--output", type=Path, default=OUTPUT)
    args = parser.parse_args()
    incoming = pd.read_csv(args.input_csv, dtype=str, keep_default_na=False, encoding="utf-8-sig")
    required = {"content", "suggested_stage1_label", "suggested_stage2_label", "source", "review_status"}
    missing = required - set(incoming.columns)
    if missing:
        raise ValueError(f"Missing app-feedback columns: {sorted(missing)}")

    rows = []
    for _, item in incoming.iterrows():
        content = str(item["content"]).strip()[:2000]
        stage1 = str(item["suggested_stage1_label"]).strip().lower()
        stage2 = str(item["suggested_stage2_label"]).strip().lower()
        if not content:
            continue
        if stage1 and stage1 not in VALID_STAGE1:
            raise ValueError(f"Unsupported suggested Stage-1 label: {stage1}")
        if stage2 and stage2 not in VALID_STAGE2:
            raise ValueError(f"Unsupported suggested Stage-2 label: {stage2}")
        if stage2 and stage1 != "scam":
            raise ValueError("A Stage-2 subtype can only accompany a scam suggestion")
        status = "pending_review" if stage1 in VALID_STAGE1 else "uncertain"
        seed = " ".join(content.lower().split()) + "|" + stage1 + "|" + stage2
        review_id = "USER-" + hashlib.sha256(seed.encode("utf-8")).hexdigest()[:20]
        notes = "Nguồn=ứng dụng; score=" + str(item.get("predicted_risk_score", ""))
        notes += "; predicted_level=" + str(item.get("predicted_risk_level", ""))
        notes += "; created_at_ms=" + str(item.get("created_at_ms", ""))
        rows.append({
            "review_id": review_id,
            "content": content,
            "source": "in_app_user_feedback",
            "source_category": "user_feedback",
            "current_binary_label": "",
            "proposed_stage1_label": stage1 if stage1 in VALID_STAGE1 else "",
            "proposed_stage2_label": stage2,
            "final_stage1_label": "",
            "final_stage2_label": "",
            "review_priority": "P2" if stage1 == "scam" else "P3",
            "review_status": status,
            "review_reason": "Nhãn do người dùng đề xuất; chưa được xác minh độc lập.",
            "review_notes": notes,
        })

    args.output.parent.mkdir(parents=True, exist_ok=True)
    new = pd.DataFrame(rows, columns=COLUMNS)
    if args.output.exists():
        old = pd.read_csv(args.output, dtype=str, keep_default_na=False, encoding="utf-8-sig")
        combined = pd.concat([old, new], ignore_index=True).drop_duplicates("review_id", keep="first")
    else:
        combined = new
    combined.to_csv(args.output, index=False, encoding="utf-8-sig")
    print({"imported_rows": len(new), "queue_total": len(combined), "output": str(args.output),
           "note": "All imported labels remain pending/uncertain; no row was marked confirmed."})

if __name__ == "__main__":
    main()
