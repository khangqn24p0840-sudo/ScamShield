#!/usr/bin/env python3
"""Run multi-task ScamShield PhoBERT inference on one conversation JSON file."""

from __future__ import annotations

import argparse
import json
from pathlib import Path

import torch
from transformers import AutoTokenizer

from .data import ConversationCollator, VnCoreNLPWordSegmenter, prepare_examples
from .labels import (
    CONVERSATION_LABELS,
    CONVERSATION_RISKS,
    MESSAGE_FLAGS,
    MESSAGE_INTENTS,
    TARGET_ACTIONS,
)
from .model import PhoBERTConversationMultiTask


def parse_args():
    parser = argparse.ArgumentParser()
    parser.add_argument("--model-dir", type=Path, required=True)
    parser.add_argument("--input-json", type=Path, required=True)
    parser.add_argument(
        "--segmenter-dir",
        type=Path,
        default=Path("~/.cache/scamshield/vncorenlp"),
    )
    parser.add_argument("--device", default="auto", choices=("auto", "cpu", "cuda"))
    return parser.parse_args()


def main() -> int:
    args = parse_args()
    model_dir = args.model_dir.resolve()
    with (model_dir / "model_config.json").open("r", encoding="utf-8") as handle:
        config = json.load(handle)
    with args.input_json.open("r", encoding="utf-8") as handle:
        conversation = json.load(handle)

    if isinstance(conversation, list):
        messages = conversation
        conversation = {
            "conversation_id": "inference",
            "messages": messages,
            "conversation_label": "INSUFFICIENT_CONTEXT",
            "conversation_risk": "UNCERTAIN",
        }
    if not isinstance(conversation, dict) or not isinstance(
        conversation.get("messages"), list
    ):
        raise ValueError("Input JSON must be a conversation object or a list of messages.")

    device_name = args.device
    if device_name == "auto":
        device_name = "cuda" if torch.cuda.is_available() else "cpu"
    if device_name == "cuda" and not torch.cuda.is_available():
        raise RuntimeError("CUDA was requested but no CUDA device is available.")
    device = torch.device(device_name)

    tokenizer = AutoTokenizer.from_pretrained(model_dir, use_fast=False)
    segmenter_dir = args.segmenter_dir.expanduser()
    segmenter = VnCoreNLPWordSegmenter(segmenter_dir)

    # Dummy conversation-level labels are used only to satisfy the shared input pipeline.
    inference_conversation = {
        "conversation_id": str(conversation.get("conversation_id", "inference")),
        "messages": [],
        "conversation_label": "INSUFFICIENT_CONTEXT",
        "conversation_risk": "UNCERTAIN",
    }
    for index, item in enumerate(conversation["messages"], start=1):
        if isinstance(item, str):
            item = {"text": item, "speaker": "CONTACT", "time_seconds": index}
        inference_conversation["messages"].append(
            {
                "turn_id": item.get("turn_id", index),
                "time_seconds": item.get("time_seconds", index),
                "speaker": item.get("speaker", "CONTACT"),
                "text": item.get("text", ""),
                "intent": "NEUTRAL",
                "target_action": "NONE",
                "contains_quote": False,
                "trust_building": False,
                "secrecy": False,
                "pressure": False,
                "blocks_verification": False,
            }
        )
    if not inference_conversation["messages"]:
        raise ValueError("At least one message is required.")

    examples = prepare_examples(
        [inference_conversation],
        tokenizer=tokenizer,
        segmenter=segmenter,
        max_length=int(config["max_length"]),
        max_messages=int(config["max_messages"]),
    )
    collator = ConversationCollator(tokenizer.pad_token_id)
    batch = collator(examples)
    batch = {key: value.to(device) for key, value in batch.items()}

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
    state = torch.load(
        model_dir / "best_model.pt",
        map_location=device,
        weights_only=True,
    )
    model.load_state_dict(state)
    model.to(device)
    model.eval()

    with torch.no_grad():
        outputs = model(
            input_ids=batch["input_ids"],
            attention_mask=batch["attention_mask"],
            message_mask=batch["message_mask"],
            speaker_ids=batch["speaker_ids"],
            gap_buckets=batch["gap_buckets"],
        )

    message_predictions = []
    intent_probabilities = torch.softmax(outputs["intent_logits"][0], dim=-1)
    action_probabilities = torch.softmax(outputs["action_logits"][0], dim=-1)
    flag_probabilities = torch.sigmoid(outputs["flags_logits"][0])
    for index, message in enumerate(inference_conversation["messages"]):
        intent_id = int(intent_probabilities[index].argmax().item())
        action_id = int(action_probabilities[index].argmax().item())
        message_predictions.append(
            {
                "turn_id": message["turn_id"],
                "speaker": message["speaker"],
                "text": message["text"],
                "intent": MESSAGE_INTENTS[intent_id],
                "intent_confidence": float(intent_probabilities[index, intent_id].item()),
                "target_action": TARGET_ACTIONS[action_id],
                "target_action_confidence": float(
                    action_probabilities[index, action_id].item()
                ),
                "flags": {
                    name: bool(flag_probabilities[index, flag_index].item() >= 0.5)
                    for flag_index, name in enumerate(MESSAGE_FLAGS)
                },
                "flag_probabilities": {
                    name: float(flag_probabilities[index, flag_index].item())
                    for flag_index, name in enumerate(MESSAGE_FLAGS)
                },
            }
        )

    label_probabilities = torch.softmax(
        outputs["conversation_label_logits"][0], dim=-1
    )
    risk_probabilities = torch.softmax(
        outputs["conversation_risk_logits"][0], dim=-1
    )
    label_id = int(label_probabilities.argmax().item())
    risk_id = int(risk_probabilities.argmax().item())

    result = {
        "conversation_id": conversation.get("conversation_id", "inference"),
        "conversation_label": CONVERSATION_LABELS[label_id],
        "conversation_label_confidence": float(label_probabilities[label_id].item()),
        "conversation_risk": CONVERSATION_RISKS[risk_id],
        "conversation_risk_confidence": float(risk_probabilities[risk_id].item()),
        "message_predictions": message_predictions,
        "model": config["model_id"],
        "note": (
            "Model outputs are predictions, not proof. Confirm suspicious requests "
            "through a separate trusted channel."
        ),
    }
    print(json.dumps(result, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
