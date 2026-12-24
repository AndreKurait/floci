#!/usr/bin/env python3
"""Tests for fetch_data_exports_tables.py, on pages in the Data Exports user guide's markup."""
from __future__ import annotations

import json

import pytest

import fetch_data_exports_tables as f

DICTIONARY = ('<h1>Data Exports table dictionary</h1><p>The following topics describe the schema.</p>'
              '<div class="highlights"><h2 class="awsdocs-topiclist-title">Topics</h2><ul>'
              '<li><p><a href="./table-dictionary-focus-1-2-aws.html">FOCUS 1.2 with AWS columns</a></p></li>'
              '<li><p><a href="./table-dictionary-cur2.html">Cost and Usage Report (CUR) 2.0</a></p></li></ul></div>'
              '<div class="prev-link"><a href="./dataexports-manifest.html">Manifest file reference</a></div>')
FOCUS = ('<p>See the FOCUS website.</p><p>The SQL table name for FOCUS 1.2 with AWS columns is\n\t\t\t'
         '<code class="code">FOCUS_1_2_AWS</code></p>\n<p>Set <code class="code">INCLUDE_RESOURCES</code>.</p>')
CUR = '<p>The SQL table name for CUR 2.0 is <code class="code">COST_AND_USAGE_REPORT</code>.</p>'
PAGES = {f.DICTIONARY: DICTIONARY, f.GUIDE + "table-dictionary-focus-1-2-aws.html": FOCUS,
         f.GUIDE + "table-dictionary-cur2.html": CUR}


def test_each_page_the_dictionary_lists_gives_its_table_one_name():
    built = f.build(PAGES.__getitem__)
    assert built["_source"]["fetcher"] == "tools/aws/fetch_data_exports_tables.py"
    assert built["tables"] == [
        {"name": "COST_AND_USAGE_REPORT", "page": f.GUIDE + "table-dictionary-cur2.html"},
        {"name": "FOCUS_1_2_AWS", "page": f.GUIDE + "table-dictionary-focus-1-2-aws.html"}]


def test_every_page_the_dictionary_lists_is_read_and_a_table_added_to_it_makes_the_file_stale(monkeypatch, tmp_path):
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "tables.json")
    assert f.main([], fetch=PAGES.__getitem__) == 0
    assert len(json.loads(f.OUTPUT.read_text())["tables"]) == 2
    assert f.main(["--verify"], fetch=PAGES.__getitem__) == 0
    added = {**PAGES, f.DICTIONARY: DICTIONARY.replace("</ul>", '<li><p><a href="./table-dictionary-new.html">New</a>'
                                                                "</p></li></ul>"),
             f.GUIDE + "table-dictionary-new.html": CUR.replace("COST_AND_USAGE_REPORT", "CARBON_EMISSIONS")}
    assert f.main(["--verify"], fetch=added.__getitem__) == 1


@pytest.mark.parametrize("page, content, message", [
    (f.DICTIONARY, "<h1>Data Exports table dictionary</h1>", "not a page for each table"),
    (f.DICTIONARY, DICTIONARY.replace('<a href="./table-dictionary-cur2.html">', "<a>"), "not a page for each table"),
    (f.GUIDE + "table-dictionary-cur2.html", CUR.replace("SQL table name", "name"), "as the SQL table name, not one"),
    (f.GUIDE + "table-dictionary-cur2.html", CUR + CUR.replace("REPORT", "OTHER"), "as the SQL table name, not one"),
    (f.GUIDE + "table-dictionary-cur2.html", CUR.replace("COST_AND_USAGE_REPORT", "any table"),
     "as the SQL table name, not one"),
])
def test_a_page_whose_wording_changed_is_refused(page, content, message):
    with pytest.raises(ValueError, match=message):
        f.build({**PAGES, page: content}.__getitem__)
