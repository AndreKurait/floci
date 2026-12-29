#!/usr/bin/env python3
"""Tests for fetch_codebuild_conditions.py, on the guide's sentences, a table in the Service Authorization Reference's
markup and a model in botocore's."""
from __future__ import annotations

import json

import pytest

import fetch_codebuild_conditions as f

PROJECT_KEYS = {
    "artifacts": "Bool", "artifacts.location": "String", "environment.computeType": "String",
    "environment.environmentVariables": "Bool", "environment.environmentVariables.name": "ArrayOfString",
    "environment.environmentVariables/${name}.value": "String", "environment.privilegedMode": "Bool",
    "secondarySources": "Bool", "secondarySources.buildspec": "ArrayOfBool", "source": "Bool",
    "source.buildspec": "Bool", "source.insecureSsl": "Bool", "source.location": "String"}
LISTED = {"CreateProject": list(PROJECT_KEYS), "UpdateProject": list(PROJECT_KEYS), "StartBuild": list(PROJECT_KEYS),
          "StartBuildBatch": ["source.buildspec"], "CreateFleet": ["vpcConfig.subnets"],
          "UpdateFleet": ["vpcConfig.subnets"]}
OVERRIDES = {"artifactsOverride": "Artifacts", "secondarySourcesOverride": "Sources", "sourceLocationOverride": "Text",
             "insecureSslOverride": "Switch", "buildspecOverride": "Text", "computeTypeOverride": "Text",
             "privilegedModeOverride": "Switch", "environmentVariablesOverride": "Variables"}


def pages(says: str = " ".join(f.SAYS), row: str = f.ROW, listed: dict | None = None,
          types: dict | None = None) -> dict[str, str]:
    kinds = PROJECT_KEYS | {"vpcConfig.subnets": "ArrayOfString"} | (types or {})
    cells = "".join(f'<tr>\n<td><a id="k">codebuild:{key}</a></td>\n<td>{row}</td>\n<td>{kind}</td></tr>'
                    for key, kind in kinds.items())
    return {f.GUIDE: f"<p>{says}</p>", f.KEYS_PAGE: f"<table>{cells}</table>", f.REFERENCE: json.dumps({
        "ConditionKeys": [{"Name": f"codebuild:{key}", "Types": [kind]} for key, kind in kinds.items()],
        "Actions": [{"Name": "ListProjects", "ActionConditionKeys": ["codebuild:source"]}, *(
            {"Name": action, "ActionConditionKeys": ["aws:TagKeys", *(f"codebuild:{key}" for key in keys)]}
            for action, keys in (LISTED | (listed or {})).items())]})}


def model(overrides: dict | None = None) -> dict:
    def structure(**members: str) -> dict:
        return {"type": "structure", "members": {name: {"shape": shape} for name, shape in members.items()}}
    project = structure(artifacts="Artifacts", environment="Environment", secondarySources="Sources", source="Source")
    fleet = structure(vpcConfig="VpcConfig")
    return {"operations": {name: {"input": {"shape": name}} for name in f.OPERATIONS}, "shapes": {
        "Text": {"type": "string"}, "Switch": {"type": "boolean"},
        "Texts": {"type": "list", "member": {"shape": "Text"}}, "VpcConfig": structure(subnets="Texts"),
        "Variable": structure(name="Text", value="Text"), "Variables": {"type": "list", "member": {"shape": "Variable"}},
        "Artifacts": structure(location="Text"), "Sources": {"type": "list", "member": {"shape": "Source"}},
        "Source": structure(buildspec="Text", insecureSsl="Switch", location="Text"),
        "Environment": structure(computeType="Text", environmentVariables="Variables", privilegedMode="Switch"),
        "CreateProject": project, "UpdateProject": project, "CreateFleet": fleet, "UpdateFleet": fleet,
        "StartBuild": structure(**(OVERRIDES if overrides is None else overrides)),
        "StartBuildBatch": structure(buildspecOverride="Text")}}


def paths(built: dict, action: str) -> dict[str, list[str]]:
    return {entry["key"].removeprefix("codebuild:"): entry["request"][action]["paths"]
            for entry in built["keys"] if action in entry["request"]}


