#!/usr/bin/env python3
"""Train and evaluate ScamShield's binary hashed n-gram Logistic Regression.

Run from the ScamShield repository root:
    python ml/merged/train_merged.py
Optional separate TFLite export (requires TensorFlow):
    python ml/merged/train_merged.py --export-tflite
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

import numpy as np
import pandas as pd
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import (
    accuracy_score, confusion_matrix, f1_score,
    precision_score, recall_score, classification_report,
)

ROOT = Path(__file__).resolve().parents[2]
ML_DIR = ROOT / "ml"
DATA_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(ML_DIR))
from features import DIM, featurize_many, norm  # noqa: E402


def key(text: str) -> str:
    return " ".join(norm(str(text)[:2000]).split())


def load_split(name: str) -> pd.DataFrame:
    path = DATA_DIR / name
    df = pd.read_csv(path, encoding="utf-8")
    required = {"content", "label"}
    if not required.issubset(df.columns):
        raise ValueError(f"{path} must contain columns {sorted(required)}")
    df = df.dropna(subset=["content", "label"]).copy()
    df["label"] = df["label"].astype(int)
    if not set(df["label"].unique()).issubset({0, 1}):
        raise ValueError(f"Invalid binary labels in {path}")
    return df


def verify_splits(train_df, val_df, test_df, adv_df) -> None:
    splits = {
        "train": train_df,
        "validation": val_df,
        "clean_test": test_df,
        "adversarial_test": adv_df,
    }
    keys = {}
    for name, df in splits.items():
        values = [key(x) for x in df["content"].astype(str)]
        if len(values) != len(set(values)):
            raise ValueError(f"Duplicate content remains inside {name}")
        keys[name] = set(values)

    for left, right in (
        ("train", "validation"),
        ("train", "clean_test"),
        ("train", "adversarial_test"),
        ("validation", "clean_test"),
        ("validation", "adversarial_test"),
    ):
        overlap = keys[left] & keys[right]
        if overlap:
            raise ValueError(f"Data leakage: {len(overlap)} overlap(s) between {left} and {right}")


def evaluate(model, df: pd.DataFrame, name: str) -> dict:
    X = featurize_many(df["content"].astype(str).tolist())
    y = df["label"].to_numpy(dtype=int)
    p = model.predict_proba(X)[:, 1]
    pred = (p >= 0.5).astype(int)
    tn, fp, fn, tp = confusion_matrix(y, pred, labels=[0, 1]).ravel()
    result = {
        "name": name,
        "n": int(len(y)),
        "accuracy": float(accuracy_score(y, pred)),
        "precision": float(precision_score(y, pred, zero_division=0)),
        "recall": float(recall_score(y, pred, zero_division=0)),
        "f1": float(f1_score(y, pred, zero_division=0)),
        "specificity": float(tn / (tn + fp)) if tn + fp else 0.0,
        "false_positive_rate": float(fp / (tn + fp)) if tn + fp else 0.0,
        "confusion_matrix": {"tn": int(tn), "fp": int(fp), "fn": int(fn), "tp": int(tp)},
    }
    if "source_category" in df.columns:
        category_recall = {}
        for category in ("phishing", "scam_loan"):
            mask = df["source_category"].astype(str).eq(category).to_numpy()
            if mask.any():
                category_recall[category] = {
                    "n": int(mask.sum()),
                    "recall": float(recall_score(y[mask], pred[mask], zero_division=0)),
                }
        result["category_recall"] = category_recall
    print(f"\n{name}:")
    print(classification_report(y, pred, labels=[0, 1], target_names=["normal", "spam/fraud"], zero_division=0))
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return result


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--export-tflite", action="store_true")
    args = parser.parse_args()

    train_df = load_split("train_binary.csv")
    val_df = load_split("validation_binary.csv")
    test_df = load_split("test_binary.csv")
    adv_df = load_split("test_adversarial_binary.csv")
    verify_splits(train_df, val_df, test_df, adv_df)

    X_train = featurize_many(train_df["content"].astype(str).tolist())
    y_train = train_df["label"].to_numpy(dtype=int)

    # Same feature representation and C value as ScamShield's starter model.
    model = LogisticRegression(C=4.0, max_iter=2000)
    model.fit(X_train, y_train)

    results = {
        "model": "LogisticRegression(C=4.0) over 4096 hashed unigram/bigram features",
        "threshold": 0.5,
        "train_rows": int(len(train_df)),
        "validation": evaluate(model, val_df, "Validation"),
        "clean_test": evaluate(model, test_df, "Clean test"),
        "adversarial_test": evaluate(model, adv_df, "Adversarial test"),
    }

    out = DATA_DIR / "evaluation_results.json"
    out.write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\nSaved: {out}")

    if args.export_tflite:
        import tensorflow as tf

        keras_model = tf.keras.Sequential([
            tf.keras.layers.Input(shape=(DIM,)),
            tf.keras.layers.Dense(1, activation="sigmoid"),
        ])
        keras_model.layers[-1].set_weights([
            model.coef_.astype(np.float32).T,
            model.intercept_.astype(np.float32),
        ])
        converter = tf.lite.TFLiteConverter.from_keras_model(keras_model)
        blob = converter.convert()
        out_model = ROOT / "app" / "src" / "main" / "assets" / "scam_text_merged.tflite"
        out_model.write_bytes(blob)
        print(f"Exported TFLite (separate filename): {out_model} ({len(blob)} bytes)")


if __name__ == "__main__":
    main()
