#!/usr/bin/env python3
"""Train ScamShield's two-stage hierarchical SMS classifier.

1. Review hierarchical_label_review_autolabeled.csv.
2. Fill final_stage1_label/final_stage2_label and set review_status=confirmed.
3. Run: python ml/merged/train_hierarchical.py
4. TFLite export is hard-gated on held-out macro-F1, class recall and minimum independent test support.

Only confirmed rows are used. Pending and uncertain rows are excluded.
"""
from __future__ import annotations

import argparse
import json
import re
import sys
from pathlib import Path

import joblib
import numpy as np
import pandas as pd
from sklearn.linear_model import LogisticRegression
from sklearn.metrics import accuracy_score, classification_report, confusion_matrix, f1_score
from sklearn.model_selection import train_test_split

ROOT = Path(__file__).resolve().parents[2]
DATA_DIR = Path(__file__).resolve().parent
ML_DIR = ROOT / "ml"
sys.path.insert(0, str(ML_DIR))
from features import DIM, featurize_many, norm  # noqa: E402

REVIEW_FILE = DATA_DIR / "hierarchical_label_review_autolabeled.csv"
EXTERNAL_REVIEW_FILE = DATA_DIR / "hierarchical_external_test_review.csv"
STAGE1_LABELS = {"legitimate", "spam", "scam"}
STAGE2_LABELS = {"phishing", "financial_scam", "job_scam", "impersonation_scam"}


def normalized_key(value: str) -> str:
    return " ".join(norm(str(value)[:2000]).split())


def load_confirmed(path=REVIEW_FILE, allow_empty=False):
    if not path.exists():
        raise FileNotFoundError(f"Missing review file: {path}")
    df = pd.read_csv(path, dtype=str, keep_default_na=False, encoding="utf-8-sig")
    required = {"content", "final_stage1_label", "final_stage2_label", "review_status"}
    missing = required - set(df.columns)
    if missing:
        raise ValueError(f"Missing columns: {sorted(missing)}")
    status = df["review_status"].str.strip().str.lower()
    allowed_status = {"confirmed", "pending_review", "pending_subtype", "uncertain"}
    unknown = sorted(set(status) - allowed_status)
    if unknown:
        raise ValueError(f"Unsupported review_status values: {unknown}")
    data = df.loc[status.eq("confirmed")].copy()
    if data.empty and not allow_empty:
        raise ValueError(
            f"No confirmed labels in {path}. Fill final_* labels and set review_status=confirmed."
        )
    if data.empty:
        return data, {
            "review_rows": int(len(df)), "confirmed": 0,
            "pending": int(status.isin(["pending_review", "pending_subtype"]).sum()),
            "uncertain": int(status.eq("uncertain").sum()),
        }
    data["final_stage1_label"] = data["final_stage1_label"].str.strip().str.lower()
    data["final_stage2_label"] = data["final_stage2_label"].str.strip().str.lower()
    invalid1 = sorted(set(data["final_stage1_label"]) - STAGE1_LABELS)
    if invalid1:
        raise ValueError(f"Invalid stage-1 labels: {invalid1}")
    scams = data["final_stage1_label"].eq("scam")
    invalid2 = sorted(set(data.loc[scams, "final_stage2_label"]) - STAGE2_LABELS)
    if invalid2 or data.loc[scams, "final_stage2_label"].eq("").any():
        raise ValueError(f"Every scam row needs a valid stage-2 label; invalid={invalid2}")
    if data.loc[~scams, "final_stage2_label"].ne("").any():
        raise ValueError("Stage-2 label must be blank for legitimate and spam rows.")
    if data["content"].str.strip().eq("").any():
        raise ValueError("Confirmed rows cannot have empty content.")
    data["_key"] = data["content"].map(normalized_key)
    conflicts = data.groupby("_key").apply(
        lambda g: len(set(zip(g["final_stage1_label"], g["final_stage2_label"]))) > 1
    )
    if conflicts.any():
        raise ValueError(f"{int(conflicts.sum())} normalized text groups have conflicting labels.")
    before = len(data)
    data = data.drop_duplicates("_key").drop(columns=["_key"]).copy()
    summary = {
        "review_rows": len(df),
        "confirmed_before_exact_dedup": before,
        "confirmed_after_exact_dedup": len(data),
        "pending": int(status.isin(["pending_review", "pending_subtype"]).sum()),
        "uncertain": int(status.eq("uncertain").sum()),
        "stage1_counts": data["final_stage1_label"].value_counts().to_dict(),
        "stage2_counts": data.loc[data["final_stage1_label"].eq("scam"), "final_stage2_label"].value_counts().to_dict(),
    }
    return data, summary


