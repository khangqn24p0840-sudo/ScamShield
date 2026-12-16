"""
Warm-start a fresh compact TFLite V2 classifier from the current scam_text.tflite.

The existing TFLite file contains the logistic-regression weights and bias, but not
its original training corpus. This script extracts those parameters, initializes a
new sklearn LogisticRegression, adds reviewed V2 synthetic examples, and writes
a SEPARATE scam_text_v2.tflite. It never overwrites the active V1 asset.
"""
import argparse
import hashlib
import json
import sys
from pathlib import Path

import numpy as np
from flatbuffers import encode
from flatbuffers import number_types as N
from flatbuffers import table as fb_table
from sklearn.linear_model import LogisticRegression

import seed_data
import seed_data_v2
from build_starter_model import build_tflite, metrics, self_check
from features import DIM, featurize_many

ROOT = Path(__file__).resolve().parent.parent
BASE_MODEL = ROOT / "app" / "src" / "main" / "assets" / "scam_text.tflite"
OUT_MODEL = ROOT / "app" / "src" / "main" / "assets" / "scam_text_v2.tflite"
OUT_METRICS = Path(__file__).resolve().parent / "tflite_v2_metrics.json"


def _vector(t, slot):
    offset = t.Offset(4 + 2 * slot)
    if not offset:
        return 0, 0
    return t.Vector(offset), t.VectorLen(offset)


def _vector_table(blob, parent, slot, index):
    base, size = _vector(parent, slot)
    if index < 0 or index >= size:
        raise ValueError(f"FlatBuffer vector index {index} is outside size {size}")
    return fb_table.Table(blob, parent.Indirect(base + 4 * index))


def _buffer_bytes(blob, root, index):
    buffer_table = _vector_table(blob, root, 4, index)
    start, size = _vector(buffer_table, 0)
    if size <= 0:
        raise ValueError(f"TFLite buffer {index} is empty")
    return bytes(blob[start:start + size])


def _scalar(t, slot, flag=N.Uint32Flags):
    offset = t.Offset(4 + 2 * slot)
    if not offset:
        return 0
    return t.Get(flag, t.Pos + offset)


def extract_logistic_parameters(model_path):
    blob = model_path.read_bytes()
    if len(blob) < 16 or blob[4:8] != b"TFL3":
        raise ValueError("File đầu vào không có chữ ký TFL3 hợp lệ.")
    root = fb_table.Table(blob, encode.Get(N.UOffsetTFlags.packer_type, blob, 0))
    subgraph = _vector_table(blob, root, 2, 0)
    tensors_base, tensors_count = _vector(subgraph, 0)

    weight_candidates = []
    bias_candidates = []
    for index in range(tensors_count):
        tensor = fb_table.Table(blob, subgraph.Indirect(tensors_base + 4 * index))
        shape_base, shape_count = _vector(tensor, 0)
        shape = tuple(
            int.from_bytes(blob[shape_base + 4 * j:shape_base + 4 * j + 4], "little", signed=True)
            for j in range(shape_count)
        )
        buffer_index = _scalar(tensor, 2)
        if buffer_index < 0:
            continue
        try:
            raw = _buffer_bytes(blob, root, buffer_index)
        except ValueError:
            continue

        if shape == (1, DIM) and len(raw) == DIM * 4:
            weight_candidates.append(raw)
        elif shape == (1,) and len(raw) == 4:
            bias_candidates.append(raw)

    if len(weight_candidates) != 1 or len(bias_candidates) != 1:
        raise ValueError(
            "Không xác định duy nhất tensor trọng số/bias từ TFLite: "
            f"weight_candidates={len(weight_candidates)}, bias_candidates={len(bias_candidates)}"
        )

    weights = np.frombuffer(weight_candidates[0], dtype="<f4").copy()
    bias = np.frombuffer(bias_candidates[0], dtype="<f4").copy()
    if weights.shape != (DIM,) or bias.size != 1:
        raise ValueError("Tensor trọng số hoặc bias không khớp kiến trúc logistic 4096 chiều.")
    return weights.astype(np.float64), float(bias[0]), hashlib.sha256(blob).hexdigest()


