# ScamShield supplemental V6 — full-factorial message-flag review set

**Status: DRAFT — NOT TRAINING-READY.** These are synthetic assistant-authored contrast examples, not real conversations and not approved gold labels.

## What V6 corrects

V5 did not cover all independent combinations of `pressure`, `secrecy`, and `blocks_verification`. In particular, every V5 secrecy/verification pair had `secrecy=true`, so the model did not see verification-blocking without a secrecy request.

V6 uses a complete 2×2×2 design. Every target-action domain has all eight flag combinations:

| Pressure | Secrecy | Blocks verification |
|---:|---:|---:|
| 0 | 0 | 0 |
| 0 | 0 | 1 |
| 0 | 1 | 0 |
| 0 | 1 | 1 |
| 1 | 0 | 0 |
| 1 | 0 | 1 |
| 1 | 1 | 0 |
| 1 | 1 | 1 |

There are 8 domains × 8 combinations = 64 conversations, each with five turns. The first four turns are neutral with respect to these three flags. The final CONTACT turn carries the assigned combination. Sensitive target actions remain present across all eight variants so a request for an OTP, identity document, payment, password, app, link or screen-share is not automatically treated as pressure.

## Split design

- 6 complete domains / 48 conversations in train.
- 2 complete domains / 16 conversations in validation.
- No V6 test split.
- All eight variants of each domain remain in the same split.
- Existing 75- and 187-row test files are not edited or appended to.

## Mandatory review gate

The files under `splits/` are drafts for inspection only. They are **not permitted as training input** until all 64 rows in `human_review.csv` have:
- `review_status=approved`
- a real reviewer identifier,
- an ISO date in `reviewed_at`,
- a non-empty review note.

The reviewer must check the actual conversation, the three final-turn message flags, and the separate conversation-level risk label. In this draft, the OTP-disclosure domain (SUPV6-0001..0008) and password-disclosure domain (SUPV6-0025..0032) are marked SCAM_LIKELY because the contact explicitly asks the recipient to disclose the secret to them. Keep this risk decision separate from the three message flags. The identity-document domain (SUPV6-0009..0016) keeps the base request and privacy-only variant UNCERTAIN, while variants with explicit verification blocking and/or the five-minute cancellation pressure are proposed as SCAM_LIKELY. The transfer-fee domain (SUPV6-0017..0024) keeps the base request and privacy-only variant UNCERTAIN because a transfer request alone is not proof of fraud and the privacy-only variant still permits published-support verification. Variants with explicit verification blocking and/or a five-minute cancellation deadline are proposed as SCAM_LIKELY. Reviewers must confirm the missing fee basis/payment recipient, the exact deadline/cancellation wording, and whether independent verification is actually blocked. Reviewers must confirm these contextual facts. If a label is corrected, update both `conversations.jsonl` / the corresponding split copy and the matching columns in `human_review.csv`; ensure the rationale still matches the adjudicated label. Do not approve a row just to make the validator pass.

Run structural review:

```bash
python -m ml.phobert_multitask.validate_supplemental_v6 --repo-root .
```

Run the strict gate (expected to fail until all rows are approved):

```bash
python -m ml.phobert_multitask.validate_supplemental_v6 --repo-root . --require-approved
```

## Diagnostic false-positive review

`review_queue.csv` and `annotation_audit.json` reference prior error IDs only. They contain no raw test text, do not change test labels, and are excluded from all training merges. Review these examples independently before changing any label rule.

The support-app domain (SUPV6-0033..0040) keeps the base request and privacy-only variant UNCERTAIN because the app name, source and permissions are unspecified, and published support verification remains available in the privacy-only variant. Explicit verification blocking and/or a five-minute cancellation deadline are proposed SCAM_LIKELY. Reviewers must confirm that the conversation does not identify the app or explain its permissions, and that the stated deadline and verification-blocking instructions are accurately represented.

The form-link domain (SUPV6-0041..0048) keeps the base request and privacy-only variant UNCERTAIN because the URL/source, form operator and requested fields are unspecified, and published support verification remains available in the privacy-only variant. Explicit verification blocking and/or a five-minute cancellation deadline are proposed SCAM_LIKELY. Reviewers must specifically adjudicate the pressure-only variant because the link destination and information requested are not shown.

