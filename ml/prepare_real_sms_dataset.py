#!/usr/bin/env python3
"""Prepare Vietnamese real SMS data for ScamShield TFLite V3.
The publisher's label 1 means spam/scam, not necessarily fraud.
Outputs are candidates and require human label review before deployment.
"""
from __future__ import annotations
import argparse, csv, hashlib, json, random, re, unicodedata
from collections import Counter, defaultdict
from pathlib import Path

SOURCE_URL = "https://github.com/trannguyenthaituan251209/vietnamese_sms_dataset"
SOURCE_LICENSE = "CC BY 4.0 (as stated by publisher)"
SOURCE_LABEL_SEMANTICS = "0=legitimate, 1=spam_or_scam"
DEFAULT_SEED = 20261215
DEFAULT_JACCARD = 0.85
EMAIL_RE = re.compile(r"(?i)\b[A-Z0-9._%+-]+@[A-Z0-9.-]+\.[A-Z]{2,}\b")
VN_PHONE_RE = re.compile(r"(?<!\d)(?:\+?84|0)(?:[\s().-]*\d){8,10}(?!\d)")
LONG_NUMBER_RE = re.compile(r"(?<!\d)\d{9,16}(?!\d)")
TOKEN_RE = re.compile(r"[a-z0-9]+")

def strip_accents(value: str) -> str:
    value = unicodedata.normalize("NFD", str(value).casefold())
    value = "".join(ch for ch in value if unicodedata.category(ch) != "Mn")
    return value.replace("đ", "d")

def normalize_exact(value: str) -> str:
    """Exact-text normalization keeps URL and numeric differences intact."""
    value = strip_accents(value)
    value = re.sub(r"[^a-z0-9]+", " ", value)
    return " ".join(value.split())

def normalize_for_group(value: str) -> str:
    """Near-duplicate normalization intentionally ignores URLs and numeric IDs."""
    value = strip_accents(value)
    value = re.sub(r"https?://\S+|www\.\S+", " url ", value)
    value = re.sub(r"\b\d+\b", " num ", value)
    value = re.sub(r"[^a-z0-9]+", " ", value)
    return " ".join(value.split())

URL_RE = re.compile(r"(?i)\b(?:https?://|www\.)\S+")

def redact_pii(value: str) -> tuple[str, dict[str, int]]:
    """Mask identifiers but preserve URLs because their domains are fraud signals."""
    urls = []
    def hold_url(match):
        index = len(urls)
        urls.append(match.group(0))
        return f"__KEEPURL{index}__"

    value = URL_RE.sub(hold_url, value)
    stats = {"email": 0, "phone": 0, "long_number": 0}
    value, stats["email"] = EMAIL_RE.subn("[EMAIL]", value)
    value, stats["phone"] = VN_PHONE_RE.subn("[PHONE]", value)
    value, stats["long_number"] = LONG_NUMBER_RE.subn("[NUMBER]", value)
    for index, url in enumerate(urls):
        value = value.replace(f"__KEEPURL{index}__", url)
    return value, stats

def read_source(path: Path) -> list[dict]:
    with path.open("r", encoding="utf-8-sig", newline="") as handle:
        reader = csv.DictReader(handle)
        if not reader.fieldnames:
            raise ValueError("CSV nguồn không có header.")
        fields = {name.lstrip("\ufeff").strip(): name for name in reader.fieldnames}
        required = {"message_id", "date", "message", "label"}
        missing = required - fields.keys()
        if missing:
            raise ValueError(f"CSV nguồn thiếu cột: {sorted(missing)}")
        records = []
        for line_no, raw in enumerate(reader, start=2):
            content = (raw.get(fields["message"]) or "").strip()
            label = (raw.get(fields["label"]) or "").strip()
            if not content:
                continue
            if label not in {"0", "1"}:
                raise ValueError(f"Nhãn không hợp lệ tại dòng {line_no}: {label!r}")
            records.append({
                "message_id": (raw.get(fields["message_id"]) or "").strip(),
                "date": (raw.get(fields["date"]) or "").strip(),
                "original_content": content,
                "source_label": int(label),
            })
    return records

class UnionFind:
    def __init__(self, size: int):
        self.parent = list(range(size))
        self.rank = [0] * size
    def find(self, item: int) -> int:
        if self.parent[item] != item:
            self.parent[item] = self.find(self.parent[item])
        return self.parent[item]
    def union(self, left: int, right: int) -> None:
        left, right = self.find(left), self.find(right)
        if left == right:
            return
        if self.rank[left] < self.rank[right]:
            left, right = right, left
        self.parent[right] = left
        if self.rank[left] == self.rank[right]:
            self.rank[left] += 1

def deduplicate_exact(raw_rows: list[dict]) -> tuple[list[dict], int]:
    by_key = {}
    duplicates_removed = 0
    for row in raw_rows:
        key = normalize_exact(row["original_content"])
        if not key:
            continue
        if key not in by_key:
            item = dict(row)
            item["_dedupe_key"] = key
            item["_group_key"] = normalize_for_group(row["original_content"])
            item["_source_labels"] = {row["source_label"]}
            item["_raw_count"] = 1
            by_key[key] = item
        else:
            item = by_key[key]
            item["_source_labels"].add(row["source_label"])
            item["_raw_count"] += 1
            duplicates_removed += 1
    return list(by_key.values()), duplicates_removed