def warm_start_classifier(weights, bias):
    model = LogisticRegression(
        C=4.0,
        max_iter=3000,
        solver="lbfgs",
        warm_start=True,
    )
    model.classes_ = np.asarray([0, 1], dtype=np.int64)
    model.coef_ = np.asarray(weights, dtype=np.float64).reshape(1, DIM)
    model.intercept_ = np.asarray([bias], dtype=np.float64)
    model.n_features_in_ = DIM
    return model


def split_by_template_groups(groups, labels, seed=20261214):
    """Split each class by whole template groups: 60% train, 20% validation, 20% test."""
    if len(groups) != len(labels):
        raise ValueError("groups và labels phải cùng số phần tử.")
    group_labels = {}
    for group, label in zip(groups, labels):
        label = int(label)
        if group in group_labels and group_labels[group] != label:
            raise ValueError(f"Template group chứa nhiều nhãn: {group}")
        group_labels[group] = label

    rng = np.random.default_rng(seed)
    train_groups, val_groups, test_groups = set(), set(), set()
    for label in (0, 1):
        members = sorted(g for g, y in group_labels.items() if y == label)
        if len(members) < 5:
            raise ValueError(f"Cần ít nhất 5 template group cho nhãn {label}; hiện có {len(members)}.")
        rng.shuffle(members)
        test_count = max(1, round(len(members) * 0.20))
        val_count = max(1, round(len(members) * 0.20))
        test_groups.update(members[:test_count])
        val_groups.update(members[test_count:test_count + val_count])
        train_groups.update(members[test_count + val_count:])

    train = np.asarray([i for i, g in enumerate(groups) if g in train_groups], dtype=np.int64)
    validation = np.asarray([i for i, g in enumerate(groups) if g in val_groups], dtype=np.int64)
    test = np.asarray([i for i, g in enumerate(groups) if g in test_groups], dtype=np.int64)
    if train_groups & val_groups or train_groups & test_groups or val_groups & test_groups:
        raise AssertionError("Template leakage between splits.")
    for name, indexes in (("train", train), ("validation", validation), ("test", test)):
        if set(np.asarray(labels)[indexes].astype(int)) != {0, 1}:
            raise ValueError(f"Tập {name} phải có đủ nhãn 0 và 1.")
    return train, validation, test


def probabilities(X, weights, bias):
    logits = np.clip(X @ np.asarray(weights, dtype=np.float64) + float(bias), -80.0, 80.0)
    return 1.0 / (1.0 + np.exp(-logits))


