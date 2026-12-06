"""
Huấn luyện mô hình TFLite ScamShield từ CSV.

Khuyến nghị với bộ SMS 2.991 mẫu:
  py ml/build_starter_model.py --train-csv <train.csv> --test-csv <test.csv>

- train.csv chỉ dùng để fit mô hình.
- test.csv chỉ dùng để đánh giá độc lập; tuyệt đối không fit lại trên test.
- Hỗ trợ cột văn bản "content" hoặc "message", và cột nhãn "label".
- Nhãn: 0 = hợp lệ, 1 = rác/lừa đảo.
- Không cần TensorFlow; cần numpy, scikit-learn, flatbuffers.
"""
import argparse
import csv
import json
import sys
from collections import Counter
from pathlib import Path

import flatbuffers
import numpy as np
from sklearn.linear_model import LogisticRegression
from sklearn.model_selection import StratifiedGroupKFold

import seed_data
from features import DIM, featurize_many, norm

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / "app" / "src" / "main" / "assets" / "scam_text.tflite"
REPORT = ROOT / "ml" / "dataset_metrics.json"


def load_csv(path):
    """Đọc CSV có cột content hoặc message và label; không âm thầm bỏ nhãn sai."""
    texts, labels = [], []
    with open(path, encoding="utf-8-sig", newline="") as f:
        reader = csv.DictReader(f)
        fields = set(reader.fieldnames or [])
        text_col = "content" if "content" in fields else "message" if "message" in fields else None
        if not text_col or "label" not in fields:
            raise ValueError(
                f"{path}: cần cột 'content' hoặc 'message' và cột 'label'; "
                f"các cột hiện có: {sorted(fields)}"
            )
        for line_no, row in enumerate(reader, start=2):
            text = (row.get(text_col) or "").strip()
            label = str(row.get("label", "")).strip()
            if not text:
                raise ValueError(f"{path}: dòng {line_no} không có nội dung tin nhắn.")
            if label not in ("0", "1"):
                raise ValueError(f"{path}: nhãn ở dòng {line_no} phải là 0 hoặc 1, nhận được {label!r}.")
            texts.append(text)
            labels.append(int(label))
    if not texts:
        raise ValueError(f"{path}: không có mẫu dữ liệu.")
    return texts, labels


def split(texts, labels, groups):
    """Stratified 80/20 split that keeps identical/template groups on one side."""
    y = np.asarray(labels, dtype=np.int32)
    group_values = np.asarray(groups, dtype=str)
    if len(y) != len(group_values) or len(y) < 10:
        raise ValueError("Need at least 10 rows with one group id per row.")

    group_label_sets = {}
    for group_id, label in zip(group_values.tolist(), y.tolist()):
        group_label_sets.setdefault(group_id, set()).add(int(label))
    conflicting_groups = [group_id for group_id, values in group_label_sets.items() if len(values) > 1]
    if conflicting_groups:
        raise ValueError(
            f"Conflicting labels for {len(conflicting_groups)} normalized text group(s); "
            "review these records before splitting."
        )

    for label in (0, 1):
        count = len(set(group_values[y == label]))
        if count < 5:
            raise ValueError(
                f"Need at least 5 independent groups for class {label}; found {count}."
            )

    splitter = StratifiedGroupKFold(n_splits=5, shuffle=True, random_state=42)
    train_indices, test_indices = next(
        splitter.split(np.zeros((len(y), 1)), y, group_values)
    )
    if set(y[train_indices]) != {0, 1} or set(y[test_indices]) != {0, 1}:
        raise ValueError("Grouped split did not retain both labels in train and test.")
    if set(group_values[train_indices]) & set(group_values[test_indices]):
        raise AssertionError("Group leakage detected after split.")
    return train_indices.tolist(), test_indices.tolist()


