# Copyright 2026 TingYuNya
#
# Licensed under the Apache License, Version 2.0 (the "License");
# you may not use this file except in compliance with the License.
# You may obtain a copy of the License at
#
#     http://www.apache.org/licenses/LICENSE-2.0
#
# Unless required by applicable law or agreed to in writing, software
# distributed under the License is distributed on an "AS IS" BASIS,
# WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
# See the License for the specific language governing permissions and
# limitations under the License.

import hashlib
import importlib.util
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch


ROOT = Path(__file__).resolve().parent.parent
SPEC = importlib.util.spec_from_file_location(
    "join_recording_parts", ROOT / "tools" / "join_recording_parts.py"
)
join_parts = importlib.util.module_from_spec(SPEC)
assert SPEC.loader is not None
SPEC.loader.exec_module(join_parts)

SAMPLE_HASH = "0123456789ab"


def write_parts(directory: Path, original_name: str, payload: bytes, part_bytes: int):
    checksum = hashlib.sha256(payload).hexdigest()[:12]
    chunks = [payload[i : i + part_bytes] for i in range(0, len(payload), part_bytes)]
    count = len(chunks)
    width = max(3, len(str(count)))
    paths = []
    for index, chunk in enumerate(chunks, start=1):
        part = directory / f"{original_name}.{checksum}.part{index:0{width}d}-of-{count}"
        part.write_bytes(chunk)
        paths.append(part)
    return paths


class JoinRecordingPartsSecurityTests(unittest.TestCase):
    def test_rejects_all_windows_reserved_device_names(self):
        reserved = [
            "CON", "PRN", "AUX", "NUL",
            *(f"COM{i}" for i in range(1, 10)),
            *(f"LPT{i}" for i in range(1, 10)),
        ]
        variants = []
        for base in reserved:
            variants.extend([
                base,
                base.lower(),
                f"{base}.wav",
                f"{base.lower()}.m4a",
                f"{base.title()}.tar.gz",
                f"{base} .wav",
            ])
        for name in variants:
            part = Path(f"{name}.{SAMPLE_HASH}.part001-of-2")
            with self.subTest(name=name):
                with self.assertRaises(join_parts.JoinError) as err:
                    join_parts.parse_part(part)
                self.assertIn("--output", str(err.exception))

    def test_rejects_trailing_dots_and_spaces(self):
        invalid_names = [
            "recording.wav.",
            "recording.wav..",
            "recording.wav ",
            "recording.wav   ",
            "clip. ",
            "clip .",
            "...",
            "   ",
        ]
        for name in invalid_names:
            part = Path(f"{name}.{SAMPLE_HASH}.part001-of-2")
            with self.subTest(name=name):
                with self.assertRaises(join_parts.JoinError) as err:
                    join_parts.parse_part(part)
                self.assertIn("--output", str(err.exception))

    def test_allows_non_reserved_similar_names(self):
        valid_names = [
            "COM0.wav",
            "COM10.wav",
            "LPT0.wav",
            "LPT10.wav",
            "CONSOLE.wav",
            "NULL.m4a",
            "my_con.wav",
            "通话录音_20261206.m4a",
        ]
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            for name in valid_names:
                part = directory / f"{name}.{SAMPLE_HASH}.part001-of-2"
                part.write_bytes(b"x")
                with self.subTest(name=name):
                    parsed_name, checksum, count_text, count, width = join_parts.parse_part(part)
                    self.assertEqual(parsed_name, name)
                    self.assertEqual(checksum, SAMPLE_HASH)
                    self.assertEqual(count_text, "2")
                    self.assertEqual(count, 2)
                    self.assertEqual(width, 3)

    def test_restore_valid_parts_from_any_part(self):
        payload = b"0123456789abcdef" + b"ghijklmnop"
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            parts = write_parts(directory, "meeting.m4a", payload, part_bytes=16)
            with patch.object(join_parts, "PART_BYTES", 16), patch.object(join_parts, "SINGLE_LIMIT", 20):
                restored = join_parts.restore(parts[1], None)
            self.assertEqual(restored, directory / "meeting.m4a")
            self.assertEqual(restored.read_bytes(), payload)

    def test_trailing_dot_or_space_requires_safe_output_override(self):
        payload = b"A" * 16 + b"B" * 10
        for unsafe_original in ("call.wav ", "call.wav."):
            with self.subTest(original=unsafe_original), tempfile.TemporaryDirectory() as tmp:
                directory = Path(tmp)
                parts = write_parts(directory, unsafe_original, payload, part_bytes=16)
                with patch.object(join_parts, "PART_BYTES", 16), patch.object(join_parts, "SINGLE_LIMIT", 20):
                    with self.assertRaises(join_parts.JoinError) as err:
                        join_parts.restore(parts[0], None)
                    self.assertIn("--output", str(err.exception))

                    safe_target = directory / "restored_call.wav"
                    restored = join_parts.restore(parts[0], safe_target)
                    self.assertEqual(restored, safe_target)
                    self.assertEqual(safe_target.read_bytes(), payload)

    def test_explicit_output_also_rejects_reserved_and_trailing_chars(self):
        payload = b"A" * 16 + b"B" * 10
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            parts = write_parts(directory, "safe.wav", payload, part_bytes=16)
            with patch.object(join_parts, "PART_BYTES", 16), patch.object(join_parts, "SINGLE_LIMIT", 20):
                for bad_name in ("CON.wav", "nul", "Com5.m4a", "out.wav.", "out.wav "):
                    with self.subTest(bad_name=bad_name):
                        with self.assertRaises(join_parts.JoinError) as err:
                            join_parts.restore(parts[0], directory / bad_name)
                        self.assertIn("--output", str(err.exception))

    def test_checksum_mismatch_missing_part_and_existing_output(self):
        payload = b"X" * 16 + b"Y" * 10
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            parts = write_parts(directory, "voice.wav", payload, part_bytes=16)
            with patch.object(join_parts, "PART_BYTES", 16), patch.object(join_parts, "SINGLE_LIMIT", 20):
                # Corrupt part 2 -> checksum failure, destination not created
                parts[1].write_bytes(b"Z" * 10)
                with self.assertRaises(join_parts.JoinError):
                    join_parts.restore(parts[0], None)
                self.assertFalse((directory / "voice.wav").exists())

                # Remove part 2 -> missing part error
                parts[1].unlink()
                with self.assertRaises(join_parts.JoinError):
                    join_parts.restore(parts[0], None)

                # Restore part 2, create existing target -> FileExistsError without overwrite
                parts[1].write_bytes(b"Y" * 10)
                existing = directory / "voice.wav"
                existing.write_bytes(b"keep-existing")
                with self.assertRaises(FileExistsError):
                    join_parts.restore(parts[0], None)
                self.assertEqual(existing.read_bytes(), b"keep-existing")

    def test_invalid_part_headers_rejected(self):
        for bad in [
            "plain.wav",
            f"clip.{SAMPLE_HASH}.part001-of-1",
            f"clip.{SAMPLE_HASH}.part01-of-2",
            f"clip.{SAMPLE_HASH}.part003-of-2",
            f"..{SAMPLE_HASH}.part001-of-2",
            f"...{SAMPLE_HASH}.part001-of-2",
        ]:
            with self.subTest(bad=bad):
                with self.assertRaises(join_parts.JoinError):
                    join_parts.parse_part(Path(bad))


if __name__ == "__main__":
    unittest.main()
