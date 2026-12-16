#!/usr/bin/env python3
"""Warm-start a separate TFLite V3 candidate from approved SMS splits.

By default every row must have review_status=approved. The explicit
--allow-source-labels flag creates only a diagnostic spam-vs-scam baseline.
"""
from __future__ import annotations
import argparse, csv, hashlib, json, sys
from pathlib import Path
import numpy as np
from sklearn.metrics import confusion_matrix

from build_starter_model import build_tflite, self_check
from features import DIM, featurize_many
from retrain_tflite_v2 import extract_logistic_parameters, warm_start_classifier

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_BASE = ROOT / "app" / "src" / "main" / "assets" / "scam_text.tflite"
DEFAULT_OUT = ROOT / "app" / "src" / "main" / "assets" / "scam_text_v3_candidate.tflite"
DEFAULT_REPORT = ROOT / "ml" / "tflite_v3_candidate_metrics.json"

def load_split(path: Path, allow_source_labels: bool):
    texts, labels, groups = [], [], []
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        required = {"content", "label", "group_id", "review_status"}
        missing = required - set(reader.fieldnames or [])
        if missing:
            raise ValueError(f"{path}: thiếu cột {sorted(missing)}")
        for line, row in enumerate(reader, start=2):
            text = (row.get("content") or "").strip()
            label = (row.get("label") or "").strip()
            status = (row.get("review_status") or "").strip().casefold()
            group = (row.get("group_id") or "").strip()
            if not text or label not in {"0", "1"} or not group:
                raise ValueError(f"{path}:{line}: content/label/group_id không hợp lệ.")
            if not allow_source_labels and status != "approved":
                raise ValueError(
                    f"{path}:{line}: review_status={status!r}; cần duyệt thủ công "
                    "và đặt review_status=approved trước khi huấn luyện."
                )
            texts.append(text)
            labels.append(int(label))
            groups.append(group)
    if set(labels) != {0, 1}:
        raise ValueError(f"{path}: cần có đủ nhãn 0 và 1.")
    return texts, np.asarray(labels, dtype=np.int64), groups

def calculate_metrics(y_true, probabilities, threshold):
    predicted = (np.asarray(probabilities) >= threshold).astype(np.int64)
    tn, fp, fn, tp = confusion_matrix(y_true, predicted, labels=[0, 1]).ravel()
    precision = tp / (tp + fp) if tp + fp else 0.0
    recall = tp / (tp + fn) if tp + fn else 0.0
    fpr = fp / (fp + tn) if fp + tn else 0.0
    f1 = 2 * precision * recall / (precision + recall) if precision + recall else 0.0
    return {
        "n": int(len(y_true)), "tp": int(tp), "fp": int(fp),
        "fn": int(fn), "tn": int(tn),
        "precision": round(precision, 4), "recall": round(recall, 4),
        "f1": round(f1, 4), "fpr": round(fpr, 4),
        "threshold": round(float(threshold), 4),
    }

