# Data merge and baseline evaluation report

Prepared on 2026-12-05 for the ScamShield binary text classifier.

## Summary

- Final training set: **2295** messages, including **120** ScamShield examples.
- Validation: **452** messages.
- Clean test: **564** messages.
- Adversarial test: **564** messages aligned one-to-one with the clean test.
- Binary labels: `0 = legitimate/normal`; `1 = spam/fraud`.

## Why cleaning was required

The upstream dataset has repeated and cross-split messages. Before cleaning, the original `train_split.csv` contained 369 repeated rows; `val_split.csv` contained 15; and `test.csv` contained 32. There were 375 distinct training-message keys overlapping clean test, 70 distinct training-message keys overlapping the remaining validation set, and 60 validation/test overlap keys. One repeated test group had conflicting labels and was excluded.

To avoid leakage:
1. Remove duplicated training rows using accent-insensitive normalized text.
2. Remove any training text that appears in validation or clean test.
3. Remove validation texts that appear in clean test.
4. Deduplicate clean test; exclude conflicting duplicate groups.
5. Keep the adversarial example aligned to the surviving clean-test row.

## Final splits

| Split | Rows | Normal (0) | Spam/fraud (1) |
|---|---:|---:|---:|
| Training | 2295 | 907 | 1388 |
| Validation | 452 | 178 | 274 |
| Clean test | 564 | 431 | 133 |
| Adversarial test | 564 | same as clean test | same as clean test |

Training composition: 2175 deduplicated external training examples + 120 ScamShield examples. The external four-class labels are collapsed using `legitimate -> 0` and `phishing/scam_loan/promotion -> 1`. The ScamShield source is already binary.

## Baseline evaluation

The following preview was trained during data preparation using the same 4096-dimensional hashed unigram/bigram representation. Its optimizer is a batch-Adam Logistic Regression implementation; it is **not** the exact Scikit-learn run. For reproducible project metrics, run:

```bash
python ml/merged/train_merged.py
```

| Metric | Validation | Clean test | Adversarial test |
|---|---:|---:|---:|
| Accuracy | 98.67% | 89.89% | 91.13% |
| Precision | 98.91% | 71.84% | 76.77% |
| Recall | 98.91% | 93.98% | 89.47% |
| F1 | 98.91% | 81.43% | 82.64% |
| False-positive rate | 1.69% | 11.37% | 8.35% |

Clean-test confusion matrix: TP=125, FP=49, TN=382, FN=8.  
Adversarial-test confusion matrix: TP=119, FP=36, TN=395, FN=14.

The clean-test precision of 71.84% means false alerts remain a significant issue. Do not present accuracy alone. The class-level test subset is small after deduplication, especially for the loan/debt category, so per-category recall is indicative, not conclusive.

## Important limitations

- The upstream four-class labels are heuristically derived from the source binary labels.
- Some training examples in the upstream project are synthetic augmentations.
- ScamShield's 120 examples are binary-only and cannot be reliably assigned to the upstream four semantic classes without human review.
- URLs/domains and phone-like contact strings were replaced with placeholders before export.
- This prepared set is for research/testing, not a production fraud decision system.
- `train_merged.py` trains with Scikit-learn's Logistic Regression (C=4.0) on the existing ScamShield feature extractor, evaluates on validation and both held-out tests, and can export a separate `scam_text_merged.tflite` without overwriting the current model.

## Sources

- ScamShield: `ml/du_lieu_mau.csv`.
- Vietnamese Fraud Detection: `data/processed/{train_split,val_split,test,test_adversarial}.csv`, plus its `DATASET_SUMMARY.md` and scripts.
- The upstream repository attributes its primary source to the Vietnamese SMS dataset by `trannguyenthaituan`. Check the upstream license and attribution terms before broader redistribution.
