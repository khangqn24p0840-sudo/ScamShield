import unittest
from prepare_real_sms_dataset import (
    assign_group_splits, deduplicate_exact, group_near_duplicates,
    normalize_for_group, redact_pii,
)

class RealSmsPreparationTests(unittest.TestCase):
    def test_normalization_groups_accents_and_case_variants(self):
        self.assertEqual(
            normalize_for_group("Tài khoản bị KHÓA 123"),
            normalize_for_group("Tai khoan bi khoa 999"),
        )

    def test_pii_redaction(self):
        text = "Gọi 0912345678, email a.person@example.com, STK 0276844637666"
        redacted, counts = redact_pii(text)
        self.assertIn("[PHONE]", redacted)
        self.assertIn("[EMAIL]", redacted)
        self.assertIn("[NUMBER]", redacted)
        self.assertEqual(counts["email"], 1)
        self.assertGreaterEqual(counts["phone"] + counts["long_number"], 2)

    def test_numeric_domain_parts_in_urls_are_preserved(self):
        redacted, _ = redact_pii("Open https://m.123456789.com/path now")
        self.assertIn("m.123456789.com", redacted)
        self.assertNotIn("[NUMBER].com", redacted)

    def test_exact_dedup(self):
        rows = [
            {"original_content": "Tài khoản của bạn", "source_label": 1},
            {"original_content": "Tai khoan cua ban", "source_label": 1},
            {"original_content": "Nội dung khác", "source_label": 0},
        ]
        unique, removed = deduplicate_exact(rows)
        self.assertEqual(len(unique), 2)
        self.assertEqual(removed, 1)

    def test_near_duplicate_grouping(self):
        rows = [
            {"_dedupe_key": "tai khoan cua ban dang bi khoa ngay hom nay"},
            {"_dedupe_key": "tai khoan cua ban dang bi khoa ngay hom nay"},
            {"_dedupe_key": "hom nay lop minh hop luc bay gio"},
        ]
        sizes = sorted(len(group) for group in group_near_duplicates(rows, 0.85))
        self.assertEqual(sizes, [1, 2])

    def test_group_splits_are_disjoint_and_cover_all_groups(self):
        rows = []
        for label in (0, 1):
            for group in range(30):
                for _ in range(2):
                    rows.append({"label": label, "group_id": f"{label}-{group}"})
        assignments = assign_group_splits(rows, seed=17)
        self.assertEqual(set(assignments.values()), {"train", "validation", "test"})
        self.assertEqual(len(assignments), 60)

if __name__ == "__main__":
    unittest.main()
