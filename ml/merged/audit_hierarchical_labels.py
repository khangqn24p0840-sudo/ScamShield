#!/usr/bin/env python3
"""Audit hierarchical labels and create a conservative human-review queue.

This tool never edits labels or marks a row confirmed.
"""
from __future__ import annotations

from pathlib import Path
import pandas as pd

ROOT = Path(__file__).resolve().parents[2]
DATA = Path(__file__).resolve().parent
TRAIN_FILE = DATA / "hierarchical_label_review_autolabeled.csv"
EXTERNAL_FILE = DATA / "hierarchical_external_test_review.csv"
USER_FEEDBACK_FILE = DATA / "hierarchical_label_review_user_feedback.csv"
QUEUE_FILE = DATA / "hierarchical_manual_review_queue.csv"
REPORT_FILE = DATA / "hierarchical_review_audit.md"


def required_evidence(row: pd.Series) -> str:
    reason = str(row.get("review_reason", "")).lower()
    content = str(row.get("content", "")).lower()
    category = str(row.get("source_category", "")).lower()
    combined = reason + " " + content
    if any(k in combined for k in ["đòi nợ", "khoản vay", "nợ xấu", "thu hồi nợ"]):
        return "Đối chiếu độc lập tính xác thực của khoản vay/người nhận và đơn vị gửi; SMS đơn lẻ không đủ."
    if any(k in combined for k in ["tuyển dụng", "việc làm", "nhiệm vụ", "đơn hàng"]):
        return "Xác minh doanh nghiệp và kênh tuyển dụng chính thức; kiểm tra có yêu cầu nộp phí/đặt cọc/nạp tiền không."
    if category == "phishing" or any(k in combined for k in ["otp", "đăng nhập", "[url]"]):
        return "Xác định hành động được yêu cầu và mục tiêu lấy thông tin/quyền truy cập; kiểm tra URL qua nguồn an toàn, không mở liên kết đáng ngờ."
    if any(k in combined for k in ["đầu tư", "lợi nhuận", "cổ tức"]):
        return "Đối chiếu pháp nhân, giấy phép và thông tin chào mời qua nguồn độc lập."
    if any(k in combined for k in ["quảng cáo", "khuyến mãi", "tiếp thị"]):
        return "Cần biết người nhận có đăng ký/đồng ý nhận quảng cáo và xác minh nguồn gửi; phân biệt spam với scam."
    if any(k in combined for k in ["mạo danh", "cơ quan", "ngân hàng"]):
        return "Xác minh người gửi bằng kênh liên hệ chính thức độc lập, không dùng thông tin liên hệ trong SMS."
    return "Cần ngữ cảnh tối thiểu và nguồn gốc độc lập đủ để kết luận; nếu thiếu, tiếp tục giữ uncertain."


