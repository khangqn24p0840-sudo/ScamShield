# Local blocks-verification experiment

Branch: `ml/phobert-local-blocks-v1-2026-12-07`

## Motivation

The 1,211-row checkpoint produced repeated false positives for a repeated urgency
message whose gold `blocks_verification` label is false. The model also marked
a secrecy-only message as blocking verification. In the current architecture,
the message-flag head reads the bidirectional conversation-context representation,
so a flag present on a neighboring turn can influence this message's flag.

## Controlled architecture change

The default `contextual` mode is unchanged and remains the default for legacy
runs/checkpoints. The new `local_blocks_verification` mode changes only the
`blocks_verification` logit: that one logit is computed from the current
message's PhoBERT pooled vector before the conversation Transformer. Other four
message flags and all other task heads retain their existing behavior.

No parameters are added or resized; saved state dictionaries remain tensor-shape
compatible. Each checkpoint's `model_config.json` records `flag_head_mode`.
Inference, standalone evaluation, and checkpoint comparison read that setting.
Legacy configs without the field use `contextual`.

## Training

Use the separate Colab notebook:

`ScamShield_PhoBERT_Merged_1211_LocalBlocks_Training.ipynb`

Output folder:

`/content/drive/MyDrive/ScamShield/PhoBERT_Merged_1211_LocalBlocks_Run1`

The notebook retains the 1,211-row split and all prior checkpoints. Compare all
three original checkpoints and the new local-blocks checkpoint on the same
common 75-row test set and separately on the 187-row merged test set.

## Interpretation

This is an ablation, not a guaranteed improvement. Because `blocks_verification`
is explicitly message-local in the labeling policy, isolating that logit is a
testable hypothesis. It may reduce context carry-over false positives, but could
also lose useful contextual evidence. Review both false positives and false
negatives; do not select a threshold using either test set. Synthetic test
metrics are not proof of real-world generalisation.
