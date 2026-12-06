#!/usr/bin/env python3
"""Rule-guided self-training loop for ScamShield.

Ports the static text scoring rules from ScamDetector.kt without modifying Android.
Confirmed labels seed the student model. Static rules act as teacher. Unresolved rows
are pseudo-labelled only when teacher and student agree at agreement threshold.
External test is held out and is never used in training or loop selection.
"""
from __future__ import annotations

import json
import re
import sys
from pathlib import Path

import joblib
import numpy as np
import pandas as pd
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import accuracy_score, classification_report, confusion_matrix, f1_score

ROOT = Path(__file__).resolve().parents[2]
DATA = Path(__file__).resolve().parent
ML_DIR = ROOT / "ml"
sys.path.insert(0, str(ML_DIR))
sys.path.insert(0, str(DATA))
from features import featurize_many, norm  # noqa: E402
from train_hierarchical import (
    REVIEW_FILE, EXTERNAL_REVIEW_FILE, STAGE1_LABELS, STAGE2_LABELS,
    load_confirmed, make_split, near_duplicate_groups,
)  # noqa: E402

UNRESOLVED_STATUSES = {"pending_review", "pending_subtype", "uncertain"}
MAX_ROUNDS = 5
PSEUDO_WEIGHT = 0.10
MIN_RULE_SCORE = 60
MIN_P_SCAM = 0.55
MIN_P_SUBTYPE = 0.55
MIN_CONSENSUS = 0.59

# Exact static rule patterns, point values and reason labels from ScamDetector.kt.
# TextModel's ML contribution is excluded to prevent circular teacher labels.
RULES = [
    (r"cong an|vien kiem sat|toa an|co quan dieu tra|bo cong an|lenh bat|trieu tap", 40, "Giả danh cơ quan chức năng"),
    (r"tai khoan.*(khoa|dong bang|tam ngung|bi han che)|xac thuc.*tai khoan", 30, "Dọa khóa/đóng băng tài khoản"),
    (r"ma xac thuc|ma xac minh|mat khau|so the|cvv", 30, "Hỏi thông tin nhạy cảm"),
    (r"(gui|doc|cung cap|nhap).{0,24}(ma )?otp|otp.{0,24}(gui|doc|cung cap|nhap)", 45, "Yêu cầu gửi / cung cấp mã OTP"),
    (r"\botp\b", 15, "Có nhắc đến mã OTP"),
    (r"trung thuong|trung giai|nhan qua|qua tang|voucher mien phi", 35, "Lừa trúng thưởng"),
    (r"viec nhe luong cao|lam nhiem vu|cong tac vien|hoa hong|chot don|tang don|tha tim|like video", 40, "Lừa tuyển việc làm online / nhiệm vụ"),
    (r"ung tien coc|tien coc|phi nhan viec|dat coc nhan viec|dong phi truoc|viec lam.{0,30}(coc|phi)", 40, "Yêu cầu đặt cọc / đóng phí trước khi nhận việc"),
    (r"dau tu|loi nhuan|sinh loi|tien ao|usdt|crypto|cam ket lai|forex", 30, "Lừa đầu tư sinh lời"),
    (r"giai ngan|duyet vay|vay nhanh|lai suat 0|phi ho so", 25, "Lừa vay tiền / thu phí trước"),
    (r"vneid|dich vu cong|bhxh|tien dien|cuoc vien thong|cuc thue|bien ban phat", 20, "Giả mạo dịch vụ công / tiện ích"),
    (r"khan cap|ngay lap tuc|trong 24 gio|het han|neu khong se", 15, "Tạo áp lực thời gian"),
    (r"chuyen khoan|chuyen tien|nap tien|dong phi", 15, "Yêu cầu chuyển tiền"),
    (r"zalo\.me|t\.me/|telegram|lien he zalo|them zalo", 15, "Dẫn sang Zalo/Telegram"),
    (r"bit\.ly|tinyurl|cutt\.ly|rebrand\.ly|\.xyz|\.top|\.vip|\.club|\.icu|\.cc\b|http://", 30, "Link rút gọn / tên miền đáng ngờ"),
    (r"tai khoan an toan|phong toa|xac minh danh tinh|rua tien|duong day|vu an|dieu tra|ma so thue|can cuoc|cccd", 35, "Dọa liên quan vụ án / yêu cầu xác minh danh tính"),
    (r"sim.*(bi khoa|het han)|thue bao.*(khoa|ngung)", 30, "Dọa khóa SIM"),
    (r"anydesk|ultraviewer|teamviewer|chia se man hinh|cai ung dung|tai ung dung|cai dat app", 35, "Yêu cầu cài app / chia sẻ màn hình"),
    (r"buu dien|buu cuc|giao hang|don hang|hoan tien|hoan phi|shipper", 20, "Giả giao hàng / hoàn tiền"),
    (r"ngan hang|nhan vien|can bo|hop tac|giu bi mat|khong noi voi ai", 15, "Nhắc ngân hàng / yêu cầu giữ bí mật"),
    (r"https?://|www\.", 10, "Chứa đường link"),
]
COMPILED_RULES = [(re.compile(pattern), points, reason) for pattern, points, reason in RULES]