def near_duplicate_groups(data: pd.DataFrame, threshold: float = 0.90) -> list[int]:
    """Join normalized-text rows whose token-set Jaccard similarity is >= threshold."""
    texts = data["content"].astype(str).tolist()
    token_sets = [set(re.findall(r"[a-z0-9]+", norm(t)[:2000])) for t in texts]
    parent = list(range(len(token_sets)))
    rank = [0] * len(token_sets)

    def find(x: int) -> int:
        while parent[x] != x:
            parent[x] = parent[parent[x]]
            x = parent[x]
        return x

    def union(a: int, b: int) -> None:
        ra, rb = find(a), find(b)
        if ra == rb:
            return
        if rank[ra] < rank[rb]:
            ra, rb = rb, ra
        parent[rb] = ra
        if rank[ra] == rank[rb]:
            rank[ra] += 1

    inverted: dict[str, list[int]] = {}
    for i, tokens in enumerate(token_sets):
        if not tokens:
            continue
        candidates: set[int] = set()
        for token in tokens:
            candidates.update(inverted.get(token, ()))
        for j in candidates:
            other = token_sets[j]
            if not other:
                continue
            if min(len(tokens), len(other)) / max(len(tokens), len(other)) < threshold:
                continue
            if len(tokens & other) / len(tokens | other) >= threshold:
                union(i, j)
        for token in tokens:
            inverted.setdefault(token, []).append(i)

    roots: dict[int, int] = {}
    ids = []
    for i in range(len(token_sets)):
        root = find(i)
        if root not in roots:
            roots[root] = len(roots)
        ids.append(roots[root])
    return ids


def make_split(data):
    """Create a 70/10/20 split by leaf class, keeping near-duplicate groups together."""
    frame = data.copy().reset_index(drop=True)
    missing_stage1 = STAGE1_LABELS - set(frame["final_stage1_label"])
    missing_stage2 = STAGE2_LABELS - set(
        frame.loc[frame["final_stage1_label"].eq("scam"), "final_stage2_label"]
    )
    if missing_stage1 or missing_stage2:
        raise ValueError(
            "The two-stage model needs all planned classes before training. "
            f"Missing stage-1 classes: {sorted(missing_stage1)}; "
            f"missing stage-2 classes: {sorted(missing_stage2)}. "
            "Review/add suitable independent examples first."
        )
    frame["_leaf"] = frame.apply(
        lambda r: "scam::" + r["final_stage2_label"]
        if r["final_stage1_label"] == "scam" else r["final_stage1_label"],
        axis=1,
    )
    frame["_group"] = near_duplicate_groups(frame)
    group_rows = []
    conflict_details = []
    for group_id, group in frame.groupby("_group"):
        leaves = set(group["_leaf"])
        if len(leaves) != 1:
            sample_rows = []
            for _, row in group.head(8).iterrows():
                review_id = str(row.get("review_id", "unknown"))
                stage1 = str(row.get("final_stage1_label", ""))
                stage2 = str(row.get("final_stage2_label", ""))
                content = " ".join(str(row.get("content", "")).split())[:220]
                sample_rows.append(
                    f"    - {review_id}: {stage1}/{stage2 or '-'} | {content}"
                )
            conflict_details.append(
                f"Group {int(group_id)}; labels={sorted(leaves)}; rows={len(group)}\\n"
                + "\\n".join(sample_rows)
            )
            continue
        group_rows.append({"group_id": int(group_id), "leaf": next(iter(leaves))})
    if conflict_details:
        preview = "\\n".join(conflict_details[:30])
        remaining = len(conflict_details) - min(len(conflict_details), 30)
        suffix = f"\\n... and {remaining} more conflicting groups." if remaining else ""
        raise ValueError(
            f"Found {len(conflict_details)} near-duplicate groups with conflicting labels. "
            "Review the listed records together before training:\\n" + preview + suffix
        )
    groups = pd.DataFrame(group_rows)
    counts = groups["leaf"].value_counts()
    small = counts[counts < 5]
    if not small.empty:
        raise ValueError(
            "Need at least 5 independent near-duplicate groups in every leaf class "
            "for a 70/10/20 split:\n"
            + small.to_string()
            + "\nCollect/review more examples for rare classes before training."
        )
    train_val_groups, test_groups = train_test_split(
        groups, test_size=0.20, random_state=42, stratify=groups["leaf"]
    )
    train_groups, val_groups = train_test_split(
        train_val_groups,
        test_size=0.125,
        random_state=43,
        stratify=train_val_groups["leaf"],
    )

    def select(
        group_frame: pd.DataFrame,
        *,
        one_representative_per_group: bool = False,
    ) -> pd.DataFrame:
        selected = set(group_frame["group_id"].astype(int))
        subset = frame.loc[frame["_group"].isin(selected)].copy()
        if one_representative_per_group:
            # Evaluation must count independent message templates, not repeated
            # near-duplicate variants from the same source/template family.
            subset = subset.drop_duplicates("_group", keep="first")
        return subset.drop(columns=["_leaf", "_group"]).copy()

    return (
        select(train_groups),
        select(val_groups, one_representative_per_group=True),
        select(test_groups, one_representative_per_group=True),
    )