def group_near_duplicates(records: list[dict], threshold: float = DEFAULT_JACCARD) -> list[list[int]]:
    if not 0 < threshold <= 1:
        raise ValueError("Jaccard threshold phải nằm trong (0, 1].")
    token_sets = [set(TOKEN_RE.findall(row.get("_group_key", row["_dedupe_key"]))) for row in records]
    uf = UnionFind(len(records))
    postings = defaultdict(set)
    for index, tokens in enumerate(token_sets):
        if not tokens:
            continue
        candidates = set()
        for token in tokens:
            candidates.update(postings.get(token, ()))
        for other in candidates:
            other_tokens = token_sets[other]
            if not other_tokens:
                continue
            smaller, larger = min(len(tokens), len(other_tokens)), max(len(tokens), len(other_tokens))
            if smaller / larger < threshold:
                continue
            intersection = len(tokens.intersection(other_tokens))
            union_size = len(tokens) + len(other_tokens) - intersection
            if union_size and intersection / union_size >= threshold:
                uf.union(index, other)
        for token in tokens:
            postings[token].add(index)
    components = defaultdict(list)
    for index in range(len(records)):
        components[uf.find(index)].append(index)
    return list(components.values())

def stable_group_id(rows: list[dict]) -> str:
    basis = "\n".join(sorted(row.get("_group_key", row["_dedupe_key"]) for row in rows))
    return "sms-" + hashlib.sha256(basis.encode("utf-8")).hexdigest()[:16]

def assign_group_splits(records: list[dict], seed: int = DEFAULT_SEED) -> dict[str, str]:
    grouped = defaultdict(list)
    for row in records:
        grouped[row["group_id"]].append(row)
    assignments = {}
    fractions = (("train", 0.80), ("validation", 0.10), ("test", 0.10))
    for label in (0, 1):
        members = [(gid, rows) for gid, rows in grouped.items() if int(rows[0]["label"]) == label]
        if len(members) < 3:
            raise ValueError(f"Không đủ nhóm cho nhãn {label} để chia ba tập.")
        rng = random.Random(seed + label)
        shuffled = list(members)
        rng.shuffle(shuffled)
        tie_break = {gid: rng.random() for gid, _ in shuffled}
        shuffled.sort(key=lambda item: (-len(item[1]), tie_break[item[0]]))
        target = {name: sum(len(rows) for _, rows in members) * frac for name, frac in fractions}
        current = {name: 0 for name, _ in fractions}
        for gid, rows in shuffled:
            chosen = max(
                fractions,
                key=lambda item: (target[item[0]] - current[item[0]]) / max(target[item[0]], 1.0)
            )[0]
            assignments[gid] = chosen
            current[chosen] += len(rows)
    return assignments

def write_csv(path: Path, rows: list[dict], columns: list[str]) -> None:
    with path.open("w", encoding="utf-8-sig", newline="") as handle:
        writer = csv.DictWriter(handle, fieldnames=columns, extrasaction="ignore")
        writer.writeheader()
        writer.writerows(rows)