def test_a_project_s_key_is_read_from_the_argument_it_names():
    built = f.build(pages().__getitem__, model())
    assert paths(built, "CreateProject") == paths(built, "UpdateProject") == {
        "artifacts": ["artifacts.given()"], "artifacts.location": ["artifacts.location"],
        "environment.computeType": ["environment.computeType"],
        "environment.environmentVariables": ["environment.environmentVariables.given()"],
        "environment.environmentVariables.name": ["environment.environmentVariables.*.name"],
        "environment.environmentVariables/${name}.value": ["environment.environmentVariables.*(name).value"],
        "environment.privilegedMode": ["environment.privilegedMode"],
        "secondarySources": ["secondarySources.given()"],
        "secondarySources.buildspec": ["secondarySources.*.buildspec.given()"],
        "source": ["source.given()"], "source.buildspec": ["source.buildspec.given()"],
        "source.insecureSsl": ["source.insecureSsl"], "source.location": ["source.location"]}
    assert paths(built, "CreateFleet") == {"vpcConfig.subnets": ["vpcConfig.subnets"]}
    assert "ListProjects" not in {action for entry in built["keys"] for action in entry["request"]}


def test_a_build_s_key_is_read_from_what_overrides_the_setting():
    built = f.build(pages().__getitem__, model())
    assert paths(built, "StartBuildBatch") == {"source.buildspec": ["buildspecOverride.given()"]}
    assert paths(built, "StartBuild") == {
        "artifacts": ["artifactsOverride.given()"], "artifacts.location": ["artifactsOverride.location"],
        "environment.computeType": ["computeTypeOverride"],
        "environment.environmentVariables": ["environmentVariablesOverride.given()"],
        "environment.environmentVariables.name": ["environmentVariablesOverride.*.name"],
        "environment.environmentVariables/${name}.value": ["environmentVariablesOverride.*(name).value"],
        "environment.privilegedMode": ["privilegedModeOverride"],
        "secondarySources": ["secondarySourcesOverride.given()"],
        "secondarySources.buildspec": ["secondarySourcesOverride.*.buildspec.given()"],
        # A switch turned off is an override of the source too.
        "source": ["buildspecOverride.given()", "insecureSslOverride.given()", "sourceLocationOverride.given()"],
        "source.buildspec": ["buildspecOverride.given()"], "source.insecureSsl": ["insecureSslOverride"],
        "source.location": ["sourceLocationOverride"]}


@pytest.mark.parametrize("changed, overrides, problem", [
    ({"says": " ".join(f.SAYS[1:])}, None, "no longer says \"This policy does not allow"),
    ({"row": "Filters access by the source"}, None, "not \"Filters access by the API corresponding"),
    ({"types": {"cache": "Bool"}, "listed": {"CreateFleet": ["cache"]}}, None, "CreateFleet has no argument that"),
    ({"types": {"source/x": "Bool"}, "listed": {"CreateFleet": ["source/x"]}}, None, "names no argument of a request"),
    ({"types": {"source/${id}.location": "String"}, "listed": {"CreateProject": ["source/${id}.location"]}}, None,
     "CreateProject has no argument that"),
    ({"listed": {"UpdateFleet": []}}, None, "lists no key of CodeBuild's on UpdateFleet"),
    ({}, {name: shape for name, shape in OVERRIDES.items() if name != "computeTypeOverride"},
     "StartBuild has no argument that codebuild:environment.computeType"),
    ({}, OVERRIDES | {"locationOverride": "Text"},
     "source.location is overridden by locationOverride and sourceLocationOverride")])
def test_a_page_or_a_model_that_says_something_else_is_refused(changed, overrides, problem):
    with pytest.raises(ValueError) as refused:
        f.build(pages(**changed).__getitem__, model(overrides))
    assert problem in str(refused.value)


def test_main_writes_the_file_and_verify_refuses_one_whose_page_moved(tmp_path, monkeypatch):
    monkeypatch.setattr(f.vendored_sources, "REPO_ROOT", tmp_path)
    monkeypatch.setattr(f, "OUTPUT", tmp_path / "codebuild.json")
    monkeypatch.setattr(f, "build", lambda read: {"_source": {}, "keys": [read(f.GUIDE)], "says": []})
    assert f.main([], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "a") == 0
    assert f.main(["--verify"], lambda url: "b") == 1


def test_the_vendored_file_gives_both_kinds_of_builds_the_keys_of_what_they_override():
    vendored = json.loads(f.OUTPUT.read_text(encoding="utf-8"))
    keys = [entry["key"] for entry in vendored["keys"]]
    assert keys == sorted(keys)
    single, batch = paths(vendored, "StartBuild"), paths(vendored, "StartBuildBatch")
    for key, read in {"source.buildspec": ["buildspecOverride.given()"], "serviceRole": ["serviceRoleOverride"],
                      "environment.image": ["imageOverride"],
                      "secondarySources": ["secondarySourcesOverride.given()"]}.items():
        assert single[key] == batch[key] == read
    assert "buildBatchConfig" in batch and "buildBatchConfig" not in single
