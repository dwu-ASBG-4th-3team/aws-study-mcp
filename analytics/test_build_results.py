import unittest

from build_results import build


class SnapshotTest(unittest.TestCase):
    def test_snapshot_is_written_as_extended_utc(self):
        for source, expected in [
            ("20261217T144713Z", "2026-12-17T14:47:13.000Z"),
            ("2026-12-17 14:47:13.123+00:00", "2026-12-17T14:47:13.123Z"),
            ("2026-12-17T14:47:13.000Z", "2026-12-17T14:47:13.000Z"),
        ]:
            with self.subTest(source=source):
                results = build([], source, "2026-12-17T15:00:00Z", ["owner"])
                self.assertEqual(results["owner"]["snapshotAt"], expected)

    def test_invalid_snapshots_are_rejected_before_formatting(self):
        for source in ["2026-12-17T14:47:13+09:00", "2026-12-17T15:00:00.000001Z"]:
            with self.subTest(source=source), self.assertRaises(ValueError):
                build([], source, "2026-12-17T15:00:00Z", ["owner"])
