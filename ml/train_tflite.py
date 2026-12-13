"""
Huấn luyện mô hình TFLite tuyến tính cho văn bản ScamShield.

Mọi đặc trưng phải khớp app TextModel.kt / ml/features.py.
- Synthetic seed data: chia train/validation/test theo GROUP TEMPLATE để tránh rò rỉ câu khuôn.
- CSV: khuyến nghị thêm cột group_id; nếu không có, dùng split stratified theo hàng và in cảnh báo.
- Tập test chỉ được dùng đánh giá một lần, không dùng làm validation.
Dữ liệu tổng hợp chỉ kiểm tra pipeline, không chứng minh độ chính xác ngoài thực tế.
"""
import argparse
import csv
import sys
from pathlib import Path

import numpy as np
import tensorflow as tf
from sklearn.model_selection import train_test_split

import seed_data
from build_starter_model import metrics
from features import DIM, featurize_many

OUT = Path(__file__).resolve().parent.parent / "app" / "src" / "main" / "assets" / "scam_text.tflite"


def load_training_csv(path):
    texts, labels, groups = [], [], []
    has_group_column = False
    with open(path, encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        if not {"content", "label"}.issubset(set(reader.fieldnames or [])):
            raise ValueError("CSV phải có hai cột content,label.")
        has_group_column = "group_id" in (reader.fieldnames or [])
        for index, row in enumerate(reader):
            content = (row.get("content") or "").strip()
            label = str(row.get("label", "")).strip()
            if not content or label not in ("0", "1"):
                continue
            texts.append(content)
            labels.append(int(label))
            group = (row.get("group_id") or "").strip() if has_group_column else ""
            groups.append(group or f"row-{index}")
    if not texts:
        raise ValueError("CSV không có mẫu hợp lệ.")
    return texts, labels, groups, has_group_column and len(set(groups)) < len(groups)


def split_by_group(groups):
    """Deterministic 60/20/20-ish split; every template belongs to one split only."""
    unique = sorted(set(groups))
    if len(unique) < 5:
        raise ValueError("Cần ít nhất 5 group_id khác nhau để tách theo nhóm.")
    test_groups = {group for index, group in enumerate(unique) if index % 5 == 4}
    validation_groups = {group for index, group in enumerate(unique) if index % 5 == 3}
    train = [index for index, group in enumerate(groups) if group not in test_groups | validation_groups]
    validation = [index for index, group in enumerate(groups) if group in validation_groups]
    test = [index for index, group in enumerate(groups) if group in test_groups]
    return np.asarray(train), np.asarray(validation), np.asarray(test)


def split_stratified(labels):
    indices = np.arange(len(labels))
    train_validation, test = train_test_split(
        indices, test_size=0.2, stratify=labels, random_state=1
    )
    train, validation = train_test_split(
        train_validation, test_size=0.25,
        stratify=np.asarray(labels)[train_validation], random_state=2
    )
    return np.asarray(train), np.asarray(validation), np.asarray(test)


def assert_split_support(y, train, validation, test):
    for name, indices in (("train", train), ("validation", validation), ("test", test)):
        observed = set(np.asarray(y)[indices].astype(int).tolist())
        if observed != {0, 1}:
            raise ValueError(f"Tập {name} phải có đủ hai nhãn 0 và 1; hiện có {sorted(observed)}.")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--csv", help="CSV có content,label và tùy chọn group_id")
    parser.add_argument("--epochs", type=int, default=40)
    args = parser.parse_args()

    if args.csv:
        texts, labels, groups, grouped = load_training_csv(args.csv)
        if grouped:
            raise ValueError("CSV có group_id rỗng/trùng không nhất quán; kiểm tra lại cột group_id.")
        if "group_id" in csv_columns(args.csv):
            train_indices, val_indices, test_indices = split_by_group(groups)
            split_mode = "group_id"
        else:
            train_indices, val_indices, test_indices = split_stratified(labels)
            split_mode = "stratified_rows_no_group_id"
            print("CẢNH BÁO: CSV không có group_id; không thể kiểm soát rò rỉ giữa các khuôn câu.")
        source = f"CSV {args.csv} ({len(texts)} mẫu)"
    else:
        texts, labels, groups = seed_data.generate()
        train_indices, val_indices, test_indices = split_by_group(groups)
        split_mode = "synthetic_template_groups"
        source = "dữ liệu TỔNG HỢP (chỉ để chạy thử)"

    if len(set(labels)) < 2 or len(texts) < 40:
        sys.exit("Cần ít nhất ~40 mẫu, gồm cả hai loại nhãn.")
    X, y = featurize_many(texts), np.asarray(labels, dtype="float32")
    assert_split_support(y, train_indices, val_indices, test_indices)
    train_groups = {groups[i] for i in train_indices}
    val_groups = {groups[i] for i in val_indices}
    test_groups = {groups[i] for i in test_indices}
    if train_groups & val_groups or train_groups & test_groups or val_groups & test_groups:
        raise AssertionError("Group leakage giữa train/validation/test.")

    print(f"Nguồn: {source}; split={split_mode}; n={len(train_indices)}/{len(val_indices)}/{len(test_indices)}")
    model = tf.keras.Sequential([
        tf.keras.layers.Input(shape=(DIM,)),
        tf.keras.layers.Dense(
            1, activation="sigmoid",
            kernel_regularizer=tf.keras.regularizers.l2(1e-4)
        ),
    ])
    model.compile(optimizer=tf.keras.optimizers.Adam(0.02), loss="binary_crossentropy")
    model.fit(
        X[train_indices], y[train_indices],
        epochs=args.epochs, batch_size=32, verbose=0,
        validation_data=(X[val_indices], y[val_indices])
    )

    # Hold-out test is evaluated only after training/validation is complete.
    probabilities = model.predict(X[test_indices], verbose=0)[:, 0]
    print("Kiểm tra hold-out:", metrics(y[test_indices], (probabilities >= 0.5).astype(int)))

    # Train the deployable copy on all reviewed input rows only after hold-out evaluation.
    model.fit(X, y, epochs=args.epochs, batch_size=32, verbose=0)
    blob = tf.lite.TFLiteConverter.from_keras_model(model).convert()
    OUT.parent.mkdir(parents=True, exist_ok=True)
    OUT.write_bytes(blob)
    print(f"Đã ghi {OUT} ({len(blob)} byte).")


def csv_columns(path):
    with open(path, encoding="utf-8-sig", newline="") as handle:
        return next(csv.reader(handle), [])


if __name__ == "__main__":
    main()
