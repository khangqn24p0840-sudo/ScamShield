"""Dataset preparation and batching for conversation-level PhoBERT fine-tuning."""

from __future__ import annotations

import json
import math
from pathlib import Path
from typing import Any

import torch
from torch.utils.data import Dataset

from .labels import (
    CONVERSATION_LABELS,
    CONVERSATION_RISKS,
    MESSAGE_FLAGS,
    MESSAGE_INTENTS,
    SPEAKER_TO_ID,
    TARGET_ACTIONS,
)


def load_jsonl(path: Path) -> list[dict[str, Any]]:
    if not path.is_file():
        raise FileNotFoundError(f"Missing dataset file: {path}")
    rows: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, start=1):
            if not line.strip():
                continue
            try:
                value = json.loads(line)
            except json.JSONDecodeError as exc:
                raise ValueError(f"Invalid JSON at {path}:{line_number}: {exc}") from exc
            if not isinstance(value, dict):
                raise ValueError(f"Expected an object at {path}:{line_number}")
            rows.append(value)
    return rows


class VnCoreNLPWordSegmenter:
    """Use the RDRSegmenter recommended by the PhoBERT model documentation."""

    def __init__(self, model_dir: Path):
        try:
            import py_vncorenlp
        except ImportError as exc:
            raise RuntimeError(
                "Missing py-vncorenlp. Install ml/phobert_multitask/requirements.txt."
            ) from exc

        self.model_dir = model_dir.expanduser().resolve()
        self.model_dir.mkdir(parents=True, exist_ok=True)
        jar_files = list(self.model_dir.glob("VnCoreNLP*.jar"))
        if not jar_files:
            print(f"Downloading VnCoreNLP word-segmentation files to {self.model_dir}")
            py_vncorenlp.download_model(save_dir=str(self.model_dir))

        try:
            self.segmenter = py_vncorenlp.VnCoreNLP(
                annotators=["wseg"],
                save_dir=str(self.model_dir),
            )
        except Exception as exc:
            raise RuntimeError(
                "Cannot start VnCoreNLP. Check that Java is installed and that "
                f"the model files exist in {self.model_dir}. Original error: {exc}"
            ) from exc

    def segment(self, text: str) -> str:
        text = " ".join(str(text).replace("\r", " ").replace("\n", " ").split())
        if not text:
            return ""
        try:
            result = self.segmenter.word_segment(text)
        except Exception as exc:
            raise RuntimeError(f"VnCoreNLP failed to segment a message: {exc}") from exc

        if isinstance(result, list):
            segmented = " ".join(str(part).strip() for part in result if str(part).strip())
        else:
            segmented = str(result).strip()
        if not segmented:
            raise RuntimeError("VnCoreNLP returned an empty segmentation for non-empty text.")
        return segmented


def _gap_bucket(previous_seconds: float | int | None, current_seconds: float | int | None) -> int:
    if previous_seconds is None or current_seconds is None:
        return 0
    try:
        delta = max(0.0, float(current_seconds) - float(previous_seconds))
    except (TypeError, ValueError):
        return 0
    return min(15, int(math.log2(delta + 1.0)))


def prepare_examples(
    conversations: list[dict[str, Any]],
    tokenizer,
    segmenter: VnCoreNLPWordSegmenter,
    max_length: int,
    max_messages: int,
) -> list[dict[str, Any]]:
    """Segment and tokenize each message while retaining conversation structure."""
    intent_to_id = {label: index for index, label in enumerate(MESSAGE_INTENTS)}
    action_to_id = {label: index for index, label in enumerate(TARGET_ACTIONS)}
    conversation_to_id = {label: index for index, label in enumerate(CONVERSATION_LABELS)}
    risk_to_id = {label: index for index, label in enumerate(CONVERSATION_RISKS)}

    examples: list[dict[str, Any]] = []
    for conversation in conversations:
        conversation_id = str(conversation.get("conversation_id", ""))
        messages = conversation.get("messages")
        if not isinstance(messages, list) or not messages:
            raise ValueError(f"Conversation {conversation_id!r} has no messages.")
        if len(messages) > max_messages:
            raise ValueError(
                f"Conversation {conversation_id!r} has {len(messages)} messages, "
                f"above --max-messages={max_messages}. Increase the limit; messages "
                "are not silently dropped."
            )

        ids: list[list[int]] = []
        speakers: list[int] = []
        gaps: list[int] = []
        intents: list[int] = []
        actions: list[int] = []
        flags: list[list[float]] = []
        previous_time = None

        for message in messages:
            raw_text = str(message.get("text", "")).strip()
            segmented_text = segmenter.segment(raw_text)
            if not segmented_text:
                segmented_text = tokenizer.unk_token or "<unk>"
            encoded = tokenizer(
                segmented_text,
                add_special_tokens=True,
                truncation=True,
                max_length=max_length,
                padding=False,
            )
            token_ids = encoded["input_ids"]
            if len(token_ids) < 2:
                raise ValueError(
                    f"Message in conversation {conversation_id!r} produced fewer than "
                    "two special/token IDs."
                )

            speaker = str(message.get("speaker", "UNKNOWN")).upper()
            speaker_id = SPEAKER_TO_ID.get(speaker, SPEAKER_TO_ID["UNKNOWN"])
            current_time = message.get("time_seconds")
            ids.append(token_ids)
            speakers.append(speaker_id)
            gaps.append(_gap_bucket(previous_time, current_time))
            previous_time = current_time

            intent = message.get("intent")
            action = message.get("target_action")
            if intent not in intent_to_id:
                raise ValueError(f"Unknown message intent {intent!r} in {conversation_id!r}.")
            if action not in action_to_id:
                raise ValueError(f"Unknown target action {action!r} in {conversation_id!r}.")
            intents.append(intent_to_id[intent])
            actions.append(action_to_id[action])

            row_flags = []
            for flag in MESSAGE_FLAGS:
                value = message.get(flag)
                if not isinstance(value, bool):
                    raise ValueError(
                        f"Flag {flag!r} in {conversation_id!r} must be a JSON boolean."
                    )
                row_flags.append(float(value))
            flags.append(row_flags)

        conversation_label = conversation.get("conversation_label")
        conversation_risk = conversation.get("conversation_risk")
        if conversation_label not in conversation_to_id:
            raise ValueError(
                f"Unknown conversation label {conversation_label!r} in {conversation_id!r}."
            )
        if conversation_risk not in risk_to_id:
            raise ValueError(
                f"Unknown conversation risk {conversation_risk!r} in {conversation_id!r}."
            )

        examples.append(
            {
                "conversation_id": conversation_id,
                "input_ids": ids,
                "speaker_ids": speakers,
                "gap_buckets": gaps,
                "intent_labels": intents,
                "action_labels": actions,
                "flag_labels": flags,
                "conversation_label": conversation_to_id[conversation_label],
                "conversation_risk": risk_to_id[conversation_risk],
            }
        )
    return examples


