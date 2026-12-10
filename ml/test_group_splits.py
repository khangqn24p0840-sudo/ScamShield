#!/usr/bin/env python3
"""Small regression check for duplicate-safe stratified group holdout."""
from __future__ import annotations

from build_starter_model import split


def main() -> None:
    texts = []
    labels = []
    groups = []
    for label in (0, 1):
        for group_index in range(10):
            group_id = f"class-{label}-template-{group_index}"
            # Repeated rows mimic multiple examples generated from the same template.
            for repeat in range(3):
                texts.append(f"sample {label} template {group_index} variation {repeat}")
                labels.append(label)
                groups.append(group_id)

    train_indices, test_indices = split(texts, labels, groups)
    train_groups = {groups[index] for index in train_indices}
    test_groups = {groups[index] for index in test_indices}
    assert train_groups.isdisjoint(test_groups), "A template group leaked across splits."
    assert {labels[index] for index in train_indices} == {0, 1}
    assert {labels[index] for index in test_indices} == {0, 1}
    assert len(train_indices) + len(test_indices) == len(texts)
    print({
        "rows": len(texts),
        "train_rows": len(train_indices),
        "test_rows": len(test_indices),
        "train_groups": len(train_groups),
        "test_groups": len(test_groups),
        "group_overlap": len(train_groups & test_groups),
        "status": "PASS",
    })


if __name__ == "__main__":
    main()
