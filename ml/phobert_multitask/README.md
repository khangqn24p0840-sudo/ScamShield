# ScamShield PhoBERT Multi-task Conversation Model

This folder implements supervised fine-tuning of the existing pretrained
PhoBERT encoder. It does **not** pretrain a new language model and does not
generate chat responses. The task-specific heads predict message intent,
requested action, message flags, conversation type, and conversation risk.

## Architecture

1. Each message is processed independently by the pretrained
   **vinai/phobert-base-v2** encoder.
2. The message representation is enriched with speaker, turn-position, and
   time-gap embeddings.
3. A small Transformer encoder reads the sequence of message representations
   to learn the relationship between earlier and later turns.
4. Five supervised outputs are trained jointly:

| Level | Output | Labels |
|---|---|---:|
| Message | Intent | 7 |
| Message | Target action | 9 |
| Message | Behaviour flags | 5 binary flags |
| Conversation | Conversation label | 6 |
| Conversation | Risk | 3 |

The model predicts each message label in its conversation context, so a short
fragment can be interpreted alongside nearby messages. The training data is
not rewritten or automatically relabelled by this script.

## Dataset

The scripts use only:

- vietnamese_scam_intent_dataset/cleaned/splits/train.jsonl
- vietnamese_scam_intent_dataset/cleaned/splits/val.jsonl
- vietnamese_scam_intent_dataset/cleaned/splits/test.jsonl
- vietnamese_scam_intent_dataset/cleaned/template_groups.csv

The current cleaned corpus contains 795 conversations, 5,112 messages, and
536 template groups. Its current split sizes are 640/80/75 conversations and
426/55/55 independent template groups.

**Important limitation:** this corpus is generated from templates. It is not
795 verified real-world user conversations. Repeated templates are grouped
before splitting, but the independent validation and test support is only 55
template groups each. Report both the conversation count and group count.
These metrics do not establish generalisation to new, real-world scam patterns.
Collect more consented, anonymised, naturally occurring examples before making
deployment claims. Keep the separate single-message SMS set separate; do not
merge it into this multi-turn corpus without a reviewed task design.

## Conversation labeling guideline

Before adding or reviewing conversation-level labels, follow
[CONVERSATION_LABELING_GUIDELINES_VI.md](CONVERSATION_LABELING_GUIDELINES_VI.md).
It separates conversation structure from scam risk and defines how to handle
quoted scam messages, reported incidents, OTP mentions, teencode, and
insufficient context. The guideline applies to new supplemental data; it does
not relabel the existing 795-conversation corpus.

## Why word segmentation is included

PhoBERT expects Vietnamese input that has already been word-segmented. This
pipeline uses the VnCoreNLP RDRSegmenter through py-vncorenlp, rather than
silently feeding raw unsegmented text to the tokenizer. Message spelling,
accents, and teencode are otherwise kept as supplied by the dataset.

## Run in Google Colab

Use a GPU runtime. Mount Google Drive first if the model output should persist
after the Colab session ends.

~~~python
from google.colab import drive
drive.mount('/content/drive')
~~~

Clone the experiment branch and install dependencies:

~~~bash
!git clone -b ml/phobert-audit-fix-2026-12-07 https://github.com/khangqn24p0840-sudo/ScamShield.git
%cd /content/ScamShield
!apt-get update -qq
!apt-get install -y openjdk-11-jdk-headless
!pip install -r ml/phobert_multitask/requirements.txt
~~~

The training entrypoint also re-runs this validator before loading the splits, so schema errors or template-group leakage stop the run before training begins.

Validate the cleaned data before training:

~~~bash
!python ml/phobert_multitask/validate_dataset.py --repo-root .
~~~

Run fine-tuning (the segmenter and trained checkpoint are stored on Drive):

~~~bash
!python -m ml.phobert_multitask.train --repo-root . --model-id vinai/phobert-base-v2 --output-dir /content/drive/MyDrive/ScamShield/PhoBERT_Multitask_Run1 --segmenter-dir /content/drive/MyDrive/ScamShield/VnCoreNLP --epochs 6 --batch-size 2 --gradient-accumulation 8 --max-length 128 --max-messages 16
~~~

If the GPU reports out-of-memory, use batch size 1 and increase gradient
accumulation to 16. The script refuses CPU training by default; **--allow-cpu**
is intended only for a deliberate diagnostic run.