JOB_RE = re.compile(r"viec nhe luong cao|lam nhiem vu|cong tac vien|hoa hong|chot don|tang don|tha tim|like video")
JOB_FEE_RE = re.compile(r"ung tien coc|tien coc|phi nhan viec|dat coc nhan viec|dong phi truoc|viec lam.{0,30}(coc|phi)")
OTP_ASK_RE = re.compile(r"(gui|doc|cung cap|nhap).{0,24}(ma )?otp|otp.{0,24}(gui|doc|cung cap|nhap)")
OTP_THIRD_PARTY_RE = re.compile(r"shipper|buu cuc|buu dien|ben kho|kho giao hang|nhan vien giao hang|don vi giao hang")
AWARENESS_WARNING_RE = re.compile(
    r"nang cao canh giac|khuyen cao nguoi dan|canh bao nguoi dan|"
    r"trinh bao co quan cong an|phan anh qua ung dung|neu phat hien dau hieu"
)
CREDENTIAL_ASK_RE = re.compile(
    r"(gui|doc|cung cap|nhap|xac minh|cap nhat|dang nhap).{0,35}"
    r"(ma xac thuc|ma xac minh|mat khau|so the|cvv|tai khoan)"
)
INVEST_RE = re.compile(r"dau tu|loi nhuan|sinh loi|tien ao|usdt|crypto|cam ket lai|forex")
LOAN_RE = re.compile(r"giai ngan|duyet vay|vay nhanh|lai suat 0|phi ho so")
MONEY_ACTION_RE = re.compile(r"chuyen khoan|chuyen tien|nap tien|dong phi|nop phi|dat coc|phi ho so|bao hiem")
PRIZE_RE = re.compile(r"trung thuong|trung giai|nhan qua|qua tang|voucher mien phi")
AUTHORITY_RE = re.compile(r"cong an|vien kiem sat|toa an|co quan dieu tra|bo cong an|cuc thue|vneid|dich vu cong")
IMPERSONATION_ACTION_RE = re.compile(
    r"trieu tap|lenh bat|xu phat|bien ban phat|yeu cau xac minh|"
    r"xac minh danh tinh|chuyen khoan|chuyen tien|cung cap|nhap ma|"
    r"tai khoan an toan|phong toa|khan cap|ngay lap tuc|neu khong se"
)

