#!/usr/bin/env python3
"""Build or validate leakage-reduced ScamShield conversation data (stdlib only)."""
from __future__ import annotations

import argparse
import csv
import json
import math
import re
import unicodedata
from collections import Counter, defaultdict
from pathlib import Path

LABELS = {
    "MULTI_TURN_ESCALATION", "SINGLE_DIRECT_REQUEST", "REPORT_ONLY",
    "SAFETY_DISCUSSION", "NORMAL_CONVERSATION", "INSUFFICIENT_CONTEXT",
}
RISKS = {"SCAM_LIKELY", "BENIGN", "UNCERTAIN"}
INTENTS = {
    "DIRECT_REQUEST", "INDIRECT_REQUEST", "REPORTING", "SAFETY_ADVICE",
    "QUESTION", "NEUTRAL", "FRAGMENT_CONTEXT",
}
ACTIONS = {
    "OTP", "TRANSFER_MONEY", "PASSWORD", "IDENTITY", "INSTALL_APP",
    "CLICK_LINK", "SHARE_SCREEN", "NONE", "OTHER",
}
MESSAGE_FIELDS = [
    "conversation_id", "turn_id", "time_seconds", "speaker", "text",
    "intent", "target_action", "contains_quote", "trust_building",
    "secrecy", "pressure", "blocks_verification",
    "conversation_label", "conversation_risk",
]
MASK32 = 0xFFFFFFFF


def normalize_tokens(text: str) -> list[str]:
    value = unicodedata.normalize("NFD", str(text).casefold())
    value = "".join(ch for ch in value if unicodedata.category(ch) != "Mn")
    value = value.replace("đ", "d")
    value = re.sub(r"https?://\S+|www\.\S+", " urltoken ", value)
    value = re.sub(
        r"\b[\w.-]+\.(?:com|vn|net|org|top|xyz|cc|click|info|app)\b",
        " urltoken ", value,
    )
    value = re.sub(r"\d+(?:[.,]\d+)?", " numtoken ", value)
    return re.findall(r"[a-z0-9]+", value)


def load_jsonl(path: Path) -> list[dict]:
    rows = []
    with path.open("r", encoding="utf-8") as handle:
        for line_no, line in enumerate(handle, start=1):
            if not line.strip():
                continue
            try:
                rows.append(json.loads(line))
            except json.JSONDecodeError as exc:
                raise ValueError(f"{path}:{line_no}: invalid JSON: {exc}") from exc
    return rows


def validate_conversations(conversations: list[dict]) -> None:
    seen = set()
    for conv in conversations:
        cid = str(conv.get("conversation_id", ""))
        if not cid or cid in seen:
            raise ValueError(f"Missing or duplicate conversation_id: {cid!r}")
        seen.add(cid)
        if conv.get("conversation_label") not in LABELS:
            raise ValueError(f"{cid}: invalid conversation_label")
        if conv.get("conversation_risk") not in RISKS:
            raise ValueError(f"{cid}: invalid conversation_risk")
        messages = conv.get("messages")
        if not isinstance(messages, list) or len(messages) < 2:
            raise ValueError(f"{cid}: expected at least two messages")
        previous_time = -1
        for turn, msg in enumerate(messages, start=1):
            required = {
                "turn_id", "time_seconds", "speaker", "text", "intent",
                "target_action", "contains_quote", "trust_building",
                "secrecy", "pressure", "blocks_verification",
            }
            missing = required - set(msg)
            if missing:
                raise ValueError(f"{cid}/{turn}: missing {sorted(missing)}")
            if msg["turn_id"] != turn:
                raise ValueError(f"{cid}: non-contiguous turn_id at {turn}")
            if not isinstance(msg["time_seconds"], (int, float)) or msg["time_seconds"] < previous_time:
                raise ValueError(f"{cid}: invalid/non-monotonic time_seconds")
            previous_time = msg["time_seconds"]
            if msg["intent"] not in INTENTS or msg["target_action"] not in ACTIONS:
                raise ValueError(f"{cid}/{turn}: invalid intent or target_action")
            if not isinstance(msg["text"], str) or not msg["text"].strip():
                raise ValueError(f"{cid}/{turn}: empty text")
            for flag in ("contains_quote", "trust_building", "secrecy", "pressure", "blocks_verification"):
                if not isinstance(msg[flag], bool):
                    raise ValueError(f"{cid}/{turn}: {flag} must be boolean")