class ConversationDataset(Dataset):
    def __init__(self, examples: list[dict[str, Any]]):
        self.examples = examples

    def __len__(self) -> int:
        return len(self.examples)

    def __getitem__(self, index: int) -> dict[str, Any]:
        return self.examples[index]


class ConversationCollator:
    """Pad both the number of messages and token length within each batch."""

    def __init__(self, pad_token_id: int):
        self.pad_token_id = int(pad_token_id)

    def __call__(self, examples: list[dict[str, Any]]) -> dict[str, torch.Tensor]:
        batch_size = len(examples)
        max_messages = max(len(item["input_ids"]) for item in examples)
        max_tokens = max(
            len(token_ids)
            for item in examples
            for token_ids in item["input_ids"]
        )

        input_ids = torch.full(
            (batch_size, max_messages, max_tokens),
            self.pad_token_id,
            dtype=torch.long,
        )
        attention_mask = torch.zeros(
            (batch_size, max_messages, max_tokens), dtype=torch.long
        )
        message_mask = torch.zeros((batch_size, max_messages), dtype=torch.bool)
        speaker_ids = torch.full((batch_size, max_messages), 2, dtype=torch.long)
        gap_buckets = torch.zeros((batch_size, max_messages), dtype=torch.long)
        intent_labels = torch.full((batch_size, max_messages), -100, dtype=torch.long)
        action_labels = torch.full((batch_size, max_messages), -100, dtype=torch.long)
        flag_labels = torch.zeros(
            (batch_size, max_messages, len(MESSAGE_FLAGS)), dtype=torch.float
        )

        conversation_labels = torch.empty(batch_size, dtype=torch.long)
        conversation_risks = torch.empty(batch_size, dtype=torch.long)

        for row, item in enumerate(examples):
            count = len(item["input_ids"])
            message_mask[row, :count] = True
            speaker_ids[row, :count] = torch.tensor(item["speaker_ids"], dtype=torch.long)
            gap_buckets[row, :count] = torch.tensor(item["gap_buckets"], dtype=torch.long)
            intent_labels[row, :count] = torch.tensor(
                item["intent_labels"], dtype=torch.long
            )
            action_labels[row, :count] = torch.tensor(
                item["action_labels"], dtype=torch.long
            )
            flag_labels[row, :count] = torch.tensor(
                item["flag_labels"], dtype=torch.float
            )
            for message_index, token_ids in enumerate(item["input_ids"]):
                token_count = len(token_ids)
                input_ids[row, message_index, :token_count] = torch.tensor(
                    token_ids, dtype=torch.long
                )
                attention_mask[row, message_index, :token_count] = 1

            conversation_labels[row] = item["conversation_label"]
            conversation_risks[row] = item["conversation_risk"]

        return {
            "input_ids": input_ids,
            "attention_mask": attention_mask,
            "message_mask": message_mask,
            "speaker_ids": speaker_ids,
            "gap_buckets": gap_buckets,
            "intent_labels": intent_labels,
            "action_labels": action_labels,
            "flag_labels": flag_labels,
            "conversation_label": conversation_labels,
            "conversation_risk": conversation_risks,
        }
