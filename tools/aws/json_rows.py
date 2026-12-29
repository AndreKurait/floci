"""The form of a vendored file with one row to a line: a type, an operation or a shape is one line of the file, and a
change of it one line of a diff. json.dumps with an indent writes every value on a line of its own."""

from __future__ import annotations

import json


def render(document: dict, opened: int = 2) -> str:
    """The document as JSON text, its containers on the first `opened` levels with each member on a line of its own."""
    return _written(document, opened, "") + "\n"


def _written(value: object, opened: int, indent: str) -> str:
    if opened == 0 or not value or not isinstance(value, (dict, list)):
        return json.dumps(value)
    inner = indent + "  "
    if isinstance(value, dict):
        rows = [f"{json.dumps(name)}: {_written(member, opened - 1, inner)}" for name, member in value.items()]
    else:
        rows = [_written(member, opened - 1, inner) for member in value]
    start, end = "{}" if isinstance(value, dict) else "[]"
    return f"{start}\n{inner}" + f",\n{inner}".join(rows) + f"\n{indent}{end}"
