# ScamShield supplemental v4 — paired pressure / verification dataset

**Status: synthetic draft requiring independent human review.** These are assistant-authored counterfactual examples, not real user conversations and not approved gold labels.

## Purpose

V4 is designed to separate three message-level behaviours that were confused in the checkpoint comparison:

- `pressure`: urgency, a deadline, threatened loss, or fear used to push action.
- `secrecy`: an explicit request to keep information or the conversation confidential.
- `blocks_verification`: an explicit restriction on an independent check, such as discouraging a call to a published number, a visit to a listed office, a check through an official site/app, or consultation with another responsible source.

These labels are independent and may co-occur. A privacy instruction such as not posting another person's personal data in a public group can be `secrecy=true` while `blocks_verification=false` when the message still allows an independent check. If the sender also prohibits an official check or outside advice, `blocks_verification=true`. A general urgency statement is not by itself a verification block.

The v4 distinction is a **proposed operational clarification** for this supplemental draft. It does not silently change the v1.0 guideline or relabel old data.

## Counterfactual design

- 24 scenario-pair domains.
- 48 conversations, each with 5 messages (240 messages total).
- Every pair has two variants: `ALLOW_INDEPENDENT_CHECK` and `BLOCK_INDEPENDENT_CHECK`.
- The first four messages are identical within a pair. Both variants contain the same sensitive request and the same pressure turn (`pressure=true`, `blocks_verification=false)).
- Only the final message changes: one explicitly permits independent verification; the other explicitly blocks it.
- 8 pairs also contain the same confidentiality/privacy request (`secrecy=true`) in the shared request turn, allowing the model to learn that secrecy and verification-blocking are related but not synonymous.
- Paired variants are kept in the same split to avoid counterfactual leakage.

## Split policy

| Split | Domains / pairs | Conversations | Messages |
|---|---:|---:|---:|
| Train | 16 pairs | 32 | 160 |
| Validation | 8 pairs | 16 | 80 |
| Test | 0 | 0 | 0 |

There is deliberately **no v4 test split**. The 187-row merged test and the 75-row common comparison file are inherited unchanged by the derived v4 merged dataset. V4 examples are never appended to test.

## Files

- `conversations.jsonl`: 48-row master file.
- `splits/train.jsonl`: 32 rows.
- `splits/val.jsonl`: 16 rows.
- `template_groups.csv`: pair grouping and split manifest.
- `pair_review_matrix.csv`: one row per counterfactual pair for human review.
- `annotation_audit.json`: review-only notes for existing ambiguous labels; not a training source.
- `quality_review_report.json`: counts, provenance, and limitations.

## Validation

Run after the v1/v2/v3 source files are present:

```bash
python -m ml.phobert_multitask.validate_supplemental_v4_pairs --repo-root .
```

The validator checks schema, provenance, exactly 24 matched pairs, pair consistency, the intended flag contrast, train/validation grouping, no v4 test split, no exact normalized message overlap with existing test sources, and no cross-split lexical near-duplicate groups.

## Merge into a separate training experiment

```bash
python -m ml.phobert_multitask.build_merged_dataset_v3 --repo-root .
python -m ml.phobert_multitask.build_merged_dataset_v4 --repo-root .
python -m ml.phobert_multitask.build_merged_dataset_v4 --repo-root . --check
```

The derived directory is `ml/phobert_multitask/merged_v1v2v3v4/`. Expected split sizes are 864 train / 208 validation / 187 test. The 32 train and 16 validation v4 rows are the only additions. The 187 test rows and 75-row comparison file are copied from v1/v2/v3 without adding, editing, or reusing any v4 example.

## Important limitations

- All v4 rows remain synthetic drafts and require independent human review before being treated as gold labels.
- The 24 domains are deliberately constructed counterfactuals, not a representative sample of real scam conversations.
- This dataset targets message-level behavioural distinctions; it is not evidence of real-world performance.
- NEW_1115 remains the reference checkpoint. LocalBlocks is not the primary model.
- Existing test sets have already been examined in prior comparisons. They may be reported as repeated diagnostic comparisons, but must not be described as a new untouched benchmark or used to tune thresholds.
- Do not overwrite source datasets, prior merged datasets, or any saved checkpoint.
