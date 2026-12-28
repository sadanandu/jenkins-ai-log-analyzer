"""Exercise search and its shared descriptor-relative file policy."""

import json
import os
import sys
import tempfile
import unittest
from itertools import permutations
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import patch
from uuid import NAMESPACE_URL, uuid5

sys.path.insert(0, str(Path(__file__).resolve().parents[2] / "main/webapp/WEB-INF/harness"))

from tools import open_log_root, read  # noqa: E402


class SearchLogsTests(unittest.TestCase):
    def setUp(self):
        folder = tempfile.TemporaryDirectory()
        self.addCleanup(folder.cleanup)
        self.directory = Path(folder.name).resolve()
        mount = patch("tools.os.fstatvfs", return_value=SimpleNamespace(f_flag=os.ST_RDONLY, f_fsid=10))
        self.mount = mount.start()
        self.addCleanup(mount.stop)

    def write(self, path, data):
        target = self.directory / path
        target.parent.mkdir(parents=True, exist_ok=True)
        target.write_bytes(data)
        return target

    def search(self, query, path=".", newest_first=False):
        from tools import search_logs

        with open_log_root(self.directory) as root:
            return search_logs(root, query, path, newest_first)

    def read(self, path, offset=0):
        with open_log_root(self.directory) as root:
            return read(root, path, offset)

    def test_depth_first_sorted_discovery_includes_extensionless_and_rotated_logs(self):
        self.write("z.log", b"event z")
        self.write("rman_duplicate_spool_1", b"event rman")
        self.write("a.log", b"event a")
        self.write("a/run.log.2", b"event rotated")
        self.write("a/deeper/run", b"event nested")
        self.write("a/other.txt", b"unrelated")

        result = self.search("event")
        self.assertTrue(result["complete"])
        self.assertEqual(result["incomplete_reasons"], [])
        self.assertEqual([hit["path"] for hit in result["matches"]], [
            "a/deeper/run", "a/run.log.2", "a.log", "rman_duplicate_spool_1", "z.log",
        ])
        narrowed = self.search("event", "a")
        self.assertEqual([hit["path"] for hit in narrowed["matches"]], ["a/deeper/run", "a/run.log.2"])

    def test_line_numbers_and_offsets_are_based_on_original_bytes(self):
        prefix = "café\r\n".encode()
        second = b"fault \xff\r\n"
        self.write("rman", prefix + second + b"fault final")
        matches = self.search(r"^fault .*?$", "rman")["matches"]
        self.assertEqual(
            [(hit["line"], hit["offset"], hit["excerpt"]) for hit in matches],
            [(2, len(prefix), "fault \ufffd"), (3, len(prefix + second), "fault final")],
        )
        for hit in matches:
            with self.subTest(line=hit["line"]):
                self.assertEqual(self.read(hit["path"], hit["offset"])["text"].splitlines()[0], hit["excerpt"])

    def test_regex_is_case_sensitive_and_matches_once_per_line_even_when_zero_width(self):
        self.write("run", b"ERROR error error\nOK\r\nERROR")
        self.assertEqual([m["line"] for m in self.search("ERROR", "run")["matches"]], [1, 3])
        self.assertEqual([m["line"] for m in self.search(r"(?i)(?=error)", "run")["matches"]], [1, 3])
        self.assertEqual([m["line"] for m in self.search("^OK$", "run")["matches"]], [2])
        self.assertEqual(self.search("OK.*ERROR", "run")["matches"], [])

    def test_rejects_invalid_queries_and_paths(self):
        self.write("run", b"event")
        for query in (None, 2, "", " \t ", "[", "a\nb", "a\rb", "\u00e9" * 513):
            with self.subTest(query=repr(query)[:70]), self.assertRaises(ValueError):
                self.search(query, "run")
        self.assertTrue(self.search("a" * 1024, "run")["complete"])
        for path in (None, 2, "", str(self.directory / "run"), "../run", "a/../run", "bad\0path"):
            with self.subTest(path=path), self.assertRaises(ValueError):
                self.search("event", path)

    def test_hidden_entries_are_searched_and_protected_names_are_denied(self):
        self.write("regular", b"event")
        self.write(".hidden", b"event")
        self.write(".hidden-dir/nested", b"event")
        private_paths = [
            ".git/index", ".ssh/config", ".aws/config", ".codex/log",
            ".log-analysis-harness/log", ".api_key", ".netrc",
            ".npmrc", ".env", ".env.production", "nested/.env.local",
        ]
        for path in private_paths:
            self.write(path, b"event")
        result = self.search("event")
        self.assertEqual([hit["path"] for hit in result["matches"]], [".hidden", ".hidden-dir/nested", "regular"])
        self.assertTrue(result["complete"])
        self.assertEqual(result["skipped"], {"protected": len(private_paths)})
        self.assertEqual(self.search("event", ".hidden")["matches"][0]["path"], ".hidden")
        self.assertEqual(self.search("event", ".hidden-dir/nested")["matches"][0]["path"], ".hidden-dir/nested")
        for path in private_paths:
            with self.subTest(path=path):
                with self.assertRaises((ValueError, PermissionError)):
                    self.search("event", path)
                with self.assertRaises((ValueError, PermissionError)):
                    self.read(path)

    def test_symlinks_hard_links_special_files_and_nested_mounts_are_excluded(self):
        original = self.write("original", b"event")
        (self.directory / "alias").symlink_to(original)
        (self.directory / "dir-link").symlink_to(self.directory, target_is_directory=True)
        os.link(original, self.directory / "hard-link")
        os.mkfifo(self.directory / "pipe")
        nested = self.write("nested/run", b"event")
        nested_inode = nested.parent.stat().st_ino
        self.mount.side_effect = lambda fd: SimpleNamespace(
            f_flag=os.ST_RDONLY, f_fsid=11 if os.fstat(fd).st_ino == nested_inode else 10
        )

        self.write("safe", b"event")
        result = self.search("event")
        self.assertTrue(result["complete"])
        self.assertEqual([hit["path"] for hit in result["matches"]], ["safe"])
        self.assertTrue(result["skipped"])
        for path in ("original", "hard-link", "alias", "dir-link/safe", "pipe", "nested/run"):
            with self.subTest(path=path):
                with self.assertRaises((ValueError, OSError)):
                    self.search("event", path)
                with self.assertRaises((ValueError, OSError)):
                    self.read(path)

    def test_binary_with_a_late_nul_does_not_return_earlier_hits(self):
        self.write("binary", b"event\n" + b"a" * 4096 + b"\0")
        self.write("text", b"event")
        result = self.search("event")
        self.assertEqual([hit["path"] for hit in result["matches"]], ["text"])
        self.assertTrue(result["complete"])
        self.assertTrue(result["skipped"])
        with self.assertRaises((ValueError, OSError)):
            self.search("event", "binary")

    def test_empty_targets_and_complete_no_match_are_distinct_from_missing_targets(self):
        self.write("empty", b"")
        self.write("nonmatch", b"normal\n")
        (self.directory / "empty-dir").mkdir()
        for path in ("empty", "nonmatch", "empty-dir", "."):
            with self.subTest(path=path):
                result = self.search("error", path)
                self.assertEqual(result["matches"], [])
                self.assertTrue(result["complete"])
                self.assertEqual(result["incomplete_reasons"], [])
        with self.assertRaises((ValueError, OSError)):
            self.search("error", "missing")

    def test_excerpt_is_utf8_bounded_and_includes_a_match_away_from_line_start(self):
        self.write("run", ("é" * 400 + "TARGET" + "猫" * 400).encode())
        excerpt = self.search("TARGET", "run")["matches"][0]["excerpt"]
        self.assertIn("TARGET", excerpt)
        self.assertLessEqual(len(excerpt.encode("utf-8")), 512)

    def test_long_line_keeps_offsets_after_skipping_the_line_and_marks_coverage_incomplete(self):
        long_line = b"x" * (64 * 1024 + 1) + b"\n"
        self.write("run", b"hit\n" + long_line + b"hit")
        result = self.search("hit", "run")
        self.assertFalse(result["complete"])
        self.assertIn("long_line", result["incomplete_reasons"])
        self.assertEqual(
            [(hit["line"], hit["offset"]) for hit in result["matches"]],
            [(1, 0), (3, 4 + len(long_line))],
        )

    def test_up_to_fifty_matches_are_listed_one_by_one(self):
        self.write("run", b"".join(b"hit %d\n" % i for i in range(50)))
        result = self.search("hit", "run")
        self.assertTrue(result["complete"])
        self.assertEqual((result["note"], result["matches_per_file"], result["total_matches"]), ("", {}, 50))
        self.assertEqual([(hit["line"], hit["count"]) for hit in result["matches"]], [(i, 1) for i in range(1, 51)])

    def test_one_rare_line_among_many_similar_ones_is_shown(self):
        routine = b"10:%02d:%02d warning: retry %d for %s\nstep %d done\n"
        lines = [routine % (i // 60 % 60, i % 60, i, str(uuid5(NAMESPACE_URL, str(i))).encode(), i) for i in range(20_000)]
        rare = b"11:06:07 warning: queue is almost full\n"
        lines.insert(13_000, rare)
        self.write("a/run", b"".join(lines))
        self.write("b/run", b"warning: retry 7 for %s\n" % str(NAMESPACE_URL).encode())
        result = self.search("warning")
        self.assertTrue(result["complete"])
        self.assertEqual([(hit["path"], hit["count"]) for hit in result["matches"]],
                         [("a/run", 20_000), ("a/run", 1), ("b/run", 1)])
        self.assertEqual(result["matches"][1]["excerpt"], rare.decode().strip())
        self.assertEqual(self.read("a/run", result["matches"][1]["offset"])["text"][:len(rare)], rare.decode())
        self.assertIn("shown once", result["note"])
        self.assertEqual((result["total_matches"], result["files_with_matches"]), (20_002, 2))
        self.assertEqual(result["matches_per_file"], {"a/run": 20_001, "b/run": 1})

    def test_capped_search_keeps_rare_kinds_and_says_that_it_is_capped(self):
        def word(i):
            return "".join(chr(ord("a") + int(digit)) for digit in str(i))

        lines = [f"error in {word(i)}" for i in range(60)] * 2
        lines.insert(90, "error: only once")
        self.write("run", "\n".join(lines).encode())
        result = self.search("error", "run")
        self.assertFalse(result["complete"])
        self.assertEqual(result["incomplete_reasons"], ["matches"])
        self.assertIn("CAPPED: only 50 of at least 61 are shown", result["note"])
        self.assertIn("Do not conclude", result["note"])
        self.assertEqual(result["matches_per_file"], {"run": 121})
        self.assertEqual(len(result["matches"]), 50)
        self.assertIn(("error: only once", 1), [(hit["excerpt"], hit["count"]) for hit in result["matches"]])

    def test_kinds_that_continue_alike_are_merged_when_there_are_too_many(self):
        lines = [f"job {word} warning: slow reply from the node named {word}" for word in map("".join, permutations("abcdefgh", 5))]
        lines.insert(4_500, "job a warning: queue is almost full")
        self.write("run", "\n".join(lines).encode())
        for newest_first in (False, True):
            with self.subTest(newest_first=newest_first):
                result = self.search("warning", newest_first=newest_first)
                self.assertEqual({(hit["line"], hit["count"]) for hit in result["matches"]},
                                 {(len(lines) if newest_first else 1, len(lines) - 1), (4_501, 1)})
                self.assertEqual((result["complete"], result["incomplete_reasons"]), (False, ["matches"]))
                self.assertIn("CAPPED: more than 50 different kinds", result["note"])

    def test_more_kinds_than_can_be_remembered_are_still_counted(self):
        from tools import search_logs

        self.write("run", b"error a\nerror b\nerror c\n" * 20)
        for newest_first, expected in ((False, ["error a", "error b"]), (True, ["error c", "error b"])):
            with self.subTest(newest_first=newest_first), patch(f"{search_logs.__module__}.SEARCH_MAX_KINDS", 2):
                result = self.search("error", "run", newest_first)
                self.assertEqual([hit["excerpt"] for hit in result["matches"]], expected)
                self.assertEqual((result["complete"], result["total_matches"]), (False, 60))

    def test_newest_first_orders_by_file_time_and_prefers_the_last_lines(self):
        for path, modified in (("b", 100), ("a", 300), ("c", 200)):
            os.utime(self.write(path, b"event one\nevent two\n"), (modified, modified))
        result = self.search("event", newest_first=True)
        self.assertEqual([(hit["path"], hit["line"]) for hit in result["matches"]],
                         [("a", 2), ("a", 1), ("c", 2), ("c", 1), ("b", 2), ("b", 1)])
        os.utime(self.write("a", b"event 1\n" * 60), (300, 300))
        self.assertEqual(self.search("event 1", "a")["matches"][0]["line"], 1)
        self.assertEqual(self.search("event 1", "a", newest_first=True)["matches"][0]["line"], 60)

    def test_serialized_result_cap_counts_json_escaping(self):
        self.write("run", b"".join(b"hit" + b"\x01" * i + b"\n" for i in range(460, 510)))
        result = self.search("hit", "run")
        encoded = json.dumps(result, separators=(",", ":")).encode("utf-8")
        self.assertLessEqual(len(encoded), 32 * 1024)
        self.assertFalse(result["complete"])
        self.assertIn("response_bytes", result["incomplete_reasons"])
        self.assertIn("CAPPED", result["note"])
        self.assertGreater(len(result["matches"]), 0)
        self.assertLess(len(result["matches"]), 50)

    def test_counts_per_file_stay_within_the_result_limit(self):
        for i in range(60):
            self.write(f"{i:03}{'x' * 200}/{'y' * 200}", b"hit\n")
        result = self.search("hit")
        self.assertLessEqual(len(json.dumps(result, separators=(",", ":"))), 32 * 1024)
        self.assertEqual((result["files_with_matches"], result["total_matches"]), (60, 60))
        self.assertLess(len(result["matches_per_file"]), 60)
        self.assertEqual([(hit["count"], hit["path"][:3]) for hit in result["matches"]], [(60, "000")])

    def test_early_eof_is_incomplete_when_the_file_shrinks_after_open(self):
        log = self.write("run", b"hit\n")
        original_fstat = os.fstat
        inode = log.stat().st_ino

        def inflated_size(fd):
            info = original_fstat(fd)
            if info.st_ino != inode:
                return info
            fields = list(info)
            fields[6] += 64
            return os.stat_result(fields)

        with patch("tools.os.fstat", side_effect=inflated_size):
            result = self.search("hit", "run")
        self.assertEqual([hit["line"] for hit in result["matches"]], [1])
        self.assertFalse(result["complete"])
        self.assertIn("early_eof", result["incomplete_reasons"])

    def test_unreadable_discovered_file_is_incomplete_but_explicit_file_errors(self):
        self.write("denied", b"secret")
        self.write("safe", b"event")
        original_open = os.open

        def reject_one_file(path, *args, **kwargs):
            if path == "denied":
                raise PermissionError("synthetic inaccessible entry")
            return original_open(path, *args, **kwargs)

        with patch("tools.os.open", side_effect=reject_one_file):
            result = self.search("event")
            self.assertEqual([hit["path"] for hit in result["matches"]], ["safe"])
            self.assertFalse(result["complete"])
            self.assertIn("unreadable", result["incomplete_reasons"])
            with self.assertRaises((ValueError, OSError)):
                self.search("event", "denied")


    def test_scan_byte_cap_keeps_hits_before_the_cutoff(self):
        from tools import search_logs

        self.write("a.log", b"hit\n")
        self.write("z.log", b"other line\n" * 10)
        with patch(f"{search_logs.__module__}.SEARCH_MAX_BYTES", 12):
            result = self.search("hit", ".")
        self.assertEqual([hit["path"] for hit in result["matches"]], ["a.log"])
        self.assertFalse(result["complete"])
        self.assertIn("scan_bytes", result["incomplete_reasons"])
        self.assertIn("INCOMPLETE: part of the text was not searched", result["note"])

    def test_early_eof_does_not_complete_a_later_file_cut_off_mid_line(self):
        from tools import search_logs

        first = self.write("a.log", b"hit\n")
        self.write("z.log", b"hit incomplete\n")
        original_pread = os.pread

        def shrink(fd, count, offset):
            if os.fstat(fd).st_ino == first.stat().st_ino:
                return b""
            return original_pread(fd, count, offset)

        with (patch(f"{search_logs.__module__}.SEARCH_MAX_BYTES", 3),
              patch(f"{search_logs.__module__}.os.pread", side_effect=shrink)):
            result = self.search("hit", ".")
        self.assertEqual(result["matches"], [])
        self.assertEqual(set(result["incomplete_reasons"]), {"early_eof", "scan_bytes"})

    def test_entry_cap_leaves_later_paths_unsearched(self):
        from tools import search_logs

        for path in ("a.log", "b.log", "c.log"):
            self.write(path, b"hit\n")
        with patch(f"{search_logs.__module__}.SEARCH_MAX_ENTRIES", 2):
            result = self.search("hit", ".")
        self.assertEqual([hit["path"] for hit in result["matches"]], ["a.log", "b.log"])
        self.assertFalse(result["complete"])
        self.assertIn("entries", result["incomplete_reasons"])

    def test_soft_deadline_returns_an_incomplete_result_without_starting_scan(self):
        from tools import search_logs

        self.write("run", b"hit\n")
        clock = iter((0.0, 10.0))
        with patch(f"{search_logs.__module__}.monotonic", side_effect=lambda: next(clock, 10.0)):
            result = self.search("hit", ".")
        self.assertEqual(result["matches"], [])
        self.assertFalse(result["complete"])
        self.assertIn("deadline", result["incomplete_reasons"])

    def test_file_scan_uses_the_size_at_open_until_a_later_call(self):
        log = self.write("run", b"hit initial\n")
        original_fstat = os.fstat
        inode = log.stat().st_ino
        appended = False

        def append_once(fd):
            nonlocal appended
            info = original_fstat(fd)
            if info.st_ino == inode and not appended:
                appended = True
                with log.open("ab") as stream:
                    stream.write(b"hit later\n")
            return info

        with patch("tools.os.fstat", side_effect=append_once):
            first = self.search("hit", "run")
        self.assertTrue(first["complete"])
        self.assertEqual([hit["excerpt"] for hit in first["matches"]], ["hit initial"])
        self.assertEqual([hit["excerpt"] for hit in self.search("hit", "run")["matches"]], ["hit initial", "hit later"])


if __name__ == "__main__":
    unittest.main()
