# PhoBERT merged-data retraining plan

This is an experiment-only data build. It does not start training or replace
the epoch-5 checkpoint.

## Validate the merged input

~~~bash
python -m ml.phobert_multitask.build_merged_dataset --repo-root .
python -m ml.phobert_multitask.build_merged_dataset --repo-root . --check
~~~

## Google Colab command

Use a GPU runtime. Mount Drive before training so the resulting checkpoint is
saved outside the temporary Colab VM.

~~~python
from google.colab import drive
drive.mount('/content/drive')
~~~

~~~bash
python -m ml.phobert_multitask.train \
  --repo-root . \
  --data-dir ml/phobert_multitask/merged_v1v2/splits \
  --groups-file ml/phobert_multitask/merged_v1v2/template_groups.csv \
  --model-id vinai/phobert-base-v2 \
  --output-dir /content/drive/MyDrive/ScamShield/PhoBERT_Merged_1115_Run1 \
  --segmenter-dir /content/drive/MyDrive/ScamShield/VnCoreNLP \
  --epochs 6 --batch-size 2 --gradient-accumulation 8 \
  --max-length 128 --max-messages 16 --seed 42
~~~

If CUDA memory is insufficient, use batch size 1 and gradient accumulation 16.
Do not use --allow-cpu for the real fine-tuning run.

## Data policy

- Train contains 800 conversations; validation 160; test 155.
- Do not move rows between splits or use test labels for tuning.
- The trainer computes class weights from the train split only.
- No oversampling is applied. The source contribution and class support are
  reported in dataset_report.json.
- Validation selects the best checkpoint. The full 155-row test is evaluated
  once after selection.

## Comparison with epoch 5

The merged experiment also includes comparison/base_test.jsonl, the original
75-conversation test subset. After training:

1. Evaluate the new checkpoint on this same 75-row file.
2. Evaluate the saved epoch-5 checkpoint on the exact same 75-row file using
   the same tokenizer, VnCoreNLP version, label order, and preprocessing.
3. Report those 75-row metrics separately from the new model's full 155-row
   test metrics. Do not compare scores from different test populations.
4. Do not overwrite the epoch-5 checkpoint.

This step only prepares and validates data. It does not access a Drive
checkpoint, run GPU fine-tuning, or integrate a model into Android.
