"""Which action of S3 Tables the Amazon S3 user guide has each S3 API of a table's objects need is copied whole or not
at all."""
import json

import pytest

import fetch_s3tables_data_actions as f

UNIQUE = "All actions are part of a unique IAM namespace: <code>s3tables</code>."
SUPPORTS = ("To perform table-level read and write actions, S3 Tables supports Amazon S3 API operations such as "
            "<code>GetObject</code> and <code>PutObject</code>.")
USED = "When granting read and write permissions to your tables, you use the following actions."
# As the guide marks them up: a comma inside a <code>, and a space before a name.
READS = ("<code>s3tables:GetTableData</code>",
         "<code>GetObject</code><code>, ListParts</code>,\n <code>HeadObject</code>")
WRITES = ("<code>s3tables:PutTableData</code>", "<code>PutObject</code>, <code> UploadPart</code>")


def page(unique=UNIQUE, supports=SUPPORTS, used=USED, rows=(READS, WRITES), header=("Action", "S3 object APIs")):
    head = "".join(f"<th>{cell}</th>" for cell in header)
    body = "".join("<tr>" + "".join(f"<td>{cell}</td>" for cell in row) + "</tr>" for row in rows)
    return (f'<div id="main-col-body"><p>{unique}</p><table><tr><th>Action</th><th>Description</th></tr></table>'
            f'<p>{supports} The following table provides a list of object-level actions. {used}</p>'
            f'<table><thead><tr>{head}</tr></thead>{body}</table></div><div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def test_copies_the_apis_each_action_is_for():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["namespace"] == "s3tables"
    assert built["actions"] == {"s3tables:GetTableData": ["GetObject", "ListParts", "HeadObject"],
                                "s3tables:PutTableData": ["PutObject", "UploadPart"]}
    assert [sentence.split()[0] for sentence in built["sentences"]] == ["All", "To", "When"]


@pytest.mark.parametrize("text, refusal", [
    (page(unique="Tables actions correspond to API operations."), "the namespace of the actions"),
    (page(supports="S3 Tables supports GetObject."), "that a table is read and written with S3's APIs"),
    (page(used="Use the following actions."), "which actions permit it"),
    (page(header=("Action", "APIs")), "has 0 tables with the columns"),
    (page(rows=()), "not each to one action"),
    (page(rows=(("<code>s3:GetObject</code>", "GetObject"),)), "not an action of s3tables"),
    (page(rows=(READS, READS)), "not an action of s3tables it has not given before"),
    (page(rows=((READS[0], "every read"),)), "the S3 APIs it is for"),
    (page(rows=(READS, (WRITES[0], "GetObject"))), "not each to one action"),
])
def test_a_page_in_another_form_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_the_vendored_file_is_stale_once_the_page_says_something_else():
    vendored = f.build(served())
    assert not f.stale(vendored, page())
    assert f.stale(vendored, page(rows=(READS, (WRITES[0], "PutObject"))))
    assert f.fetch_all(served()) == (page(),)


def test_the_vendored_file_is_what_the_script_writes():
    vendored = json.loads(f.OUTPUT.read_text())
    assert list(vendored["actions"]) == ["s3tables:GetTableData", "s3tables:PutTableData"]
    assert vendored["_source"]["pages"] == list(f.SOURCES)
    assert set(f.FIELDS) == set(vendored) - {"_source"}
