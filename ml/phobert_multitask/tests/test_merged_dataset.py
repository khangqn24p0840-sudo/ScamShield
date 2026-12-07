import unittest

from ml.phobert_multitask.build_merged_dataset import class_weights_from_counts


class MergedDatasetHelperTests(unittest.TestCase):
    def test_class_weights_follow_train_only_inverse_sqrt_formula(self):
        weights = class_weights_from_counts(
            {"SCAM_LIKELY": 64, "BENIGN": 16, "UNCERTAIN": 16},
            ["SCAM_LIKELY", "BENIGN", "UNCERTAIN"],
        )
        self.assertAlmostEqual(weights["SCAM_LIKELY"], 0.70710678, places=7)
        self.assertAlmostEqual(weights["BENIGN"], 1.41421356, places=7)
        self.assertAlmostEqual(weights["UNCERTAIN"], 1.41421356, places=7)

    def test_missing_class_is_clipped_not_divided_by_zero(self):
        weights = class_weights_from_counts({"A": 100}, ["A", "B"])
        self.assertEqual(weights["B"], 3.0)

    def test_empty_counts_are_rejected(self):
        with self.assertRaises(ValueError):
            class_weights_from_counts({}, ["A", "B"])


if __name__ == "__main__":
    unittest.main()