def metrics(y_true, y_pred):
    y_true, y_pred = np.asarray(y_true), np.asarray(y_pred)
    tp = int(((y_pred == 1) & (y_true == 1)).sum())
    fp = int(((y_pred == 1) & (y_true == 0)).sum())
    fn = int(((y_pred == 0) & (y_true == 1)).sum())
    tn = int(((y_pred == 0) & (y_true == 0)).sum())
    precision = tp / (tp + fp) if tp + fp else 0.0
    recall = tp / (tp + fn) if tp + fn else 0.0
    accuracy = (tp + tn) / len(y_true) if len(y_true) else 0.0
    return {
        "n": int(len(y_true)), "tp": tp, "fp": fp, "fn": fn, "tn": tn,
        "accuracy": round(accuracy, 4),
        "precision": round(precision, 4),
        "recall": round(recall, 4),
        "f1": round(2 * precision * recall / (precision + recall), 4) if precision + recall else 0.0,
        "fpr": round(fp / (fp + tn), 4) if fp + tn else 0.0,
    }


def label_counts(labels):
    counts = Counter(str(x) for x in labels)
    return {"0_legitimate": counts.get("0", 0), "1_spam_or_scam": counts.get("1", 0)}


# TFLite built manually: FullyConnected + Logistic.
FULLY_CONNECTED, LOGISTIC = 9, 14


def build_tflite(w, bias):
    b = flatbuffers.Builder(1 << 15)

    def ivec(vals):
        b.StartVector(4, len(vals), 4)
        for v in reversed(vals):
            b.PrependInt32(v)
        return b.EndVector()

    def tvec(offs):
        b.StartVector(4, len(offs), 4)
        for o in reversed(offs):
            b.PrependUOffsetTRelative(o)
        return b.EndVector()

    def buffer(data):
        if data is None:
            b.StartObject(1)
            return b.EndObject()
        raw = np.asarray(data, dtype="<f4").tobytes()
        b.StartVector(1, len(raw), 1)
        for byte in reversed(raw):
            b.PrependByte(byte)
        vec = b.EndVector()
        b.StartObject(1)
        b.PrependUOffsetTRelativeSlot(0, vec, 0)
        return b.EndObject()

    buffers = [buffer(None), buffer(w.reshape(1, -1)), buffer(bias)]

    def tensor(shape, buf, name):
        sh, nm = ivec(shape), b.CreateString(name)
        b.StartObject(8)
        b.PrependUOffsetTRelativeSlot(0, sh, 0)
        b.PrependUint32Slot(2, buf, 0)
        b.PrependUOffsetTRelativeSlot(3, nm, 0)
        return b.EndObject()

    tensors = [
        tensor([1, DIM], 0, "input"),
        tensor([1, DIM], 1, "fc/weights"),
        tensor([1], 2, "fc/bias"),
        tensor([1, 1], 0, "fc/logit"),
        tensor([1, 1], 0, "scam_probability"),
    ]

    def opcode(code):
        b.StartObject(4)
        b.PrependInt8Slot(0, code, 0)
        b.PrependInt32Slot(2, 1, 1)
        b.PrependInt32Slot(3, code, 0)
        return b.EndObject()

    codes = [opcode(FULLY_CONNECTED), opcode(LOGISTIC)]
    b.StartObject(4)
    fc_opts = b.EndObject()

    def operator(idx, ins, outs, opt_type=0, opts=None):
        i, o = ivec(ins), ivec(outs)
        b.StartObject(9)
        b.PrependUint32Slot(0, idx, 0)
        b.PrependUOffsetTRelativeSlot(1, i, 0)
        b.PrependUOffsetTRelativeSlot(2, o, 0)
        if opts is not None:
            b.PrependUint8Slot(3, opt_type, 0)
            b.PrependUOffsetTRelativeSlot(4, opts, 0)
        return b.EndObject()

    ops = [operator(0, [0, 1, 2], [3], 8, fc_opts), operator(1, [3], [4])]
    t_vec, i_vec, o_vec = tvec(tensors), ivec([0]), ivec([4])
    op_vec, name = tvec(ops), b.CreateString("main")
    b.StartObject(5)
    b.PrependUOffsetTRelativeSlot(0, t_vec, 0)
    b.PrependUOffsetTRelativeSlot(1, i_vec, 0)
    b.PrependUOffsetTRelativeSlot(2, o_vec, 0)
    b.PrependUOffsetTRelativeSlot(3, op_vec, 0)
    b.PrependUOffsetTRelativeSlot(4, name, 0)
    sub = b.EndObject()
    sg_vec, oc_vec, bf_vec = tvec([sub]), tvec(codes), tvec(buffers)
    desc = b.CreateString("ScamShield text classifier (logistic regression)")
    b.StartObject(8)
    b.PrependUint32Slot(0, 3, 0)
    b.PrependUOffsetTRelativeSlot(1, oc_vec, 0)
    b.PrependUOffsetTRelativeSlot(2, sg_vec, 0)
    b.PrependUOffsetTRelativeSlot(3, desc, 0)
    b.PrependUOffsetTRelativeSlot(4, bf_vec, 0)
    model = b.EndObject()
    b.Finish(model, b"TFL3")
    return bytes(b.Output())