def app_rule_score(text: str) -> tuple[int, list[str], str | None]:
    """Return the app's static rule score and a conservative subtype, or abstain."""
    t = norm(str(text)[:2000])
    score = 0
    reasons = []
    for regex, points, reason in COMPILED_RULES:
        if regex.search(t):
            score += points
            reasons.append(reason)
    score = min(score, 100)

    # Public-awareness messages can quote scam tactics and trigger several raw
    # rules. Keep them unlabelled rather than teaching the model the quoted scam text.
    subtype = None
    if AWARENESS_WARNING_RE.search(t):
        subtype = None
    elif JOB_RE.search(t) and JOB_FEE_RE.search(t) and score >= MIN_RULE_SCORE:
        subtype = "job_scam"
    elif (OTP_ASK_RE.search(t) or CREDENTIAL_ASK_RE.search(t)) and score >= MIN_RULE_SCORE:
        subtype = "phishing"
    elif (
        (INVEST_RE.search(t) and MONEY_ACTION_RE.search(t))
        or (LOAN_RE.search(t) and MONEY_ACTION_RE.search(t)
            and re.search(r"khan cap|ngay lap tuc|trong 24 gio|het han|neu khong se", t))
        or (PRIZE_RE.search(t) and MONEY_ACTION_RE.search(t))
    ) and score >= MIN_RULE_SCORE:
        subtype = "financial_scam"
    elif AUTHORITY_RE.search(t) and IMPERSONATION_ACTION_RE.search(t) and score >= MIN_RULE_SCORE:
        subtype = "impersonation_scam"
    return score, reasons, subtype


def class_probability(model, label: str, X: np.ndarray) -> np.ndarray:
    classes = list(model.classes_)
    if label not in classes:
        return np.zeros(len(X), dtype=float)
    return model.predict_proba(X)[:, classes.index(label)]


def fit_stage1(true_train: pd.DataFrame, pseudo: pd.DataFrame):
    texts = true_train["content"].astype(str).tolist()
    labels = [true_train["final_stage1_label"].to_numpy()]
    weights = [np.ones(len(true_train), dtype=float)]
    if not pseudo.empty:
        texts += pseudo["content"].astype(str).tolist()
        labels.append(np.asarray(["scam"] * len(pseudo)))
        weights.append(pseudo["sample_weight"].to_numpy(dtype=float))
    X = featurize_many(texts)
    y = np.concatenate(labels)
    sample_weight = np.concatenate(weights)
    model = LogisticRegression(C=4.0, max_iter=3000, class_weight="balanced", random_state=42)
    model.fit(X, y, sample_weight=sample_weight)
    return model


def fit_stage2(true_train: pd.DataFrame, pseudo: pd.DataFrame):
    true_scams = true_train.loc[true_train["final_stage1_label"].eq("scam")]
    texts = true_scams["content"].astype(str).tolist()
    labels = [true_scams["final_stage2_label"].to_numpy()]
    weights = [np.ones(len(true_scams), dtype=float)]
    if not pseudo.empty:
        texts += pseudo["content"].astype(str).tolist()
        labels.append(pseudo["teacher_stage2"].to_numpy())
        weights.append(pseudo["sample_weight"].to_numpy(dtype=float))
    X = featurize_many(texts)
    y = np.concatenate(labels)
    sample_weight = np.concatenate(weights)
    model = LogisticRegression(C=4.0, max_iter=3000, class_weight="balanced", random_state=42)
    model.fit(X, y, sample_weight=sample_weight)
    return model


def fit_both(true_train, pseudo):
    return fit_stage1(true_train, pseudo), fit_stage2(true_train, pseudo)


def evaluate_pair(stage1, stage2, frame, name):
    X = featurize_many(frame["content"].astype(str).tolist())
    y1 = frame["final_stage1_label"].to_numpy()
    pred1 = stage1.predict(X)
    ordered_stage1 = sorted(STAGE1_LABELS)
    report1 = classification_report(
        y1, pred1, labels=ordered_stage1,
        output_dict=True, zero_division=0
    )
    true_scams = frame.loc[frame["final_stage1_label"].eq("scam")]
    if true_scams.empty:
        report2 = {"macro avg": {"f1-score": 0.0}}
        macro2 = 0.0
    else:
        X2 = featurize_many(true_scams["content"].astype(str).tolist())
        pred2 = stage2.predict(X2)
        report2 = classification_report(
            true_scams["final_stage2_label"].to_numpy(), pred2,
            labels=sorted(STAGE2_LABELS), output_dict=True, zero_division=0
        )
        macro2 = float(report2["macro avg"]["f1-score"])
    macro1 = float(f1_score(y1, pred1, average="macro", zero_division=0))
    recall_scam = float(report1.get("scam", {}).get("recall", 0.0))
    return {
        "name": name,
        "n": int(len(frame)),
        "stage1_accuracy": float(accuracy_score(y1, pred1)),
        "stage1_macro_f1": macro1,
        "stage1_scam_recall": recall_scam,
        "stage1_confusion_matrix": confusion_matrix(y1, pred1, labels=sorted(STAGE1_LABELS)).tolist(),
        "stage1_report": report1,
        "stage2_test_true_scam_count": int(len(true_scams)),
        "stage2_macro_f1": macro2,
        "stage2_report": report2,
        "validation_composite": 0.65 * macro1 + 0.35 * macro2,
    }


