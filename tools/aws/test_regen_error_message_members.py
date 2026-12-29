"""Tests for tools/aws/regen_error_message_members.py."""
from __future__ import annotations

import json
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import regen_error_message_members as regen  # noqa: E402


def error(member: str | None, **extra) -> dict:
    return {"type": "structure", "exception": True, "members": {member: {"shape": "S"}} if member else {}, **extra}


class DeclaredTest(unittest.TestCase):
    def test_the_member_of_each_error_by_the_name_an_answer_gives_it(self):
        self.assertEqual({"Upper": "Message", "Lower": "message", "Coded": "Message", "Located": "Message"},
                         regen.declared({"shapes": {
                             "Upper": error("Message"), "Lower": error("message"), "None": error(None),
                             "Named": error("Message", error={"code": "Coded"}), "Other": error("Reason"),
                             "Located": {"exception": True, "members": {"text": {"locationName": "Message"}}},
                             "NoError": {"type": "structure", "members": {"Message": {"shape": "S"}}}}}))

    def test_the_latest_model_of_each_target_prefix_with_those_that_share_it(self):
        with tempfile.TemporaryDirectory() as folder:
            data = Path(folder)
            for directory, prefix, shapes in (("a/2020-01-01", "svc", {"Old": error("Message")}),
                                              ("a/2026-01-01", "svc", {"New": error("Message")}),
                                              ("b/2026-01-01", "svc", {"Shared": error("message")}),
                                              ("c/2026-01-01", None, {"Rest": error("Message")})):
                (data / directory).mkdir(parents=True)
                (data / directory / "service-2.json").write_text(json.dumps(
                    {"metadata": {"targetPrefix": prefix} if prefix else {}, "shapes": shapes}), encoding="utf-8")
            self.assertEqual({"svc": {"New": "Message", "Shared": "message"}}, dict(regen.models(data)))


class ServiceTest(unittest.TestCase):
    def test_a_record_counts_before_the_model_and_the_model_before_the_framework(self):
        self.assertEqual(
            {"Message": ["Modeled", "Recorded", "SerializationException"]},
            regen.service("svc", {"constraints": "message", "errors": {"Recorded": "Message", "Other": "message"}},
                          {"Modeled": "Message", "Other": "Message", "Recorded": "message",
                           "AccessDeniedException": "message"}))

    def test_a_validation_exception_of_the_framework_in_message_is_told(self):
        self.assertEqual("Message", regen.service("svc", {"constraints": "Message", "errors": {}}, {})["constraints"])

    def test_a_record_against_the_frameworks_member_fails(self):
        with self.assertRaisesRegex(ValueError, "svc is recorded with the message of SerializationException"):
            regen.service("svc", {"errors": {"SerializationException": "message"}}, {})


class TableTest(unittest.TestCase):
    def test_it_agrees_with_every_record_vendored(self):
        recorded = json.loads(regen.SOURCE.read_text(encoding="utf-8"))["services"]
        table = json.loads(regen.OUTPUT.read_text(encoding="utf-8"))["services"]
        self.assertEqual(set(recorded), set(table))
        for prefix, says in recorded.items():
            self.assertEqual({name for name, member in says["errors"].items() if member == "Message"},
                             set(says["errors"]) & set(table[prefix]["Message"]), prefix)
            self.assertEqual(says.get("constraints") == "Message", "constraints" in table[prefix], prefix)


if __name__ == "__main__":
    unittest.main()