def self_check(blob, w, bias, X):
    """Kiểm tra header và xác nhận phép tính TFLite tương đương Logistic Regression."""
    from flatbuffers import encode, number_types as N, table

    assert blob[4:8] == b"TFL3", "thiếu định danh TFL3"
    root = table.Table(blob, encode.Get(N.UOffsetTFlags.packer_type, blob, 0))

    def vec(t, slot):
        off = t.Offset(4 + 2 * slot)
        return (t.Vector(off), t.VectorLen(off)) if off else (0, 0)

    def sub_table(t, slot, i):
        base, _ = vec(t, slot)
        return table.Table(blob, t.Indirect(base + 4 * i))

    codes = []
    for i in range(vec(root, 1)[1]):
        code_table = sub_table(root, 1, i)
        code_off = code_table.Offset(10)
        codes.append(code_table.Get(N.Int32Flags, code_off + code_table.Pos))
    assert codes == [FULLY_CONNECTED, LOGISTIC], codes
    wbuf = sub_table(root, 4, 1)
    base, n = vec(wbuf, 0)
    w_back = np.frombuffer(bytes(blob[base:base + n]), dtype="<f4")
    assert w_back.shape[0] == DIM and np.allclose(w_back, w.astype("f4")), "trọng số ghi sai"
    z = X @ w_back + float(bias[0])
    return 1 / (1 + np.exp(-z))


