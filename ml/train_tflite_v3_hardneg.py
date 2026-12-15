#!/usr/bin/env python3
"""Compare source-only V3 with a contrastive hard-example V3 candidate.

The model remains a 4096-dim hashed unigram/bigram logistic model compatible
with TextModel.kt. User-provided false-positive probes are held out in STRESS.
"""
from __future__ import annotations
import argparse, csv, hashlib, json, re, sys
from collections import defaultdict
from pathlib import Path
import numpy as np

import hard_examples_v3
from build_starter_model import build_tflite, self_check
from features import DIM, featurize_many, norm, fnv1a
from retrain_tflite_v2 import extract_logistic_parameters, warm_start_classifier

ROOT = Path(__file__).resolve().parent.parent
DEFAULT_BASE = ROOT / "app" / "src" / "main" / "assets" / "scam_text.tflite"
DEFAULT_OUTPUT = ROOT / "app" / "src" / "main" / "assets" / "scam_text_v3_hardneg_candidate.tflite"
DEFAULT_REPORT = ROOT / "ml" / "tflite_v3_hardneg_metrics.json"
TOKEN_RE = re.compile(r"[a-z0-9]+")

def load_split(path: Path):
    texts, labels, groups = [], [], []
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        required = {"content", "label", "group_id"}
        missing = required - set(reader.fieldnames or [])
        if missing:
            raise ValueError(f"{path}: thiếu cột {sorted(missing)}")
        for line, row in enumerate(reader, start=2):
            text = (row.get("content") or "").strip()
            label = (row.get("label") or "").strip()
            group = (row.get("group_id") or "").strip()
            if not text or label not in {"0", "1"} or not group:
                raise ValueError(f"{path}:{line}: dữ liệu không hợp lệ.")
            texts.append(text)
            labels.append(int(label))
            groups.append(group)
    if set(labels) != {0, 1}:
        raise ValueError(f"{path}: phải có đủ nhãn 0 và 1.")
    return texts, np.asarray(labels, dtype=np.int64), groups

def metrics(y_true, probs, threshold):
    pred = (np.asarray(probs) >= threshold).astype(np.int64)
    tp = int(((pred == 1) & (y_true == 1)).sum())
    fp = int(((pred == 1) & (y_true == 0)).sum())
    fn = int(((pred == 0) & (y_true == 1)).sum())
    tn = int(((pred == 0) & (y_true == 0)).sum())
    precision = tp / (tp + fp) if tp + fp else 0.0
    recall = tp / (tp + fn) if tp + fn else 0.0
    f1 = 2 * precision * recall / (precision + recall) if precision + recall else 0.0
    fpr = fp / (fp + tn) if fp + tn else 0.0
    return {"n": len(y_true), "tp": tp, "fp": fp, "fn": fn, "tn": tn,
            "precision": round(precision, 4), "recall": round(recall, 4),
            "f1": round(f1, 4), "fpr": round(fpr, 4),
            "threshold": float(threshold)}

def choose_threshold(y_true, probs, max_fpr=0.05):
    candidates = np.arange(0.10, 0.951, 0.025)
    rows = [(metrics(y_true, probs, float(t)), float(t)) for t in candidates]
    accepted = [(m, t) for m, t in rows if m["fpr"] <= max_fpr]
    if accepted:
        # Under the FPR ceiling, prefer F1 and precision; use the higher threshold on ties.
        return max(accepted, key=lambda item: (
            item[0]["f1"], item[0]["precision"], item[1]
        ))[1]
    return min(rows, key=lambda item: (item[0]["fpr"], -item[0]["recall"], -item[1]))[1]

def hard_arrays():
    train = hard_examples_v3.TRAIN_EXAMPLES
    stress = hard_examples_v3.STRESS_EXAMPLES
    train_texts = [x[0] for x in train]
    train_labels = np.asarray([x[1] for x in train], dtype=np.int64)
    train_groups = [x[2] for x in train]
    stress_texts = [x[0] for x in stress]
    stress_labels = np.asarray([x[1] for x in stress], dtype=np.int64)
    if set(train_labels) != {0, 1} or set(stress_labels) != {0, 1}:
        raise ValueError("Hard examples phải chứa hai nhãn.")
    if set(train_texts) & set(stress_texts):
        raise ValueError("Hard train và stress test có câu trùng chính xác.")
    return train_texts, train_labels, train_groups, stress_texts, stress_labels

