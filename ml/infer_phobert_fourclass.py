#!/usr/bin/env python3
"""Load a trained four-class PhoBERT checkpoint for server-side inference."""
from __future__ import annotations

import argparse
import json

import torch
from transformers import AutoModelForSequenceClassification, AutoTokenizer

LABELS = ["legitimate", "phishing", "scam_loan", "promotion"]


class FourClassFraudDetector:
    def __init__(self, model_dir: str, device: str | None = None):
        self.device = torch.device(device or ("cuda" if torch.cuda.is_available() else "cpu"))
        self.tokenizer = AutoTokenizer.from_pretrained(model_dir)
        self.model = AutoModelForSequenceClassification.from_pretrained(model_dir).to(self.device)
        configured = self.model.config.id2label or {}
        self.labels = [
            str(configured.get(index, configured.get(str(index), ""))).lower()
            for index in range(int(self.model.config.num_labels))
        ]
        if (
            len(self.labels) != len(LABELS)
            or set(self.labels) != set(LABELS)
            or len(set(self.labels)) != len(self.labels)
        ):
            raise ValueError(
                "Checkpoint label mapping is missing/invalid. "
                f"Expected exactly {LABELS}; found {self.labels}. "
                "Refuse to guess class order."
            )
        self.model.eval()

    @torch.inference_mode()
    def predict(self, text: str) -> dict:
        if not isinstance(text, str) or not text.strip():
            raise ValueError("text must be a non-empty string")
        inputs = self.tokenizer(
            text,
            return_tensors="pt",
            truncation=True,
            max_length=256,
        ).to(self.device)
        probabilities = self.model(**inputs).logits.softmax(dim=-1)[0].detach().cpu()
        values = [float(value) for value in probabilities]
        index = max(range(len(values)), key=values.__getitem__)
        return {
            "label": self.labels[index],
            "confidence": values[index],
            "scores": {label: values[i] for i, label in enumerate(self.labels)},
            "model": "PhoBERT four-class research model",
        }


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("model_dir")
    parser.add_argument("text")
    args = parser.parse_args()
    detector = FourClassFraudDetector(args.model_dir)
    print(json.dumps(detector.predict(args.text), ensure_ascii=False, indent=2))


if __name__ == "__main__":
    main()
