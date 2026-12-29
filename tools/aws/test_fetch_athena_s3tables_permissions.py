"""The actions of S3 Tables the Amazon Athena user guide has a statement's caller need are copied whole or not at all."""
import json

import pytest

import fetch_athena_s3tables_permissions as f

NEEDS = ("When using IAM access control, your principal needs permissions on both AWS Glue Data Catalog resources and "
         "Amazon S3 Tables resources.")
LISTS = ("The following list contains all <code>s3tables</code> permissions required to perform any supported DDL or DML "
         "operation against your S3 Tables in Athena:")
ACTIONS = ("s3tables:GetTableBucket", "s3tables:CreateTable", "s3tables:DeleteTable")


def page(needs=NEEDS, lists=LISTS, actions=ACTIONS, more=""):
    items = "".join(f'<li class="listitem"><p><code class="code">{action}</code></p></li>' for action in actions)
    return (f'<div id="main-col-body"><p>Register catalogs.</p><div class="itemizedlist"><ul><li>s3:GetObject</li></ul>'
            f'</div><p>{needs}</p><p>{lists}</p>\n <div class="itemizedlist">\n <ul class="itemizedlist">{items}</ul></div>'
            f'{more}</div><div class="prev-next"></div>')


def served(text=None):
    return {f.PAGE: text or page()}.__getitem__


def test_copies_the_actions_below_the_sentence_that_lists_them():
    built = f.build(served())
    assert built["_source"]["pages"] == [f.PAGE]
    assert built["namespace"] == "s3tables"
    assert built["actions"] == list(ACTIONS)
    assert [sentence.split()[0] for sentence in built["sentences"]] == ["When", "The"]


@pytest.mark.parametrize("text, refusal", [
    (page(needs="Your principal needs permissions."), "whose permissions a statement needs"),
    (page(lists="The following list contains some s3tables permissions:"), "has 0 lists"),
    (page(lists="The following list contains all permissions required to perform any supported DDL or DML operation "
                "against your S3 Tables in Athena:"), "has 0 lists"),
    (page(more=f"<p>{LISTS}</p><ul><li>s3tables:RenameTable</li></ul>"), "has 2 lists"),
    (page(actions=()), "not actions of s3tables"),
    (page(actions=("s3tables:GetTable", "glue:GetTable")), "not actions of s3tables"),
    (page(actions=("s3tables:GetTable", "s3tables:GetTable")), "each once"),
    (page(actions=("s3tables:Get*",)), "not actions of s3tables"),
])
def test_a_page_in_another_form_is_refused(text, refusal):
    with pytest.raises(ValueError, match=refusal):
        f.build(served(text))


def test_the_vendored_file_is_stale_once_the_page_says_something_else():
    vendored = f.build(served())
    assert not f.stale(vendored, page())
    assert f.stale(vendored, page(actions=(*ACTIONS, "s3tables:RenameTable")))
    assert f.fetch_all(served()) == (page(),)


def test_the_vendored_file_is_what_the_script_writes():
    vendored = json.loads(f.OUTPUT.read_text())
    assert vendored["namespace"] == "s3tables"
    assert "s3tables:GetTableData" in vendored["actions"]
    assert vendored["_source"]["pages"] == list(f.SOURCES)
    assert set(f.FIELDS) == set(vendored) - {"_source"}