## Supplemental synthetic dataset v2

A separate expanded draft dataset is stored in
`ml/phobert_multitask/supplemental_v2/`. It contains 256 conversations and
688 messages across the 16 semantically supported label-risk combinations
from guideline v1.0. It is split by independently authored template group into
128 train, 64 validation and 64 test examples. The v2 validator checks exact
master/split consistency, schema, provenance, label-risk distribution,
near-duplicates against the base corpus and v1, split isolation, and the
combined label-only risk baseline:

```bash
python -m ml.phobert_multitask.validate_supplemental_v2 --repo-root .
```

V2 is a synthetic draft requiring human review. It is not automatically
included in the trainer; the existing 795 examples, v1 files and epoch-5
checkpoint remain unchanged.

## Conversation-risk shortcut audit

Before training, inspect whether a simple lookup from `conversation_label` to
`conversation_risk` already predicts the held-out risk labels:

~~~bash
python -m ml.phobert_multitask.audit_dataset --repo-root .
~~~

The audit fits the majority risk for each conversation label on the training
split only, then reports its accuracy and macro-F1 on all three splits. If this
lookup is perfect on both validation and test, the trainer stops by default:
the corpus does not independently evaluate the conversation-risk head. Add
independently reviewed examples with valid variation between conversation type
and risk before training again. The
`--allow-label-risk-shortcut` option is for diagnostic ablations only; any
resulting conversation-risk metrics must not be presented as evidence of
generalisation or used to justify deployment.

The trainer also sets the configured random seed and writes
`dataset_audit.json` alongside the run reports.

## Evaluation and model selection

- The validation set selects the checkpoint using the unweighted mean of
  macro-F1 for all five outputs.
- The test split is held out during training and evaluated once after the best
  validation checkpoint has been restored.
- Reports include macro-F1, accuracy, and per-class precision/recall/F1/support.
- Class weighting is computed from the training split only.
- Early stopping uses validation metrics only.

The output folder contains **best_model.pt**, the PhoBERT tokenizer and encoder
config, **model_config.json**, **training_history.json**, **test_metrics.json**,
and **run_metadata.json**.

## Run inference

Create a UTF-8 JSON file with one conversation:

~~~json
{
  "conversation_id": "demo-001",
  "messages": [
    {"turn_id": 1, "speaker": "CONTACT", "time_seconds": 0, "text": "Chào bạn, tôi cần xác minh tài khoản."},
    {"turn_id": 2, "speaker": "USER", "time_seconds": 12, "text": "Tôi sẽ gọi tổng đài để kiểm tra."},
    {"turn_id": 3, "speaker": "CONTACT", "time_seconds": 25, "text": "Không cần gọi, hãy bấm vào đường dẫn này ngay."}
  ]
}
~~~

Then run:

~~~bash
python -m ml.phobert_multitask.infer --model-dir /path/to/PhoBERT_Multitask_Run1 --input-json conversation.json --segmenter-dir /path/to/VnCoreNLP
~~~

The output is structured JSON and can be used later by a server-side API.
This branch does not change Android code, the production server, or the app UI.

## Important model licence note

The selected **vinai/phobert-base-v2** repository declares AGPL-3.0. Review the
licence and its obligations before redistributing the fine-tuned weights or
integrating the model into a distributed product. Do not treat this repository
note as legal advice.


## Merged 1,115-conversation experiment dataset

The separate experiment bundle is generated under
`ml/phobert_multitask/merged_v1v2/`. It combines the cleaned base data (795),
supplemental v1 (64), and reviewed-draft supplemental v2 (256) without
modifying any source split. The derived splits contain 800/160/155 rows.

The builder verifies source manifests, unique IDs, label/schema support,
namespaced grouping units, lexical near-duplicate groups, split isolation,
and the label-only risk baseline. It reports message-level distributions and
the same train-only class-weight formula used by the trainer:

~~~bash
python -m ml.phobert_multitask.build_merged_dataset --repo-root .
python -m ml.phobert_multitask.build_merged_dataset --repo-root . --check
~~~

For the new experiment, pass
`--data-dir ml/phobert_multitask/merged_v1v2/splits` and
`--groups-file ml/phobert_multitask/merged_v1v2/template_groups.csv` to
`ml.phobert_multitask.train`. The trainer validates the derived bundle
before tokenization. Class weights are computed from train only; no
oversampling or test-set tuning is applied.