def export_support_readiness(data: pd.DataFrame, min_test_support: int = 20) -> dict:
    """Estimate whether each Stage-2 class can meet the independent-test support gate."""
    scams = data.loc[data["final_stage1_label"].eq("scam")].copy().reset_index(drop=True)
    if scams.empty:
        return {"ready_by_class": {}, "note": "No confirmed scam rows are available."}

    scams["_leaf"] = scams["final_stage2_label"].astype(str)
    scams["_group"] = near_duplicate_groups(scams, threshold=0.90)
    independent = scams.drop_duplicates("_group")
    required_total = int(np.ceil(min_test_support / 0.20))
    ready = {}
    for label in sorted(STAGE2_LABELS):
        total_groups = int(independent["final_stage2_label"].eq(label).sum())
        ready[label] = {
            "independent_confirmed_groups": total_groups,
            "minimum_test_support": int(min_test_support),
            "approximate_total_groups_needed_for_20pct_test": required_total,
            "additional_independent_groups_needed_approximately": max(0, required_total - total_groups),
            "support_gate_potentially_reachable": total_groups >= required_total,
        }
    return {
        "ready_by_class": ready,
        "test_fraction": 0.20,
        "minimum_independent_test_support_per_class": int(min_test_support),
        "approximate_minimum_total_independent_groups_per_class": required_total,
        "note": (
            "This is a feasibility estimate, not a training result. The final export gate "
            "still uses actual held-out test support and recall. Do not lower the gate to "
            "compensate for missing data."
        ),
    }


def fit_model(frame, target):
    X = featurize_many(frame["content"].tolist())
    y = frame[target].to_numpy()
    model = LogisticRegression(C=4.0, max_iter=3000, class_weight="balanced", random_state=42)
    model.fit(X, y)
    return model


def evaluate(model, frame, target, name):
    X = featurize_many(frame["content"].tolist())
    y = frame[target].to_numpy()
    pred = model.predict(X)
    labels = sorted(
        STAGE1_LABELS if target == "final_stage1_label" else STAGE2_LABELS
    )
    return {
        "name": name,
        "n": int(len(frame)),
        "accuracy": float(accuracy_score(y, pred)),
        "macro_f1": float(f1_score(
            y, pred, labels=labels, average="macro", zero_division=0
        )),
        "weighted_f1": float(f1_score(y, pred, average="weighted", zero_division=0)),
        "labels": labels,
        "confusion_matrix": confusion_matrix(y, pred, labels=labels).tolist(),
        "classification_report": classification_report(
            y, pred, labels=labels, output_dict=True, zero_division=0
        ),
    }


