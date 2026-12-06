#!/usr/bin/env python3
"""Compare original and expanded ScamShield text models.

Run from the ScamShield repository root:
    python ml/merged/train_merged.py

The original training split is retained for a fair before/after comparison.
Threshold selection uses validation only. Clean, adversarial, external and
synthetic robustness test sets are not used for training or threshold tuning.

Optional separate TFLite export:
    python ml/merged/train_merged.py --export-tflite
"""
from __future__ import annotations

import argparse
import csv
import json
import re
import sys
from pathlib import Path
from typing import Any

import numpy as np
import pandas as pd
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import (
    accuracy_score,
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

BASE_THRESHOLD = 0.5


def normalized_key(text: str) -> str:
    return " ".join(norm(str(text)[:2000]).split())


def load_split(filename: str, require_both_labels: bool = True) -> pd.DataFrame:
    path = DATA_DIR / filename
    df = pd.read_csv(path, encoding="utf-8")
    if not {"content", "label"}.issubset(df.columns):
        raise ValueError(f"{path} must contain content,label columns")
    df = df.dropna(subset=["content", "label"]).copy()
    df["content"] = df["content"].astype(str)
    df["label"] = df["label"].astype(int)
    if not set(df["label"].unique()).issubset({0, 1}):
        raise ValueError(f"Invalid binary labels in {path}")
    if df.empty or (require_both_labels and set(df["label"].unique()) != {0, 1}):
        raise ValueError(f"{path} must be non-empty and contain both labels")
    return df


def verify_no_internal_duplicates(name: str, df: pd.DataFrame) -> set[str]:
    keys = [normalized_key(x) for x in df["content"]]
    if len(keys) != len(set(keys)):
        raise ValueError(f"Duplicate normalized text remains inside {name}")
    return set(keys)


def verify_splits(train_df, val_df, clean_df, adv_df, external_df) -> None:
    """Validate independent splits while preserving the intentional clean/adversarial pairing."""
    split_keys = {
        "train": verify_no_internal_duplicates("train", train_df),
        "validation": verify_no_internal_duplicates("validation", val_df),
        "clean_test": verify_no_internal_duplicates("clean_test", clean_df),
        "adversarial_test": verify_no_internal_duplicates("adversarial_test", adv_df),
        "external_test": verify_no_internal_duplicates("external_test", external_df),
    }
    pairs = (
        ("train", "validation"),
        ("train", "clean_test"),
        ("train", "adversarial_test"),
        ("train", "external_test"),
        ("validation", "clean_test"),
        ("validation", "adversarial_test"),
        ("validation", "external_test"),
        ("clean_test", "external_test"),
        ("adversarial_test", "external_test"),
    )
    for left, right in pairs:
        overlap = split_keys[left] & split_keys[right]
        if overlap:
            raise ValueError(
                f"Data leakage: {len(overlap)} exact overlap(s) between {left} and {right}"
            )

    # Clean and adversarial test rows are paired examples from the same held-out
    # cases. Overlap between those two sets is expected and must not be treated
    # as train/test leakage. Their labels and source categories must align rowwise.
    if len(clean_df) != len(adv_df):
        raise ValueError(
            "Clean/adversarial test pairing is incomplete: "
            f"{len(clean_df)} clean rows versus {len(adv_df)} adversarial rows"
        )
    for index, (clean_row, adv_row) in enumerate(
        zip(clean_df.itertuples(index=False), adv_df.itertuples(index=False)), start=1
    ):
        if clean_row.label != adv_row.label:
            raise ValueError(f"Adversarial label mismatch at paired test row {index}")
        clean_category = getattr(clean_row, "source_category", None)
        adv_category = getattr(adv_row, "source_category", None)
        if clean_category != adv_category:
            raise ValueError(f"Adversarial source_category mismatch at paired test row {index}")


def verify_robustness_variants(external_df: pd.DataFrame, variants_df: pd.DataFrame) -> None:
    """Check generated stress variants are correctly paired, typed and genuinely transformed."""
    required = {"content", "label", "source_category", "base_id", "variant_type"}
    missing = required - set(variants_df.columns)
    if missing:
        raise ValueError(f"Robustness data missing columns: {sorted(missing)}")

    required_types = {"accentless", "spacing_noise", "typo_or_abbreviation"}
    allowed_types = required_types | {"lexical_substitution"}
    expected_bases = {
        f"source-test-{index + 1:04d}": row
        for index, (_, row) in enumerate(external_df.reset_index(drop=True).iterrows())
    }
    grouped = variants_df.groupby("base_id", sort=False)
    if set(grouped.groups) != set(expected_bases):
        missing_ids = sorted(set(expected_bases) - set(grouped.groups))
        extra_ids = sorted(set(grouped.groups) - set(expected_bases))
        raise ValueError(
            f"Robustness base_id mismatch: missing={missing_ids[:5]}, extra={extra_ids[:5]}"
        )

    for base_id, group in grouped:
        base = expected_bases[base_id]
        types = group["variant_type"].astype(str).tolist()
        if (
            len(types) != len(set(types))
            or not required_types.issubset(set(types))
            or not set(types).issubset(allowed_types)
        ):
            raise ValueError(
                f"{base_id}: require one each of {sorted(required_types)}; "
                f"lexical_substitution is optional when no safe synonym exists; got {types}"
            )
        if group["label"].astype(str).ne(str(base["label"])).any():
            raise ValueError(f"{base_id}: robustness variant label differs from its base")
        if group["source_category"].astype(str).ne(str(base["source_category"])).any():
            raise ValueError(f"{base_id}: robustness variant category differs from its base")

        by_type = {
            str(row.variant_type): str(row.content)
            for row in group.itertuples(index=False)
        }
        if normalized_key(by_type["accentless"]) != normalized_key(base["content"]):
            raise ValueError(f"{base_id}: accentless variant changed more than diacritics/case")
        transformed = [
            by_type["spacing_noise"],
            by_type["typo_or_abbreviation"],
        ]
        if "lexical_substitution" in by_type:
            transformed.append(by_type["lexical_substitution"])
        if any(value == str(base["content"]) for value in transformed):
            raise ValueError(f"{base_id}: a non-accent robustness variant was not changed")
        if len(set(transformed)) != len(transformed):
            raise ValueError(f"{base_id}: spacing/typo/lexical variants are duplicated")


def fit_model(df: pd.DataFrame) -> LogisticRegression:
    X = featurize_many(df["content"].tolist())
    y = df["label"].to_numpy(dtype=int)
    model = LogisticRegression(C=4.0, max_iter=2000)
    model.fit(X, y)
    return model


def probabilities(model, df: pd.DataFrame) -> np.ndarray:
    X = featurize_many(df["content"].tolist())
    return model.predict_proba(X)[:, 1]


def metric_block(
    y_true: np.ndarray,
    p: np.ndarray,
    threshold: float,
    name: str,
    categories: pd.Series | None = None,
) -> dict[str, Any]:
    pred = (p >= threshold).astype(int)
    tn, fp, fn, tp = confusion_matrix(y_true, pred, labels=[0, 1]).ravel()
    result: dict[str, Any] = {
        "name": name,
        "n": int(len(y_true)),
        "threshold": float(threshold),
        "accuracy": float(accuracy_score(y_true, pred)),
        "precision": float(precision_score(y_true, pred, zero_division=0)),
        "recall": float(recall_score(y_true, pred, zero_division=0)),
        "f1": float(f1_score(y_true, pred, zero_division=0)),
        "specificity": float(tn / (tn + fp)) if tn + fp else 0.0,
        "false_positive_rate": float(fp / (tn + fp)) if tn + fp else 0.0,
        "confusion_matrix": {
            "tn": int(tn), "fp": int(fp), "fn": int(fn), "tp": int(tp)
        },
    }
    if categories is not None:
        by_category = {}
        categories = categories.astype(str)
        for category in ("phishing", "scam_loan", "other_scam"):
            mask = categories.eq(category).to_numpy()
            if mask.any():
                by_category[category] = {
                    "n": int(mask.sum()),
                    "recall": float(
                        recall_score(
                            y_true[mask], pred[mask], zero_division=0
                        )
                    ),
                }
        result["category_recall"] = by_category
    return result


def evaluate(
    model,
    df: pd.DataFrame,
    name: str,
    threshold: float,
    verbose: bool = True,
) -> dict[str, Any]:
    p = probabilities(model, df)
    categories = df["source_category"] if "source_category" in df.columns else None
    result = metric_block(
        df["label"].to_numpy(dtype=int), p, threshold, name, categories
    )
    if verbose:
        print(f"\n{name} (threshold={threshold:.6f}):")
        print(json.dumps(result, ensure_ascii=False, indent=2))
    return result


def select_threshold(model, validation_df: pd.DataFrame, min_recall: float) -> dict:
    """Maximize validation F1 subject to a minimum validation recall."""
    y = validation_df["label"].to_numpy(dtype=int)
    p = probabilities(model, validation_df)
    candidates = np.unique(np.concatenate(([BASE_THRESHOLD], p)))
    eligible = []
    for threshold in candidates:
        pred = (p >= threshold).astype(int)
        recall = float(recall_score(y, pred, zero_division=0))
        if recall + 1e-12 < min_recall:
            continue
        precision = float(precision_score(y, pred, zero_division=0))
        f1 = float(f1_score(y, pred, zero_division=0))
        tn, fp, fn, tp = confusion_matrix(y, pred, labels=[0, 1]).ravel()
        eligible.append({
            "threshold": float(threshold),
            "precision": precision,
            "recall": recall,
            "f1": f1,
            "specificity": float(tn / (tn + fp)) if tn + fp else 0.0,
            "false_positive_rate": float(fp / (tn + fp)) if tn + fp else 0.0,
            "confusion_matrix": {
                "tn": int(tn), "fp": int(fp), "fn": int(fn), "tp": int(tp)
            },
        })
    if not eligible:
        raise RuntimeError(
            f"No threshold met validation recall >= {min_recall:.3f}"
        )
    # F1 is primary; ties prefer recall, then precision, then the lower threshold.
    best = max(
        eligible,
        key=lambda x: (x["f1"], x["recall"], x["precision"], -x["threshold"]),
    )
    return {
        **best,
        "selection_method": "maximum validation F1 subject to minimum validation recall",
        "minimum_validation_recall": float(min_recall),
        "candidate_thresholds_checked": int(len(candidates)),
        "eligible_thresholds": int(len(eligible)),
    }


def _signal_tags(text: str) -> str:
    t = norm(text)
    tags = []
    patterns = {
        "url_or_link": r"\[url\]|http|www",
        "bank_or_account": r"ngan hang|tai khoan|the tin dung|chuyen khoan",
        "otp_or_auth": r"\botp\b|ma xac thuc|ma xac minh|mat khau",
        "loan_or_debt": r"khoan vay|vay tien|qua han|tra no|giai ngan|lai suat",
        "urgency_or_threat": r"ngay lap tuc|gap|hom nay|khoa|khoi to|xu ly ngay",
        "job_or_task": r"cong tac vien|lam nhiem vu|like video|viec nhe|xu ly don hang",
        "delivery_or_refund": r"buu cuc|don hang|phi luu kho|hoan tien|chuyen nham",
    }
    for tag, pattern in patterns.items():
        if re.search(pattern, t):
            tags.append(tag)
    return "|".join(tags)


def write_error_analysis(
    frames: dict[str, pd.DataFrame],
    base_model,
    expanded_model,
    selected_threshold: float,
) -> tuple[Path, Path, dict[str, int]]:
    fields = [
        "split", "row_number", "variant_type", "source_category",
        "true_label", "content",
        "base_probability", "base_prediction_0_5",
        "expanded_probability", "expanded_prediction_0_5",
        "expanded_prediction_selected", "selected_threshold",
        "selected_error", "signal_tags",
    ]
    all_rows = []
    false_negatives = []
    counts = {"base_false_negatives": 0, "expanded_false_negatives_0_5": 0,
              "expanded_false_negatives_selected": 0,
              "expanded_false_positives_selected": 0}

    for split_name, df in frames.items():
        p_base = probabilities(base_model, df)
        p_expanded = probabilities(expanded_model, df)
        y = df["label"].to_numpy(dtype=int)
        pred_base = (p_base >= BASE_THRESHOLD).astype(int)
        pred_expanded_base = (p_expanded >= BASE_THRESHOLD).astype(int)
        pred_expanded_selected = (p_expanded >= selected_threshold).astype(int)

        for i in range(len(df)):
            category = (
                str(df.iloc[i].get("source_category", ""))
                if "source_category" in df.columns else ""
            )
            variant = (
                str(df.iloc[i].get("variant_type", ""))
                if "variant_type" in df.columns else ""
            )
            error = (
                "false_negative" if y[i] == 1 and pred_expanded_selected[i] == 0
                else "false_positive" if y[i] == 0 and pred_expanded_selected[i] == 1
                else "correct"
            )
            row = {
                "split": split_name,
                "row_number": i + 1,
                "variant_type": variant,
                "source_category": category,
                "true_label": int(y[i]),
                "content": str(df.iloc[i]["content"]),
                "base_probability": float(p_base[i]),
                "base_prediction_0_5": int(pred_base[i]),
                "expanded_probability": float(p_expanded[i]),
                "expanded_prediction_0_5": int(pred_expanded_base[i]),
                "expanded_prediction_selected": int(pred_expanded_selected[i]),
                "selected_threshold": float(selected_threshold),
                "selected_error": error,
                "signal_tags": _signal_tags(str(df.iloc[i]["content"])),
            }
            all_rows.append(row)
            if y[i] == 1 and pred_base[i] == 0:
                counts["base_false_negatives"] += 1
            if y[i] == 1 and pred_expanded_base[i] == 0:
                counts["expanded_false_negatives_0_5"] += 1
            if y[i] == 1 and pred_expanded_selected[i] == 0:
                counts["expanded_false_negatives_selected"] += 1
                false_negatives.append(row.copy())
            if y[i] == 0 and pred_expanded_selected[i] == 1:
                counts["expanded_false_positives_selected"] += 1

    all_path = DATA_DIR / "error_analysis.csv"
    fn_path = DATA_DIR / "false_negatives.csv"
    for path, rows in ((all_path, all_rows), (fn_path, false_negatives)):
        with path.open("w", newline="", encoding="utf-8-sig") as f:
            writer = csv.DictWriter(f, fieldnames=fields)
            writer.writeheader()
            writer.writerows(rows)
    return all_path, fn_path, counts


def evaluate_robustness(
    model,
    external_df: pd.DataFrame,
    variants_df: pd.DataFrame,
    threshold: float,
) -> tuple[dict[str, Any], dict[str, Any]]:
    results = {}
    p_clean = probabilities(model, external_df)
    clean_by_id = {
        f"source-test-{i+1:04d}": float(p_clean[i])
        for i in range(len(external_df))
    }
    accentless_diffs = []
    for variant_type, group in variants_df.groupby("variant_type", sort=True):
        results[str(variant_type)] = evaluate(
            model,
            group,
            f"External robustness: {variant_type}",
            threshold,
            verbose=False,
        )
        if variant_type == "accentless":
            for _, row in group.iterrows():
                base_id = str(row.get("base_id", ""))
                if base_id in clean_by_id:
                    pv = float(probabilities(model, pd.DataFrame([row]))[0])
                    accentless_diffs.append(abs(pv - clean_by_id[base_id]))
    invariance = {
        "accentless_rows_compared": int(len(accentless_diffs)),
        "max_probability_difference": (
            float(max(accentless_diffs)) if accentless_diffs else None
        ),
        "identical_within_1e_6": bool(
            accentless_diffs and max(accentless_diffs) <= 1e-6
        ),
        "note": "Accentless text should map to the same normalized features as its original.",
    }
    return results, invariance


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

    assets = ROOT / "app" / "src" / "main" / "assets"
    assets.mkdir(parents=True, exist_ok=True)
    model_path = assets / "scam_text_merged.tflite"
    threshold_path = assets / "scam_text_merged_threshold.txt"
    model_path.write_bytes(blob)
    threshold_path.write_text(f"{threshold:.8f}\n", encoding="utf-8")
    print(f"\nExported separate model: {model_path} ({len(blob)} bytes)")
    print(f"Exported threshold: {threshold_path} ({threshold:.6f})")
    print("The original scam_text.tflite file was not overwritten.")


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--min-validation-recall",
        type=float,
        default=0.90,
        help="Minimum recall constraint for selecting the threshold (default 0.90)",
    )
    parser.add_argument("--export-tflite", action="store_true")
    args = parser.parse_args()
    if not 0.0 < args.min_validation_recall <= 1.0:
        parser.error("--min-validation-recall must be in (0, 1]")

    base_train = load_split("train_binary_before_source_addition.csv")
    train = load_split("train_binary.csv")
    validation = load_split("validation_binary.csv")
    clean_test = load_split("test_binary.csv")
    adversarial_test = load_split("test_adversarial_binary.csv")
    external_test = load_split("external_test_binary.csv")
    robustness = load_split("external_robustness_variants.csv")

    verify_splits(train, validation, clean_test, adversarial_test, external_test)
    if len(train) <= len(base_train):
        raise ValueError("Expanded training set must be larger than the preserved base set")
    verify_robustness_variants(external_test, robustness)

    print(f"Original training rows: {len(base_train)}")
    print(f"Expanded training rows: {len(train)}")
    print(f"Supplemental rows: {len(train) - len(base_train)}")

    # Train both models so the effect of the additional data is measurable.
    base_model = fit_model(base_train)
    expanded_model = fit_model(train)

    selected = select_threshold(
        expanded_model, validation, args.min_validation_recall
    )
    tuned_threshold = float(selected["threshold"])
    print("\nThreshold selected using validation only (F1 constrained by recall):")
    print(json.dumps(selected, ensure_ascii=False, indent=2))

    evaluation_frames = {
        "validation": validation,
        "clean_test": clean_test,
        "adversarial_test": adversarial_test,
        "external_test": external_test,
        "external_robustness": robustness,
    }

    baseline_results = {}
    for name, df in evaluation_frames.items():
        baseline_results[name] = evaluate(
            base_model, df, f"Original model / {name}", BASE_THRESHOLD
        )

    expanded_05 = {}
    expanded_tuned = {}
    for name, df in evaluation_frames.items():
        expanded_05[name] = evaluate(
            expanded_model, df, f"Expanded model / {name} at 0.50", BASE_THRESHOLD
        )
        expanded_tuned[name] = evaluate(
            expanded_model, df, f"Expanded model / {name} at selected threshold",
            tuned_threshold,
        )

    robustness_by_type, accentless_invariance = evaluate_robustness(
        expanded_model, external_test, robustness, tuned_threshold
    )

    errors_path, fn_path, error_counts = write_error_analysis(
        evaluation_frames, base_model, expanded_model, tuned_threshold
    )

    results = {
        "models": {
            "original": {
                "name": "LogisticRegression(C=4.0), existing 4096 hashed unigram/bigram features",
                "training_rows": int(len(base_train)),
            },
            "expanded": {
                "name": "LogisticRegression(C=4.0), same feature pipeline",
                "training_rows": int(len(train)),
                "supplemental_rows": int(len(train) - len(base_train)),
            },
        },
        "threshold_policy": {
            "selection_split": "validation_binary.csv",
            "test_splits_used_for_threshold_selection": False,
            "objective": "maximize validation F1 subject to minimum validation recall",
            "minimum_validation_recall": float(args.min_validation_recall),
        },
        "threshold_selection": selected,
        "thresholds": {
            "original_baseline": BASE_THRESHOLD,
            "expanded_baseline": BASE_THRESHOLD,
            "expanded_selected": tuned_threshold,
        },
        "original_model_at_0_5": baseline_results,
        "expanded_model_at_0_5": expanded_05,
        "expanded_model_at_selected_threshold": expanded_tuned,
        "robustness_by_variant_at_selected_threshold": robustness_by_type,
        "accentless_invariance_check": accentless_invariance,
        "error_analysis": {
            "all_predictions_csv": str(errors_path),
            "false_negatives_csv": str(fn_path),
            **error_counts,
        },
        "data_sizes": {
            "validation": int(len(validation)),
            "clean_test": int(len(clean_test)),
            "adversarial_test": int(len(adversarial_test)),
            "external_test": int(len(external_test)),
            "external_robustness_variants": int(len(robustness)),
        },
    }

    out = DATA_DIR / "evaluation_results.json"
    out.write_text(json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8")
    print(f"\nSaved: {out}")
    print(f"Saved: {errors_path}")
    print(f"Saved: {fn_path}")
    print(json.dumps(error_counts, ensure_ascii=False, indent=2))

    if args.export_tflite:
        export_tflite(expanded_model, tuned_threshold)


if __name__ == "__main__":
    main()
