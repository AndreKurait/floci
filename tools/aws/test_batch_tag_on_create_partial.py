"""An operation-limited REST addition must not widen older Batch create authorization."""
import copy
import json
from pathlib import Path

import pytest

import regen_iam_tag_on_create as r


@pytest.fixture
def batch_alone(monkeypatch):
    """For the documents below that hold Batch alone: the operations measured in other namespaces, and the keys other
    namespaces have for the tags of a request, are not theirs to carry. Without this each fails validation for one it
    lacks, and a test that only asks for some failure would pass whatever it was written to refuse. The regeneration
    test reads the vendored table, which carries them."""
    monkeypatch.setattr(r, "MEASURED_ON_OPERATION", {})
    monkeypatch.setattr(r, "REQUEST_TAG_ACTION_SOURCES", {})


def document():
    return {
        "namespaces": {"batch": ["batch"]},
        "operations": {"batch:CreateSchedulingPolicy": {
            "tagging": ["batch:TagResource"], "requestTags": True, "tags": [{"member": "tags{}"}]}},
        "partialNamespaces": {"batch": ["CreateSchedulingPolicy"]},
    }


@pytest.mark.parametrize("partial", [
    None, [], "batch", {"unknown": ["CreateSchedulingPolicy"]}, {"batch": []},
    {"batch": "CreateSchedulingPolicy"}, {"batch": [None]}, {"batch": [1]},
    {"batch": ["CreateSchedulingPolicy", "CreateSchedulingPolicy"]},
    {"batch": ["CreateJobQueue"]}, {"batch": ["batch:CreateSchedulingPolicy"]},
])
def test_invalid_partial_metadata_is_refused(batch_alone, partial):
    selected = document()
    selected["partialNamespaces"] = partial
    assert r.validate(selected)


def test_extra_operation_is_rejected_instead_of_silently_expanding_scope(batch_alone):
    selected = document()
    selected["operations"]["batch:CreateJobQueue"] = copy.deepcopy(
        selected["operations"]["batch:CreateSchedulingPolicy"])
    assert any("partialNamespaces" in problem for problem in r.validate(selected))


def test_reference_comparison_leaves_excluded_batch_creates_outside_coverage(batch_alone):
    selected = document()
    upstream = {name: {"tagging": ["batch:TagResource"], "createAction": False,
                       "requestTags": True, "clients": ["batch"]}
                for name in ("batch:CreateSchedulingPolicy", "batch:CreateJobQueue",
                             "batch:CreateComputeEnvironment", "batch:RegisterJobDefinition")}
    assert r.validate(selected) == []
    assert r.verify_against(selected, upstream) == ([], [])


def test_regeneration_preserves_every_existing_namespace_operation_set(monkeypatch, tmp_path):
    # The full Batch integration now reads member-scoped tagging. An explicitly limited addition must still
    # preserve its declared subset, without requiring evidence for operations it deliberately excludes.
    monkeypatch.setitem(r.PARTIAL_NAMESPACES, "batch", ["CreateSchedulingPolicy"])
    vendored = json.loads((Path(__file__).resolve().parents[2]
                          / "src/main/resources/aws/iam-tag-on-create.json").read_text())
    original = {name: value for name, value in vendored["operations"].items()
                if not name.startswith("batch:")}
    upstream = {
        name: {"tagging": value["tagging"], "createAction": value.get("createAction", False),
               "requestTags": value.get("requestTags", False),
               "clients": vendored["namespaces"][r.namespace_of(name)]}
        for name, value in original.items()
    }
    for name in ("CreateSchedulingPolicy", "CreateJobQueue", "CreateComputeEnvironment", "RegisterJobDefinition"):
        upstream["batch:" + name] = {"tagging": ["batch:TagResource"], "createAction": False,
                                     "requestTags": True, "clients": ["batch"]}
    monkeypatch.setattr(r, "tag_on_create_operations", lambda documents: dict(sorted(upstream.items())))
    monkeypatch.setattr(r, "with_rest_operations", lambda upstream, documents, given, scopes: upstream)
    monkeypatch.setattr(r, "rest_operations", lambda data, scopes, namespaces: {})
    monkeypatch.setattr(r, "rest_scopes", lambda data: {})
    monkeypatch.setattr(r, "load_models", lambda data, clients: {})
    # The synthetic reference and models carry no source-fetch questions. Validation below
    # still checks every retained entry against the actual vendored source wording.
    monkeypatch.setattr(r, "_check_overrides", lambda covered: None)
    monkeypatch.setattr(r, "request_tag_key_problems", lambda documents, covered: [])
    monkeypatch.setattr(r, "description_problems", lambda requests: [])
    monkeypatch.setattr(r, "query_name_problems", lambda namespaces, data: [])
    monkeypatch.setattr(r, "entry_for", lambda operation, value, models, listed:
                        copy.deepcopy(vendored["operations"].get(operation, document()["operations"]["batch:CreateSchedulingPolicy"])))
    monkeypatch.setattr(r, "resource_arns", lambda documents, namespaces: vendored["resourceArns"])
    monkeypatch.setattr(r, "request_tag_actions", lambda documents, operations: vendored["requestTagActions"])
    documents = [{"Name": "s3", "Actions": [{"Name": "TagResource",
                  "Annotations": {"Properties": {"IsTaggingOnly": True}}}]}]
    generated = r.build(documents, "fixture", tmp_path, "fixture")
    assert r.validate(generated) == []
    assert {name: value for name, value in generated["operations"].items()
            if not name.startswith("batch:")} == original
    assert {name for name in generated["operations"] if name.startswith("batch:")} == {"batch:CreateSchedulingPolicy"}
    assert generated["partialNamespaces"] == {
        "appconfig": [
            "CreateApplication", "CreateConfigurationProfile", "CreateDeploymentStrategy", "CreateEnvironment",
            "CreateExperimentDefinition", "CreateExtension", "CreateExtensionAssociation", "StartDeployment",
            "StartExperimentRun", "TagResource", "UntagResource",
        ],
        "batch": ["CreateSchedulingPolicy"],
    }
    assert json.loads(r.render(generated)) == generated
