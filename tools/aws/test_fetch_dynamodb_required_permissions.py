import pytest

import fetch_dynamodb_required_permissions as f

URL = f.API_PAGE.format(operation="CreateTable")

PAGE = """
<dt id="DDB-CreateTable-request-TableName"><span class="term"><b><a href="#x">TableName</a></b></span></dt>
<dd><p>The name of the table to create.</p><p>Type: String</p></dd>
<dt id="DDB-CreateTable-request-ResourcePolicy"><span class="term"><b><a href="#x">ResourcePolicy</a></b></span></dt>
<dd><p>An AWS resource-based policy document in JSON format that will be
attached to the table.</p><div class="awsdocs-note"><div class="awsdocs-note-title">
<div class="awsdocs-block-title">Note</div></div><div class="awsdocs-note-text"><p>You need to specify the
<code class="code">CreateTable</code> and
<code class="code">PutResourcePolicy</code>
IAM actions for authorizing a user to create a table with a
resource-based policy.</p></div></div><p>Type: String</p></dd>
"""

EXPECTED = [{"operation": "CreateTable",
             "permissions": [{"action": "dynamodb:PutResourcePolicy", "member": "ResourcePolicy"}]}]

BULK_PAGE = """
<h2 id="BulkPutItems.Considerations.IAM">IAM permissions</h2>
<p>Bulk put items requires the following IAM actions. A minimum policy must include all five.</p>
<table><thead><tr><th>Action</th><th>Scope</th><th>Description</th></tr></thead>
<tr><td tabindex="-1"><code class="code">dynamodb:StartBulkOperation</code></td>
<td tabindex="-1"><code class="code">bulk-operation/*</code></td>
<td tabindex="-1">Required to start a bulk put
items operation.</td></tr>
<tr><td tabindex="-1"><code class="code">dynamodb:BulkPutItems</code></td><td tabindex="-1">The target table</td>
<td tabindex="-1">Required to write items.</td></tr></table>
<p>In addition to the DynamoDB actions, the IAM principal that calls <code class="code">StartBulkPutItems</code>
needs the Amazon S3 permissions in the example policy.</p>
<h3 id="BulkPutItems.Considerations.IAM.Example">Example IAM policy</h3>
<table><tr><td>dynamodb:ListTables</td></tr></table>
"""


def test_fetches_the_api_page_and_parses_the_member_note():
    fetched = f.fetch_all({URL: PAGE, f.BULK_PAGE: BULK_PAGE}.__getitem__)
    document = f.build(fetched.__getitem__)
    assert document["required"] == EXPECTED
    assert not f.stale(document, fetched)
    fetched[URL] = PAGE.replace("PutResourcePolicy", "UpdateTable")
    assert f.stale(document, fetched)


def test_reads_the_actions_bulk_put_items_needs_and_what_each_is_granted_on():
    assert f.read_bulk(BULK_PAGE) == {"page": f.BULK_PAGE, "operation": "StartBulkPutItems", "actions": [
        {"action": "dynamodb:StartBulkOperation", "scope": "bulk-operation/*",
         "text": "Required to start a bulk put items operation."},
        {"action": "dynamodb:BulkPutItems", "scope": "The target table", "text": "Required to write items."}]}


@pytest.mark.parametrize("words, changed", [
    ("requires the following IAM actions", "needs these IAM actions"),
    ("the IAM principal that calls", "a caller of"),
    ("dynamodb:BulkPutItems", "BulkPutItems"),
    ("BulkPutItems.Considerations.IAM\"", "BulkPutItems.Considerations.Permissions\"")])
def test_refuses_a_reworded_bulk_page(words, changed):
    with pytest.raises(ValueError, match="layout changed"):
        f.read_bulk(BULK_PAGE.replace(words, changed))


def test_refuses_a_note_naming_another_operation_as_its_own():
    changed = PAGE.replace('<code class="code">CreateTable</code>', '<code class="code">UpdateTable</code>')
    with pytest.raises(ValueError, match="another operation"):
        f.read_required("CreateTable", changed)


def test_refuses_a_reworded_note():
    with pytest.raises(ValueError, match="wording"):
        f.read_required("CreateTable", PAGE.replace("You need to specify", "You must have"))


def test_refuses_a_page_without_request_members():
    with pytest.raises(ValueError, match="no request members"):
        f.read_required("CreateTable", "<html>Amazon DynamoDB API Reference</html>")


def test_refuses_a_page_whose_members_name_no_iam_actions():
    note = PAGE[PAGE.index("<p>You need"):PAGE.index("</p></div></div>") + len("</p>")]
    with pytest.raises(ValueError, match="names no IAM actions"):
        f.read_required("CreateTable", PAGE.replace(note, ""))
