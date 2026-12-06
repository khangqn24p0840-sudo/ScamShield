#!/usr/bin/env python3
"""Export the confirmed-label Stage-1 model as the SSQ2 Android preview asset."""
from __future__ import annotations
import argparse, json, struct, sys
from pathlib import Path
import joblib
import numpy as np
import pandas as pd
ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / "ml"))
from features import featurize_many, DIM
MAGIC = b"SSQ2"
VERSION = 1
EXPECTED = {"legitimate", "scam", "spam"}

def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--model", type=Path, required=True)
    parser.add_argument("--evaluation", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--info", type=Path, required=True)
    args = parser.parse_args()
    model = joblib.load(args.model)
    classes = [str(v) for v in model.classes_]
    if set(classes) != EXPECTED or model.coef_.shape != (3, DIM) or model.intercept_.shape != (3,):
        raise ValueError("Unexpected Stage-1 model classes or dimensions")
    evaluation = json.loads(args.evaluation.read_text(encoding="utf-8"))
    tested = evaluation["stage1_test"]
    report = tested["classification_report"]
    macro_f1 = float(tested["macro_f1"])
    scam_recall = float(report["scam"]["recall"])
    if macro_f1 < 0.90 or scam_recall < 0.90:
        raise RuntimeError(f"Stage-1 preview quality gate failed: macro_f1={macro_f1:.4f}, scam_recall={scam_recall:.4f}")

    coef = np.asarray(model.coef_, dtype=np.float32)
    bias = np.asarray(model.intercept_, dtype="<f4")
    scales = np.max(np.abs(coef), axis=1) / 127.0
    if np.any(scales <= 0):
        raise ValueError("Model has a zero coefficient row; cannot quantize safely")
    quantized = np.rint(coef / scales[:, None]).clip(-127, 127).astype(np.int8)
    labels = bytearray()
    for label in classes:
        raw = label.encode("utf-8")
        labels += struct.pack("<H", len(raw)) + raw
    payload = bytearray(struct.pack("<4sIII", MAGIC, VERSION, DIM, len(classes))) + labels
    for index in range(len(classes)):
        payload += struct.pack("<f", float(scales[index]))
        payload += quantized[index].tobytes(order="C")
    payload += bias.tobytes(order="C")

    sample_frames = []
    for filename in ("rule_loop_all_predictions.csv", "external_source_binary_error_analysis.csv"):
        sample_path = args.model.parent / filename
        if sample_path.exists():
            frame = pd.read_csv(sample_path, dtype=str, keep_default_na=False, encoding="utf-8-sig")
            if "content" in frame:
                sample_frames.append(frame["content"].tolist())
    samples = [text for group in sample_frames for text in group]
    if samples:
        X = featurize_many(samples)
        restored = quantized.astype(np.float32) * scales[:, None]
        ref_logits = X @ coef.T + bias
        new_logits = X @ restored.T + bias
        ref_logits -= ref_logits.max(axis=1, keepdims=True)
        new_logits -= new_logits.max(axis=1, keepdims=True)
        ref_prob = np.exp(ref_logits); ref_prob /= ref_prob.sum(axis=1, keepdims=True)
        new_prob = np.exp(new_logits); new_prob /= new_prob.sum(axis=1, keepdims=True)
        max_delta = float(np.max(np.abs(ref_prob - new_prob)))
    else:
        max_delta = 0.0
    if max_delta > 0.01:
        raise RuntimeError(f"Quantized model mismatch is too large: {max_delta}")

    args.output.parent.mkdir(parents=True, exist_ok=True)
    args.output.write_bytes(payload)
    external = evaluation.get("external_source_label_evaluation", {}).get("source_binary_external_test", {})
    info = {
        "model": "ScamShield Stage-1 Logistic Regression",
        "format": "SSQ2; int8 weights with per-class scale",
        "format_version": VERSION,
        "feature_dimension": DIM,
        "feature_pipeline": "ml/features.py; same 4096 hashed unigram/bigram L2-normalized features as TextModel.kt",
        "class_order": classes,
        "scam_probability_class": "scam",
        "decision_threshold": 0.5,
        "training_rows": int(sum(evaluation.get("split_sizes", {}).values())),
        "held_out_test": {"rows": int(tested["n"]), "macro_f1": macro_f1, "accuracy": float(tested["accuracy"]), "scam_recall": scam_recall},
        "external_test_warning": {"rows": int(external.get("n", 0)), "combined_spam_or_scam_recall": float(external.get("positive_spam_or_scam_recall", 0.0)),
            "note": "Current separate external sample: only 9/36 combined spam/scam positives detected. Keep static rules active; do not use ML as the sole safety control."},
        "stage2_status": "Not deployed: subtype gate failed and rare subtype test support is inadequate.",
        "app_integration": "Preview assist only; existing rules remain unchanged and ML contributes at most 30 risk points.",
        "quantized_max_probability_delta": max_delta,
        "quantized_validation_samples": len(samples)
    }
    args.info.parent.mkdir(parents=True, exist_ok=True)
    args.info.write_text(json.dumps(info, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({"asset": str(args.output), "bytes": len(payload), "info": info}, ensure_ascii=False, indent=2))

if __name__ == "__main__":
    main()
