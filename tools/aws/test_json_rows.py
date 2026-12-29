"""Tests for json_rows.py."""

import json

import pytest

import json_rows

DOCUMENT = {"_source": {"note": "a \u201cnote\u201d", "pages": ["one", "two"]}, "types": {"A": {"b": [1, {"c": None}]}, "D": {}},
            "none": {}, "said": True}
ROWS = r"""{
  "_source": {
    "note": "a \u201cnote\u201d",
    "pages": ["one", "two"]
  },
  "types": {
    "A": {"b": [1, {"c": null}]},
    "D": {}
  },
  "none": {},
  "said": true
}
"""


def test_a_row_is_a_line():
    assert json_rows.render(DOCUMENT) == ROWS


@pytest.mark.parametrize("opened", range(6))
def test_the_form_changes_no_data(opened):
    assert json.loads(json_rows.render(DOCUMENT, opened)) == DOCUMENT


def test_every_level_opened_is_the_indented_form():
    assert json_rows.render(DOCUMENT, 9) == json.dumps(DOCUMENT, indent=2) + "\n"
