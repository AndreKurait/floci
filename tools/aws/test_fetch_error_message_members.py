"""Tests for tools/aws/fetch_error_message_members.py."""
from __future__ import annotations

import io
import json
import sys
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, str(Path(__file__).resolve().parent))
import fetch_error_message_members as fetcher  # noqa: E402

COMMIT = "f50b34c641b6bf6672ece25e44e6ac269475d276"
LISTED = "1 validation error detected: Value '' at 'name' failed to satisfy constraint: ..."


def step(target: str | None, body: object, status: int = 400, content_type: str | None = None) -> dict:
    headers = {"X-Amz-Target": target, "Content-Type": content_type}
    return {"input": {"headers": {name: value for name, value in headers.items() if value}},
            "output": {"status": status, "body": body}}


def archive(files: dict[str, list[dict]], commit: str | None = COMMIT) -> bytes:
    data = io.BytesIO()
    with tarfile.open(fileobj=data, mode="w:gz", format=tarfile.PAX_FORMAT,
                      pax_headers={"comment": commit} if commit else {}) as tar:
        for name, steps in files.items():
            content = json.dumps({"steps": steps}).encode()
            entry = tarfile.TarInfo(f"suite-main/{name}")
            entry.size = len(content)
            tar.addfile(entry, io.BytesIO(content))
    return data.getvalue()


class AnsweredTest(unittest.TestCase):
    def test_the_member_of_each_refusal_by_the_prefix_of_its_target(self):
        self.assertEqual(
            [("svc_2026", "errors", "NotFound", "Message"), ("svc_2026", "errors", "Gone", "message"),
             ("com.svc", "constraints", "ValidationException", "message"),
             ("com.svc", "errors", "ValidationException", "Message"), ("svc_2026", "errors", "Invalid", "Message")],
            list(fetcher.answered([
                step("svc_2026.Get", {"__type": "NotFound", "Message": "a"}),
                step("svc_2026.Get", {"__type": "com.example#Gone:http://doc", "message": "a"}),
                step("com.svc.Get", {"__type": "ValidationException", "message": LISTED}),
                step("com.svc.Get", {"__type": "ValidationException", "Message": "No such state"}),
                step("svc_2026.Get", {"__type": "Invalid", "Message": LISTED})])))

    def test_what_is_no_refusal_of_a_json_service_with_one_message(self):
        self.assertEqual([], list(fetcher.answered([
            step(None, {"__type": "NotFound", "Message": "a"}),
            step("garbage", {"__type": "NotFound", "Message": "a"}),
            step("svc.Get", {"__type": "NotFound", "Message": "a"}, status=200),
            step("svc.Get", {"__type": "NotFound", "message": "a"}, content_type="application/x-amz-cbor-1.1"),
            step("svc.Get", {"__type": "NotFound"}), step("svc.Get", {"__type": "NotFound", "message": None}),
            step("svc.Get", {"__type": "NotFound", "message": "a", "Message": "a"}),
            step("svc.Get", {"message": "a"}), step("svc.Get", "text"), step("svc.Get", None)])))


class BuildTest(unittest.TestCase):
    def test_a_service_has_the_member_most_of_an_errors_records_have(self):
        read = fetcher.read_all(archive({
            "wire/svc/a.json": [step("svc.Get", {"__type": "NotFound", "Message": "a"})] * 2,
            "wire/svc/b.json": [step("svc.Get", {"__type": "NotFound", "message": "a"}),
                                step("svc.Get", {"__type": "ValidationException", "message": LISTED})],
            "wire/other/a.json": [step("other.Get", {"__type": "Gone", "message": "a"})],
            "behavioral/svc/a.json": [step("svc.Get", {"__type": "Unread", "message": "a"})]}))

        built = fetcher.build(read)

        self.assertEqual({"other": {"errors": {"Gone": "message"}},
                          "svc": {"constraints": "message", "errors": {"NotFound": "Message"}}}, built["services"])
        self.assertEqual(COMMIT, built["_source"]["commit"])

    def test_an_archive_without_a_commit_or_a_refusal_is_refused(self):
        refusal = {"wire/svc/a.json": [step("svc.Get", {"__type": "Gone", "message": "a"})]}
        with self.assertRaisesRegex(ValueError, "names no commit"):
            fetcher.read_all(archive(refusal, commit=None))
        with self.assertRaisesRegex(ValueError, "no refusal"):
            fetcher.read_all(archive({"wire/svc/a.json": []}))


class VerifyTest(unittest.TestCase):
    def verify(self, vendored: dict, records: list[dict]) -> int:
        with tempfile.TemporaryDirectory() as folder:
            output = Path(folder) / "members.json"
            output.write_text(json.dumps({"services": vendored}), encoding="utf-8")
            with mock.patch.object(fetcher, "OUTPUT", output), mock.patch("sys.stderr", io.StringIO()):
                return fetcher.main(["--verify"], fetch_archive=lambda url: archive({"wire/svc/a.json": records}))

    def test_only_what_the_suite_no_longer_records_fails(self):
        records = [step("svc.Get", {"__type": "Gone", "message": "a"}),
                   step("svc.Get", {"__type": "New", "Message": "a"}),
                   step("svc.Get", {"__type": "ValidationException", "message": LISTED})]
        self.assertEqual(0, self.verify({"svc": {"constraints": "message", "errors": {"Gone": "message"}}}, records))
        self.assertEqual(1, self.verify({"svc": {"errors": {"Gone": "Message"}}}, records))
        self.assertEqual(1, self.verify({"svc": {"constraints": "Message", "errors": {}}}, records))
        self.assertEqual(1, self.verify({"other": {"errors": {"Gone": "message"}}}, records))

    def test_a_suite_that_cannot_be_read_is_told_apart(self):
        def unread(url):
            raise OSError("refused")
        with mock.patch("sys.stderr", io.StringIO()):
            self.assertEqual(2, fetcher.main(["--verify"], fetch_archive=unread))


class VendoredFileTest(unittest.TestCase):
    def test_it_holds_both_members_and_names_its_commit(self):
        vendored = json.loads(fetcher.OUTPUT.read_text(encoding="utf-8"))
        self.assertRegex(vendored["_source"]["commit"], r"^[0-9a-f]{40}$")
        members = {member for service in vendored["services"].values() for member in service["errors"].values()}
        self.assertEqual({"message", "Message"}, members)


if __name__ == "__main__":
    unittest.main()