def prepare(input_csv: Path, output_dir: Path, seed: int = DEFAULT_SEED,
            jaccard: float = DEFAULT_JACCARD) -> dict:
    raw_rows = read_source(input_csv)
    raw_labels = Counter(row["source_label"] for row in raw_rows)
    exact_rows, exact_duplicates_removed = deduplicate_exact(raw_rows)
    components = group_near_duplicates(exact_rows, threshold=jaccard)
    grouped_records, conflict_groups = [], set()
    pii_totals = Counter()
    near_duplicate_groups = 0

    for component in components:
        component_rows = [exact_rows[index] for index in component]
        labels = set()
        for row in component_rows:
            labels.update(row["_source_labels"])
        group_id = stable_group_id(component_rows)
        if len(component_rows) > 1:
            near_duplicate_groups += 1
        conflict = len(labels) != 1
        if conflict:
            conflict_groups.add(group_id)
        for row in component_rows:
            content, pii_counts = redact_pii(row["original_content"])
            pii_totals.update(pii_counts)
            source_label = next(iter(row["_source_labels"])) if len(row["_source_labels"]) == 1 else ""
            grouped_records.append({
                "content": content,
                "label": source_label if not conflict else "",
                "source_label": source_label,
                "group_id": group_id,
                "message_id": row["message_id"],
                "date": row["date"],
                "redaction_count": sum(pii_counts.values()),
                "review_status": "needs_human_review",
                "source_label_semantics": SOURCE_LABEL_SEMANTICS,
                "_label_conflict": conflict,
            })

    eligible = [row for row in grouped_records if not row["_label_conflict"]]
    split_assignments = assign_group_splits(eligible, seed=seed)
    for row in eligible:
        row["split"] = split_assignments[row["group_id"]]

    output_dir.mkdir(parents=True, exist_ok=True)
    columns = ["content", "label", "group_id", "message_id", "date",
               "source_label", "review_status", "redaction_count", "source_label_semantics"]
    splits = {}
    for name in ("train", "validation", "test"):
        rows = [row for row in eligible if row["split"] == name]
        splits[name] = rows
        write_csv(output_dir / f"{name}.csv", rows, columns)

    review_rows = []
    for row in grouped_records:
        reasons = []
        if row["source_label"] == 1:
            reasons.append("label nguồn gộp spam và scam; cần xác minh có hành vi lừa đảo")
        if row["_label_conflict"]:
            reasons.append("nhóm gần trùng có nhãn nguồn xung đột")
        if reasons:
            review_rows.append({
                "content": row["content"],
                "source_label": row["source_label"],
                "reviewed_label": "",
                "group_id": row["group_id"],
                "message_id": row["message_id"],
                "date": row["date"],
                "review_status": "pending",
                "review_reason": "; ".join(reasons),
            })
    write_csv(
        output_dir / "positive_and_conflict_review_queue.csv", review_rows,
        ["content", "source_label", "reviewed_label", "group_id", "message_id",
         "date", "review_status", "review_reason"]
    )

    negatives = [row for row in eligible if row["label"] == 0]
    rng = random.Random(seed + 99)
    rng.shuffle(negatives)
    spotcheck = negatives[:max(1, round(len(negatives) * 0.10))] if negatives else []
    write_csv(output_dir / "negative_spotcheck.csv", spotcheck,
              ["content", "label", "group_id", "message_id", "date", "review_status"])

    group_splits = defaultdict(set)
    split_report = {}
    for name, rows in splits.items():
        for row in rows:
            group_splits[row["group_id"]].add(name)
        counts = Counter(int(row["label"]) for row in rows)
        split_report[name] = {
            "rows": len(rows), "label_0_legitimate": counts[0],
            "label_1_source_spam_or_scam": counts[1],
            "groups": len({row["group_id"] for row in rows}),
        }
    cross_split = sum(1 for values in group_splits.values() if len(values) > 1)
    if cross_split:
        raise AssertionError(f"Phát hiện {cross_split} nhóm bị rò rỉ giữa các tập.")

    residual_pii = Counter()
    for row in grouped_records:
        outside_urls = URL_RE.sub(" ", row["content"])
        residual_pii["email"] += len(EMAIL_RE.findall(outside_urls))
        residual_pii["phone"] += len(VN_PHONE_RE.findall(outside_urls))
        residual_pii["long_number"] += len(LONG_NUMBER_RE.findall(outside_urls))

    report = {
        "dataset": "Vietnamese Quality-Assured SMS Scam Dataset",
        "source_url": SOURCE_URL,
        "source_license": SOURCE_LICENSE,
        "source_label_semantics": SOURCE_LABEL_SEMANTICS,
        "warning": "Nhãn 1 là spam/scam, không đồng nghĩa mọi mẫu đều là lừa đảo. Cần duyệt nhãn trước khi triển khai.",
        "seed": seed,
        "near_duplicate_jaccard_threshold": jaccard,
        "counts": {
            "raw_rows": len(raw_rows),
            "raw_label_0": raw_labels[0],
            "raw_label_1": raw_labels[1],
            "after_exact_dedup_rows": len(exact_rows),
            "exact_duplicate_rows_removed": exact_duplicates_removed,
            "near_duplicate_groups": near_duplicate_groups,
            "near_duplicate_or_exact_groups": len(components),
            "label_conflict_groups_excluded": len(conflict_groups),
            "eligible_rows_after_conflict_exclusion": len(eligible),
            "positive_and_conflict_review_queue_rows": len(review_rows),
            "negative_spotcheck_rows": len(spotcheck),
        },
        "pii_redactions": dict(pii_totals),
        "pii_residuals_outside_urls": dict(residual_pii),
        "splits": split_report,
        "cross_split_group_leaks": cross_split,
        "human_review_required": True,
        "training_asset_replaced": False,
    }
    (output_dir / "dataset_audit.json").write_text(
        json.dumps(report, ensure_ascii=False, indent=2), encoding="utf-8"
    )
    (output_dir / "SOURCE_ATTRIBUTION.txt").write_text(
        f"Source: {SOURCE_URL}\nLicense: {SOURCE_LICENSE}\n"
        "Source labels retained. Label 1 means spam/scam, not necessarily fraud.\n",
        encoding="utf-8"
    )
    return report

def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output-dir", type=Path, default=Path("processed_real_sms_v3"))
    parser.add_argument("--seed", type=int, default=DEFAULT_SEED)
    parser.add_argument("--jaccard", type=float, default=DEFAULT_JACCARD)
    args = parser.parse_args()
    report = prepare(args.input, args.output_dir, args.seed, args.jaccard)
    print(json.dumps(report, ensure_ascii=False, indent=2))
    print("Đã tạo dữ liệu ứng viên; chưa phê duyệt nhãn và chưa thay mô hình đang dùng.")

if __name__ == "__main__":
    main()