def export_tflite(model, destination):
    import tensorflow as tf
    n_classes = len(model.classes_)
    keras_model = tf.keras.Sequential([
        tf.keras.layers.Input(shape=(DIM,)),
        tf.keras.layers.Dense(n_classes, activation="softmax"),
    ])
    coef = model.coef_.astype(np.float32)
    bias = model.intercept_.astype(np.float32)
    if n_classes == 2 and coef.shape[0] == 1:
        weights = np.concatenate([np.zeros_like(coef.T), coef.T], axis=1)
        bias = np.concatenate([np.zeros_like(bias), bias])
    else:
        weights = coef.T
    keras_model.layers[-1].set_weights([weights, bias])
    converter = tf.lite.TFLiteConverter.from_keras_model(keras_model)
    destination.parent.mkdir(parents=True, exist_ok=True)
    destination.write_bytes(converter.convert())



def evaluate_external_source_labels(stage1):
    """Evaluate untouched source-test labels; never fit or tune on external rows."""
    if not EXTERNAL_REVIEW_FILE.exists():
        return {"status": "external review file missing"}
    external = pd.read_csv(EXTERNAL_REVIEW_FILE, dtype=str, keep_default_na=False, encoding="utf-8-sig")
    required = {"content", "current_binary_label", "source_category"}
    missing = required - set(external.columns)
    if missing:
        return {"status": "skipped", "reason": f"missing columns: {sorted(missing)}"}

    # Upstream source definition: 0=legitimate, 1=spam/scam.
    # Collapse our spam and scam predictions to compare like-for-like.
    binary = external.loc[external["current_binary_label"].str.strip().isin({"0", "1"})].copy()
    if not binary.empty:
        y_true = binary["current_binary_label"].astype(int).to_numpy()
        predicted_stage1 = stage1.predict(featurize_many(binary["content"].tolist()))
        y_pred = np.isin(predicted_stage1, ["spam", "scam"]).astype(int)
        error_rows = binary.copy()
        error_rows["predicted_stage1_label"] = predicted_stage1
        error_rows["predicted_source_binary_label"] = y_pred
        error_rows["source_binary_error"] = np.where(
            y_true == y_pred, "correct",
            np.where(y_true == 0, "false_positive", "false_negative")
        )
        error_file = DATA_DIR / "external_source_binary_error_analysis.csv"
        error_rows.loc[error_rows["source_binary_error"] != "correct"].to_csv(
            error_file, index=False, encoding="utf-8-sig"
        )
        error_breakdown = (
            error_rows.loc[error_rows["source_binary_error"] != "correct"]
            .groupby(["source_category", "source_binary_error"])
            .size().to_dict()
        )
        error_breakdown = {
            f"{category}::{kind}": int(count)
            for (category, kind), count in error_breakdown.items()
        }
        binary_result = {
            "misclassified_rows": int((y_true != y_pred).sum()),
            "error_breakdown_by_source_category": error_breakdown,
            "error_file": error_file.name,
            "n": int(len(binary)),
            "source_definition": "0=legitimate; 1=spam/scam",
            "model_definition": "legitimate=0; predicted spam or scam=1",
            "accuracy": float(accuracy_score(y_true, y_pred)),
            "macro_f1": float(f1_score(y_true, y_pred, average="macro", zero_division=0)),
            "positive_spam_or_scam_recall": float(
                classification_report(y_true, y_pred, labels=[0, 1], output_dict=True, zero_division=0)["1"]["recall"]
            ),
            "confusion_matrix_labels_0_legitimate_1_spam_or_scam": confusion_matrix(y_true, y_pred, labels=[0, 1]).tolist(),
            "classification_report": classification_report(
                y_true, y_pred, labels=[0, 1],
                target_names=["legitimate", "spam_or_scam"],
                output_dict=True, zero_division=0
            ),
            "source_category_counts": binary["source_category"].value_counts().to_dict(),
            "note": "This is recall for the combined spam/scam class, not scam-only recall. External rows are not used for training or threshold selection.",
        }
    else:
        binary_result = {"status": "skipped", "reason": "no valid source binary labels"}

    # Independent three-class reference evaluation for source categories that
    # map to the Stage-1 taxonomy. uncertain_spam is intentionally excluded.
    category_to_stage1 = {
        "normal": "legitimate",
        "promotion_spam": "spam",
        "scam_loan": "scam",
        "other_scam": "scam",  # Stage 1 only; no Stage-2 other_scam class.
        "phishing": "scam",
    }
    multi = external.loc[external["source_category"].isin(category_to_stage1)].copy()
    if not multi.empty:
        y_true_multi = multi["source_category"].map(category_to_stage1).to_numpy()
        y_pred_multi = stage1.predict(featurize_many(multi["content"].tolist()))
        ordered_labels = ["legitimate", "spam", "scam"]
        multi_result = {
            "n": int(len(multi)),
            "excluded_ambiguous_rows": int(len(external) - len(multi)),
            "source_category_to_stage1_mapping": category_to_stage1,
            "accuracy": float(accuracy_score(y_true_multi, y_pred_multi)),
            "macro_f1": float(f1_score(
                y_true_multi, y_pred_multi, labels=ordered_labels,
                average="macro", zero_division=0
            )),
            "confusion_matrix_labels_legitimate_spam_scam": confusion_matrix(
                y_true_multi, y_pred_multi, labels=ordered_labels
            ).tolist(),
            "classification_report": classification_report(
                y_true_multi, y_pred_multi, labels=ordered_labels,
                output_dict=True, zero_division=0
            ),
            "note": "The 17 uncertain_spam rows remain in the binary test but are excluded from the three-class mapping.",
        }
    else:
        multi_result = {"status": "skipped", "reason": "no unambiguous source categories"}
    return {
        "source_binary_external_test": binary_result,
        "source_category_stage1_external_test": multi_result,
    }


