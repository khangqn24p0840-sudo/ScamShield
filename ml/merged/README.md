# ScamShield — cleaned binary message dataset

This folder contains prepared data for ScamShield's existing hashed n-gram Logistic Regression pipeline.

## Files

- `train_binary.csv`: training examples only.
- `validation_binary.csv`: held-out validation examples.
- `test_binary.csv`: clean held-out test examples.
- `test_adversarial_binary.csv`: noisy variants aligned one-to-one with the clean test rows.
- `train_merged.py`: reproducible Scikit-learn training and evaluation.
- `preparation_report.md`: cleaning decisions and baseline results.

CSV schema: `content,label,source,source_category`. Label 0 is legitimate/normal; label 1 is spam/suspected fraud.

## Sources and attribution

- ScamShield's original `ml/du_lieu_mau.csv`.
- The processed train, validation, clean-test and adversarial-test splits from `tocong282/vietnamese-fraud-detection`.
- The upstream project attributes its primary SMS source to `trannguyenthaituan/vietnamese_sms_dataset` and reports CC BY 4.0. Verify the upstream terms before redistributing beyond this repository.

## Cleaning

Duplicate detection is performed after sanitization so two messages that become identical after redaction cannot leak across splits. It uses Unicode normalization, removal of diacritics, lowercasing, conversion of `đ` to `d`, and whitespace normalization.

- Duplicate and overlapping messages are removed across all splits.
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