A common 75-conversation base-only test file is also generated under
`merged_v1v2/comparison/base_test.jsonl` to support a like-for-like future
comparison with the saved epoch-5 checkpoint. Keep that comparison separate
from the new experiment's full 155-conversation test metrics. This step does
not launch GPU training or replace the epoch-5 checkpoint.


Colab notebook for the 1,115-conversation experiment: [ScamShield_PhoBERT_Merged_1115_Training.ipynb](https://github.com/khangqn24p0840-sudo/ScamShield/blob/ml/phobert-audit-fix-2026-12-07/ml/phobert_multitask/ScamShield_PhoBERT_Merged_1115_Training.ipynb). Open the notebook in Colab and choose a GPU runtime.


Kaggle notebook for the 1,115-conversation experiment (use only when the account meets Kaggle's minor-consent requirements): [ScamShield_PhoBERT_Merged_1115_Kaggle.ipynb](https://github.com/khangqn24p0840-sudo/ScamShield/blob/ml/phobert-audit-fix-2026-12-07/ml/phobert_multitask/ScamShield_PhoBERT_Merged_1115_Kaggle.ipynb).


## Supplemental synthetic dataset v3 — message-level flag counterfactuals

The separate `supplemental_v3/` dataset contains 96 assistant-authored draft
conversations (312 messages) across 24 scenario domains. Four counterfactual
variants for each domain stay in one split (8 domains per train/validation/test
split). It focuses on local `pressure` and `blocks_verification` semantics:

- A sensitive request is not automatically a pressure signal.
- A later pressure turn must not cause earlier turns to inherit `pressure=true`.
- A verification block requires an explicit instruction to avoid independent
  checking; a hurry-up message alone is not a verification block.
- Pressure and verification blocking are represented separately.
- Benign official-channel flows and routine administrative deadlines are
  counterexamples to a simple scam-risk shortcut.

Every message includes rationale for pressure, secrecy and verification-block
labels. All v3 examples remain `synthetic_assistant_draft` with
`draft_requires_human_review`; they are not real user messages or approved
gold labels.

Validate v3:

~~~bash
python -m ml.phobert_multitask.validate_supplemental_v3 --repo-root .
~~~

Build the new, separate 1,211-row experiment bundle:

~~~bash
python -m ml.phobert_multitask.build_merged_dataset_v3 --repo-root .
python -m ml.phobert_multitask.build_merged_dataset_v3 --repo-root . --check
~~~

The new output is under `merged_v1v2v3/` with 832 train, 192 validation and
187 test conversations. The previous `merged_v1v2/` bundle and 75-row common
base comparison file remain unchanged.

Fine-tune through the existing trainer using:

~~~bash
python -m ml.phobert_multitask.train \
  --repo-root . \
  --data-dir ml/phobert_multitask/merged_v1v2v3/splits \
  --groups-file ml/phobert_multitask/merged_v1v2v3/template_groups.csv \
  --model-id vinai/phobert-base-v2 \
  --output-dir /content/drive/MyDrive/ScamShield/PhoBERT_Merged_1211_Run1 \
  --segmenter-dir /content/drive/MyDrive/ScamShield/VnCoreNLP \
  --epochs 6 --batch-size 2 --gradient-accumulation 8 \
  --max-length 128 --max-messages 16 --seed 42
~~~

After training, compare checkpoints on exactly the same input JSONL. The
comparison utility evaluates all message/conversation heads and emits confusion
matrices plus message-level false-positive/false-negative examples for each
flag. Run it in a fresh Python process so VnCoreNLP's Java VM is initialized
only once:

~~~bash
python -m ml.phobert_multitask.compare_checkpoints \
  --input-jsonl ml/phobert_multitask/merged_v1v2v3/comparison/base_test.jsonl \
  --segmenter-dir /path/to/VnCoreNLP \
  --output-json /path/to/compare_base_test_75.json \
  --model OLD_EPOCH5=/path/to/PhoBERT_Multitask_Run1 \
  --model NEW_1115=/path/to/PhoBERT_Merged_1115_Retry1 \
  --model NEW_1211=/path/to/PhoBERT_Merged_1211_Run1
~~~

The 75-row common comparison and 187-row merged test must be reported
separately. Do not tune thresholds on either held-out test. Synthetic test
metrics do not establish real-world performance.