def explain_features(text, weights, top_n=12):
    """Approximate hashed n-gram contribution to the model logit."""
    words = TOKEN_RE.findall(norm(text[:2000]))
    counts = defaultdict(int)
    names = defaultdict(list)
    for i, word in enumerate(words):
        features = ["u:" + word]
        if i + 1 < len(words):
            features.append("b:" + word + " " + words[i + 1])
        for feature in features:
            index = fnv1a(feature) % DIM
            counts[index] += 1
            names[index].append(feature)
    values = {index: np.log1p(count) for index, count in counts.items()}
    norm_value = float(np.sqrt(sum(v * v for v in values.values())))
    if norm_value:
        values = {index: value / norm_value for index, value in values.items()}
    ranked = sorted(
        ((float(weights[index]) * value, index) for index, value in values.items()),
        reverse=True
    )
    return [
        {"feature_index": index, "contribution_to_logit": round(contribution, 5),
         "hashed_features": sorted(set(names[index]))}
        for contribution, index in ranked[:top_n]
    ]

def fit_model(base_weights, base_bias, texts, labels, sample_weight=None):
    model = warm_start_classifier(base_weights, base_bias)
    model.fit(featurize_many(texts), labels, sample_weight=sample_weight)
    return model

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--train-csv", type=Path, required=True)
    parser.add_argument("--validation-csv", type=Path, required=True)
    parser.add_argument("--test-csv", type=Path, required=True)
    parser.add_argument("--base-model", type=Path, default=DEFAULT_BASE)
    parser.add_argument("--output-model", type=Path, default=DEFAULT_OUTPUT)
    parser.add_argument("--output-report", type=Path, default=DEFAULT_REPORT)
    parser.add_argument("--hard-example-weight", type=float, default=5.0)
    parser.add_argument("--max-validation-fpr", type=float, default=0.05)
    args = parser.parse_args()
    if args.hard_example_weight <= 0:
        sys.exit("--hard-example-weight phải > 0.")

    train_texts, y_train, train_groups = load_split(args.train_csv)
    val_texts, y_val, val_groups = load_split(args.validation_csv)
    test_texts, y_test, test_groups = load_split(args.test_csv)
    if (set(train_groups) & set(val_groups) or set(train_groups) & set(test_groups)
            or set(val_groups) & set(test_groups)):
        sys.exit("group_id bị rò rỉ giữa train/validation/test.")

    hard_texts, hard_labels, hard_groups, stress_texts, stress_labels = hard_arrays()
    # Keep all stress probes out of training and standard source splits.
    split_texts = set(train_texts) | set(val_texts) | set(test_texts)
    if set(stress_texts) & split_texts:
        sys.exit("Stress examples overlap the source dataset; review the test suite.")

    base_weights, base_bias, base_sha = extract_logistic_parameters(args.base_model)
    # Source-only baseline matches the diagnostic training method for an A/B comparison.
    baseline = fit_model(base_weights, base_bias, train_texts, y_train)
    base_val_probs = baseline.predict_proba(featurize_many(val_texts))[:, 1]
    baseline_threshold = choose_threshold(y_val, base_val_probs, args.max_validation_fpr)
    baseline_test_probs = baseline.predict_proba(featurize_many(test_texts))[:, 1]
    baseline_stress_probs = baseline.predict_proba(featurize_many(stress_texts))[:, 1]

    combined_texts = train_texts + hard_texts
    combined_labels = np.concatenate([y_train, hard_labels])
    sample_weights = np.concatenate([
        np.ones(len(train_texts), dtype=np.float64),
        np.full(len(hard_texts), args.hard_example_weight, dtype=np.float64),
    ])
    candidate = fit_model(base_weights, base_bias, combined_texts, combined_labels, sample_weights)
    candidate_val_probs = candidate.predict_proba(featurize_many(val_texts))[:, 1]
    selected_threshold = choose_threshold(y_val, candidate_val_probs, args.max_validation_fpr)
    candidate_test_probs = candidate.predict_proba(featurize_many(test_texts))[:, 1]
    candidate_stress_probs = candidate.predict_proba(featurize_many(stress_texts))[:, 1]

    # Report the exact user probes, without fitting on them.
    stress_rows = []
    for (text, expected, case_id), prob in zip(hard_examples_v3.STRESS_EXAMPLES, candidate_stress_probs):
        stress_rows.append({
            "case_id": case_id, "content": text, "expected_label": int(expected),
            "predicted_label": int(prob >= selected_threshold),
            "score_spam_or_scam": round(float(prob), 6),
            "score_legitimate": round(float(1.0 - prob), 6),
            "top_positive_features": explain_features(text, candidate.coef_[0]),
        })

    output_weights = candidate.coef_[0].astype(np.float32)
    output_bias = candidate.intercept_.astype(np.float32)
    blob = build_tflite(output_weights, output_bias)
    probe = featurize_many(combined_texts[:min(64, len(combined_texts))])
    if not np.allclose(self_check(blob, output_weights, output_bias, probe),
                       candidate.predict_proba(probe)[:, 1], atol=1e-4):
        raise AssertionError("TFLite hard-negative candidate không khớp sklearn.")

    args.output_model.parent.mkdir(parents=True, exist_ok=True)
    args.output_model.write_bytes(blob)
    stress_y = stress_labels
    report = {
        "model": "ScamShield TFLite V3 hard-negative candidate",
        "base_model_sha256": base_sha,
        "candidate_model_sha256": hashlib.sha256(blob).hexdigest(),
        "architecture": "FNV-1a hashed unigram+bigram (4096) -> logistic regression",
        "feature_dimensions": DIM,
        "training_method": "warm-start V1; source train + contrastive hard examples; validation-only threshold selection",
        "source_label_semantics": "0=legitimate, 1=spam_or_scam; not scam-specific",
        "production_ready": False,
        "hard_examples_are_synthetic": True,
        "hard_example_weight": args.hard_example_weight,
        "counts": {
            "source_train": len(train_texts), "hard_train": len(hard_texts),
            "hard_train_legitimate": int((hard_labels == 0).sum()),
            "hard_train_spam_scam": int((hard_labels == 1).sum()),
            "source_validation": len(val_texts), "source_test": len(test_texts),
            "stress_test": len(stress_texts),
        },
        "thresholds": {
            "baseline_selected_on_validation": baseline_threshold,
            "candidate_selected_on_validation": selected_threshold,
            "max_validation_fpr_target": args.max_validation_fpr,
        },
        "source_validation": {
            "baseline_at_0_45": metrics(y_val, base_val_probs, 0.45),
            "candidate_at_0_45": metrics(y_val, candidate_val_probs, 0.45),
            "baseline_at_own_threshold": metrics(y_val, base_val_probs, baseline_threshold),
            "candidate_at_own_threshold": metrics(y_val, candidate_val_probs, selected_threshold),
        },
        "source_test": {
            "baseline_at_0_45": metrics(y_test, baseline_test_probs, 0.45),
            "candidate_at_0_45": metrics(y_test, candidate_test_probs, 0.45),
            "baseline_at_own_threshold": metrics(y_test, baseline_test_probs, baseline_threshold),
            "candidate_at_own_threshold": metrics(y_test, candidate_test_probs, selected_threshold),
        },
        "stress_test": {
            "baseline_at_0_45": metrics(stress_y, baseline_stress_probs, 0.45),
            "candidate_at_0_45": metrics(stress_y, candidate_stress_probs, 0.45),
            "candidate_at_own_threshold": metrics(stress_y, candidate_stress_probs, selected_threshold),
            "cases": stress_rows,
        },
        "output_model": str(args.output_model),
        "active_model_overwritten": False,
        "note": "Synthetic stress suite is diagnostic, not a real-world benchmark. Review labels and test on consented real messages before deployment.",
    }
    args.output_report.parent.mkdir(parents=True, exist_ok=True)
    args.output_report.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    print(f"TFLite candidate: {args.output_model} ({len(blob)} bytes)")

if __name__ == "__main__":
    main()
