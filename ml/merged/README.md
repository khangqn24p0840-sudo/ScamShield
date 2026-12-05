# ScamShield — cleaned binary message dataset

This folder contains cleaned data for ScamShield's hashed unigram/bigram Logistic Regression pipeline.

## Files

- train_binary.csv: training examples only.
- validation_binary.csv: held-out validation examples used to select the decision threshold.
- test_binary.csv: clean held-out test examples.
- test_adversarial_binary.csv: noisy variants aligned one-to-one with the clean test rows.
- train_merged.py: reproducible training, validation-only threshold selection and held-out evaluation.
- preparation_report.md: cleaning decisions and dataset preparation notes.

CSV schema: content,label,source,source_category. Label 0 is legitimate/normal; label 1 is spam/suspected fraud.

## Run

From the ScamShield repository root:

    python ml/merged/train_merged.py

The script trains Logistic Regression, then selects the threshold using validation only. By default, it maximizes validation precision while requiring validation recall to remain at least 90%. It then reports metrics at both the old 0.50 threshold and the selected threshold on validation, clean test and adversarial test.

To require a different minimum validation recall:

    python ml/merged/train_merged.py --min-validation-recall 0.95

Do not use either test split to choose the threshold. The test results are only for the final evaluation.

## Export for Android

After reviewing the metrics, run:

    python ml/merged/train_merged.py --export-tflite

This writes two separate assets:

- app/src/main/assets/scam_text_merged.tflite
- app/src/main/assets/scam_text_merged_threshold.txt

The original scam_text.tflite is not overwritten. Android will prefer the merged model when the new asset exists, and otherwise fall back to the original model with threshold 0.50. Build and install a new APK to use the merged model on-device.

TensorFlow is required only for --export-tflite. Training and metric evaluation require the project's Python dependencies.

## Sources and attribution

- ScamShield's original ml/du_lieu_mau.csv.
- Processed train, validation, clean-test and adversarial-test splits from tocong282/vietnamese-fraud-detection.
- The upstream project attributes its primary SMS source to trannguyenthaituan/vietnamese_sms_dataset and reports CC BY 4.0. Verify the upstream terms before redistributing beyond this repository.

## Cleaning

Duplicate detection is performed after sanitization so messages that become identical after redaction cannot leak across splits. It uses Unicode normalization, removal of diacritics, lowercasing, conversion of đ to d, and whitespace normalization.

- Duplicate and overlapping messages are removed across splits.
- Validation messages appearing in either test set are removed.
- URLs/domains, email addresses, phone-like numbers and long numeric identifiers are replaced with generic placeholders.
- A mixed promotional category and text flagged as age-restricted commercial material are omitted from this prepared copy.

## Final sizes

| Split | Rows |
|---|---:|
| Train | 1693 |
| Validation | 342 |
| Clean test | 501 |
| Adversarial test | 501 |

Training composition: 1574 external training messages plus 119 ScamShield examples. Validation and test were not added to training.