def make_shingles(conv: dict) -> set[str]:
    result = set()
    for msg in conv["messages"]:
        tokens = normalize_tokens(msg["text"])
        for i in range(len(tokens) - 2):
            result.add(" ".join(tokens[i:i + 3]))
    return result


def find_template_groups(conversations: list[dict]):
    """Group conversations with Jaccard >= .90 and at least 5 shared 3-grams."""
    shingles = [make_shingles(conv) for conv in conversations]
    inverted = defaultdict(list)
    for i, values in enumerate(shingles):
        for value in values:
            inverted[value].append(i)

    parent = list(range(len(conversations)))

    def find(i):
        while parent[i] != i:
            parent[i] = parent[parent[i]]
            i = parent[i]
        return i

    pair_links = 0
    conflicts = []
    for i, values in enumerate(shingles):
        candidates = set()
        for value in values:
            candidates.update(j for j in inverted[value] if j > i)
        for j in sorted(candidates):
            other = shingles[j]
            shared = len(values & other)
            if shared < 5:
                continue
            union = len(values) + len(other) - shared
            similarity = shared / union if union else 0.0
            if similarity < 0.90:
                continue
            left, right = conversations[i], conversations[j]
            if (
                left["conversation_label"] != right["conversation_label"]
                or left["conversation_risk"] != right["conversation_risk"]
            ):
                conflicts.append((left["conversation_id"], right["conversation_id"], similarity))
                continue
            pair_links += 1
            a, b = find(i), find(j)
            if a != b:
                parent[b] = a

    if conflicts:
        raise ValueError(
            "Near-duplicate conversations have conflicting labels/risks: "
            + repr(conflicts[:20])
        )

    by_root = defaultdict(list)
    for index in range(len(conversations)):
        by_root[find(index)].append(index)
    members_list = list(by_root.values())
    members_list.sort(key=lambda indices: str(conversations[indices[0]]["conversation_id"]))

    groups = []
    for number, indices in enumerate(members_list, start=1):
        members = [conversations[i] for i in indices]
        groups.append({
            "group_id": f"TG{number:04d}",
            "indices": indices,
            "members": members,
            "label": members[0]["conversation_label"],
            "risk": members[0]["conversation_risk"],
        })
    return groups, pair_links


def mulberry32(seed: int):
    state = seed & MASK32

    def next_value():
        nonlocal state
        state = (state + 0x6D2B79F5) & MASK32
        value = state
        value = ((value ^ (value >> 15)) * (value | 1)) & MASK32
        value ^= (value + (((value ^ (value >> 7)) * (value | 61)) & MASK32)) & MASK32
        value &= MASK32
        return ((value ^ (value >> 14)) & MASK32) / 4294967296.0

    return next_value


def shuffle(values: list, rand):
    values = list(values)
    for i in range(len(values) - 1, 0, -1):
        j = int(rand() * (i + 1))
        values[i], values[j] = values[j], values[i]
    return values


def split_groups(class_groups: list[dict], seed: int) -> dict[str, str]:
    total = sum(len(group["members"]) for group in class_groups)
    n = len(class_groups)
    n_val = max(3, math.floor(n * 0.10 + 0.5))
    n_test = n_val
    n_train = n - n_val - n_test
    if n_train < 1:
        raise ValueError("Not enough independent groups to create three splits")

    rand = mulberry32(seed)
    by_id = {group["group_id"]: group for group in class_groups}

    def cost(counts):
        return (
            (counts["train"] / total - 0.8) ** 2
            + (counts["val"] / total - 0.1) ** 2
            + (counts["test"] / total - 0.1) ** 2
        )

    best_assignment = None
    best_cost = float("inf")
    for _ in range(18):
        order = shuffle(class_groups, rand)
        labels = shuffle(
            ["train"] * n_train + ["val"] * n_val + ["test"] * n_test,
            rand,
        )
        assignment = {group["group_id"]: labels[i] for i, group in enumerate(order)}
        counts = {"train": 0, "val": 0, "test": 0}
        for group_id, split in assignment.items():
            counts[split] += len(by_id[group_id]["members"])

        for _step in range(300):
            best_improvement = 1e-12
            best_swap = None
            entries = list(assignment.items())
            for i in range(len(entries)):
                for j in range(i + 1, len(entries)):
                    group_a, split_a = entries[i]
                    group_b, split_b = entries[j]
                    if split_a == split_b:
                        continue
                    size_a = len(by_id[group_a]["members"])
                    size_b = len(by_id[group_b]["members"])
                    next_counts = dict(counts)
                    next_counts[split_a] += size_b - size_a
                    next_counts[split_b] += size_a - size_b
                    improvement = cost(counts) - cost(next_counts)
                    if improvement > best_improvement:
                        best_improvement = improvement
                        best_swap = (group_a, split_a, group_b, split_b, next_counts)
            if best_swap is None:
                break
            group_a, split_a, group_b, split_b, counts = best_swap
            assignment[group_a] = split_b
            assignment[group_b] = split_a

        final_cost = cost(counts)
        if final_cost < best_cost:
            best_cost = final_cost
            best_assignment = dict(assignment)
    return best_assignment


