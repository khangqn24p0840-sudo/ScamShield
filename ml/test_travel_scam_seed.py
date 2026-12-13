"""Regression checks for lightweight travel-scam TFLite seed data."""
import unittest

import seed_data


class TravelScamSeedTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.texts, cls.labels, cls.groups = seed_data.generate()

    def test_has_both_binary_classes(self):
        self.assertEqual(set(self.labels), {0, 1})

    def test_travel_fraud_domains_are_present_in_scam_class(self):
        scam_texts = [
            text.casefold()
            for text, label in zip(self.texts, self.labels)
            if label == 1
        ]
        combined = "\n".join(scam_texts)
        for evidence in (
            "tour du lịch", "đặt cọc", "visa", "hoàn phí",
            "fanpage", "biên lai", "vé máy bay", "mã giữ chỗ",
        ):
            with self.subTest(evidence=evidence):
                self.assertIn(evidence, combined)

    def test_legitimate_and_prevention_examples_are_in_benign_class(self):
        benign_texts = [
            text.casefold()
            for text, label in zip(self.texts, self.labels)
            if label == 0
        ]
        combined = "\n".join(benign_texts)
        for evidence in (
            "hợp đồng", "không thể bảo đảm", "website chính thức",
            "số vé điện tử", "cảnh báo",
        ):
            with self.subTest(evidence=evidence):
                self.assertIn(evidence, combined)

    def test_template_groups_do_not_mix_binary_labels(self):
        labels_by_group = {}
        for label, group in zip(self.labels, self.groups):
            labels_by_group.setdefault(group, set()).add(label)
        self.assertTrue(labels_by_group)
        self.assertTrue(all(len(labels) == 1 for labels in labels_by_group.values()))

    def test_every_template_group_has_multiple_variations(self):
        counts = {}
        for group in self.groups:
            counts[group] = counts.get(group, 0) + 1
        self.assertTrue(all(count >= 2 for count in counts.values()))


if __name__ == "__main__":
    unittest.main()
