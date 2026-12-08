# Thu nghiem: app-level chat monitoring and reviewed feedback

This document defines the experimental behavior for the `thu-nghiem` branch. It is a design/acceptance specification, not a claim that the runtime implementation is complete.

## 1. Chat monitoring

### User experience
- Remove the requirement to select and track individual contacts/conversations.
- Offer a per-app switch for supported messaging apps (initially Zalo and Messenger). Enabling an app means visible-content checks start automatically while that app is in the foreground.
- The feature is OFF by default. The user must explicitly enable each supported app in ScamShield and separately approve Android Accessibility in system settings.
- ScamShield must show a persistent, understandable status/notification while app-level monitoring is enabled, plus a one-tap pause/stop control. The settings screen must show the current state and a clear disable control.
- Do not prompt for every contact or silently enable monitoring after installation.

### Collection boundaries
- Use Accessibility events only for the allowlisted app currently in the foreground; do not take periodic screenshots or inspect other apps.
- Read only visible, non-editable text nodes. Exclude password/OTP fields, message composers, payment/identity forms, hidden/off-screen nodes, and system UI.
- Debounce content-change events and analyze only a bounded visible snapshot. Do not crawl full conversation history or infer/read messages that are not on screen.
- Prefer on-device analysis. Do not upload raw chat text by default. Any optional server analysis needs a separate, clear consent step and redaction before transmission.
- Pause immediately when the user disables the feature, Accessibility permission is revoked, the app leaves the foreground, or a protected/sensitive screen is detected.
- Do not use accessibility to automate taps, send messages, or alter the other app.

### Warning UX
- Show concrete reasons, not just a risk score: e.g. urgent pressure, request for OTP/password, suspicious payment link, request to install an unknown app, impersonation, or secrecy pressure.
- Explain that a warning is a signal to verify independently, not proof that a person is a scammer.
- Avoid exposing message content in lock-screen notifications.

## 2. Feedback without contaminating training data

### Immediate feedback
- Each warning has two actions: “Đúng” and “Không đúng”.
- A click is feedback only; it is never a training label by itself.
- Store a minimal review record: opaque event ID, model/version, predicted category and confidence band, user feedback, timestamp, and review state. Do not store raw message text or contact identity in the feedback record.
- “Không đúng” moves the event to `PENDING_RECHECK`; it must not change model weights, thresholds, or training data.

### Independent re-check
- Re-run the event through an independent validation path (for example, a second rule/model version or a human review queue) using only data the user separately consented to retain.
- If the original content is unavailable or was not consented for retention, mark the case `INSUFFICIENT_EVIDENCE`; do not reconstruct it from private chat history.
- Outcomes: `CONFIRMED_FALSE_POSITIVE`, `CONFIRMED_TRUE_POSITIVE`, `INSUFFICIENT_EVIDENCE`, or `NEEDS_HUMAN_REVIEW`.
- Only confirmed, quality-checked examples may be proposed for a future offline training dataset. Require deduplication, label review, privacy review, and a versioned evaluation before any model release.
- Never perform online/self-training from a single user's tap. Keep a rollback path and compare candidate models against a fixed evaluation set.

## 3. Call-time voice prompt

- On a call-state event, show a notification with an action that opens a small in-app prompt; do not force-launch an activity from the background.
- The prompt asks whether the user wants voice-AI screening for this call. Default is No.
- Only after explicit Yes may the app check microphone permission and start an audio path, and only if Android/device APIs permit it. Do not attempt to bypass call-audio restrictions.
- Stop processing immediately when the call ends, permission is revoked, or the user stops the feature.
- If call audio is inaccessible, say so and keep text/call-number protections available. Speech-to-text is not voice-deepfake detection; do not label it as such.

## 4. Permission onboarding

- Do not present one “grant everything” action. Android runtime permissions, call-screening role, notification listener, Accessibility, overlay, and MediaProjection have separate system consent surfaces and should be requested only when the user enables the corresponding feature.
- Explain each permission in plain language before opening its Android settings page.
- Provide a central privacy/settings page where users can see and revoke each feature independently.

## 5. Acceptance tests before enabling by default

- App-level allowlist: only enabled packages are observed; switching apps stops processing.
- Per-app disable and global pause take effect immediately.
- Password, OTP, composer, payment and identity-entry screens are excluded.
- No raw chat content appears in logs, feedback records, analytics, or lock-screen notifications.
- “Không đúng” creates a pending review record and never changes the active model.
- Missing consent/evidence yields `INSUFFICIENT_EVIDENCE`, not a guessed label.
- Call prompt is notification-action based; No/timeout does not start microphone capture.
- Call processing stops on hang-up and on permission revocation.
- Build and device tests cover supported Android versions and major OEM behavior.

## 6. Current implementation status

The existing main-branch chat service is contact-target based and therefore does not yet satisfy the app-level behavior above. The existing conversation AI monitor also has a separate opt-in/backend path. This document does not claim those runtime paths have been replaced. Implementation must be done in small, reviewable commits and validated with Android builds and device tests before the feature is described as active.
