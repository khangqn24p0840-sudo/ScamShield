import unittest
import hard_examples_v3

class V3HardExampleTests(unittest.TestCase):
    def test_training_set_has_both_classes(self):
        labels = {row[1] for row in hard_examples_v3.TRAIN_EXAMPLES}
        self.assertEqual(labels, {0, 1})

    def test_stress_set_has_both_classes(self):
        labels = {row[1] for row in hard_examples_v3.STRESS_EXAMPLES}
        self.assertEqual(labels, {0, 1})

    def test_user_false_positive_probes_are_held_out(self):
        train_texts = {row[0] for row in hard_examples_v3.TRAIN_EXAMPLES}
        stress_texts = {row[0] for row in hard_examples_v3.STRESS_EXAMPLES}
        self.assertEqual(len(stress_texts), len(hard_examples_v3.STRESS_EXAMPLES))
        self.assertFalse(train_texts & stress_texts)
        user_cases = {"user-fp-01", "user-fp-02", "user-fp-03", "user-fp-04"}
        stress_ids = {row[2] for row in hard_examples_v3.STRESS_EXAMPLES}
        self.assertTrue(user_cases.issubset(stress_ids))

    def test_expected_labels_for_contrast_examples(self):
        by_id = {row[2]: row for row in hard_examples_v3.STRESS_EXAMPLES}
        for case_id in ("user-fp-01", "user-fp-02", "user-fp-03", "user-fp-04", "user-fp-05",
                        "stress-benign-01", "stress-benign-08"):
            self.assertEqual(by_id[case_id][1], 0)
        for case_id in ("stress-scam-01", "stress-scam-12"):
            self.assertEqual(by_id[case_id][1], 1)

if __name__ == "__main__":
    unittest.main()

    def test_call_otp_pressure_case_is_held_out_positive(self):
        train_texts = {row[0] for row in hard_examples_v3.TRAIN_EXAMPLES}
        by_id = {row[2]: row for row in hard_examples_v3.STRESS_EXAMPLES}
        self.assertIn("stress-scam-11", by_id)
        self.assertEqual(by_id["stress-scam-11"][1], 1)
        self.assertNotIn(by_id["stress-scam-11"][0], train_texts)
