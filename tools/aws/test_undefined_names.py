"""Every name a script under tools/ uses is one it defines, imports or gets from Python.

A name nothing defines stops a script only when the line using it runs, which for a line a test does not reach (the
fetch, the last line of the script) is when someone starts it.
"""

import builtins
import symtable
from pathlib import Path

TOOLS = Path(__file__).resolve().parents[1]
# Python 3.14 and later read the last one in a module with annotations; no script writes it.
MODULE_NAMES = {"__doc__", "__file__", "__name__", "__conditional_annotations__"}


def undefined_names(source: str) -> list[str]:
    """The names {source} reads that neither it nor Python defines, in each scope of it."""
    module = symtable.symtable(source, "script", "exec")
    scopes = [module]
    for scope in scopes:
        scopes.extend(scope.get_children())
    defined = set(dir(builtins)) | MODULE_NAMES
    defined |= {symbol.get_name() for symbol in module.get_symbols() if symbol.is_assigned() or symbol.is_imported()}
    defined |= {symbol.get_name() for scope in scopes for symbol in scope.get_symbols()
                if symbol.is_declared_global() and symbol.is_assigned()}
    return sorted({symbol.get_name() for scope in scopes for symbol in scope.get_symbols()
                   if symbol.is_referenced() and (scope is module or symbol.is_global())} - defined)


def test_no_script_uses_a_name_nothing_defines():
    scripts = sorted(TOOLS.rglob("*.py"))
    assert scripts
    found = {str(script.relative_to(TOOLS)): undefined_names(script.read_text(encoding="utf-8")) for script in scripts}
    assert {script: names for script, names in found.items() if names} == {}


def test_an_import_inside_the_docstring_defines_nothing():
    assert undefined_names('"""Reads a page.\n\nimport http_fetch\n"""\n\nif __name__ == "__main__":\n'
                           '    http_fetch.run_main(print)\n') == ["http_fetch"]


def test_a_name_of_another_function_is_not_defined():
    assert undefined_names("def one():\n    page = 1\n    return page\n\n\ndef two():\n    return page\n") == ["page"]


def test_names_defined_in_any_way_are_known():
    assert undefined_names("import json as j\nfrom pathlib import Path\n\n\nclass Page:\n    size: int = 1\n\n\n"
                           "def read(path, *rest, **options):\n    global last\n    last = [part for part in rest]\n"
                           "    try:\n        return j.loads(Path(path).read_text()), options, Page, __file__\n"
                           "    except ValueError as failure:\n        return failure\n\n\ndef again():\n"
                           "    return read(last)\n") == []
