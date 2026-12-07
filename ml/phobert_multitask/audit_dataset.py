#!/usr/bin/env python3
"""Run the conversation-label/risk shortcut audit on cleaned JSONL splits."""

from __future__ import annotations

import argparse
import json
from pathlib import Path

from .audit import audit_split_directory


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument(
        "--data-dir",
        type=Path,
        default=Path("vietnamese_scam_intent_dataset/cleaned/splits"),
        help="Directory containing train.jsonl, val.jsonl and test.jsonl.",
    )
    parser.add_argument("--repo-root", type=Path, default=Path(__file__).resolve().parents[2])
    parser.add_argument("--output", type=Path, default=None)
    args = parser.parse_args()

    data_dir = args.data_dir
    if not data_dir.is_absolute():
        data_dir = args.repo_root.resolve() / data_dir

    report = audit_split_directory(data_dir)
    rendered = json.dumps(report, ensure_ascii=False, indent=2)
    print(rendered)

    if args.output:
        output = args.output
        if not output.is_absolute():
            output = args.repo_root.resolve() / output
        output.parent.mkdir(parents=True, exist_ok=True)
        output.write_text(rendered + "\n", encoding="utf-8")
        print(f"Audit report saved to: {output}")

    return 0


if __name__ == "__main__":
    raise SystemExit(main())