def choose_threshold(y_true, probs, max_fpr=0.05):
    candidates = [0.05, 0.10, 0.15, 0.20, 0.25, 0.30, 0.35, 0.40, 0.45,
                  0.50, 0.55, 0.60, 0.65, 0.70, 0.75, 0.80, 0.85, 0.90, 0.95]
    scored = [(calculate_metrics(y_true, probs, threshold), threshold)
              for threshold in candidates]
    accepted = [(metric, threshold) for metric, threshold in scored
                if metric["fpr"] <= max_fpr]
    if accepted:
        return max(accepted, key=lambda item: (
            item[0]["recall"], item[0]["precision"], item[1]
        ))[1]
    return min(scored, key=lambda item: (
        item[0]["fpr"], -item[0]["recall"], -item[1]
    ))[1]

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--train-csv", type=Path, required=True)
    parser.add_argument("--validation-csv", type=Path, required=True)
    parser.add_argument("--test-csv", type=Path, required=True)
    parser.add_argument("--base-model", type=Path, default=DEFAULT_BASE)
    parser.add_argument("--output-model", type=Path, default=DEFAULT_OUT)
    parser.add_argument("--output-report", type=Path, default=DEFAULT_REPORT)
    parser.add_argument("--allow-source-labels", action="store_true",
                        help="Chỉ tạo baseline chẩn đoán theo nhãn rộng spam/scam.")
    parser.add_argument("--max-validation-fpr", type=float, default=0.05)
    args = parser.parse_args()

    if not args.base_model.is_file():
        sys.exit(f"Không tìm thấy TFLite nền: {args.base_model}")
    train_texts, y_train, train_groups = load_split(args.train_csv, args.allow_source_labels)
    val_texts, y_val, val_groups = load_split(args.validation_csv, args.allow_source_labels)
    test_texts, y_test, test_groups = load_split(args.test_csv, args.allow_source_labels)

    if (set(train_groups) & set(val_groups) or
            set(train_groups) & set(test_groups) or
            set(val_groups) & set(test_groups)):
        sys.exit("Phát hiện group_id bị rò rỉ giữa train/validation/test.")
    if not 0 < args.max_validation_fpr < 1:
        sys.exit("--max-validation-fpr phải nằm trong (0, 1).")

    weights, bias, base_sha = extract_logistic_parameters(args.base_model)
    model = warm_start_classifier(weights, bias)
    model.class_weight = None
    model.fit(featurize_many(train_texts), y_train)

    val_prob = model.predict_proba(featurize_many(val_texts))[:, 1]
    selected_threshold = choose_threshold(y_val, val_prob, args.max_validation_fpr)
    # Test is held out: evaluate only after selecting the operating threshold on validation.
    test_prob = model.predict_proba(featurize_many(test_texts))[:, 1]

    out_weights = model.coef_[0].astype(np.float32)
    out_bias = model.intercept_.astype(np.float32)
    blob = build_tflite(out_weights, out_bias)
    probe = featurize_many(train_texts[:min(64, len(train_texts))])
    if not np.allclose(self_check(blob, out_weights, out_bias, probe),
                       model.predict_proba(probe)[:, 1], atol=1e-4):
        raise AssertionError("TFLite V3 output không khớp LogisticRegression.")

    args.output_model.parent.mkdir(parents=True, exist_ok=True)
    args.output_model.write_bytes(blob)
    args.output_report.parent.mkdir(parents=True, exist_ok=True)
    report = {
        "model": "ScamShield TFLite V3 real-SMS warm-start candidate",
        "base_model_sha256": base_sha,
        "candidate_model_sha256": hashlib.sha256(blob).hexdigest(),
        "feature_dimensions": DIM,
        "architecture": "FNV-1a hashed unigram+bigram (4096) -> logistic regression",
        "training_method": "warm-start current TFLite weights; fit only train split",
        "data_semantics": "source_spam_or_scam_diagnostic" if args.allow_source_labels
                          else "human_approved_scam_specific",
        "production_ready": not args.allow_source_labels,
        "sample_counts": {
            "train": len(train_texts), "validation": len(val_texts), "test": len(test_texts),
            "train_groups": len(set(train_groups)),
            "validation_groups": len(set(val_groups)),
            "test_groups": len(set(test_groups)),
        },
        "validation": {
            "metrics_at_0_5": calculate_metrics(y_val, val_prob, 0.5),
            "selected_threshold": selected_threshold,
            "selected_threshold_metrics": calculate_metrics(y_val, val_prob, selected_threshold),
            "max_validation_fpr_target": args.max_validation_fpr,
        },
        "test": {
            "metrics_at_0_5": calculate_metrics(y_test, test_prob, 0.5),
            "metrics_at_validation_selected_threshold": calculate_metrics(
                y_test, test_prob, selected_threshold
            ),
        },
        "output_model": str(args.output_model),
        "active_model_overwritten": False,
        "note": "Candidate only; do not replace the active app asset before independent review.",
    }
    args.output_report.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    print(f"TFLite V3 candidate: {args.output_model} ({len(blob)} bytes)")

if __name__ == "__main__":
    main()