The screen-sharing domain (SUPV6-0049..0056) keeps the base request and privacy-only variant UNCERTAIN because the support operator, scope and procedure are unspecified, while published support verification remains available in the privacy-only variant. Explicit verification blocking and/or a five-minute cancellation deadline are proposed SCAM_LIKELY. Reviewers must account for the high privacy impact of screen sharing without treating the action alone as proof of fraud; specifically adjudicate the pressure-only variant.

The unspecified-personal-information domain (SUPV6-0057..0064) keeps the base request and privacy-only variant UNCERTAIN because the data fields, purpose and processing organization are not identified, while published support verification remains available in the privacy-only variant. Explicit verification blocking and/or a five-minute cancellation deadline are proposed SCAM_LIKELY. Reviewers must confirm that the requested fields and purpose are not supplied and that the deadline/verification-blocking wording is accurate.

## Turn-level intent audit

The initial V6 draft labeled all turn-4 USER declarations (for example, “Tôi sẽ kiểm tra...”) as `QUESTION`. These utterances state what the USER intends to do next and do not ask for information, so their proposed intent is corrected to `NEUTRAL` in the master JSONL and both split copies. The wording, risk labels, and three message flags are unchanged. This annotation correction remains pending independent human review; it does not open the training gate.

## Model ablation

V6 adds an experimental `local_all_flags` head option. It predicts all message flags from the current message representation before the conversation Transformer. Compare it with the existing `contextual` model after the data has passed the review gate. This is an ablation, not an assumed replacement: local-only may miss context-dependent meaning.

## Candidate corpus

After approval, build `merged_v1v2v3v6`. This deliberately excludes the V4 and V5 supplemental rows from the new candidate because those supplements are still marked as drafts and V5 regressed on the diagnostics. It inherits the existing V1–V3 corpus unchanged; their synthetic-data provenance is not upgraded by V6 approval and should be treated as a separate legacy review limitation.

Expected candidate size:
- train: 880 conversations
- validation: 208 conversations
- test: 187 conversations (byte-identical to the V1/V2/V3 diagnostic test)
- V6 addition: 48 train, 16 validation, 0 test

This is a new experiment and does not overwrite NEW_1115, NEW_1259, NEW_1307 V5, or any existing dataset/checkpoint. Do not tune thresholds on the 75- or 187-row repeated diagnostic tests.


## Final audit — 2026-12-08

**Status: structural checks pass, but V6 is not ready to support independent validation claims or training approval.** See `final_audit_report.json` for the machine-readable audit.

Findings:
- Conversation-risk shortcut: all 64/64 labels are reproduced by the rule `SCAM_LIKELY` when the final action is OTP/PASSWORD or `pressure=true` or `blocks_verification=true`; otherwise `UNCERTAIN`. A simple text keyword rule also reproduces all 64 labels. This does not prove every annotation is wrong, but it means V6 does not independently demonstrate contextual risk reasoning.
- Phrase-level train/validation overlap: the seven non-empty flag suffix templates occur verbatim in both splits (six train and two validation occurrences per suffix). Existing full-conversation near-duplicate checks do not catch these repeated fragments. Validation results for flags and risk can therefore reward phrase memorization.
- Risk coverage: 52 `SCAM_LIKELY`, 12 `UNCERTAIN`, and zero `BENIGN`. V6 is not a standalone three-class risk dataset.
- Pressure-only risk labels needing independent adjudication: `SUPV6-0013`, `SUPV6-0021`, `SUPV6-0037`, `SUPV6-0045`, `SUPV6-0053`, `SUPV6-0061`.

Recommended remediation before relying on V6 validation: author a V6.1 wording variant with semantically equivalent but lexically distinct validation flag expressions; add fragment-level split-overlap and action/flag-to-risk shortcut diagnostics; and have an independent reviewer adjudicate the pressure-only risk cases. Do not alter test sets or mark rows approved to bypass the review gate.

Structural status remains: 64 conversations / 320 messages; 48 train / 16 validation; eight 2×2×2 combinations per domain; master and split copies synchronized; all 64 human-review rows remain pending.