def csv_to_text(headers: list[str], rows: list[dict]) -> str:
    from io import StringIO
    output = StringIO(newline="")
    writer = csv.DictWriter(output, fieldnames=headers, lineterminator="\n")
    writer.writeheader()
    for row in rows:
        converted = {
            key: str(value).lower() if isinstance(value, bool) else value
            for key, value in row.items()
        }
        writer.writerow(converted)
    return output.getvalue()


def flatten(conversations: list[dict]) -> list[dict]:
    rows = []
    for conv in conversations:
        for msg in conv["messages"]:
            rows.append({
                "conversation_id": conv["conversation_id"],
                **msg,
                "conversation_label": conv["conversation_label"],
                "conversation_risk": conv["conversation_risk"],
            })
    return rows


def build_outputs(repo_root: Path) -> dict[str, str]:
    source_root = repo_root / "vietnamese_scam_intent_dataset"
    conversations = load_jsonl(source_root / "full_dataset.jsonl")
    validate_conversations(conversations)
    if len(conversations) != 795 or sum(len(c["messages"]) for c in conversations) != 5112:
        raise ValueError("Unexpected full conversation corpus size")

    old_split = {}
    for split in ("train", "val", "test"):
        for conv in load_jsonl(source_root / "splits" / f"{split}.jsonl"):
            cid = conv["conversation_id"]
            if cid in old_split:
                raise ValueError(f"Conversation appears in multiple original splits: {cid}")
            old_split[cid] = split
    if set(old_split) != {c["conversation_id"] for c in conversations}:
        raise ValueError("Original splits do not cover the full corpus exactly once")

    groups, pair_links = find_template_groups(conversations)
    assignments = {}
    class_stats = {}
    for label in sorted({group["label"] for group in groups}):
        class_groups = [group for group in groups if group["label"] == label]
        assigned = split_groups(class_groups, seed=42 + len(label))
        assignments.update(assigned)
        counts = Counter(assigned.values())
        class_stats[label] = {
            "groups": len(class_groups),
            "conversations": sum(len(g["members"]) for g in class_groups),
            "split_counts": {key: int(counts.get(key, 0)) for key in ("train", "val", "test")},
        }

    split_data = {"train": [], "val": [], "test": []}
    manifest = []
    for group in groups:
        split = assignments[group["group_id"]]
        for conv in group["members"]:
            split_data[split].append(conv)
            manifest.append({
                "conversation_id": conv["conversation_id"],
                "template_group_id": group["group_id"],
                "conversation_label": group["label"],
                "conversation_risk": group["risk"],
                "original_split": old_split[conv["conversation_id"]],
                "cleaned_split": split,
                "template_group_size": len(group["members"]),
                "grouping_method": "within-message 3-token-shingle Jaccard >= 0.90; min 5 shared shingles",
            })
    for split in split_data:
        split_data[split].sort(key=lambda c: str(c["conversation_id"]))

    groups_per_split = defaultdict(set)
    for row in manifest:
        groups_per_split[row["cleaned_split"]].add(row["template_group_id"])
    if (
        groups_per_split["train"] & groups_per_split["val"]
        or groups_per_split["train"] & groups_per_split["test"]
        or groups_per_split["val"] & groups_per_split["test"]
    ):
        raise AssertionError("A near-duplicate template group crosses clean splits")

    outputs = {}
    split_stats = {}
    for split, convs in split_data.items():
        label_counts = Counter(c["conversation_label"] for c in convs)
        risk_counts = Counter(c["conversation_risk"] for c in convs)
        split_stats[split] = {
            "conversations": len(convs),
            "messages": sum(len(c["messages"]) for c in convs),
            "template_groups": len(groups_per_split[split]),
            "conversation_label_counts": dict(label_counts),
            "conversation_risk_counts": dict(risk_counts),
        }
        compact_jsonl = "".join(
            json.dumps(c, ensure_ascii=False, separators=(",", ":")) + "\n"
            for c in convs
        )
        base = f"vietnamese_scam_intent_dataset/cleaned/splits/{split}"
        outputs[base + ".jsonl"] = compact_jsonl
        outputs[base + ".csv"] = csv_to_text(MESSAGE_FIELDS, flatten(convs))

    size_counts = Counter(len(group["members"]) for group in groups)
    report = {
        "title": "ScamShield conversation dataset cleaning and grouped split",
        "source": {
            "path": "vietnamese_scam_intent_dataset/full_dataset.jsonl",
            "conversations": len(conversations),
            "messages": sum(len(c["messages"]) for c in conversations),
            "provenance": (
                "A matching generate_dataset.py exists in the repository. "
                "Treat this corpus as synthetic/template-generated, not verified real-world collected conversations."
            ),
        },
        "method": {
            "normalization": (
                "lowercase/casefold, strip Vietnamese diacritics, convert đ to d, "
                "replace URLs/domains/numbers with placeholders"
            ),
            "similarity": "Jaccard over within-message 3-token shingles",
            "threshold": 0.9,
            "minimum_shared_shingles": 5,
            "grouping": (
                "Near-duplicate conversations are grouped only when conversation_label and conversation_risk agree; "
                "all conversations are retained and each group stays in one split."
            ),
            "split": "Stratified by conversation_label at template-group level; fixed seed; target 80/10/10.",
        },
        "audit": {
            "near_duplicate_pair_links": pair_links,
            "conflicting_near_duplicate_pairs": 0,
            "template_groups": len(groups),
            "repeated_template_groups": sum(len(g["members"]) > 1 for g in groups),
            "conversations_in_repeated_template_groups": sum(
                len(g["members"]) for g in groups if len(g["members"]) > 1
            ),
            "largest_template_group": max(len(g["members"]) for g in groups),
            "template_group_size_distribution": {
                str(k): int(v) for k, v in sorted(size_counts.items())
            },
            "original_groups_spanning_multiple_splits": sum(
                len({old_split[c["conversation_id"]] for c in group["members"]}) > 1
                for group in groups
            ),
            "conversations_removed": 0,
            "cross_split_group_leakage_after_cleaning": 0,
        },
        "split_stats": split_stats,
        "per_class_template_groups": class_stats,
        "limitations": [
            "Grouping is a text-based near-duplicate heuristic; review template_groups.csv.",
            "Report independent template-group support alongside conversation counts.",
            "This generated corpus does not replace verified real-world collected conversations.",
            "These files prepare data; they do not train PhoBERT.",
        ],
    }
    outputs["vietnamese_scam_intent_dataset/cleaned/template_groups.csv"] = csv_to_text(
        [
            "conversation_id", "template_group_id", "conversation_label",
            "conversation_risk", "original_split", "cleaned_split",
            "template_group_size", "grouping_method",
        ],
        sorted(manifest, key=lambda row: row["conversation_id"]),
    )
    outputs["vietnamese_scam_intent_dataset/cleaned/cleaning_report.json"] = (
        json.dumps(report, ensure_ascii=False, indent=2) + "\n"
    )

    # Keep the separate 120-row single-message binary set outside the conversation task.
    binary_source = repo_root / "ml" / "user_collected_sms" / "source_utf8_snapshot.csv"
    with binary_source.open("r", encoding="utf-8-sig", newline="") as handle:
        binary_rows = list(csv.DictReader(handle))
    candidates, review = [], []
    label_counts, source_counts = Counter(), Counter()
    seen = {}
    for source_row, row in enumerate(binary_rows, start=2):
        content = " ".join((row.get("content") or "").split())
        label = (row.get("label") or "").strip()
        source = (row.get("nguon") or "").strip()
        if not content or label not in {"0", "1"}:
            raise ValueError(f"Invalid binary SMS row at source line {source_row}")
        label_counts[label] += 1
        source_counts[source] += 1
        key = " ".join(normalize_tokens(content))
        if key in seen and seen[key] != label:
            raise ValueError(f"Conflicting binary labels at source line {source_row}")
        seen[key] = label
        if re.search(r"[A-Za-zÀ-ỹ]\?[A-Za-zÀ-ỹ]", content):
            review.append({
                "source_row": source_row, "content": content, "label": label,
                "nguon": source,
                "review_reason": (
                    "Possible lossy encoding: '?' occurs inside a word; "
                    "do not guess the missing Vietnamese character."
                ),
            })
        else:
            candidates.append({"content": content, "label": label, "nguon": source})

    outputs["ml/user_collected_sms/clean_candidates.csv"] = csv_to_text(
        ["content", "label", "nguon"], candidates
    )
    outputs["ml/user_collected_sms/encoding_review_required.csv"] = csv_to_text(
        ["source_row", "content", "label", "nguon", "review_reason"], review
    )
    binary_report = {
        "source_file": "ml/du_lieu_mau.csv",
        "total_rows": len(binary_rows),
        "label_counts": dict(label_counts),
        "source_field_counts": dict(source_counts),
        "candidate_rows_after_whitespace_cleanup": len(candidates),
        "rows_flagged_for_encoding_review": len(review),
        "encoding_rule": (
            "Flag rows where ASCII '?' occurs between letters; preserve raw text for human correction "
            "and do not auto-reconstruct."
        ),
        "provenance_note": (
            "The source field is 'khang'. The repository alone does not verify that each row is an authentic "
            "received SMS. Keep this binary single-message set separate from multi-turn conversations."
        ),
    }
    outputs["ml/user_collected_sms/audit_report.json"] = (
        json.dumps(binary_report, ensure_ascii=False, indent=2) + "\n"
    )
    return outputs