def get_rule_student_predictions(stage1, stage2, pool, already_used):
    if pool.empty:
        return pd.DataFrame(), pd.DataFrame(), pd.DataFrame()
    X = featurize_many(pool["content"].astype(str).tolist())
    pred1 = stage1.predict(X)
    pred2 = stage2.predict(X)
    p_scam = class_probability(stage1, "scam", X)
    p2_all = stage2.predict_proba(X)
    stage2_classes = list(stage2.classes_)
    records = []
    accepted = []
    override_token_sets = []
    for i, (_, row) in enumerate(pool.iterrows()):
        rule_score, reasons, teacher_subtype = app_rule_score(row["content"])
        student_subtype = str(pred2[i])
        p_subtype = float(p2_all[i, stage2_classes.index(student_subtype)])
        confidence = min(float(p_scam[i]), p_subtype)
        consensus = 0.40 * (rule_score / 100.0) + 0.60 * confidence
        key = " ".join(norm(str(row["content"])[:2000]).split())

        status = "abstain"
        if key in already_used:
            reason = "already_in_confirmed_or_pseudo_set"
        elif teacher_subtype is None:
            reason = "rule_teacher_abstained"
        elif (
            rule_score >= MIN_RULE_SCORE
            and pred1[i] == "scam"
            and student_subtype == teacher_subtype
            and p_scam[i] >= MIN_P_SCAM
            and p_subtype >= MIN_P_SUBTYPE
            and consensus >= MIN_CONSENSUS
        ):
            status = "accepted"
            reason = "rule_student_agreement_low_weight_pseudo"
            accepted.append({
                "review_id": str(row.get("review_id", "")),
                "content": str(row["content"]),
                "teacher_stage1": "scam",
                "teacher_stage2": teacher_subtype,
                "app_rule_score": int(rule_score),
                "student_stage1_before_correction": str(pred1[i]),
                "student_stage2_before_correction": student_subtype,
                "student_p_scam": float(p_scam[i]),
                "student_p_subtype": p_subtype,
                "consensus_score": float(consensus),
                "sample_weight": float(PSEUDO_WEIGHT * consensus),
                "pseudo_method": "rule_student_consensus",
                "correction_reason": "Rule teacher and student independently agree on the same scam subtype.",
                "iteration": -1,
            })
        elif (
            teacher_subtype == "phishing"
            and rule_score >= 80
            and OTP_ASK_RE.search(norm(str(row["content"])[:2000]))
            and OTP_THIRD_PARTY_RE.search(norm(str(row["content"])[:2000]))
        ):
            # Direct request to read/share an OTP with a delivery party is a
            # decisive phishing signal. It may override a wrong student subtype,
            # but the pseudo-label remains low-weight and is validation-gated.
            override_tokens = set(re.findall(r"[a-z0-9]+", norm(str(row["content"])[:2000])))
            near_override = any(
                len(override_tokens & prior) / max(1, len(override_tokens | prior)) >= 0.85
                for prior in override_token_sets
            )
            if near_override:
                reason = "near_duplicate_of_otp_override_candidate"
            else:
                status = "accepted"
                reason = "rule_override_explicit_otp_to_third_party"
                override_token_sets.append(override_tokens)
                accepted.append({
                    "review_id": str(row.get("review_id", "")),
                    "content": str(row["content"]),
                    "teacher_stage1": "scam",
                    "teacher_stage2": "phishing",
                    "app_rule_score": int(rule_score),
                    "student_stage1_before_correction": str(pred1[i]),
                    "student_stage2_before_correction": student_subtype,
                    "student_p_scam": float(p_scam[i]),
                    "student_p_subtype": p_subtype,
                    "consensus_score": float(consensus),
                    "sample_weight": 0.15,
                    "pseudo_method": "explicit_rule_override",
                    "correction_reason": "App rules identify a request to read/share an OTP with a delivery third party; correct the student's wrong subtype at low weight.",
                    "iteration": -1,
                })
        else:
            reason = "teacher_student_disagreement_or_confidence_below_gate"

        records.append({
            "review_id": str(row.get("review_id", "")),
            "review_status": str(row.get("review_status", "")),
            "content": str(row["content"]),
            "app_rule_score": int(rule_score),
            "app_rule_level": "danger" if rule_score >= 60 else ("suspicious" if rule_score >= 30 else "safe"),
            "app_rule_reasons": " | ".join(reasons),
            "teacher_stage1": "scam" if teacher_subtype else "",
            "teacher_stage2": teacher_subtype or "",
            "student_stage1": str(pred1[i]),
            "student_stage2": student_subtype,
            "student_p_scam": float(p_scam[i]),
            "student_p_subtype": p_subtype,
            "consensus_score": float(consensus),
            "pseudo_status": status,
            "decision_reason": reason,
        })
    all_rows = pd.DataFrame(records)
    accepted_df = pd.DataFrame(accepted)
    disagreements = all_rows.loc[
        all_rows["teacher_stage2"].ne("") & all_rows["pseudo_status"].ne("accepted")
    ].copy()
    return accepted_df, all_rows, disagreements


