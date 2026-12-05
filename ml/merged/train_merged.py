#!/usr/bin/env python3
"""Train, select an operating threshold on validation, then evaluate held-out tests.

Run from the ScamShield repository root:
    python ml/merged/train_merged.py

The threshold maximizes validation precision while retaining at least the
requested validation recall (default 90%). Test sets are never used to tune it.

Optional separate TFLite export:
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
    accuracy_score,
    classification_report,
    confusion_matrix,
    f1_score,
    precision_score,
    recall_score,
)

ROOT = Path(__file__).resolve().parents[2]
ML_DIR = ROOT / "ml"
DATA_DIR = Path(__file__).resolve().parent
sys.path.insert(0, str(ML_DIR))
from features import DIM, featurize_many, norm  # noqa: E402

DEFAULT_THRESHOLD = 0.5


def normalized_key(text: str) -> str:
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
    if df.empty or set(df["label"].unique()) != {0, 1}:
        raise ValueError(f"{path} must contain both labels 0 and 1")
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
        values = [normalized_key(x) for x in df["content"].astype(str)]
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
            raise ValueError(
                f"Data leakage: {len(overlap)} overlap(s) between {left} and {right}"
            )


def select_threshold(model, val_df: pd.DataFrame, min_recall: float) -> dict:
    """Maximize precision on validation subject to recall >= min_recall."""
    X_val = featurize_many(val_df["content"].astype(str).tolist())
    y_val = val_df["label"].to_numpy(dtype=int)
    probabilities = model.predict_proba(X_val)[:, 1]

    candidates = np.unique(np.concatenate(([0.0], probabilities)))
    eligible = []

    for threshold in candidates:
        predicted = (probabilities >= threshold).astype(int)
        precision = float(precision_score(y_val, predicted, zero_division=0))
        recall = float(recall_score(y_val, predicted, zero_division=0))
        if recall + 1e-12 < min_recall:
            continue

        tn, fp, fn, tp = confusion_matrix(
            y_val, predicted, labels=[0, 1]
        ).ravel()
        specificity = float(tn / (tn + fp)) if tn + fp else 0.0
        eligible.append({
            "threshold": float(threshold),
            "precision": precision,
            "recall": recall,
            "specificity": specificity,
            "false_positive_rate": float(fp / (tn + fp)) if tn + fp else 0.0,
            "confusion_matrix": {
                "tn": int(tn), "fp": int(fp), "fn": int(fn), "tp": int(tp)
            },
        })

    if not eligible:
        raise RuntimeError(
            f"No threshold met validation recall >= {min_recall:.3f}"
        )

    best = max(
        eligible,
        key=lambda item: (
            item["precision"], item["recall"], item["threshold"]
        ),
    )
    return {
        **best,
        "selection_method": "maximum validation precision subject to minimum validation recall",
        "minimum_validation_recall": float(min_recall),
        "candidate_thresholds_checked": int(len(candidates)),
        "eligible_thresholds": int(len(eligible)),
    }


def evaluate(
    model, df: pd.DataFrame, name: str, threshold: float, verbose: bool = True
) -> dict:
    X = featurize_many(df["content"].astype(str).tolist())
    y = df["label"].to_numpy(dtype=int)
    probabilities = model.predict_proba(X)[:, 1]
    predicted = (probabilities >= threshold).astype(int)

    tn, fp, fn, tp = confusion_matrix(y, predicted, labels=[0, 1]).ravel()
    result = {
        "name": name,
        "n": int(len(y)),
        "threshold": float(threshold),
        "accuracy": float(accuracy_score(y, predicted)),
        "precision": float(precision_score(y, predicted, zero_division=0)),
        "recall": float(recall_score(y, predicted, zero_division=0)),
        "f1": float(f1_score(y, predicted, zero_division=0)),
        "specificity": float(tn / (tn + fp)) if tn + fp else 0.0,
        "false_positive_rate": float(fp / (tn + fp)) if tn + fp else 0.0,
        "confusion_matrix": {
            "tn": int(tn), "fp": int(fp), "fn": int(fn), "tp": int(tp)
        },
    }

    if "source_category" in df.columns:
        category_recall = {}
        categories = df["source_category"].astype(str)
        for category in ("phishing", "scam_loan"):
            mask = categories.eq(category).to_numpy()
            if mask.any():
                category_recall[category] = {
                    "n": int(mask.sum()),
                    "recall": float(
                        recall_score(y[mask], predicted[mask], zero_division=0)
                    ),
                }
        result["category_recall"] = category_recall

    if verbose:
        print(f"\n{name} (threshold={threshold:.6f}):")
        print(classification_report(
            y,
            predicted,
            labels=[0, 1],
            target_names=["normal", "spam/fraud"],
            zero_division=0,
        ))
        print(json.dumps(result, ensure_ascii=False, indent=2))
    return result


def export_tflite(model, threshold: float) -> None:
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

    assets_dir = ROOT / "app" / "src" / "main" / "assets"
    assets_dir.mkdir(parents=True, exist_ok=True)
    model_path = assets_dir / "scam_text_merged.tflite"
    threshold_path = assets_dir / "scam_text_merged_threshold.txt"
    model_path.write_bytes(blob)
    threshold_path.write_text(f"{threshold:.8f}\n", encoding="utf-8")

    print(f"\nExported merged TFLite: {model_path} ({len(blob)} bytes)")
    print(f"Exported decision threshold: {threshold_path} ({threshold:.6f})")
    print("The original scam_text.tflite file was not changed.")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--min-validation-recall",
        type=float,
        default=0.90,
        help="Minimum recall required when selecting the threshold on validation (default: 0.90)",
    )
    parser.add_argument(
        "--export-tflite",
        action="store_true",
        help="Export a separate merged TFLite model and its threshold asset",
    )
    args = parser.parse_args()

    if not 0.0 < args.min_validation_recall <= 1.0:
        parser.error("--min-validation-recall must be in (0, 1]")

    train_df = load_split("train_binary.csv")
    val_df = load_split("validation_binary.csv")
    test_df = load_split("test_binary.csv")
    adv_df = load_split("test_adversarial_binary.csv")
    verify_splits(train_df, val_df, test_df, adv_df)

    X_train = featurize_many(train_df["content"].astype(str).tolist())
    y_train = train_df["label"].to_numpy(dtype=int)

    model = LogisticRegression(C=4.0, max_iter=2000)
    model.fit(X_train, y_train)

    selection = select_threshold(model, val_df, args.min_validation_recall)
    threshold = selection["threshold"]
    print("\nSelected decision threshold using VALIDATION only:")
    print(json.dumps(selection, ensure_ascii=False, indent=2))

    baseline = {
        "threshold": DEFAULT_THRESHOLD,
        "validation": evaluate(model, val_df, "Baseline validation", DEFAULT_THRESHOLD),
        "clean_test": evaluate(model, test_df, "Baseline clean test", DEFAULT_THRESHOLD),
        "adversarial_test": evaluate(
            model, adv_df, "Baseline adversarial test", DEFAULT_THRESHOLD
        ),
    }

    tuned = {
        "threshold": threshold,
        "validation": evaluate(model, val_df, "Tuned validation", threshold),
        "clean_test": evaluate(model, test_df, "Tuned clean test", threshold),
        "adversarial_test": evaluate(
            model, adv_df, "Tuned adversarial test", threshold
        ),
    }

    results = {
        "model": "LogisticRegression(C=4.0) over 4096 hashed unigram/bigram features",
        "training_rows": int(len(train_df)),
        "threshold_policy": {
            "selection_split": "validation_binary.csv",
            "test_splits_used_for_threshold_selection": False,
            "objective": "maximize precision while validation recall remains at or above the configured minimum",
            "minimum_validation_recall": float(args.min_validation_recall),
        },
        "threshold_selection": selection,
        "baseline_threshold_0_5": baseline,
        "tuned_threshold": tuned,
    }

    out = DATA_DIR / "evaluation_results.json"
    out.write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\nSaved: {out}")

    if args.export_tflite:
        export_tflite(model, threshold)


if __name__ == "__main__":
    main()