def equivalent_file(path: Path, expected: str) -> bool:
    actual = path.read_text(encoding="utf-8")
    if path.name == "cleaning_report.json":
        left, right = json.loads(actual), json.loads(expected)
        # Verify scientific/data-critical fields, not prose wording in report notes.
        return (
            left["source"]["conversations"] == right["source"]["conversations"]
            and left["source"]["messages"] == right["source"]["messages"]
            and left["audit"]["template_groups"] == right["audit"]["template_groups"]
            and left["audit"]["conversations_removed"] == right["audit"]["conversations_removed"]
            and left["audit"]["cross_split_group_leakage_after_cleaning"]
                == right["audit"]["cross_split_group_leakage_after_cleaning"] == 0
            and left["split_stats"] == right["split_stats"]
            and left["per_class_template_groups"] == right["per_class_template_groups"]
        )
    if path.name == "audit_report.json":
        left, right = json.loads(actual), json.loads(expected)
        keys = (
            "total_rows", "label_counts", "source_field_counts",
            "candidate_rows_after_whitespace_cleanup", "rows_flagged_for_encoding_review",
        )
        return all(left.get(key) == right.get(key) for key in keys)
    if path.suffix == ".json":
        return json.loads(actual) == json.loads(expected)
    if path.suffix == ".jsonl":
        left = [json.loads(line) for line in actual.splitlines() if line.strip()]
        right = [json.loads(line) for line in expected.splitlines() if line.strip()]
        return left == right
    if path.suffix == ".csv":
        import io
        with path.open("r", encoding="utf-8-sig", newline="") as handle:
            left = list(csv.DictReader(handle))
        right = list(csv.DictReader(io.StringIO(expected, newline="")))
        if path.name == "encoding_review_required.csv":
            # Compare source rows, raw text and labels; the reason is explanatory metadata.
            keys = ("source_row", "content", "label", "nguon")
            return len(left) == len(right) and all(
                all(a.get(key) == b.get(key) for key in keys)
                for a, b in zip(left, right)
            )
        return left == right
    return actual == expected


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[1])
    parser.add_argument("--check", action="store_true")
    args = parser.parse_args()
    outputs = build_outputs(args.repo_root)
    mismatches = []
    for relative, content in outputs.items():
        target = args.repo_root / relative
        if args.check:
            if not target.exists() or not equivalent_file(target, content):
                mismatches.append(relative)
        else:
            target.parent.mkdir(parents=True, exist_ok=True)
            target.write_text(content, encoding="utf-8", newline="\n")
    if args.check and mismatches:
        raise SystemExit("Cleaned outputs do not match the deterministic audit: " + ", ".join(mismatches))
    print(json.dumps({
        "mode": "check" if args.check else "write",
        "files_verified_or_written": len(outputs),
        "conversation_groups": json.loads(
            (args.repo_root / "vietnamese_scam_intent_dataset/cleaned/cleaning_report.json").read_text(encoding="utf-8")
        )["audit"]["template_groups"] if args.check else "see cleaning_report.json",
    }, ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