def evaluate(y, probs):
    predicted = (np.asarray(probs) >= 0.5).astype(int)
    return metrics(np.asarray(y).astype(int), predicted)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--per-template", type=int, default=8)
    parser.add_argument("--seed", type=int, default=20261214)
    args = parser.parse_args()

    if not BASE_MODEL.is_file():
        sys.exit(f"Không tìm thấy TFLite V1: {BASE_MODEL}")

    base_weights, base_bias, base_sha = extract_logistic_parameters(BASE_MODEL)

    # V1 training examples are retained as replay data. V2 examples are split by
    # template group so paraphrases of one template can never leak into other splits.
    old_texts, old_labels, _old_groups = seed_data.generate()
    new_texts, new_labels, new_groups = seed_data_v2.generate(
        per_template=args.per_template, seed=args.seed
    )
    train_idx, val_idx, test_idx = split_by_template_groups(new_groups, new_labels, args.seed)

    X_old = featurize_many(old_texts)
    y_old = np.asarray(old_labels, dtype=np.int64)
    X_new = featurize_many(new_texts)
    y_new = np.asarray(new_labels, dtype=np.int64)

    X_fit = np.vstack((X_old, X_new[train_idx]))
    y_fit = np.concatenate((y_old, y_new[train_idx]))
    weights_fit = np.concatenate((
        np.ones(len(y_old), dtype=np.float64),
        np.full(len(train_idx), 2.0, dtype=np.float64),
    ))

    candidate = warm_start_classifier(base_weights, base_bias)
    candidate.fit(X_fit, y_fit, sample_weight=weights_fit)

    # Compare V1 and the warm-start V2 candidate only on V2 templates excluded
    # from fitting. The original V1 corpus is not reused as its own holdout.
    X_val, y_val = X_new[val_idx], y_new[val_idx]
    X_test, y_test = X_new[test_idx], y_new[test_idx]
    val_metrics_v1 = evaluate(y_val, probabilities(X_val, base_weights, base_bias))
    val_metrics_v2 = evaluate(y_val, candidate.predict_proba(X_val)[:, 1])
    test_metrics_v1 = evaluate(y_test, probabilities(X_test, base_weights, base_bias))
    test_metrics_v2 = evaluate(y_test, candidate.predict_proba(X_test)[:, 1])

    # After the holdout comparison, refit the deployable V2 copy using all V2
    # templates plus replay data. The measured holdout metrics above remain the
    # pre-refit comparison and are reported as such.
    deploy = warm_start_classifier(candidate.coef_[0], candidate.intercept_[0])
    X_all = np.vstack((X_old, X_new))
    y_all = np.concatenate((y_old, y_new))
    weights_all = np.concatenate((
        np.ones(len(y_old), dtype=np.float64),
        np.full(len(X_new), 2.0, dtype=np.float64),
    ))
    deploy.fit(X_all, y_all, sample_weight=weights_all)

    out_weights = deploy.coef_[0].astype(np.float32)
    out_bias = deploy.intercept_.astype(np.float32)
    blob = build_tflite(out_weights, out_bias)
    check = self_check(blob, out_weights, out_bias, X_all[: min(50, len(X_all))])
    expected = deploy.predict_proba(X_all[: min(50, len(X_all))])[:, 1]
    if not np.allclose(check, expected, atol=1e-4):
        raise AssertionError("TFLite V2 self-check does not match sklearn probabilities.")

    OUT_MODEL.parent.mkdir(parents=True, exist_ok=True)
    OUT_MODEL.write_bytes(blob)
    report = {
        "model": "ScamShield TFLite V2 warm-start candidate",
        "base_model": "scam_text.tflite",
        "base_model_sha256": base_sha,
        "candidate_model_sha256": hashlib.sha256(blob).hexdigest(),
        "feature_dimensions": DIM,
        "architecture": "FNV-1a hashed unigram+bigram (4096) -> logistic regression",
        "training_method": "initialize LogisticRegression from V1 TFLite weights/bias, then warm-start fit",
        "data_source": "synthetic V2 examples + existing seed replay data",
        "warning": "Synthetic-only evaluation; not evidence of real-world accuracy. V2 holdout is evaluated before final refit.",
        "sample_counts": {
            "v1_replay": len(old_texts),
            "v2_total": len(new_texts),
            "v2_train": int(len(train_idx)),
            "v2_validation": int(len(val_idx)),
            "v2_test": int(len(test_idx)),
            "v2_template_groups": len(set(new_groups)),
        },
        "validation": {
            "v1": val_metrics_v1,
            "v2_warm_start_candidate": val_metrics_v2,
        },
        "holdout": {
            "v1": test_metrics_v1,
            "v2_warm_start_candidate": test_metrics_v2,
        },
        "final_asset": "app/src/main/assets/scam_text_v2.tflite",
        "active_v1_asset_unchanged": True,
    }
    OUT_METRICS.write_text(json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8")
    print(json.dumps(report, ensure_ascii=False, indent=2))
    print(f"V2 asset written: {OUT_MODEL} ({len(blob)} bytes)")
    print("V1 asset was not modified.")


if __name__ == "__main__":
    main()