def main():
    ap = argparse.ArgumentParser(description="Huấn luyện ScamShield với tập train/test tách biệt.")
    ap.add_argument("--train-csv", help="CSV train; cột content hoặc message, label")
    ap.add_argument("--test-csv", help="CSV test độc lập; không được dùng để fit")
    ap.add_argument("--csv", help="Tương thích cũ: một CSV sẽ tự chia holdout 80/20")
    ap.add_argument("--output", default=str(OUT), help="Đường dẫn file .tflite đầu ra")
    a = ap.parse_args()

    if bool(a.train_csv) != bool(a.test_csv):
        ap.error("Phải cung cấp cả --train-csv và --test-csv.")
    if (a.train_csv or a.test_csv) and a.csv:
        ap.error("Dùng --train-csv/--test-csv hoặc --csv, không dùng đồng thời.")

    if a.train_csv:
        train_texts, train_labels = load_csv(a.train_csv)
        test_texts, test_labels = load_csv(a.test_csv)
        if len(set(train_labels)) < 2:
            sys.exit("Tập train cần có cả nhãn 0 và 1.")
        mode = "independent_test"
        src = {
            "name": "Vietnamese Quality-Assured SMS Scam Dataset",
            "url": "https://github.com/trannguyenthaituan251209/vietnamese_sms_dataset",
            "license": "CC BY 4.0 (attribution required)",
        }
        def check_label_consistency(text_values, label_values, split_name):
            grouped_labels = {}
            for text_value, label_value in zip(text_values, label_values):
                grouped_labels.setdefault(norm(text_value), set()).add(int(label_value))
            conflicts = [key for key, values in grouped_labels.items() if len(values) > 1]
            if conflicts:
                raise ValueError(
                    f"{split_name} contains {len(conflicts)} normalized text group(s) "
                    "with conflicting labels."
                )

        check_label_consistency(train_texts, train_labels, "train")
        check_label_consistency(test_texts, test_labels, "test")
        train_keys = {norm(text) for text in train_texts}
        test_keys = {norm(text) for text in test_texts}
        overlap = train_keys & test_keys
        if overlap:
            raise ValueError(
                f"Train/test leakage: {len(overlap)} normalized duplicate text(s)."
            )
        if len(set(test_labels)) < 2:
            raise ValueError("Independent test CSV must contain both labels 0 and 1.")
        Xtr = featurize_many(train_texts)
        ytr = np.asarray(train_labels, dtype=np.int32)
        Xte = featurize_many(test_texts)
        yte = np.asarray(test_labels, dtype=np.int32)
    elif a.csv:
        texts, labels = load_csv(a.csv)
        if len(set(labels)) < 2:
            sys.exit("CSV cần có cả nhãn 0 và 1.")
        # Identical normalized text is a single group; duplicates cannot cross splits.
        groups = [norm(text) for text in texts]
        tr, te = split(texts, labels, groups)
        X = featurize_many(texts)
        y = np.asarray(labels, dtype=np.int32)
        Xtr, ytr, Xte, yte = X[tr], y[tr], X[te], y[te]
        train_texts = [texts[i] for i in tr]
        test_texts = [texts[i] for i in te]
        mode, src = "single_csv_holdout", {"name": a.csv}
    else:
        texts, labels, groups = seed_data.generate()
        tr, te = split(texts, labels, groups)
        X = featurize_many(texts)
        y = np.asarray(labels, dtype=np.int32)
        Xtr, ytr, Xte, yte = X[tr], y[tr], X[te], y[te]
        train_texts = [texts[i] for i in tr]
        test_texts = [texts[i] for i in te]
        mode, src = "synthetic_demo", {"name": "synthetic seed data (demo only)"}

    if len(set(ytr.tolist())) < 2:
        sys.exit("Tập train cần có cả nhãn 0 và 1.")
    if len(yte) == 0:
        sys.exit("Tập test không có mẫu nào.")

    clf = LogisticRegression(C=4.0, max_iter=2000)
    clf.fit(Xtr, ytr)
    predictions = clf.predict(Xte)
    report = metrics(yte, predictions)

    # Chỉ fit trên train. Không fit lại trên test hoặc full_dataset.
    w = clf.coef_[0].astype("f4")
    bias = clf.intercept_.astype("f4")
    blob = build_tflite(w, bias)
    p_ref = self_check(blob, w, bias, Xte[: min(50, len(Xte))])
    p_sklearn = clf.predict_proba(Xte[: min(50, len(Xte))])[:, 1]
    if not np.allclose(p_ref, p_sklearn, atol=1e-4):
        raise AssertionError("Tự kiểm tra TFLite không khớp scikit-learn.")

    output = Path(a.output).expanduser().resolve()
    output.parent.mkdir(parents=True, exist_ok=True)
    output.write_bytes(blob)

    report_data = {
        "source": src,
        "mode": mode,
        "label_definition": {"0": "legitimate", "1": "spam_or_scam"},
        "train_samples": len(ytr),
        "test_samples": len(yte),
        "train_label_counts": label_counts(ytr),
        "test_label_counts": label_counts(yte),
        "threshold": 0.5,
        "test_metrics": report,
        "model_output": str(output),
        "test_policy": "test.csv was used only for evaluation; model fitted on train data only",
    }
    if mode != "synthetic_demo":
        REPORT.write_text(json.dumps(report_data, ensure_ascii=False, indent=2), encoding="utf-8")
    else:
        print("CẢNH BÁO: đây là dữ liệu tổng hợp để chạy thử, không dùng số liệu làm báo cáo thực tế.")

    print("Nguồn:", src.get("name"))
    print(f"Train: {len(ytr)} mẫu | nhãn: {label_counts(ytr)}")
    print(f"Test:  {len(yte)} mẫu | nhãn: {label_counts(yte)}")
    print("Đánh giá test độc lập:", json.dumps(report, ensure_ascii=False))
    print(f"Đã tạo {output} ({len(blob)} byte). Tự kiểm tra mô hình: OK")
    if mode != "synthetic_demo":
        print(f"Báo cáo: {REPORT}")


if __name__ == "__main__":
    main()