def build_export_gate(results):
    """Only export to TFLite after every quality and support condition passes."""
    stage1_report = results["stage1_test"]["classification_report"]
    stage2_result = results["stage2_test_true_scams"]
    stage2_report = stage2_result["classification_report"]
    stage2_support = {
        label: int(stage2_report.get(label, {}).get("support", 0))
        for label in sorted(STAGE2_LABELS)
    }
    stage2_recall = {
        label: float(stage2_report.get(label, {}).get("recall", 0.0))
        for label in sorted(STAGE2_LABELS)
    }
    thresholds = {
        "stage1_test_macro_f1_min": 0.90,
        "stage1_scam_recall_min": 0.90,
        "stage2_test_macro_f1_min": 0.80,
        "stage2_each_class_recall_min": 0.70,
        "stage2_each_class_independent_test_support_min": 20,
        "end_to_end_exact_subtype_recall_min": 0.80,
    }
    checks = {
        "stage1_macro_f1": float(results["stage1_test"]["macro_f1"]) >= thresholds["stage1_test_macro_f1_min"],
        "stage1_scam_recall": float(stage1_report.get("scam", {}).get("recall", 0.0)) >= thresholds["stage1_scam_recall_min"],
        "stage2_macro_f1": float(stage2_result["macro_f1"]) >= thresholds["stage2_test_macro_f1_min"],
        "stage2_each_class_recall": all(
            stage2_recall[label] >= thresholds["stage2_each_class_recall_min"]
            for label in STAGE2_LABELS
        ),
        "stage2_each_class_test_support": all(
            stage2_support[label] >= thresholds["stage2_each_class_independent_test_support_min"]
            for label in STAGE2_LABELS
        ),
        "end_to_end_exact_subtype_recall": float(results["end_to_end_test"]["end_to_end_exact_subtype_recall"]) >= thresholds["end_to_end_exact_subtype_recall_min"],
    }
    failures = [name for name, passed in checks.items() if not passed]
    return {
        "ready_for_tflite_export": not failures,
        "thresholds": thresholds,
        "checks": checks,
        "stage2_test_support": stage2_support,
        "stage2_test_recall": stage2_recall,
        "failed_conditions": failures,
        "note": "Failing this gate blocks TFLite export and Android rollout. Aggregate accuracy alone is insufficient for rare subtypes.",
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--check-only", action="store_true")
    parser.add_argument("--export-tflite", action="store_true")
    args = parser.parse_args()

    data, summary = load_confirmed()
    support_readiness = export_support_readiness(data)
    print("Confirmed label summary:")
    print(json.dumps(summary, ensure_ascii=False, indent=2))
    print("\nStage-2 export support readiness (20% held-out test; 20 independent samples/class):")
    print(json.dumps(support_readiness, ensure_ascii=False, indent=2))

    # --check-only must validate the actual grouped split, not just CSV columns.
    # This catches missing classes, near-duplicate label conflicts, and rare
    # classes that cannot support the requested train/validation/test split.
    train, val, test = make_split(data)
    if args.check_only:
        def split_summary(frame):
            stage1_counts = frame["final_stage1_label"].value_counts().to_dict()
            scam_rows = frame.loc[frame["final_stage1_label"].eq("scam")]
            stage2_counts = scam_rows["final_stage2_label"].value_counts().to_dict()
            return {
                "rows": int(len(frame)),
                "stage1": stage1_counts,
                "stage2_among_scams": stage2_counts,
            }

        print("\nGrouped split preflight (near-duplicates stay together):")
        print(json.dumps({
            "train": split_summary(train),
            "validation": split_summary(val),
            "test": split_summary(test),
            "export_support_readiness": support_readiness,
            "note": "This checks split feasibility and export-support readiness only; it does not train a model or export TFLite.",
        }, ensure_ascii=False, indent=2))
        return

    stage1 = fit_model(train, "final_stage1_label")
    train_scam = train.loc[train["final_stage1_label"].eq("scam")]
    val_scam = val.loc[val["final_stage1_label"].eq("scam")]
    test_scam = test.loc[test["final_stage1_label"].eq("scam")]
    stage2 = fit_model(train_scam, "final_stage2_label")

    results = {
        "data_support_readiness": support_readiness,
        "split_sizes": {"train": len(train), "validation": len(val), "test": len(test)},
        "stage1_validation": evaluate(stage1, val, "final_stage1_label", "stage1_validation"),
        "stage1_test": evaluate(stage1, test, "final_stage1_label", "stage1_test"),
        "stage2_validation_true_scams": evaluate(stage2, val_scam, "final_stage2_label", "stage2_validation_true_scams"),
        "stage2_test_true_scams": evaluate(stage2, test_scam, "final_stage2_label", "stage2_test_true_scams"),
    }
    X_test = featurize_many(test["content"].tolist())
    pred1 = stage1.predict(X_test)
    true_scam = test["final_stage1_label"].eq("scam").to_numpy()
    routed = true_scam & (pred1 == "scam")
    if routed.any():
        pred2 = stage2.predict(X_test[routed])
        true2 = test.loc[routed, "final_stage2_label"].to_numpy()
        subtype_acc = float(accuracy_score(true2, pred2))
        subtype_correct = int(np.sum(pred2 == true2))
    else:
        subtype_acc, subtype_correct = None, 0
    n_scam = int(true_scam.sum())
    results["end_to_end_test"] = {
        "true_scams": n_scam,
        "correctly_routed_scams": int(routed.sum()),
        "stage1_scam_recall": float(routed.sum() / n_scam) if n_scam else 0.0,
        "stage2_accuracy_among_correctly_routed_scams": subtype_acc,
        "end_to_end_exact_subtype_recall": float(subtype_correct / n_scam) if n_scam else 0.0,
    }


    results["external_source_label_evaluation"] = evaluate_external_source_labels(stage1)
    results["tflite_export_gate"] = build_export_gate(results)

    # A separate review file keeps the independent source test out of training.
    if EXTERNAL_REVIEW_FILE.exists():
        external, external_summary = load_confirmed(EXTERNAL_REVIEW_FILE, allow_empty=True)
        results["external_review_summary"] = external_summary
        if not external.empty:
            unseen_stage1 = set(external["final_stage1_label"]) - set(stage1.classes_)
            if unseen_stage1:
                raise ValueError(f"External test has stage-1 labels absent from training: {sorted(unseen_stage1)}")
            external_scams = external.loc[external["final_stage1_label"].eq("scam")].copy()
            unseen_stage2 = set(external_scams["final_stage2_label"]) - set(stage2.classes_)
            if unseen_stage2:
                raise ValueError(f"External test has stage-2 labels absent from training: {sorted(unseen_stage2)}")
            results["external_stage1_test"] = evaluate(
                stage1, external, "final_stage1_label", "external_stage1_test"
            )
            if not external_scams.empty:
                results["external_stage2_test_true_scams"] = evaluate(
                    stage2, external_scams, "final_stage2_label", "external_stage2_test_true_scams"
                )
            X_external = featurize_many(external["content"].tolist())
            external_pred1 = stage1.predict(X_external)
            external_true_scam = external["final_stage1_label"].eq("scam").to_numpy()
            external_routed = external_true_scam & (external_pred1 == "scam")
            if external_routed.any():
                external_pred2 = stage2.predict(X_external[external_routed])
                external_true2 = external.loc[external_routed, "final_stage2_label"].to_numpy()
                external_subtype_acc = float(accuracy_score(external_true2, external_pred2))
                external_subtype_correct = int(np.sum(external_pred2 == external_true2))
            else:
                external_subtype_acc, external_subtype_correct = None, 0
            external_scam_count = int(external_true_scam.sum())
            results["external_end_to_end_test"] = {
                "true_scams": external_scam_count,
                "correctly_routed_scams": int(external_routed.sum()),
                "stage1_scam_recall": float(external_routed.sum() / external_scam_count) if external_scam_count else 0.0,
                "stage2_accuracy_among_correctly_routed_scams": external_subtype_acc,
                "end_to_end_exact_subtype_recall": float(external_subtype_correct / external_scam_count) if external_scam_count else 0.0,
                "note": "Independent external test rows come only from hierarchical_external_test_review.csv; none are added to training.",
            }
        else:
            results["external_test_status"] = "Manual hierarchical subtype evaluation skipped because external subtype labels are not manually confirmed; source-provided binary and mapped Stage-1 external evaluations were completed separately."

    (DATA_DIR / "hierarchical_evaluation.json").write_text(
        json.dumps(results, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    joblib.dump(stage1, DATA_DIR / "stage1_logreg.joblib")
    joblib.dump(stage2, DATA_DIR / "stage2_logreg.joblib")
    print("\nEvaluation:")
    print(json.dumps(results, ensure_ascii=False, indent=2))
    print("\nSaved hierarchical_evaluation.json and two joblib models.")

    if args.export_tflite:
        gate = results["tflite_export_gate"]
        if not gate["ready_for_tflite_export"]:
            raise RuntimeError(
                "TFLite export BLOCKED. Evaluation did not meet the quality gate: "
                + ", ".join(gate["failed_conditions"])
                + ". Review hierarchical_evaluation.json and collect independent samples."
            )
        assets = ROOT / "app" / "src" / "main" / "assets"
        export_tflite(stage1, assets / "scam_stage1.tflite")
        export_tflite(stage2, assets / "scam_stage2.tflite")
        config = {
            "architecture": "two_stage_hierarchical",
            "feature_dim": DIM,
            "feature_pipeline": "ml/features.py; must exactly match Android TextModel.kt",
            "stage1_classes_in_model_order": [str(x) for x in stage1.classes_],
            "stage2_classes_in_model_order": [str(x) for x in stage2.classes_],
        }
        (assets / "scam_model_config.json").write_text(
            json.dumps(config, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
        print(f"Exported two TFLite models and config to {assets}.")
        print("Legacy scam_text.tflite and scam_text_merged.tflite were not overwritten.")


if __name__ == "__main__":
    main()
