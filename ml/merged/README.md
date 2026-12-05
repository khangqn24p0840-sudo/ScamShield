# ScamShield — cleaned binary message dataset

This folder contains prepared data for the existing ScamShield hashed n-gram Logistic Regression pipeline.

## Files

- `train_binary.csv`: training examples only.
- `validation_binary.csv`: held-out validation data.
- `test_binary.csv`: clean held-out test data.
- `test_adversarial_binary.csv`: noisy variants aligned one-to-one with the clean test rows.
- `train_merged.py`: reproducible Scikit-learn training and evaluation.
- `preparation_report.md`: cleaning decisions and a preparation-time baseline.

CSV schema: `content,label,source,source_category`.

- `label=0`: legitimate/normal.
- `label=1`: spam/suspected fraud.
- External categories were collapsed to binary: legitimate becomes 0; phishing and scam_loan become 1.
- ScamShield's original examples were already binary and retain the original labels.

## Sources and attribution

1. ScamShield: `ml/du_lieu_mau.csv`.
2. Vietnamese Fraud Detection: processed train, validation, clean-test and adversarial-test splits in `tocong282/vietnamese-fraud-detection`.
3. The upstream project attributes its primary SMS data to `trannguyenthaituan/vietnamese_sms_dataset` and reports CC BY 4.0. Verify upstream terms before redistribution beyond this repository.

## Cleaning

- Duplicate detection uses Unicode normalization, diacritic removal, lowercasing, converting `đ` to `d`, and whitespace normalization.
- Rows repeated across splits are removed from training to avoid leakage.
- Validation rows that also appear in clean test are removed.
- Duplicates are removed within each split; conflicting test labels are excluded.
- URLs/domains and phone-like numbers are replaced with `[URL]` and `[PHONE]`.
- Samples from a mixed promotional category and other text flagged for age-restricted commercial content were omitted from this prepared copy.

## Final sizes

| Split | Rows |
|---|---:|
| Train | 1896 |
| Validation | 367 |
| Clean test | 506 |
| Adversarial test | 506 |

Training composition: 1776 external examples + 120 ScamShield examples.

Validation and test data are never added to the training CSV.
