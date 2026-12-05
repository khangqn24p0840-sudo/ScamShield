# Supplemental data and independent evaluation report

## Source and methodology

- Repository: https://github.com/trannguyenthaituan251209/vietnamese_sms_dataset
- Training source: `train.csv` (2,394 source rows).
- Independent source test: `test.csv` (597 source rows).
- Source README labels: 0 = legitimate; 1 = spam/scam.
- Source README license: Creative Commons Attribution 4.0 International (CC BY 4.0).
- Attribution: Trần Nguyễn Thái Tuấn, Lê Hoàng Khang, Nguyễn Minh Tài, Nguyễn Văn Thắng and Mai Hoàng Đỉnh, *Vietnamese Quality-Assured SMS Dataset* (2026), linked repository above.

The linked `test.csv` is explicitly designated as an independent evaluation split. It is not used for training. Supplemental training examples are drawn from the corresponding `train.csv`; a de-duplicated, non-overlapping subset of `test.csv` is retained as a new external test.

## Cleaning and selection

- URLs/domains, email addresses, phone-like strings and long numeric identifiers are replaced with generic placeholders before deduplication.
- Source-train duplicate rows after redaction/normalization: 507; conflicting-label groups discarded: 1.
- Source-test duplicate rows after redaction/normalization: 35; conflicting-label groups discarded: 2.
- For positive training rows, only high-confidence phishing, loan/debt scam and other-scam categories are retained. Clear promotions, restricted commercial material and uncertain positives are omitted. Negative rows are retained as hard-negative examples.
- Candidates with token-set Jaccard similarity >= 0.90 against current ScamShield train/validation/clean-test/adversarial-test rows are excluded. A further near-duplicate pass is applied within the supplement.
- External-test candidates with Jaccard >= 0.90 to existing held-out data or the supplement are excluded.

## Supplemental training rows

| Category | Rows |
|---|---:|
| Legitimate / hard negatives | 1109 |
| Loan / debt scam | 33 |
| Phishing | 94 |
| Other high-confidence scam | 32 |
| **Total added** | **1268** |

Previous training rows: 1693. New combined training rows: 1269.

## Independent external test

- Final external test: 465 rows (391 legitimate, 74 spam/scam).
- Category breakdown: {"normal":391,"promotion_spam":8,"scam_loan":6,"phishing":7,"other_scam":9,"uncertain_spam":44}.
- This set is not used for training or threshold selection.

## Robustness stress test

`external_robustness_variants.csv` includes four controlled changes per external test row:
- `accentless`: remove Vietnamese diacritics. Existing feature normalization should make model scores invariant.
- `spacing_noise`: introduce an internal space in one phrase or word.
- `typo_or_abbreviation`: common shorthand/typo substitutions.
- `lexical_substitution`: close synonym or alternative wording.

These are synthetic stress tests, not independently collected real messages. Report each type separately from the clean external test.

## Audit

- Exact duplicates in combined train: 0.
- Exact overlap between external test and combined train: 0.
- Near-duplicate overlap between external test and supplemental train (Jaccard >= 0.90): 0.
- Residual URL/domain, email or long numeric identifier in final supplement/external test: 0.
- Original validation, clean-test and adversarial-test files are unchanged.
