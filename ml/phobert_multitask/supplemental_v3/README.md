# ScamShield supplemental conversation dataset v3

**Status: synthetic draft requiring independent human review.** This is not a set of real user conversations and is not yet gold training data.

## Purpose

V3 targets the exact message-level distinction observed in the 75-row review:

- A sensitive request (OTP, password, identity document, payment, link, app, or screen share) is not automatically a `pressure` signal.
- A previous turn containing pressure must not cause later or earlier turns to inherit `pressure=true`.
- A request blocks verification only when it explicitly discourages independent verification.
- `pressure` and `blocks_verification` can occur separately.
- Benign official-channel flows and ordinary administrative deadlines provide counterexamples to the assumption that urgency or a sensitive action always means a scam.

## Size and split policy

- 96 conversations and 312 messages.
- 24 scenario domains, with four counterfactual variants in each domain.
- 8 complete domains in each split: 32 conversations train, 32 validation, 32 test.
- All four variants of a domain stay in one split.
- Every message includes written rationale for `pressure`, `secrecy`, and `blocks_verification`.

## Variants

| Variant | Conversation shape | Coverage |
|---|---|---|
| A | Multi-turn progression | Sensitive request without pressure, then pressure-only turn, then verification-block-only turn; benign and uncertain counterfactuals |
| B | Single direct request | Sensitive request with no pressure, followed by an explicit verification block; benign and ambiguous alternatives |
| C | Normal conversation | Benign ordinary exchange, including selected routine deadlines without scam signals; uncertain ordinary context |
| D | Insufficient context | Harmless or ambiguous short message without invented risk |

## Files

- `conversations.jsonl`: master source, 96 rows.
- `splits/train.jsonl`, `splits/val.jsonl`, `splits/test.jsonl`: fixed split copies.
- `template_groups.csv`: scenario-domain grouping and split manifest.
- `validate_supplemental_v3.py` output reports are generated when validation runs.

## Validate

```bash
python -m ml.phobert_multitask.validate_supplemental_v3 --repo-root .
```

The validator checks schema, provenance, flag rationales, message-local counterfactuals, label/risk variation, split isolation, and lexical near-duplicate isolation against base, v1, and v2.

V3 does not modify the original 795 conversations, v1, v2, the 1,115-row merged experiment, either saved checkpoint, the Android app, or the existing 75-row comparison test.
