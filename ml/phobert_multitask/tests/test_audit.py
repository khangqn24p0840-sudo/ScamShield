import unittest

from ml.phobert_multitask.audit import audit_conversation_risk_coupling


def row(label: str, risk: str) -> dict[str, str]:
    return {"conversation_label": label, "conversation_risk": risk}


class ConversationRiskShortcutAuditTests(unittest.TestCase):
    def test_detects_perfect_label_to_risk_lookup(self):
        splits = {
            "train": [
                row("MULTI_TURN_ESCALATION", "SCAM_LIKELY"),
                row("MULTI_TURN_ESCALATION", "SCAM_LIKELY"),
                row("NORMAL_CONVERSATION", "BENIGN"),
                row("NORMAL_CONVERSATION", "BENIGN"),
                row("INSUFFICIENT_CONTEXT", "UNCERTAIN"),
            ],
            "val": [
                row("MULTI_TURN_ESCALATION", "SCAM_LIKELY"),
                row("NORMAL_CONVERSATION", "BENIGN"),
                row("INSUFFICIENT_CONTEXT", "UNCERTAIN"),
            ],
            "test": [
                row("MULTI_TURN_ESCALATION", "SCAM_LIKELY"),
                row("NORMAL_CONVERSATION", "BENIGN"),
                row("INSUFFICIENT_CONTEXT", "UNCERTAIN"),
            ],
        }

        report = audit_conversation_risk_coupling(splits)

        self.assertTrue(report["shortcut_detected"])
        self.assertEqual(report["majority_by_label_baseline"]["test"]["accuracy"], 1.0)
        self.assertEqual(report["train_mapping_purity"], 1.0)

    def test_does_not_flag_label_with_multiple_risks_in_train(self):
        splits = {
            "train": [
                row("SINGLE_DIRECT_REQUEST", "SCAM_LIKELY"),
                row("SINGLE_DIRECT_REQUEST", "BENIGN"),
                row("NORMAL_CONVERSATION", "BENIGN"),
                row("INSUFFICIENT_CONTEXT", "UNCERTAIN"),
            ],
            "val": [
                row("SINGLE_DIRECT_REQUEST", "SCAM_LIKELY"),
                row("NORMAL_CONVERSATION", "BENIGN"),
                row("INSUFFICIENT_CONTEXT", "UNCERTAIN"),
            ],
            "test": [
                row("SINGLE_DIRECT_REQUEST", "BENIGN"),
                row("NORMAL_CONVERSATION", "BENIGN"),
                row("INSUFFICIENT_CONTEXT", "UNCERTAIN"),
            ],
        }

        report = audit_conversation_risk_coupling(splits)

        self.assertFalse(report["shortcut_detected"])
        self.assertIn(
            "SINGLE_DIRECT_REQUEST",
            report["train_labels_with_multiple_risks"],
        )

    def test_mapping_is_learned_from_train_not_test(self):
        splits = {
            "train": [
                row("SINGLE_DIRECT_REQUEST", "SCAM_LIKELY"),
                row("SINGLE_DIRECT_REQUEST", "SCAM_LIKELY"),
                row("SINGLE_DIRECT_REQUEST", "BENIGN"),
                row("NORMAL_CONVERSATION", "BENIGN"),
            ],
            "val": [
                row("SINGLE_DIRECT_REQUEST", "BENIGN"),
            ],
            "test": [
                row("SINGLE_DIRECT_REQUEST", "BENIGN"),
            ],
        }

        report = audit_conversation_risk_coupling(splits)

        self.assertEqual(
            report["train_label_to_risk_mapping"]["SINGLE_DIRECT_REQUEST"],
            "SCAM_LIKELY",
        )
        self.assertEqual(
            report["majority_by_label_baseline"]["test"]["accuracy"],
            0.0,
        )


if __name__ == "__main__":
    unittest.main()
