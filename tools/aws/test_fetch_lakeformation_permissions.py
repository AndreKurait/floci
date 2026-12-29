"""The permissions of the AWS Lake Formation Developer Guide's reference are copied whole or not at all."""
import json

import pytest

import fetch_lakeformation_permissions as f

HEADER = ("Permission", "Granted on this resource", "Grantee also needs")
DROP = (("DROP", "DATABASE", "glue:DeleteDatabase"), ("DROP", "TABLE", "glue:DeleteTable"),
        ("DROP", "<p>Database resource link</p><p>Table resource link</p>", "<p>glue:DeleteDatabase</p>"))
CREATE = (("CREATE_DATABASE", "Data Catalog", "glue:CreateDatabase"),)


def table(rows, header=HEADER):
    return "<table>" + "".join("<tr>" + "".join(f"<td>{cell}</td>" for cell in row) + "</tr>"
                               for row in (header, *rows)) + "</table>"


def page(*tables, permissions=("drop", "create-database")):
    headings = "".join(f'<h3 id="perm-{name}">{name}</h3>' for name in permissions)
    return (f'<div id="main-col-body"><table><tr><th>Resource</th></tr></table>{headings}{"".join(tables)}</div>'
            f'<div class="prev-next"></div>')


def whole():
    return page(table(DROP), table(CREATE))


def served(text=None):
    return {f.PAGE: text or whole()}.__getitem__


def test_copies_the_rows_that_name_one_resource():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["permissions"] == [
        {"permission": "DROP", "resource": "DATABASE", "needs": ["glue:DeleteDatabase"]},
        {"permission": "DROP", "resource": "TABLE", "needs": ["glue:DeleteTable"]},
        {"permission": "CREATE_DATABASE", "resource": "Data Catalog", "needs": ["glue:CreateDatabase"]}]


@pytest.mark.parametrize("text, refusal", [
    (page(table(DROP)), "has 1 tables for its 2 permissions"),
    (page(permissions=()), "has 0 tables for its 0 permissions"),
    (page(table(DROP), table(CREATE, header=("Permission", "Resource", "Needs"))), "has 1 tables for its 2"),
    (page(table((("DROP", "TABLE"),)), table(CREATE)), "not a permission on a resource"),
    (page(table((("Drops it", "TABLE", "glue:DeleteTable"),)), table(CREATE)), "not a permission on a resource"),
    (page(table((("DROP", "", "glue:DeleteTable"),)), table(CREATE)), "not a permission on a resource"),
    (page(table((("DROP", "TABLE", ""),)), table(CREATE)), "not a permission on a resource"),
])
def test_a_page_in_another_form_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_the_vendored_file_is_stale_once_the_page_says_something_else():
    vendored = f.build(served())
    assert not f.stale(vendored, whole())
    assert f.stale(vendored, page(table(DROP[:1]), table(CREATE)))
    assert f.fetch_all(served()) == (whole(),)


def test_the_vendored_file_is_what_the_script_writes():
    vendored = json.loads(f.OUTPUT.read_text())
    assert vendored["_source"]["pages"] == list(f.SOURCES)
    assert set(f.FIELDS) == set(vendored) - {"_source"}
    assert {"permission": "DROP", "resource": "TABLE", "needs": ["glue:DeleteTable"]} in vendored["permissions"]
