#!/usr/bin/env python3
"""Evaluate a saved PhoBERT multi-task checkpoint on a JSONL split."""

from __future__ import annotations

import argparse
import json
from pathlib import Path

import torch
from torch.utils.data import DataLoader
from transformers import AutoTokenizer

from .data import (
    ConversationCollator,
    ConversationDataset,
    VnCoreNLPWordSegmenter,
    load_jsonl,
    prepare_examples,
)
from .model import PhoBERTConversationMultiTask
from .train import evaluate


def parse_args() -> argparse.Namespace:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--model-dir", type=Path, required=True)
    parser.add_argument("--input-jsonl", type=Path, required=True)
    parser.add_argument(
        "--segmenter-dir",
        type=Path,
        default=Path("~/.cache/scamshield/vncorenlp"),
    )
    parser.add_argument("--batch-size", type=int, default=2)
    parser.add_argument("--device", choices=("auto", "cpu", "cuda"), default="auto")
    parser.add_argument("--output-json", type=Path, default=None)
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    model_dir = args.model_dir.expanduser().resolve()
    input_path = args.input_jsonl.expanduser().resolve()
    if args.batch_size < 1:
        raise ValueError("--batch-size must be positive")

    config_path = model_dir / "model_config.json"
    weights_path = model_dir / "best_model.pt"
    if not config_path.is_file() or not weights_path.is_file():
        raise FileNotFoundError(
            "Model directory must contain model_config.json and best_model.pt: "
            + str(model_dir)
        )
    with config_path.open("r", encoding="utf-8") as handle:
        config = json.load(handle)

    device_name = args.device
    if device_name == "auto":
        device_name = "cuda" if torch.cuda.is_available() else "cpu"
    if device_name == "cuda" and not torch.cuda.is_available():
        raise RuntimeError("CUDA was requested but no CUDA device is available.")
    device = torch.device(device_name)

    conversations = load_jsonl(input_path)
    if not conversations:
        raise ValueError("Evaluation JSONL is empty: " + str(input_path))

    tokenizer = AutoTokenizer.from_pretrained(model_dir, use_fast=False)
    segmenter_dir = args.segmenter_dir.expanduser().resolve()
    segmenter = VnCoreNLPWordSegmenter(segmenter_dir)
    examples = prepare_examples(
        conversations,
        tokenizer=tokenizer,
        segmenter=segmenter,
        max_length=int(config["max_length"]),
        max_messages=int(config["max_messages"]),
    )
    loader = DataLoader(
        ConversationDataset(examples),
        batch_size=args.batch_size,
        shuffle=False,
        num_workers=0,
        collate_fn=ConversationCollator(tokenizer.pad_token_id),
        pin_memory=(device.type == "cuda"),
    )

    model = PhoBERTConversationMultiTask(
        model_name=config["model_id"],
        max_messages=int(config["max_messages"]),
        pretrained=False,
        config_source=str(model_dir),
        dropout=float(config.get("dropout", 0.1)),
        context_layers=int(config.get("context_layers", 2)),
        context_heads=int(config.get("context_heads", 8)),
        flag_head_mode=config.get("flag_head_mode", "contextual"),
    )
    state = torch.load(weights_path, map_location=device, weights_only=True)
    model.load_state_dict(state)
    model.to(device)

    metrics = evaluate(model, loader, device)
    report = {
        "model_dir": str(model_dir),
        "input_jsonl": str(input_path),
        "conversation_count": len(conversations),
        "device": str(device),
        "metrics": metrics,
    }
    rendered = json.dumps(report, ensure_ascii=False, indent=2)
    print(rendered)
    if args.output_json:
        output_path = args.output_json.expanduser().resolve()
        output_path.parent.mkdir(parents=True, exist_ok=True)
        output_path.write_text(rendered + "\n", encoding="utf-8")
        print("Saved evaluation report to:", output_path)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
