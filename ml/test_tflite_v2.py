"""Regression checks for the V2 warm-start TFLite training pipeline."""
import unittest

import seed_data_v2
from retrain_tflite_v2 import split_by_template_groups


class TFLiteV2Tests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.texts, cls.labels, cls.groups = seed_data_v2.generate(per_template=3)

    def test_both_binary_classes_exist(self):
        self.assertEqual(set(self.labels), {0, 1})

    def test_each_template_group_has_one_label(self):
        by_group = {}
        for label, group in zip(self.labels, self.groups):
            by_group.setdefault(group, set()).add(label)
        self.assertTrue(by_group)
        self.assertTrue(all(len(values) == 1 for values in by_group.values()))

    def test_splits_are_group_disjoint_and_have_both_classes(self):
        train, validation, test = split_by_template_groups(self.groups, self.labels)
        group_sets = [
            {self.groups[i] for i in indexes}
            for indexes in (train, validation, test)
        ]
        self.assertFalse(group_sets[0] & group_sets[1])
        self.assertFalse(group_sets[0] & group_sets[2])
        self.assertFalse(group_sets[1] & group_sets[2])
        for indexes in (train, validation, test):
            self.assertEqual({self.labels[i] for i in indexes}, {0, 1})

    def test_incoming_code_requests_and_travel_fraud_are_covered(self):
        scam = "\n".join(
            text.casefold()
            for text, label in zip(self.texts, self.labels)
            if label == 1
        )
        for term in ("otp", "6 số", "đặt cọc", "visa", "fanpage", "vé máy bay", "mã giữ chỗ"):
            with self.subTest(term=term):
                self.assertIn(term, scam)

    def test_narrative_advice_and_legitimate_codes_are_benign(self):
        benign = "\n".join(
            text.casefold()
            for text, label in zip(self.texts, self.labels)
            if label == 0
        )
        for term in ("hồi trước", "khuyến cáo", "mã nhận hàng", "website chính thức", "số vé điện tử"):
            with self.subTest(term=term):
                self.assertIn(term, benign)


if __name__ == "__main__":
    unittest.main()
