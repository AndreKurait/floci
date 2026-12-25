"""The reviewed AppConfig admission scope survives generation and validation."""
import copy
import json

import pytest

import regen_iam_tag_on_create as r
from test_regen_iam_tag_on_create import (TAG_SHAPES, descriptions, model, query_names, reference,
                                        rest_models, structure)


NAMES = [
    "CreateApplication", "CreateConfigurationProfile", "CreateDeploymentStrategy", "CreateEnvironment",
    "CreateExperimentDefinition", "CreateExtension", "CreateExtensionAssociation", "StartDeployment",
    "StartExperimentRun", "TagResource", "UntagResource",
]


@pytest.fixture
def partial_document(monkeypatch, tmp_path):
    operations = NAMES + ["FutureCreate"]
    public = reference("appconfig", {
        name: [] if name in {"TagResource", "UntagResource"} else ["appconfig:TagResource"]
        for name in operations
    }, keys={name: ["aws:RequestTag/${TagKey}", "aws:TagKeys"] for name in operations},
        tagging={"TagResource": ["aws:RequestTag/${TagKey}", "aws:TagKeys"],
                 "UntagResource": ["aws:TagKeys"]})
    sdk = model({name: "UntagInput" if name == "UntagResource" else "Input" for name in operations},
                {"Input": structure(Tags="TagMap"),
                 "UntagInput": structure(tagKeys={"shape": "TagKeys", "location": "querystring"}),
                 "TagKeys": {"type": "list", "member": {"shape": "String"}},
                 **TAG_SHAPES}, protocol="rest-json")
    monkeypatch.setattr(r, "NAMESPACES", ("appconfig",))
    monkeypatch.setattr(r, "load_models", lambda data, clients: {"appconfig": sdk} if "appconfig" in clients else {})
    for name in ("TAG_ACTION_SOURCES", "REQUEST_TAG_KEY_SOURCES", "REQUEST_TAG_ACTION_SOURCES", "MADE_TAG_SOURCES",
                 "QUERY_SERVICES", "MEASURED_ON_OPERATION"):
        monkeypatch.setattr(r, name, {})
    descriptions(monkeypatch, tmp_path)
    query_names(monkeypatch, tmp_path, {})
    rest_models(monkeypatch, {})
    return r.build([public], "public-contract-fixture", tmp_path, "test"), public


def test_only_the_reviewed_appconfig_operations_are_generated(partial_document):
    document, public = partial_document
    assert r.PARTIAL_NAMESPACES["appconfig"] == NAMES
    assert document["partialNamespaces"] == {"appconfig": NAMES}
    assert set(document["operations"]) == {"appconfig:" + name for name in NAMES}
    assert "appconfig" not in document["notCovered"]
    assert r.validate(document) == []
    for name in NAMES[:-2]:
        assert document["operations"]["appconfig:" + name] == {
            "tagging": ["appconfig:TagResource"], "requestTags": True, "tags": [{"member": "Tags{}"}]}
    assert document["operations"]["appconfig:TagResource"] == {
        "tagging": [], "requestTags": True, "tags": [{"member": "Tags{}"}]}
    assert document["operations"]["appconfig:UntagResource"] == {
        "tagging": [], "requestTags": True, "tagKeys": [{"member": "tagKeys[]", "location": "querystring"}]}
    upstream = r.tag_on_create_operations([public])
    untrue, added = r.verify_against(document, upstream)
    assert untrue == []
    assert added == []
    assert json.loads(r.render(document))["partialNamespaces"] == {"appconfig": NAMES}


@pytest.mark.parametrize("names", [[], ["CreateApplication"], NAMES + ["FutureCreate"],
                                   NAMES + ["CreateApplication"], ["CreateApplication", "Bad:Name"]])
def test_partial_inventory_cannot_omit_or_expand_the_exact_operation_set(partial_document, names):
    document = copy.deepcopy(partial_document[0])
    document["partialNamespaces"]["appconfig"] = names
    assert r.validate(document)


def test_an_extra_namespace_operation_is_rejected_even_with_valid_tag_members(partial_document):
    document = copy.deepcopy(partial_document[0])
    document["operations"]["appconfig:FutureCreate"] = copy.deepcopy(
        document["operations"]["appconfig:CreateApplication"])
    document["operations"] = dict(sorted(document["operations"].items()))
    assert any("does not exactly match" in failure for failure in r.validate(document))