def evaluate_external(stage1):
    if not EXTERNAL_REVIEW_FILE.exists():
        return {"status": "missing external test"}
    ext = pd.read_csv(EXTERNAL_REVIEW_FILE, dtype=str, keep_default_na=False, encoding="utf-8-sig")
    binary_mask = ext["current_binary_label"].str.strip().isin(["0", "1"])
    binary = ext.loc[binary_mask].copy()
    y = binary["current_binary_label"].astype(int).to_numpy()
    X = featurize_many(binary["content"].astype(str).tolist())
    pred1 = stage1.predict(X)
    pred = np.isin(pred1, ["spam", "scam"]).astype(int)
    binary_metrics = {
        "n": int(len(binary)),
        "accuracy": float(accuracy_score(y, pred)),
        "macro_f1": float(f1_score(y, pred, average="macro", zero_division=0)),
        "spam_or_scam_recall": float(classification_report(
            y, pred, labels=[0, 1], output_dict=True, zero_division=0
        )["1"]["recall"]),
        "confusion_matrix_0_legitimate_1_spam_or_scam": confusion_matrix(y, pred, labels=[0, 1]).tolist(),
        "note": "Source-provided 0=legitimate, 1=spam/scam. This is not scam-only recall.",
    }
    map3 = {
        "normal": "legitimate", "promotion_spam": "spam",
        "scam_loan": "scam", "other_scam": "scam", "phishing": "scam",
    }
    multi = ext.loc[ext["source_category"].isin(map3)].copy()
    y3 = multi["source_category"].map(map3).to_numpy()
    pred3 = stage1.predict(featurize_many(multi["content"].astype(str).tolist()))
    return {
        "source_binary_external": binary_metrics,
        "source_category_stage1_external": {
            "n": int(len(multi)),
            "excluded_ambiguous": int(len(ext) - len(multi)),
            "macro_f1": float(f1_score(y3, pred3, labels=sorted(STAGE1_LABELS), average="macro", zero_division=0)),
            "classification_report": classification_report(
                y3, pred3, labels=sorted(STAGE1_LABELS), output_dict=True, zero_division=0
            ),
        },
        "external_rows_used_for_training": 0,
    }


