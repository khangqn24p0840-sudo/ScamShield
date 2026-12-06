#!/usr/bin/env python3
"""Build honest, deterministic robustness variants from the held-out external test.

Variants are stress tests only; they are never used for fitting or threshold tuning.
Lexical substitutions are emitted only when a meaning-preserving replacement exists.
"""
from __future__ import annotations

import re
import unicodedata
from pathlib import Path

import pandas as pd

ROOT = Path(__file__).resolve().parents[2]
DATA_DIR = Path(__file__).resolve().parent
SOURCE = DATA_DIR / "external_test_binary.csv"
OUTPUT = DATA_DIR / "external_robustness_variants.csv"

TYPO_PAIRS = [
    ("không", "ko"), ("quý khách", "qk"), ("khách hàng", "kh"),
    ("tài khoản", "tk"), ("thông báo", "tb"), ("vui lòng", "vui long"),
    ("liên hệ", "lh"), ("được", "dc"), ("bạn", "bn"), ("người", "ng"),
    ("đăng nhập", "dang nhap"), ("xác minh", "xac minh"),
    ("xác thực", "xac thuc"), ("chuyển khoản", "ck"), ("giao dịch", "gd"),
    ("ứng dụng", "app"), ("nhận", "nhan"), ("gửi", "gui"), ("mã", "ma"),
]
LEXICAL_PAIRS = [
    ("vui lòng", "xin vui lòng"), ("thông báo", "thông tin"),
    ("liên hệ", "liên lạc"), ("ứng dụng", "app"), ("truy cập", "vào"),
    ("kiểm tra", "xem"), ("cung cấp", "đưa"), ("nhận", "tiếp nhận"),
    ("gửi", "gởi"), ("chuyển khoản", "chuyển tiền"),
    ("chuyển tiền", "chuyển khoản"), ("đơn hàng", "đơn mua"),
    ("khuyến mãi", "ưu đãi"), ("quà tặng", "phần quà"),
    ("hỗ trợ", "giúp đỡ"), ("cảnh báo", "khuyến cáo"),
    ("đường dẫn", "liên kết"), ("mã xác nhận", "mã xác thực"),
    ("xác minh", "xác thực"), ("sử dụng", "dùng"),
    ("cập nhật", "bổ sung"), ("thanh toán", "chi trả"),
    ("hoàn tiền", "trả lại tiền"), ("thông tin", "dữ liệu"),
    ("giao hàng", "vận chuyển"), ("hết hạn", "đến hạn"),
    ("nộp phạt", "đóng phạt"), ("trong ngày", "hôm nay"),
    ("bạn", "quý khách"), ("quý khách", "bạn"), ("người", "cá nhân"),
    ("mã", "code"), ("đăng ký", "ghi danh"), ("vấn đề", "sự cố"),
    ("chi tiết", "thông tin"), ("được giao", "đã giao"),
    ("dịch vụ", "tiện ích"), ("thẻ", "card"),
    ("điện thoại", "di động"), ("miễn phí", "không tính phí"),
    ("tin nhắn", "thông điệp"), ("đăng nhập", "truy nhập"),
    ("có hiệu lực", "còn giá trị"),
]


def fold(value: str) -> str:
    value = unicodedata.normalize("NFD", value.casefold())
    value = "".join(ch for ch in value if unicodedata.category(ch) != "Mn")
    return value.replace("đ", "d")


def replace_first_folded(text: str, source: str, replacement: str) -> str | None:
    target = fold(source)
    for start in range(len(text)):
        for length in range(max(1, len(source) - 1), len(source) + 3):
            end = start + length
            if end <= len(text) and fold(text[start:end]) == target:
                return text[:start] + replacement + text[end:]
    return None


def replace_first_any(text: str, pairs: list[tuple[str, str]]) -> str | None:
    for source, replacement in pairs:
        updated = replace_first_folded(text, source, replacement)
        if updated is not None and updated != text:
            return updated
    return None


def outside_brackets(text: str, position: int) -> bool:
    return text.rfind("[", 0, position) <= text.rfind("]", 0, position)


def spacing_variant(text: str) -> str:
    for match in re.finditer(r"[A-Za-zÀ-ỹĐđ]{3,}", text):
        if not outside_brackets(text, match.start()):
            continue
        word = match.group(0)
        middle = len(word) // 2
        if middle:
            return text[:match.start()] + word[:middle] + " " + word[middle:] + text[match.end():]
    raise ValueError(f"No eligible token for spacing stress: {text!r}")


def typo_variant(text: str) -> str:
    updated = replace_first_any(text, TYPO_PAIRS)
    if updated is not None and updated != text:
        return updated

    candidates = [
        match for match in re.finditer(r"[A-Za-zÀ-ỹĐđ]{3,}", text)
        if outside_brackets(text, match.start())
    ]
    if not candidates:
        raise ValueError(f"No eligible token for typo stress: {text!r}")
    match = max(candidates, key=lambda item: len(item.group(0)))
    word = match.group(0)
    index = len(word) // 2
    return text[:match.start()] + word[:index] + word[index + 1:] + text[match.end():]


def main() -> None:
    source = pd.read_csv(SOURCE, dtype=str, keep_default_na=False, encoding="utf-8-sig")
    required = {"content", "label", "source_category"}
    missing = required - set(source.columns)
    if missing:
        raise ValueError(f"External test missing columns: {sorted(missing)}")

    rows = []
    lexical_skipped = 0
    for index, base in source.iterrows():
        text = str(base["content"])
        base_id = f"source-test-{index + 1:04d}"
        accentless = unicodedata.normalize("NFD", text)
        accentless = "".join(ch for ch in accentless if unicodedata.category(ch) != "Mn")
        accentless = accentless.replace("đ", "d").replace("Đ", "D")
        spacing = spacing_variant(text)
        typo = typo_variant(text)
        lexical = replace_first_any(text, LEXICAL_PAIRS)

        variants = [
            ("accentless", accentless),
            ("spacing_noise", spacing),
            ("typo_or_abbreviation", typo),
        ]
        if lexical is not None:
            variants.append(("lexical_substitution", lexical))
        else:
            lexical_skipped += 1

        transformed = [value for kind, value in variants if kind != "accentless"]
        if any(value == text for value in transformed):
            raise ValueError(f"{base_id}: a non-accent variant is unchanged")
        if len(set(transformed)) != len(transformed):
            raise ValueError(f"{base_id}: two robustness variants are identical")

        for kind, value in variants:
            rows.append({
                "content": value,
                "label": str(base["label"]),
                "source": str(base.get("source", "")),
                "source_category": str(base["source_category"]),
                "base_id": base_id,
                "variant_type": kind,
            })

    result = pd.DataFrame(rows, columns=[
        "content", "label", "source", "source_category", "base_id", "variant_type"
    ])
    result.to_csv(OUTPUT, index=False, encoding="utf-8-sig")
    print({
        "base_rows": int(len(source)),
        "variant_rows": int(len(result)),
        "by_type": result["variant_type"].value_counts().to_dict(),
        "lexical_substitution_not_applicable": lexical_skipped,
    })


if __name__ == "__main__":
    main()
