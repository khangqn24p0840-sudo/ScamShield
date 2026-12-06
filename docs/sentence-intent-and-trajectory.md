# Sentence intent and multi-turn conversation analysis

## Scope of this change

This change adds an explainable, on-device rules layer for two gaps in ScamShield:

1. Distinguish a message that reports or warns about a scam from a message that asks the recipient to take a risky action.
2. Detect a gradual sequence in which the same sender builds trust, asks for secrecy, creates urgency, or discourages verification before asking for a sensitive action.

The Android UI is unchanged. No transcript is sent to the server by these new local analyzers.

## Sentence intent

`SentenceIntentAnalyzer` assigns one primary intent:

- `DIRECT_REQUEST`: an action is explicitly requested of the recipient.
- `INDIRECT_REQUEST`: the recipient is guided toward an action such as opening an app, checking a code, visiting a link, or signing in.
- `REPORTED_SCAM`: the text appears to recount or quote a previous scam attempt.
- `SAFETY_ADVICE`: the text warns against unsafe actions.
- `NEGATED_REQUEST`: the unsafe action is explicitly negated.
- `PRESSURE`: the text contains urgency or threat cues.
- `QUESTION`: a question/information request without a classified action request.
- `NEUTRAL`: none of the above.

Action targets are recorded separately, such as OTP/verification code, money/deposit, credentials/identity, link/website, and app/remote access. A target mention alone is not enough to classify an actionable request.

`ScamDetector.analyze()` now gates the legacy keyword/TFLite score for reported scams, safety advice, negated requests, and questions. In those contexts, only suspicious shortened/unusual URL evidence is retained. Direct and indirect requests continue through the existing rules and TFLite score.

This intentionally conservative gate avoids treating phrases such as “Hôm qua có người yêu cầu tôi cung cấp mã OTP” or “Tuyệt đối không gửi OTP” as an active request to the reader.

## Multi-turn trajectory

`ConversationTrajectoryAnalyzer` accepts ordered `ConversationTurn(sender, text, timestamp)` values. It:

1. Excludes turns authored by the user and turns without a reliable sender identity from trajectory attribution.
2. Groups cues by the same external sender.
3. Looks for a later sensitive action request after earlier trust/authority, secrecy, pressure, or verification-suppression cues.
4. Adds a bounded score (maximum 40) and explanatory reasons only when at least one control/pressure cue precedes the sensitive action.

Trust/authority by itself is not enough. A sensitive action request without prior manipulation cues is still assessed by the existing single-message rules.

## Integrated capture paths

- SMS: a watched sender's recent stored messages are evaluated as a sequence; untracked SMS continues through single-message analysis.
- Social notifications: the short-lived, per-thread context buffer is passed as structured turns. It still contains only the messages exposed by Android notifications.
- Accessibility chat capture: recent stored messages retain sender labels and timestamps and are passed as structured turns.

The sender “Bạn”/“You”/“Me” is excluded from conversation risk aggregation. Accessibility turns whose sender is “Người gửi chưa xác định” do not contribute trajectory cues, although their individual message may still be assessed.

## Current limitations

- This first implementation is deterministic and explainable; it is **not** a PhoBERT intent model.
- Vietnamese paraphrases, sarcasm, mixed-language text, ambiguous quotes, and complex negation can still be misclassified.
- Notification access may omit outgoing messages, old messages, attachments, or metadata. Accessibility may not expose a reliable sender for every bubble.
- The existing four-class PhoBERT checkpoint is trained for legitimate/spam/scam and scam subtype labels. It has not been trained on the intent labels above.
- Do not claim these rules have production-level precision/recall. Run the Android unit tests and a reviewed, independent Vietnamese conversation benchmark before enabling broader deployment.

## Annotation data for a future PhoBERT intent model

Use `ml/intent/intent_review_template.csv`. Each conversation must have a stable pseudonymous `conversation_id`; split train/validation/test by conversation, never by individual message. Only manually reviewed `review_status=confirmed` rows should be used for supervised training. Keep uncertain and pending examples out of training. Never infer a ground-truth scam label from the presence of OTP, a URL, urgency, or a money-related word alone.

Suggested review workflow:

1. Annotate the primary communicative intent of each message.
2. Separately annotate action target and manipulation cues; a message can have more than one cue.
3. Review the surrounding conversation before confirming an indirect request or a reported/quoted scam.
4. Keep held-out conversations and external source data separate from training and model selection.
5. Report per-class precision, recall, F1, macro-F1, false-positive rate, and confusion matrices. Include explicit counts for rare classes.

## Regression tests

`SentenceIntentAnalyzerTest.kt` covers reported scams, safety advice, direct and indirect OTP requests, plain questions, same-sender escalation, exclusion of user-authored turns, and sender/chronology separation.
