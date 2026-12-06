# Supplemental data and independent evaluation report

## Source and methodology

- Repository: https://github.com/trannguyenthaituan251209/vietnamese_sms_dataset
- Training source: `train.csv` (2,394 source rows).
- Independent source test: `test.csv` (597 source rows).
- Source README labels: 0 = legitimate; 1 = spam/scam.
- Source README license: Creative Commons Attribution 4.0 International (CC BY 4.0).
- Attribution: Trần Nguyễn Thái Tuấn, Lê Hoàng Khang, Nguyễn Minh Tài, Nguyễn Văn Thắng and Mai Hoàng Đỉnh, *Vietnamese Quality-Assured SMS Dataset* (2026).

The linked `test.csv` is explicitly designated as an independent evaluation split. It is not used for training. Supplemental training examples come from the corresponding `train.csv`; a non-overlapping subset of `test.csv` is retained as a new external test.

## Cleaning and selection

- URLs/domains, email addresses, phone-like strings and long numeric identifiers are replaced with generic placeholders before deduplication.
- Source train duplicates after sanitization: 507; conflicting-label groups excluded: 1.
- Source test duplicates after sanitization: 35; conflicting-label groups excluded: 2.
- Only high-confidence phishing, loan/debt and other-scam positive rows are retained for training. Clear promotions, restricted commercial content and uncertain positives are excluded. Label-0 messages are retained as hard negatives.
- Candidates with token-set Jaccard >= 0.90 against existing ScamShield train/validation/clean-test/adversarial-test data are excluded. A further Jaccard >= 0.90 deduplication is applied within new training data.
- External test rows are filtered against all ScamShield splits and the new supplement.

## Supplemental training rows

| Category | Rows |
|---|---:|
| Legitimate / hard negatives | 517 |
| Loan / debt scam | 16 |
| Phishing | 37 |
| Other high-confidence scam | 12 |
| **Total added** | **582** |

Previous training rows: 1693. New combined training rows: 2275.

## Independent external test

- Final external test: 227 rows (191 legitimate, 36 spam/scam).
- Categories: {"normal":191,"promotion_spam":8,"scam_loan":3,"other_scam":5,"phishing":3,"uncertain_spam":17}.
- This set is never used for training or threshold selection.

## Robustness stress test

`external_robustness_variants.csv` contains four controlled changes per external-test row:
- `accentless`: remove Vietnamese diacritics; the current normalizer should make features invariant.
- `spacing_noise`: insert an internal space in one phrase/word.
- `typo_or_abbreviation`: apply common shorthand/typo changes.
- `lexical_substitution`: substitute a close synonym or alternative wording.

These are synthetic stress tests, not independently collected examples; report each type separately.

## Audit

- Exact duplicates in combined training after normalization: 0.
- Exact external-test overlap with combined train: 0.
- Near-duplicate overlap external-test vs supplement (Jaccard >= 0.90): 0.
- Residual URL/domain, email or long numeric sequence in supplement/external test: 0.
- Existing validation, clean-test and adversarial-test files are unchanged.