def main() -> None:
    df = pd.read_csv(TRAIN_FILE, dtype=str, keep_default_na=False, encoding="utf-8-sig")
    if USER_FEEDBACK_FILE.exists():
        user_rows = pd.read_csv(USER_FEEDBACK_FILE, dtype=str, keep_default_na=False, encoding="utf-8-sig")
        df = pd.concat([df, user_rows], ignore_index=True, sort=False).fillna("")
    required = {"review_id", "content", "review_status", "review_reason", "final_stage1_label", "final_stage2_label"}
    missing = required - set(df.columns)
    if missing:
        raise ValueError(f"Missing columns: {sorted(missing)}")

    confirmed = df.loc[df["review_status"].eq("confirmed")].copy()
    unresolved = df.loc[df["review_status"].isin(["pending_review", "pending_subtype", "uncertain"])].copy()
    unresolved["required_evidence"] = unresolved.apply(required_evidence, axis=1)
    unresolved["reviewer_decision"] = ""
    unresolved["evidence_reference"] = ""
    unresolved["reviewer_notes"] = ""
    unresolved.to_csv(QUEUE_FILE, index=False, encoding="utf-8-sig")

    statuses = df["review_status"].value_counts().to_dict()
    stage1 = confirmed["final_stage1_label"].value_counts().to_dict()
    stage2 = confirmed.loc[confirmed["final_stage1_label"].eq("scam"), "final_stage2_label"].value_counts().to_dict()

    lines = [
        "# Kiểm toán rà soát nhãn ScamShield",
        "",
        f"- Tổng số mẫu: **{len(df)}**",
        f"- Confirmed: **{len(confirmed)}**",
        f"- Pending: **{sum(v for k, v in statuses.items() if k.startswith('pending'))}**",
        f"- Uncertain: **{statuses.get('uncertain', 0)}**",
        "- Chỉ confirmed được dùng train. Báo cáo này không tự xác nhận nhãn.",
        "",
        "## Nhãn confirmed tầng 1",
        "",
        "| Nhãn | Số mẫu |",
        "|---|---:|",
    ]
    for label, count in sorted(stage1.items()):
        lines.append(f"| {label} | {count} |")
    lines += ["", "## Nhãn confirmed tầng 2", "", "| Nhãn | Số mẫu |", "|---|---:|"]
    for label, count in sorted(stage2.items()):
        lines.append(f"| {label} | {count} |")

    lines += ["", "## Lý do của các mẫu chưa xác định", ""]
    for status in ["pending_review", "pending_subtype", "uncertain"]:
        subset = unresolved.loc[unresolved["review_status"].eq(status)]
        lines += [f"### {status} — {len(subset)} mẫu", ""]
        counts = subset["review_reason"].replace("", "(không có lý do)").value_counts()
        if counts.empty:
            lines.append("Không có.")
        else:
            for reason, count in counts.items():
                lines.append(f"- **{count}** mẫu: {reason}")
        lines.append("")

    if EXTERNAL_FILE.exists():
        ext = pd.read_csv(EXTERNAL_FILE, dtype=str, keep_default_na=False, encoding="utf-8-sig")
        zero = int(ext["current_binary_label"].eq("0").sum())
        one = int(ext["current_binary_label"].eq("1").sum())
        lines += [
            "## External test độc lập",
            "",
            f"- Tổng số: **{len(ext)}**; giữ nguyên, không nhập train.",
            f"- Nhãn nhị phân nguồn: **{zero}** nhãn 0 và **{one}** nhãn 1.",
            "- Ý nghĩa nguồn: 0 = legitimate; 1 = spam/scam. Đây cho phép đo khả năng phát hiện dương tính gộp, không phải scam-only recall.",
            "",
            "| Source category | Số mẫu |",
            "|---|---:|",
        ]
        for category, count in ext["source_category"].value_counts().items():
            lines.append(f"| {category} | {count} |")
        lines += [
            "",
            "uncertain_spam vẫn nằm trong kiểm thử nhị phân theo nhãn nguồn nhưng bị loại khỏi đánh giá ba lớp vì chưa thể phân biệt spam/scam. other_scam chỉ được ánh xạ vào scam ở tầng 1 trong đánh giá ngoài; không tạo lớp tầng 2 mới.",
        ]

    lines += [
        "",
        "## Hàng đợi rà soát thủ công",
        "",
        f"Đã tạo {QUEUE_FILE.name} gồm **{len(unresolved)}** mẫu unresolved, có cột required_evidence và các cột trống để người rà soát ghi quyết định.",
        "",
        "## Nguyên tắc",
        "",
        "- Thiếu xác minh nguồn gửi/ngữ cảnh: giữ pending_review hoặc uncertain.",
        "- URL đơn lẻ không đủ xác nhận phishing.",
        "- Tin đòi nợ không tự động là scam nếu chưa xác minh khoản nợ/người gửi.",
        "- Tuyển dụng/nhiệm vụ chỉ là job_scam khi có căn cứ việc làm giả hoặc yêu cầu tiền/dữ liệu.",
        "- Chỉ nhập train khi đã có căn cứ và review_status=confirmed; không dùng external test để sửa nhãn train.",
    ]
    REPORT_FILE.write_text("\n".join(lines) + "\n", encoding="utf-8")
    print(f"Wrote {REPORT_FILE.name} and {QUEUE_FILE.name}")
    print({"statuses": statuses, "confirmed_stage1": stage1, "confirmed_stage2": stage2, "unresolved_queue": len(unresolved)})


if __name__ == "__main__":
    main()