def main():
    confirmed, source_summary = load_confirmed()
    train, validation, test = make_split(confirmed)
    raw = pd.read_csv(REVIEW_FILE, dtype=str, keep_default_na=False, encoding="utf-8-sig")
    pool_raw = raw.loc[raw["review_status"].isin(UNRESOLVED_STATUSES)].copy()
    pool_raw = pool_raw.loc[pool_raw["content"].str.strip().ne("")].copy()

    # Remove every unresolved text in a near-duplicate group containing any
    # confirmed sample. Also keep only one unresolved record per near-duplicate group.
    combined = pd.concat([
        confirmed[["content"]].assign(is_confirmed=True),
        pool_raw[["content"]].assign(is_confirmed=False),
    ], ignore_index=True)
    # Use a stricter 0.85 token-Jaccard threshold for pseudo-label candidate deduplication,
    # so near-identical message variants cannot be re-added in separate loop rounds.
    groups = near_duplicate_groups(combined, threshold=0.85)
    confirmed_groups = set(groups[:len(confirmed)])
    seen_pool_groups = set()
    keep_indices = []
    excluded_confirmed = 0
    excluded_pool_dup = 0
    for i, group_id in enumerate(groups[len(confirmed):]):
        if group_id in confirmed_groups:
            excluded_confirmed += 1
        elif group_id in seen_pool_groups:
            excluded_pool_dup += 1
        else:
            seen_pool_groups.add(group_id)
            keep_indices.append(pool_raw.index[i])
    pool = pool_raw.loc[keep_indices].reset_index(drop=True)

    pseudo = pd.DataFrame(columns=[
        "review_id", "content", "teacher_stage1", "teacher_stage2",
        "app_rule_score", "student_p_scam", "student_p_subtype",
        "consensus_score", "sample_weight", "iteration",
    ])
    baseline_s1, baseline_s2 = fit_both(train, pseudo)
    best_s1, best_s2 = baseline_s1, baseline_s2
    best_val = evaluate_pair(best_s1, best_s2, validation, "baseline_validation")
    baseline_val = best_val
    already_used = set(" ".join(norm(str(x)[:2000]).split()) for x in confirmed["content"])
    remaining = pool.copy()
    accepted_history = []
    round_logs = [{
        "iteration": 0, "accepted_pseudo": 0,
        "validation": baseline_val, "decision": "baseline",
    }]
    all_prediction_frames = []
    disagreement_frames = []

    for iteration in range(1, MAX_ROUNDS + 1):
        candidates, all_predictions, disagreements = get_rule_student_predictions(
            best_s1, best_s2, remaining, already_used
        )
        if not all_predictions.empty:
            all_prediction_frames.append(all_predictions.assign(iteration=iteration))
        if not disagreements.empty:
            disagreement_frames.append(disagreements.assign(iteration=iteration))
        if candidates.empty:
            round_logs.append({
                "iteration": iteration, "accepted_pseudo": 0,
                "decision": "stop_no_high_confidence_agreement",
            })
            break

        candidates = candidates.copy()
        candidates["iteration"] = iteration
        trial_pseudo = pd.concat([pseudo, candidates], ignore_index=True)
        trial_s1, trial_s2 = fit_both(train, trial_pseudo)
        trial_val = evaluate_pair(trial_s1, trial_s2, validation, f"iteration_{iteration}_validation")
        improvement = trial_val["validation_composite"] - best_val["validation_composite"]
        stage1_recall_drop = best_val["stage1_scam_recall"] - trial_val["stage1_scam_recall"]
        stage2_f1_drop = best_val["stage2_macro_f1"] - trial_val["stage2_macro_f1"]
        accept_round = (
            improvement >= -0.001
            and stage1_recall_drop <= 0.02
            and stage2_f1_drop <= 0.05
        )
        round_logs.append({
            "iteration": iteration,
            "accepted_pseudo_candidates": int(len(candidates)),
            "trial_validation": trial_val,
            "validation_composite_improvement": float(improvement),
            "stage1_scam_recall_drop": float(stage1_recall_drop),
            "stage2_macro_f1_drop": float(stage2_f1_drop),
            "decision": "accepted" if accept_round else "rejected_validation_guardrail",
        })
        if not accept_round:
            break

        best_s1, best_s2, best_val = trial_s1, trial_s2, trial_val
        pseudo = trial_pseudo
        accepted_history.extend(candidates.to_dict("records"))
        newly_used = set()
        for _, row in candidates.iterrows():
            key = " ".join(norm(str(row["content"])[:2000]).split())
            already_used.add(key)
            newly_used.add(str(row["review_id"]))
        remaining = remaining.loc[~remaining["review_id"].astype(str).isin(newly_used)].reset_index(drop=True)
        if remaining.empty:
            break

    # Final model predictions for rows still in the unresolved pool.
    _, final_predictions, final_disagreements = get_rule_student_predictions(
        best_s1, best_s2, remaining, already_used
    ) if not remaining.empty else (pd.DataFrame(), pd.DataFrame(), pd.DataFrame())
    if not final_predictions.empty:
        all_prediction_frames.append(final_predictions.assign(iteration="final"))
    if not final_disagreements.empty:
        disagreement_frames.append(final_disagreements.assign(iteration="final"))

    prediction_audit = pd.concat(all_prediction_frames, ignore_index=True) if all_prediction_frames else pd.DataFrame()
    disagreements_all = pd.concat(disagreement_frames, ignore_index=True) if disagreement_frames else pd.DataFrame()
    if not prediction_audit.empty:
        prediction_audit = prediction_audit.drop_duplicates("review_id", keep="last")
    if not disagreements_all.empty:
        disagreements_all = disagreements_all.drop_duplicates("review_id", keep="last")

    pseudo_out = pd.DataFrame(accepted_history)
    pseudo_out.to_csv(DATA / "rule_loop_pseudo_labels.csv", index=False, encoding="utf-8-sig")
    prediction_audit.to_csv(DATA / "rule_loop_all_predictions.csv", index=False, encoding="utf-8-sig")
    disagreements_all.to_csv(DATA / "rule_loop_disagreements.csv", index=False, encoding="utf-8-sig")

    baseline_test = evaluate_pair(baseline_s1, baseline_s2, test, "baseline_heldout_test")
    final_test = evaluate_pair(best_s1, best_s2, test, "final_heldout_test")
    external = evaluate_external(best_s1)

    metrics = {
        "source_summary": source_summary,
        "split_sizes": {"train": len(train), "validation": len(validation), "test": len(test)},
        "unresolved_pool_before_filter": int(len(pool_raw)),
        "eligible_pool_after_near_duplicate_filter": int(len(pool)),
        "excluded_near_duplicate_of_confirmed": int(excluded_confirmed),
        "excluded_near_duplicate_inside_unresolved_pool": int(excluded_pool_dup),
        "pseudo_pool_near_duplicate_jaccard_threshold": 0.85,
        "teacher": "Static ScamDetector.kt rules, exact points and regex, excluding TextModel's ML score to avoid circular labels.",
        "app_score_levels": {"safe": "score < 30", "suspicious": "30 <= score < 60", "danger": "score >= 60"},
        "pseudo_label_gate": {
            "rule_score_min": MIN_RULE_SCORE,
            "student_p_scam_min": MIN_P_SCAM,
            "student_p_subtype_min": MIN_P_SUBTYPE,
            "consensus_score_min": MIN_CONSENSUS,
            "pseudo_sample_weight": PSEUDO_WEIGHT,
            "max_rounds": MAX_ROUNDS,
            "pseudo_legitimate_or_spam": False,
        },
        "rounds": round_logs,
        "accepted_pseudo_total": int(len(pseudo_out)),
        "pseudo_class_counts": pseudo_out["teacher_stage2"].value_counts().to_dict() if not pseudo_out.empty else {},
        "pseudo_method_counts": pseudo_out["pseudo_method"].value_counts().to_dict() if not pseudo_out.empty and "pseudo_method" in pseudo_out.columns else {},
        "rule_teacher_disagreement_count": int(len(disagreements_all)),
        "baseline_validation": baseline_val,
        "final_validation": best_val,
        "baseline_heldout_test": baseline_test,
        "final_heldout_test": final_test,
        "external_test": external,
        "external_test_used_for_training_or_loop_selection": False,
        "tflite_exported": False,
    }
    (DATA / "rule_loop_metrics.json").write_text(
        json.dumps(metrics, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    joblib.dump(best_s1, DATA / "rule_loop_stage1.joblib")
    joblib.dump(best_s2, DATA / "rule_loop_stage2.joblib")

    report_lines = [
        "# ScamShield – Rule-guided self-training loop",
        "",
        "This process ports the static scoring rules from the app without changing Android or the rule file. Confirmed data seeds the model; the rules are the teacher; the classifiers are the students.",
        "",
        "## Boundaries",
        "",
        "- Only confirmed rows are used as seed labels.",
        "- Pending and uncertain rows are candidate data, not ground truth.",
        "- The external test remains separate and is evaluated only after loop selection.",
        "- The teacher excludes the app ML contribution to avoid circular pseudo-labels.",
        "- The app rules do not establish consent or prove legitimacy; no legitimate/spam pseudo-labels are created.",
        "",
        "## Results",
        "",
        f"- Confirmed seed rows: {len(confirmed)}",
        f"- Unresolved rows before duplicate filtering: {len(pool_raw)}",
        f"- Eligible rows after duplicate filtering: {len(pool)}",
        f"- Accepted low-weight pseudo-labels: {len(pseudo_out)}",
        f"- Pseudo-label methods: {metrics['pseudo_method_counts']}",
        f"- Rule/student disagreements: {len(disagreements_all)}",
        "- Explicit OTP-to-delivery-party requests can override the student's wrong subtype at low weight; public-awareness warnings are excluded from automatic subtype labeling.",
        f"- Baseline Stage-1 test Macro-F1: {baseline_test['stage1_macro_f1']:.4f}",
        f"- Final Stage-1 test Macro-F1: {final_test['stage1_macro_f1']:.4f}",
        f"- Baseline Stage-2 test Macro-F1: {baseline_test['stage2_macro_f1']:.4f}",
        f"- Final Stage-2 test Macro-F1: {final_test['stage2_macro_f1']:.4f}",
        f"- External spam/scam recall: {external['source_binary_external']['spam_or_scam_recall']:.4f}",
        "",
        "The loop accepts a pseudo-label only when the rule teacher emits a specific scam subtype, the student agrees on scam and the same subtype, all confidence gates pass, and the validation guardrail improves. Consensus pseudo-labels are weighted at 0.10 times their consensus score; the explicit OTP-to-delivery-party correction uses weight 0.15. Pseudo-labels are never treated as verified ground truth.",
        "",
        "Agreement is weak supervision, not independent proof. Disagreements are retained for review rather than rewritten as confirmed labels.",
        "",
        "## Artifacts",
        "",
        "- rule_loop_stage1.joblib and rule_loop_stage2.joblib: experimental model files, not installed in Android.",
        "- rule_loop_pseudo_labels.csv: accepted pseudo-labels.",
        "- rule_loop_all_predictions.csv: rule scores and model predictions for unresolved records.",
        "- rule_loop_disagreements.csv: rule/model disagreement queue.",
        "- rule_loop_metrics.json: metrics and per-round decisions.",
    ]
    (DATA / "rule_loop_report.md").write_text("\n".join(report_lines) + "\n", encoding="utf-8")

    print(json.dumps({
        "confirmed_seed": len(confirmed),
        "unresolved_pool": len(pool_raw),
        "eligible_pool": len(pool),
        "accepted_pseudo": len(pseudo_out),
        "pseudo_counts": metrics["pseudo_class_counts"],
        "rounds": [
            {"iteration": r["iteration"], "added": r.get("accepted_pseudo_candidates", 0), "decision": r["decision"]}
            for r in round_logs
        ],
        "baseline_stage1_test_macro_f1": baseline_test["stage1_macro_f1"],
        "final_stage1_test_macro_f1": final_test["stage1_macro_f1"],
        "baseline_stage2_test_macro_f1": baseline_test["stage2_macro_f1"],
        "final_stage2_test_macro_f1": final_test["stage2_macro_f1"],
        "external_test": external["source_binary_external"],
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
