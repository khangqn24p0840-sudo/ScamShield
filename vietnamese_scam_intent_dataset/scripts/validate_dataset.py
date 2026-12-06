import json
import sys
from collections import Counter
from pathlib import Path

INTENTS = {
    "DIRECT_REQUEST", "INDIRECT_REQUEST", "REPORTING",
    "SAFETY_ADVICE", "QUESTION", "NEUTRAL", "FRAGMENT_CONTEXT",
}
TARGET_ACTIONS = {
    "OTP", "TRANSFER_MONEY", "PASSWORD", "IDENTITY",
    "INSTALL_APP", "CLICK_LINK", "SHARE_SCREEN", "NONE", "OTHER",
}
CONVERSATION_LABELS = {
    "MULTI_TURN_ESCALATION", "SINGLE_DIRECT_REQUEST", "REPORT_ONLY",
    "SAFETY_DISCUSSION", "NORMAL_CONVERSATION", "INSUFFICIENT_CONTEXT",
}
CONVERSATION_RISKS = {"SCAM_LIKELY", "BENIGN", "UNCERTAIN"}
REQUIRED_MSG_KEYS = {
    "turn_id", "time_seconds", "speaker", "text", "intent",
    "target_action", "contains_quote", "trust_building",
    "secrecy", "pressure", "blocks_verification",
}


def validate_jsonl(path: Path):
    errors = []
    rows = []
    with open(path, "r", encoding="utf-8") as f:
        for line_no, line in enumerate(f, start=1):
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
            except json.JSONDecodeError as e:
                errors.append(f"{path.name}:{line_no} invalid JSON: {e}")
                continue
            rows.append(obj)

            for key in ("conversation_id", "messages", "conversation_label", "conversation_risk"):
                if key not in obj:
                    errors.append(f"{path.name}:{line_no} missing {key}")

            if obj.get("conversation_label") not in CONVERSATION_LABELS:
                errors.append(f"{path.name}:{line_no} invalid conversation_label: {obj.get('conversation_label')}")
            if obj.get("conversation_risk") not in CONVERSATION_RISKS:
                errors.append(f"{path.name}:{line_no} invalid conversation_risk: {obj.get('conversation_risk')}")

            msgs = obj.get("messages", [])
            if len(msgs) < 2:
                errors.append(f"{path.name}:{line_no} fewer than 2 messages")

            prev_t = -1
            for expected_turn, m in enumerate(msgs, start=1):
                missing = REQUIRED_MSG_KEYS - set(m.keys())
                if missing:
                    errors.append(f"{path.name}:{line_no} turn {expected_turn} missing {missing}")
                if m.get("turn_id") != expected_turn:
                    errors.append(f"{path.name}:{line_no} turn_id mismatch: {m.get('turn_id')} != {expected_turn}")
                if m.get("time_seconds", -1) < prev_t:
                    errors.append(f"{path.name}:{line_no} non-monotonic time_seconds")
                prev_t = m.get("time_seconds", 0)
                if m.get("intent") not in INTENTS:
                    errors.append(f"{path.name}:{line_no} invalid intent: {m.get('intent')}")
                if m.get("target_action") not in TARGET_ACTIONS:
                    errors.append(f"{path.name}:{line_no} invalid target_action: {m.get('target_action')}")
                if not isinstance(m.get("text"), str) or not m["text"].strip():
                    errors.append(f"{path.name}:{line_no} empty text")

    return rows, errors


def main():
    base = Path(__file__).resolve().parent.parent
    files = [
        base / "full_dataset.jsonl",
        base / "splits" / "train.jsonl",
        base / "splits" / "val.jsonl",
        base / "splits" / "test.jsonl",
    ]
    all_errors = []
    for p in files:
        rows, errs = validate_jsonl(p)
        all_errors.extend(errs)
        print(f"Checked {p.name}: {len(rows)} conversations, {len(errs)} errors.")

    full_rows, _ = validate_jsonl(base / "full_dataset.jsonl")
    intent_counts = Counter(m["intent"] for c in full_rows for m in c["messages"])
    low_intents = {k: v for k, v in intent_counts.items() if v < 300}
    if low_intents:
        all_errors.append(f"Intent classes below 300 samples: {low_intents}")

    # Check zero overlap across train/val/test conversation_ids
    split_ids = {}
    for name in ("train", "val", "test"):
        r, _ = validate_jsonl(base / "splits" / f"{name}.jsonl")
        split_ids[name] = {c["conversation_id"] for c in r}
    if (split_ids["train"] & split_ids["val"]) or (split_ids["train"] & split_ids["test"]) or (split_ids["val"] & split_ids["test"]):
        all_errors.append("Data leakage detected between train/val/test splits!")

    if all_errors:
        print("VALIDATION FAILED:")
        for e in all_errors[:20]:
            print(" -", e)
        sys.exit(1)
    print("VALIDATION PASSED: 100% schema compliant, >=300 samples/intent, zero split leakage.")


if __name__ == "__main__":
    main()
