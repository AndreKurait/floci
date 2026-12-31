"""Action coverage and request members for the condition keys read from requests and the resources they act on."""
import io
import json
import subprocess
import urllib.error
import urllib.request

import pytest

import http_fetch
import regen_request_condition_keys as m
import regen_request_condition_keys as r
from regen_request_condition_keys import (OUTPUT, action_keys, carried_member, input_members, member_shapes, named_candidates,
                                          named_carried, named_member, request_members, validate)


def test_resource_and_action_keys_are_combined():
    reference = {"Name": "lambda", "Resources": [{"Name": "webFunctionEndpoint",
                                                  "ConditionKeys": ["lambda:Resource/WebFunctionAuthType"]}],
                 "Actions": [{"Name": "UpdateWebFunctionEndpoint",
                              "ActionConditionKeys": ["lambda:Request/WebFunctionAuthType", "aws:TagKeys"],
                              "Resources": [{"Name": "webFunctionEndpoint"}]},
                             {"Name": "GetWebFunction", "ActionConditionKeys": ["aws:ResourceTag/${TagKey}"]}]}
    assert action_keys("lambda", reference) == {"lambda:UpdateWebFunctionEndpoint": [
        "lambda:Request/WebFunctionAuthType", "lambda:Resource/WebFunctionAuthType"]}


def test_only_the_keys_a_request_names_are_kept():
    reference = {"Name": "redshift", "Resources": [{"Name": "dbuser"}],
                 "Actions": [{"Name": "GetClusterCredentials",
                              "ActionConditionKeys": ["redshift:DbName", "redshift:DbUser",
                                                      "redshift:DurationSeconds"],
                              "Resources": [{"Name": "dbuser"}]},
                             {"Name": "JoinGroup", "Resources": [{"Name": "dbgroup"}]}]}
    model = {"metadata": {"protocol": "query"}, "operations": {
        "GetClusterCredentials": {"input": {"shape": "Input"}}}, "shapes": {
        "Input": {"members": {"DbUser": {"shape": "String"}, "ClusterIdentifier": {"shape": "String"}}},
        "String": {"type": "string"}}}
    assert action_keys("redshift", reference, {"redshift": model}) == {
        "redshift:GetClusterCredentials": ["redshift:DbUser"]}
    # Without the namespace's models, nothing is read by name.
    assert action_keys("redshift", reference) == {}


def test_a_nested_member_is_found_and_a_resource_key_has_none():
    model = {"metadata": {"protocol": "rest-json"},
             "operations": {"CreateWebFunction": {"input": {"shape": "Input"}},
                            "GetWebFunctionEndpoint": {"input": {"shape": "Get"}}}, "shapes": {
        "Input": {"members": {"endpointConfig": {"shape": "Config"}, "functionName": {"shape": "String"}}},
        "Config": {"members": {"authType": {"shape": "AuthType"}}},
        "Get": {"members": {"endpointName": {"shape": "String"}}}, "AuthType": {}, "String": {}}}
    assert request_members("lambda", model, {
        "lambda:CreateWebFunction": ["lambda:Request/WebFunctionAuthType"],
        "lambda:GetWebFunctionEndpoint": ["lambda:Resource/WebFunctionAuthType"]}) == {
        "lambda:CreateWebFunction": {"lambda:Request/WebFunctionAuthType": ["endpointConfig.authType"]}}


def test_another_namespaces_actions_are_left_to_it():
    model = {"metadata": {"protocol": "rest-xml"}, "operations": {}, "shapes": {}}
    assert request_members("route53", model, {
        "lambda:CreateWebFunction": ["lambda:Request/WebFunctionAuthType"]}) == {}


def test_a_request_without_the_member_a_vendored_page_names_carries_no_value():
    model = {"metadata": {"protocol": "rest-json"},
             "operations": {"CreateWebFunctionEndpoint": {"input": {"shape": "Input"}}},
             "shapes": {"Input": {"members": {"endpointName": {"shape": "String"}}}, "String": {}}}
    assert request_members("lambda", model,
                           {"lambda:CreateWebFunctionEndpoint": ["lambda:Request/WebFunctionAuthType"]}) == {}


def test_a_vendored_member_is_found_by_its_name_letter_case_aside():
    model = {"metadata": {"protocol": "rest-json"},
             "operations": {"CreateWebFunctionEndpoint": {"input": {"shape": "Input"}}},
             "shapes": {"Input": {"members": {"AuthType": {"shape": "AuthType"}}}, "AuthType": {"type": "string"}}}
    assert request_members("lambda", model, {"lambda:CreateWebFunctionEndpoint": [
        "lambda:Request/WebFunctionAuthType"]}) == {"lambda:CreateWebFunctionEndpoint": {
        "lambda:Request/WebFunctionAuthType": ["AuthType"]}}


def test_a_namespace_reads_each_of_its_pages_in_its_own_client_s_model():
    # Lambda Web Functions' page is read in botocore's lambda-web model, and the function URL page in its lambda model.
    import regen_request_condition_keys as r
    assert r.SERVICES["lambda"]["models"]["lambda:FunctionUrlAuthType"] == "lambda"
    assert r.SERVICES["lambda"]["models"]["lambda:Request/WebFunctionAuthType"] == "lambda-web"
    model = {"metadata": {"protocol": "rest-json"},
             "operations": {"CreateFunctionUrlConfig": {"input": {"shape": "Url"}},
                            "CreateWebFunctionEndpoint": {"input": {"shape": "Web"}}},
             "shapes": {"Url": {"members": {"AuthType": {"shape": "FunctionUrlAuthType"}}},
                        "Web": {"members": {"authType": {"shape": "FunctionUrlAuthType"}}},
                        "FunctionUrlAuthType": {"type": "string"}}}
    actions = {"lambda:CreateFunctionUrlConfig": ["lambda:FunctionUrlAuthType"],
               "lambda:CreateWebFunctionEndpoint": ["lambda:Request/WebFunctionAuthType"]}
    assert request_members("lambda", model, actions, "lambda") == {
        "lambda:CreateFunctionUrlConfig": {"lambda:FunctionUrlAuthType": ["AuthType"]}}
    assert request_members("lambda", model, actions, "lambda-web") == {
        "lambda:CreateWebFunctionEndpoint": {"lambda:Request/WebFunctionAuthType": ["authType"]}}


def test_a_key_two_pages_give_is_refused(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    page = tmp_path / "keys.json"
    page.write_text(json.dumps({"keys": [{"key": "lambda:FunctionUrlAuthType", "member": "AuthType"}]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "lambda", [{"model": "lambda", "source": page},
                                                        {"model": "lambda-web", "source": page}])
    with pytest.raises(ValueError, match="given two members for every operation"):
        r.vendored_service("lambda")
    # Each on operations of its own, unless both read it from the members of each operation's request.
    other = tmp_path / "other.json"
    page.write_text(json.dumps({"keys": [{"key": "lambda:FunctionUrlAuthType", "member": "AuthType",
                                          "operation": "CreateFunctionUrlConfig"}]}))
    other.write_text(json.dumps({"keys": [{"key": "lambda:FunctionUrlAuthType", "member": "AuthType",
                                           "operation": "UpdateFunctionUrlConfig"}]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "lambda", [{"model": "lambda", "source": page},
                                                        {"model": "lambda-web", "source": other}])
    with pytest.raises(ValueError, match="given by two vendored pages \\(keys.json, other.json\\), not each reading "
                                         "it from members"):
        r.vendored_service("lambda")


def address_page(tmp_path, name: str, entries: list[dict]) -> object:
    page = tmp_path / name
    page.write_text(json.dumps({"keys": entries}))
    return page


def test_two_pages_may_give_one_key_each_reading_it_from_another_client_s_members(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    v1 = address_page(tmp_path, "v1.json", [{"key": "ses:FromAddress", "form": "addrSpec", "request": {
        "SendEmail": {"paths": ["Source"]}, "SendRawEmail": {"paths": ["Source"], "headers": {
            "in": "RawMessage.Data", "names": ["From"], "instances": "first"}}}}])
    v2 = address_page(tmp_path, "v2.json", [
        {"key": "ses:FromAddress", "form": "addrSpec", "client": "sesv2",
         "request": {"SendEmail": {"paths": ["FromEmailAddress"]}}},
        {"key": "ses:FromAddress", "form": "addrSpec", "client": "ses",
         "request": {"SendBounce": {"paths": ["BounceSender"]}}}])
    monkeypatch.setitem(r.CONDITION_SOURCES, "ses", [{"model": "ses", "source": v1}, {"model": "sesv2", "source": v2}])
    service = r.vendored_service("ses")
    assert service["clients"] == {"ses:FromAddress": ("ses", "sesv2")}
    assert service["byClient"]["ses"]["request"]["ses:FromAddress"] == {
        "SendEmail": ("Source",), "SendRawEmail": ("Source",), "SendBounce": ("BounceSender",)}
    assert service["byClient"]["sesv2"]["request"]["ses:FromAddress"] == {"SendEmail": ("FromEmailAddress",)}
    assert service["byClient"]["ses"]["headers"]["ses:FromAddress"] == {"SendRawEmail": {
        "in": "RawMessage.Data", "names": ["From"], "instances": "first"}}
    assert service["byClient"]["sesv2"]["headers"] == {}
    # What the namespace's requests carry is each client's together.
    assert service["request"]["ses:FromAddress"]["SendEmail"] == ("Source", "FromEmailAddress")
    assert service["operations"]["ses:FromAddress"] == {"SendEmail", "SendRawEmail", "SendBounce"}


def test_one_client_s_operation_given_two_readings_of_a_key_is_refused(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    v1 = address_page(tmp_path, "v1.json", [{"key": "ses:FromAddress", "form": "addrSpec",
                                             "request": {"SendEmail": {"paths": ["Source"]}}}])
    again = address_page(tmp_path, "again.json", [{"key": "ses:FromAddress", "form": "addrSpec", "client": "ses",
                                                   "request": {"SendEmail": {"paths": ["ReturnPath"]}}}])
    monkeypatch.setitem(r.CONDITION_SOURCES, "ses", [{"model": "ses", "source": v1},
                                                     {"model": "sesv2", "source": again}])
    with pytest.raises(ValueError, match="ses:FromAddress is given two readings for ses's SendEmail"):
        r.vendored_service("ses")


def test_a_key_read_in_two_forms_is_refused(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    v1 = address_page(tmp_path, "v1.json", [{"key": "ses:FromAddress", "form": "addrSpec",
                                             "request": {"SendEmail": {"paths": ["Source"]}}}])
    v2 = address_page(tmp_path, "v2.json", [{"key": "ses:FromAddress", "form": "displayName", "client": "sesv2",
                                             "request": {"SendEmail": {"paths": ["FromEmailAddress"]}}}])
    monkeypatch.setitem(r.CONDITION_SOURCES, "ses", [{"model": "ses", "source": v1}, {"model": "sesv2", "source": v2}])
    with pytest.raises(ValueError, match="ses:FromAddress is read as addrSpec and as displayName"):
        r.vendored_service("ses")


def test_a_key_a_page_gives_the_caller_s_account_or_the_key_of_each_pair_is_read_from_no_member_of_its_own(
        monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    page = tmp_path / "keys.json"
    page.write_text(json.dumps({"keys": [
        {"key": "kms:CallerAccount", "callerAccount": True},
        {"key": "kms:EncryptionContextKeys", "keysOf": "kms:EncryptionContext:${EncryptionContextKey}"}]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "kms", [{"model": "kms", "source": page}])
    service = r.vendored_service("kms")
    assert service["caller"] == ("kms:CallerAccount",)
    assert service["keysOf"] == {"kms:EncryptionContextKeys": "kms:EncryptionContext:${EncryptionContextKey}"}
    assert service["request"] == {} and service["stored"] == ()
    monkeypatch.setitem(r.SERVICES, "kms", service)
    # Neither is read by name, nor refused for having no member of its name.
    assert r.page_reads("kms", "kms:CallerAccount", "DescribeKey")
    assert r.page_reads("kms", "kms:EncryptionContextKeys", "Encrypt")
    model = {"metadata": {"protocol": "json"}, "operations": {
        "Encrypt": {"input": {"shape": "EncryptInput"}}, "DescribeKey": {"input": {"shape": "DescribeInput"}}},
        "shapes": {"EncryptInput": {"type": "structure", "members": {"KeyId": {"shape": "String"},
                                                                     "EncryptionContext": {"shape": "Context"}}},
                   "DescribeInput": {"type": "structure", "members": {"KeyId": {"shape": "String"}}},
                   "Context": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}},
                   "String": {"type": "string"}}}
    context = "kms:EncryptionContext:${EncryptionContextKey}"
    reference = {"Name": "kms", "Resources": [{"Name": "key"}], "Actions": [
        {"Name": "Encrypt", "ActionConditionKeys": ["kms:CallerAccount", context, "kms:EncryptionContextKeys"],
         "Resources": [{"Name": "key"}]},
        # A key of each pair is taken only where the action reads the pairs.
        {"Name": "DescribeKey", "ActionConditionKeys": ["kms:CallerAccount", "kms:EncryptionContextKeys"],
         "Resources": [{"Name": "key"}]}]}
    assert action_keys("kms", reference, {"kms": model}) == {
        "kms:DescribeKey": ["kms:CallerAccount"],
        "kms:Encrypt": ["kms:CallerAccount", context, "kms:EncryptionContextKeys"]}


def test_a_key_a_page_equates_with_a_global_key_is_taken_where_listed_and_read_from_no_member(monkeypatch, tmp_path):
    page = tmp_path / "equated.json"
    page.write_text(json.dumps({"keys": [{"key": "ec2:Region", "equals": "aws:RequestedRegion", "sentences": []}]}))
    fetcher = type("Fetcher", (), {"OUTPUT": page})
    monkeypatch.setattr(r, "EQUATED_KEY_FETCHERS", (fetcher,))
    r.equated_keys.cache_clear()
    try:
        assert r.equated_keys() == {"ec2:Region": "aws:RequestedRegion"}
        # No member of its name is looked for, on any operation.
        assert r.page_reads("ec2", "ec2:Region", "DescribeInstances")
        model = {"metadata": {"protocol": "ec2"}, "operations": {
            "DescribeInstances": {"input": {"shape": "DescribeInput"}}},
            "shapes": {"DescribeInput": {"type": "structure", "members": {"DryRun": {"shape": "Boolean"}}},
                       "Boolean": {"type": "boolean"}}}
        reference = {"Name": "ec2", "Resources": [{"Name": "instance"}], "Actions": [
            {"Name": "DescribeInstances", "ActionConditionKeys": ["ec2:Region"], "Resources": []},
            # An action not listing the key does not take it.
            {"Name": "RunInstances", "ActionConditionKeys": [], "Resources": [{"Name": "instance"}]}]}
        assert action_keys("ec2", reference, {"ec2": model}) == {"ec2:DescribeInstances": ["ec2:Region"]}
    finally:
        r.equated_keys.cache_clear()


def test_a_key_two_pages_equate_with_two_global_keys_is_refused(monkeypatch, tmp_path):
    pages = []
    for name, equals in (("one.json", "aws:RequestedRegion"), ("two.json", "aws:SourceIp")):
        page = tmp_path / name
        page.write_text(json.dumps({"keys": [{"key": "ec2:Region", "equals": equals, "sentences": []}]}))
        pages.append(type("Fetcher", (), {"OUTPUT": page}))
    monkeypatch.setattr(r, "EQUATED_KEY_FETCHERS", tuple(pages))
    r.equated_keys.cache_clear()
    try:
        with pytest.raises(ValueError, match="ec2:Region is equated with aws:RequestedRegion and with aws:SourceIp"):
            r.equated_keys()
    finally:
        r.equated_keys.cache_clear()


def test_the_vendored_table_gives_every_ec2_action_the_region_it_is_called_in_as_ec2_region():
    document = json.loads(OUTPUT.read_text())
    assert document["equatedKeys"] == {"ec2:Region": "aws:RequestedRegion"}
    ec2 = [action for action in document["actions"] if action.startswith("ec2:")]
    assert len(ec2) > 800 and all("ec2:Region" in document["actions"][action] for action in ec2)
    assert not any("ec2:Region" in keys for action, keys in document["actions"].items()
                   if not action.startswith("ec2:"))
    # The Region is no member's.
    assert not any("ec2:Region" in keys for keys in document["members"].values())


def test_the_vendored_table_reads_the_attestation_keys_from_the_document_of_a_recipient():
    document = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    read = {action: {key: paths for key, paths in keys.items() if key.startswith("kms:RecipientAttestation")}
            for action, keys in document["members"].items() if action.startswith("kms:")}
    assert {action: len(keys) for action, keys in read.items() if keys} == {
        "kms:Decrypt": 59, "kms:DeriveSharedSecret": 59, "kms:GenerateDataKey": 59, "kms:GenerateDataKeyPair": 59,
        "kms:GenerateRandom": 59}
    assert read["kms:Decrypt"]["kms:RecipientAttestation:PCR17"] == ["Recipient.AttestationDocument#pcrs.17"]
    assert document["memberTypes"]["kms:Decrypt"]["Recipient.AttestationDocument#pcrs.17"] == "blob"


def test_the_vendored_table_reads_the_kms_caller_s_account_and_the_key_of_each_encryption_context_pair():
    document = json.loads(OUTPUT.read_text())
    assert document["callerAccountKeys"] == ["events:creatorAccount", "kms:CallerAccount"]
    assert "kms:CallerAccount" in document["actions"]["kms:Decrypt"]
    # The caller's account is no member's.
    assert "kms:CallerAccount" not in document["members"].get("kms:DescribeKey", {})
    for operation in ("Encrypt", "Decrypt", "GenerateDataKey", "GenerateDataKeyWithoutPlaintext", "GenerateDataKeyPair",
                      "GenerateDataKeyPairWithoutPlaintext"):
        read = document["members"][f"kms:{operation}"]
        assert read["kms:EncryptionContextKeys"] == read["kms:EncryptionContext:${EncryptionContextKey}"] == [
            "EncryptionContext.*()"]


def test_the_vendored_table_reads_what_a_ram_request_asks_for():
    members = json.loads(OUTPUT.read_text())["members"]
    assert members["ram:UpdateResourceShare"] == {
        "ram:RequestedAllowsExternalPrincipals": ["allowExternalPrincipals"]}
    asked = {"ram:RequestedPrincipals": ["principals.*"], "ram:RequestedResourceArns": ["resourceArns.*"]}
    assert members["ram:AssociateResourceShare"] == members["ram:DisassociateResourceShare"] == asked
    assert members["ram:CreateResourceShare"] == {
        **members["ram:UpdateResourceShare"], **asked, "ram:RequestedPermissionArns": ["permissionArns.*"]}


def test_a_key_a_page_gives_the_caller_s_account_on_one_operation_is_taken_on_no_other(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    page = tmp_path / "keys.json"
    page.write_text(json.dumps({"keys": [
        {"key": "events:creatorAccount", "callerAccount": True, "operations": ["PutRule"]}]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "events", [{"model": "events", "source": page}])
    monkeypatch.setitem(r.SERVICES, "events", r.vendored_service("events"))
    reference = {"Name": "events", "Resources": [{"Name": "rule"}], "Actions": [
        {"Name": name, "ActionConditionKeys": ["events:creatorAccount"], "Resources": [{"Name": "rule"}]}
        for name in ("DeleteRule", "PutRule")]}
    assert action_keys("events", reference, {"events": EVENTS}) == {"events:PutRule": ["events:creatorAccount"]}


def test_the_vendored_table_gives_the_creator_of_a_rule_to_the_operation_creating_it_alone():
    actions = json.loads(OUTPUT.read_text())["actions"]
    assert [action for action, keys in actions.items() if "events:creatorAccount" in keys] == ["events:PutRule"]


def test_a_map_s_key_a_request_names_nowhere_is_read_from_its_maps_of_that_shape():
    import regen_request_condition_keys as r
    context = "kms:EncryptionContext:${EncryptionContextKey}"
    model = {"metadata": {"protocol": "json"}, "operations": {
        "Encrypt": {"input": {"shape": "EncryptInput"}}, "CreateGrant": {"input": {"shape": "GrantInput"}},
        "RetireGrant": {"input": {"shape": "RetireInput"}}},
        "shapes": {"EncryptInput": {"type": "structure", "members": {"EncryptionContext": {"shape": "Context"}}},
                   "GrantInput": {"type": "structure", "members": {"Constraints": {"shape": "Constraints"},
                                                                   "Labels": {"shape": "Labels"}}},
                   "Constraints": {"type": "structure", "members": {"Subset": {"shape": "Context"},
                                                                    "Equals": {"shape": "Context"}}},
                   "RetireInput": {"type": "structure", "members": {"GrantId": {"shape": "String"}}},
                   "Context": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}},
                   "Labels": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}},
                   "String": {"type": "string"}}}
    models = {"kms": model}
    assert r.shaped_members("kms:CreateGrant", context, models) == (
        "kms", ["Constraints.Equals.*()", "Constraints.Subset.*()"])
    # A request naming the member itself, one holding no such map, and a key naming no map are not read so.
    assert r.shaped_members("kms:Encrypt", context, models) is None
    assert r.shaped_members("kms:RetireGrant", context, models) is None
    assert r.shaped_members("kms:CreateGrant", "kms:EncryptionContext", models) is None
    # Where the model's other requests hold members of the name in two shapes, neither is the key's.
    model["operations"]["Other"] = {"input": {"shape": "OtherInput"}}
    model["shapes"]["OtherInput"] = {"type": "structure", "members": {"EncryptionContext": {"shape": "Labels"}}}
    assert r.shaped_members("kms:CreateGrant", context, models) is None


def test_a_page_s_names_name_prefix_and_default_are_read_where_it_says(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    page = tmp_path / "keys.json"
    page.write_text(json.dumps({"keys": [
        {"key": "kms:GrantConstraintType", "names": ["EncryptionContextEquals", "EncryptionContextSubset"],
         "operations": ["CreateGrant"]},
        {"key": "kms:RequestAlias", "member": "KeyId", "prefix": "alias/"},
        {"key": "kms:EncryptionAlgorithm", "member": "EncryptionAlgorithm", "operations": ["Encrypt", "ReEncrypt"],
         "default": "SYMMETRIC_DEFAULT", "always": ["GenerateDataKey"], "alwaysValue": "SYMMETRIC_DEFAULT"},
        {"key": "kms:ReEncryptOnSameKey", "same": True, "operations": ["ReEncrypt"]}]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "kms", [{"model": "kms", "source": page}])
    service = r.vendored_service("kms")
    assert service["names"] == {"kms:GrantConstraintType": ["EncryptionContextEquals", "EncryptionContextSubset"]}
    assert service["prefixes"] == {"kms:RequestAlias": "alias/"}
    assert service["request"] == {"kms:RequestAlias": {None: "KeyId"},
                                  "kms:EncryptionAlgorithm": {"Encrypt": "EncryptionAlgorithm",
                                                              "ReEncrypt": "EncryptionAlgorithm"}}
    # An operation always giving the key its value is one of the key's, though its request carries no member of it.
    assert service["operations"]["kms:EncryptionAlgorithm"] == {"Encrypt", "ReEncrypt", "GenerateDataKey"}
    assert service["defaults"]["kms:EncryptionAlgorithm"]["value"] == "SYMMETRIC_DEFAULT"
    # A key of whether the operation's resources are one is read from no member, wherever it is taken.
    assert service["same"] == {"kms:ReEncryptOnSameKey": {"ReEncrypt"}}
    assert "kms:ReEncryptOnSameKey" not in service["request"]
    monkeypatch.setitem(r.SERVICES, "kms", service)
    assert r.page_reads("kms", "kms:ReEncryptOnSameKey", "ReEncryptTo")
    # The names are read on the operation the page names alone.
    assert r.page_reads("kms", "kms:GrantConstraintType", "CreateGrant")
    assert not r.page_reads("kms", "kms:GrantConstraintType", "RetireGrant")
    model = {"metadata": {"protocol": "json"}, "operations": {
        "CreateGrant": {"input": {"shape": "GrantInput"}}, "ReEncrypt": {"input": {"shape": "ReEncryptInput"}}},
        "shapes": {"GrantInput": {"type": "structure", "members": {"Constraints": {"shape": "Constraints"},
                                                                   "Name": {"shape": "String"}}},
                   "Constraints": {"type": "structure", "members": {
                       "EncryptionContextEquals": {"shape": "String"}, "EncryptionContextSubset": {"shape": "String"},
                       "SourceArn": {"shape": "String"}}},
                   "ReEncryptInput": {"type": "structure", "members": {
                       "SourceEncryptionAlgorithm": {"shape": "String"}}},
                   "String": {"type": "string"}}}
    assert r.names_member("kms:CreateGrant", model, ["EncryptionContextEquals", "EncryptionContextSubset"]) == \
        "Constraints"
    with pytest.raises(ValueError, match="0 members holding"):
        r.names_member("kms:CreateGrant", model, ["EncryptionContextEquals", "Missing"])
    # ReEncrypt, which the request resources table checks as kms:ReEncryptFrom and kms:ReEncryptTo, is read where
    # both of them take the key, and unread where one does not.
    taken = {"kms:Encrypt": ["kms:EncryptionAlgorithm"], "kms:GenerateDataKey": ["kms:EncryptionAlgorithm"],
             "kms:CreateGrant": ["kms:GrantConstraintType"],
             "kms:ReEncryptFrom": ["kms:EncryptionAlgorithm", "kms:ReEncryptOnSameKey"],
             "kms:ReEncryptTo": ["kms:EncryptionAlgorithm", "kms:ReEncryptOnSameKey"]}
    assert [unread for unread in r.unread_operations(taken) if unread.split(" on ")[1].startswith("kms:")] == []
    del taken["kms:ReEncryptTo"]
    assert [unread for unread in r.unread_operations(taken) if unread.split(" on ")[1].startswith("kms:")] == [
        "kms:EncryptionAlgorithm on kms:ReEncrypt", "kms:ReEncryptOnSameKey on kms:ReEncrypt"]


def test_a_part_of_an_operation_reads_the_member_of_its_own_side(monkeypatch):
    # ReEncrypt has no EncryptionAlgorithm or KeyId: each of its parts reads the one of the source and destination
    # members botocore documents as used to do what its key's member is, or the one the other part leaves.
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "parts", lambda: {
        "kms:ReEncryptFrom": {"kms:ReEncrypt": ["SourceKeyId"]},
        "kms:ReEncryptTo": {"kms:ReEncrypt": ["DestinationKeyId"]},
        "kms:CreateKey": {"kms:ReplicateKey": []}})
    model = {"metadata": {"protocol": "json"}, "operations": {
        "Encrypt": {"input": {"shape": "EncryptInput"}}, "ReEncrypt": {"input": {"shape": "ReEncryptInput"}},
        "CreateKey": {"input": {"shape": "EncryptInput"}}},
        "shapes": {"EncryptInput": {"type": "structure", "members": {
            "KeyId": {"shape": "KeyIdType"}, "EncryptionAlgorithm": {"shape": "Algorithm"}}},
            "ReEncryptInput": {"type": "structure", "members": {
                "SourceKeyId": {"shape": "KeyIdType", "documentation": "<p>The KMS key that KMS will use to "
                                                                       "decrypt the ciphertext.</p>"},
                "DestinationKeyId": {"shape": "KeyIdType", "documentation": "<p>The KMS key that is used to "
                                                                            "reencrypt the data.</p>"},
                "SourceEncryptionAlgorithm": {"shape": "Algorithm", "documentation": "<p>The algorithm that KMS "
                                                                                     "will use to decrypt it.</p>"},
                "DestinationEncryptionAlgorithm": {"shape": "Algorithm", "documentation": "<p>The algorithm KMS "
                                                                                          "will use to reecrypt it."
                                                                                          "</p>"}}},
            "KeyIdType": {"type": "string"}, "Algorithm": {"type": "string"}}}
    assert r.part_operation("kms:ReEncryptFrom", model) == "ReEncrypt"
    # An action of its own operation is read from its own request.
    assert r.part_operation("kms:CreateKey", model) is None
    assert r.part_member("kms:ReEncryptFrom", "ReEncrypt", "KeyId", model) == "SourceKeyId"
    assert r.part_member("kms:ReEncryptTo", "ReEncrypt", "KeyId", model) == "DestinationKeyId"
    assert r.part_member("kms:ReEncryptFrom", "ReEncrypt", "EncryptionAlgorithm", model) == "SourceEncryptionAlgorithm"
    # "use to reecrypt" names no verb DestinationKeyId's does: the algorithm the source side leaves.
    assert r.part_member("kms:ReEncryptTo", "ReEncrypt", "EncryptionAlgorithm", model) == \
        "DestinationEncryptionAlgorithm"
    # A key read by its own name, of a member the operation's request lacks, is read from the part's own; one whose
    # name the request has, or whose shape it holds none of for each part, is left as it is.
    assert r._part_named("kms:ReEncryptFrom", "ReEncrypt", "EncryptionAlgorithm", model) == "SourceEncryptionAlgorithm"
    assert r._part_named("kms:ReEncryptTo", "ReEncrypt", "KeyId:${Name}", model) == "DestinationKeyId:${Name}"
    assert r._part_named("kms:ReEncryptFrom", "ReEncrypt", "SourceKeyId", model) == "SourceKeyId"
    assert r._part_named("kms:ReEncryptFrom", "ReEncrypt", "GrantTokens", model) == "GrantTokens"
    assert r.request_operations("kms:ReEncryptFrom", model) == ["ReEncrypt"]
    assert r.request_operations("kms:CreateKey", model) == ["CreateKey"]
    del model["shapes"]["ReEncryptInput"]["members"]["DestinationEncryptionAlgorithm"]
    assert not r.part_holds("kms:ReEncryptTo", "ReEncrypt", "EncryptionAlgorithm", model)
    assert r._part_named("kms:ReEncryptTo", "ReEncrypt", "EncryptionAlgorithm", model) == "EncryptionAlgorithm"
    with pytest.raises(ValueError, match="2 parts hold 1 members"):
        r.part_member("kms:ReEncryptTo", "ReEncrypt", "EncryptionAlgorithm", model)


STATE_MACHINE = "arn:${Partition}:states:${Region}:${Account}:stateMachine:${StateMachineName}"
QUALIFIED_TABLE = {
    "arnFormats": {"states": {
        "statemachine": STATE_MACHINE, "statemachinealias": STATE_MACHINE + ":${StateMachineAliasName}",
        "statemachineversion": STATE_MACHINE + ":${StateMachineVersionId}",
        "activity": "arn:${Partition}:states:${Region}:${Account}:activity:${ActivityName}"}},
    "unqualified": {"states": ["statemachine"]},
    "narrowerFormats": {"states": {"statemachine": ["statemachinealias", "statemachineversion"]}},
    "operations": {
        "states:CreateStateMachineAlias": {"resources": [
            {"types": ["statemachine"], "arn": "routingConfiguration[].stateMachineVersionArn"}]},
        "states:DescribeStateMachine": {"resources": [{"types": ["statemachine"], "arn": "stateMachineArn"}]},
        "states:UpdateStateMachineAlias": {"resources": [
            {"types": ["statemachine"], "arn": "routingConfiguration[].stateMachineVersionArn"},
            {"types": ["statemachine"], "arn": "stateMachineAliasArn"}]}}}
QUALIFIED_MODEL = {"metadata": {"protocol": "json"}, "operations": {
    "CreateStateMachineAlias": {"input": {"shape": "CreateInput"}},
    "DescribeStateMachine": {"input": {"shape": "DescribeInput"}},
    "UpdateStateMachineAlias": {"input": {"shape": "UpdateInput"}}},
    "shapes": {
        "CreateInput": {"type": "structure", "members": {"name": {"shape": "Name"}, "description": {"shape": "Name"},
                                                         "routingConfiguration": {"shape": "Routing"}}},
        "UpdateInput": {"type": "structure", "members": {"stateMachineAliasArn": {"shape": "Arn"},
                                                         "routingConfiguration": {"shape": "Routing"}}},
        "DescribeInput": {"type": "structure", "members": {"stateMachineArn": {"shape": "Arn"}}},
        "Routing": {"type": "list", "member": {"shape": "Route"}},
        "Route": {"type": "structure", "members": {"stateMachineVersionArn": {"shape": "Arn"},
                                                   "weight": {"shape": "Weight"}}},
        "Name": {"type": "string"}, "Arn": {"type": "string"}, "Weight": {"type": "integer"}}}
QUALIFIER = {"example": "arn:aws:states:region:account-id:stateMachine:myStateMachine:PROD", "qualifier": "PROD",
             "written": frozenset({"CreateStateMachineAlias", "UpdateStateMachineAlias"}),
             "versionsIn": "routingConfiguration"}


def test_a_page_s_qualifier_key_is_read_on_the_operations_it_names(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    page = tmp_path / "keys.json"
    page.write_text(json.dumps({"keys": [{
        "key": "states:StateMachineQualifier", "operations": ["CreateStateMachineAlias", "DescribeStateMachine"],
        "qualifier": {"sentence": "A qualifier refers to a version number or an alias name.",
                      "example": QUALIFIER["example"], "exampleQualifier": "PROD"},
        "written": {"operations": ["CreateStateMachineAlias"], "versionsIn": "routingConfiguration"}}]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "states", [{"model": "stepfunctions", "source": page}])
    service = r.vendored_service("states")
    assert service["qualifiers"] == {"states:StateMachineQualifier": {
        "example": QUALIFIER["example"], "qualifier": "PROD", "written": {"CreateStateMachineAlias"},
        "versionsIn": "routingConfiguration"}}
    # Read from no one member a page names, on the operations it lists alone.
    assert service["request"] == {}
    monkeypatch.setitem(r.SERVICES, "states", service)
    assert r.page_reads("states", "states:StateMachineQualifier", "DescribeStateMachine")
    assert not r.page_reads("states", "states:StateMachineQualifier", "PublishStateMachineVersion")


def test_a_qualifier_is_read_from_each_arn_of_its_type_and_the_name_an_alias_create_writes(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    table = tmp_path / "iam-request-resources.json"
    table.write_text(json.dumps(QUALIFIED_TABLE))
    monkeypatch.setattr(r, "REQUEST_RESOURCES", table)
    assert r.qualifier_members("states:DescribeStateMachine", QUALIFIER, QUALIFIED_MODEL) == {
        "type": "statemachine", "arns": ["stateMachineArn"], "names": []}
    # Writing an alias: every version it routes to, and the name of the alias it creates, as the request resources
    # generator fills its last variable; an update names its alias by its ARN.
    assert r.qualifier_members("states:CreateStateMachineAlias", QUALIFIER, QUALIFIED_MODEL) == {
        "type": "statemachine", "arns": ["routingConfiguration.*.stateMachineVersionArn"], "names": ["name"]}
    assert r.qualifier_members("states:UpdateStateMachineAlias", QUALIFIER, QUALIFIED_MODEL) == {
        "type": "statemachine", "arns": ["routingConfiguration.*.stateMachineVersionArn", "stateMachineAliasArn"],
        "names": []}


@pytest.mark.parametrize("action, given, error", [
    # An example of a type checked with its qualifier, or of none.
    ("states:DescribeStateMachine", {**QUALIFIER, "example": "arn:aws:states:region:account-id:activity:a:PROD"},
     "qualifies 0 types"),
    # The evidence's versions in a member naming no ARN of the type.
    ("states:CreateStateMachineAlias", {**QUALIFIER, "versionsIn": "aliases"}, "writes versions in its aliases"),
])
def test_a_qualifier_no_type_or_member_holds_fails_the_generation(monkeypatch, tmp_path, action, given, error):
    import regen_request_condition_keys as r
    table = tmp_path / "iam-request-resources.json"
    table.write_text(json.dumps(QUALIFIED_TABLE))
    monkeypatch.setattr(r, "REQUEST_RESOURCES", table)
    with pytest.raises(ValueError, match=error):
        r.qualifier_members(action, given, QUALIFIED_MODEL)


def test_an_operation_reading_no_arn_of_the_type_fails_the_generation(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    table = tmp_path / "iam-request-resources.json"
    table.write_text(json.dumps({**QUALIFIED_TABLE, "operations": {}}))
    monkeypatch.setattr(r, "REQUEST_RESOURCES", table)
    with pytest.raises(ValueError, match="reads no ARN of one"):
        r.qualifier_members("states:DescribeStateMachine", QUALIFIER, QUALIFIED_MODEL)


def test_an_arn_fits_a_format_whose_variables_are_each_one_part():
    import regen_request_condition_keys as r
    assert r._fits(STATE_MACHINE, "arn:aws:states:region:account-id:stateMachine:orders")
    assert not r._fits(STATE_MACHINE, "arn:aws:states:region:account-id:stateMachine:orders:PROD")
    assert not r._fits(STATE_MACHINE, "arn:aws:states:region:account-id:activity:orders")


def test_the_vendored_table_reads_the_step_functions_qualifier_from_what_each_request_names():
    document = json.loads(OUTPUT.read_text())
    members = document["members"]
    assert members["states:DescribeStateMachine"]["states:StateMachineQualifier"] == ["stateMachineArn"]
    assert members["states:CreateStateMachineAlias"]["states:StateMachineQualifier"] == [
        "routingConfiguration.*.stateMachineVersionArn", "name"]
    assert document["qualifiers"] == {"states:StateMachineQualifier": {
        "type": "statemachine", "names": {"states:CreateStateMachineAlias": ["name"]}}}
    assert sorted(action for action, keys in document["actions"].items()
                  if "states:StateMachineQualifier" in keys) == [
        f"states:{operation}" for operation in (
            "CreateStateMachineAlias", "DeleteStateMachineAlias", "DeleteStateMachineVersion", "DescribeStateMachine",
            "DescribeStateMachineAlias", "ListExecutions", "ListStateMachineAliases", "StartExecution",
            "StartSyncExecution", "UpdateStateMachineAlias")]


@pytest.mark.parametrize("qualifiers, problem", [
    # A malformed section: no type, or a name member the action does not read the key from.
    ({"states:StateMachineQualifier": {"names": {}}}, "qualifiers is not"),
    ({"states:StateMachineQualifier": {"type": "statemachine",
                                       "names": {"states:CreateStateMachineAlias": ["description"]}}},
     "qualifiers is not"),
    # Step Functions' key read as no qualifier, or the alias's name as an ARN.
    ({}, "does not read states:StateMachineQualifier"),
    ({"states:StateMachineQualifier": {"type": "statemachine", "names": {}}},
     "does not read states:StateMachineQualifier"),
])
def test_a_table_not_reading_the_qualifier_of_what_a_request_names_is_refused(qualifiers, problem):
    import regen_request_condition_keys as r
    document = json.loads(OUTPUT.read_text())
    assert not r.validate(document)
    assert any(problem in found for found in r.validate({**document, "qualifiers": qualifiers}))


def test_the_vendored_table_reads_the_kms_keys_the_developer_guide_names_the_parameters_of():
    document = json.loads(OUTPUT.read_text())
    members = document["members"]
    assert members["kms:GenerateDataKeyPair"]["kms:DataKeyPairSpec"] == ["KeyPairSpec"]
    assert members["kms:CreateKey"]["kms:KeyOrigin"] == ["Origin"]
    assert members["kms:ScheduleKeyDeletion"]["kms:ScheduleKeyDeletionPendingWindowInDays"] == ["PendingWindowInDays"]
    assert members["kms:CreateGrant"]["kms:GrantOperations"] == ["Operations.*"]
    assert members["kms:CreateGrant"]["kms:GrantConstraintSourceArn"] == ["Constraints.SourceArn"]
    assert members["kms:CreateGrant"]["kms:GrantConstraintType"] == ["Constraints.*()"]
    assert document["memberNames"]["kms:GrantConstraintType"] == ["EncryptionContextEquals", "EncryptionContextSubset"]
    assert document["namePrefixes"] == {"kms:RequestAlias": "alias/"}
    for operation in ("Decrypt", "DescribeKey", "GetPublicKey", "Sign"):
        assert members[f"kms:{operation}"]["kms:RequestAlias"] == ["KeyId"]
    defaults = document["memberDefaults"]
    for operation in ("Encrypt", "Decrypt", "GenerateDataKey", "GenerateDataKeyPair",
                      "GenerateDataKeyPairWithoutPlaintext", "GenerateDataKeyWithoutPlaintext"):
        assert defaults[f"kms:{operation}"] == {"kms:EncryptionAlgorithm": "SYMMETRIC_DEFAULT"}
    # A data key's request carries no algorithm; each of ReEncrypt's parts reads its own side's.
    assert "kms:EncryptionAlgorithm" not in members["kms:GenerateDataKey"]
    for part, side in (("kms:ReEncryptFrom", "Source"), ("kms:ReEncryptTo", "Destination")):
        assert members[part]["kms:EncryptionAlgorithm"] == [f"{side}EncryptionAlgorithm"]
        assert members[part]["kms:RequestAlias"] == [f"{side}KeyId"]
    assert defaults["kms:ReEncryptFrom"] == defaults["kms:ReEncryptTo"] == {
        "kms:EncryptionAlgorithm": "SYMMETRIC_DEFAULT"}
    assert document["sameResourceKeys"] == {"kms:ReEncryptFrom": ["kms:ReEncryptOnSameKey"],
                                            "kms:ReEncryptTo": ["kms:ReEncryptOnSameKey"]}
    # The encryption context keys, read by the key's own name, read each part's own context too.
    context = "kms:EncryptionContext:${EncryptionContextKey}"
    for part, side in (("kms:ReEncryptFrom", "Source"), ("kms:ReEncryptTo", "Destination")):
        assert members[part][context] == members[part]["kms:EncryptionContextKeys"] == [
            f"{side}EncryptionContext.*()"]
    # A grant's request holds its context in its constraints alone; RetireGrant's holds none.
    assert members["kms:CreateGrant"][context] == members["kms:CreateGrant"]["kms:EncryptionContextKeys"] == [
        "Constraints.EncryptionContextEquals.*()", "Constraints.EncryptionContextSubset.*()"]
    assert "kms:RetireGrant" not in members
    assert defaults["kms:GetKeyPolicy"] == defaults["kms:PutKeyPolicy"] == {"kms:PolicyName": "default"}
    # A parameter's default the guide does not give the key is not its value: BypassPolicyLockoutSafetyCheck's.
    assert "kms:CreateKey" not in defaults


def test_a_page_s_value_on_each_of_some_operations_is_read_from_no_member_on_those_operations(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    page = tmp_path / "keys.json"
    page.write_text(json.dumps({"keys": [
        {"key": "s3:ObjectCreationOperation", "operationValues": {"PutObject": "true", "UploadPart": "false"}}]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "s3", [{"model": "s3", "source": page}])
    service = r.vendored_service("s3")
    assert service["operationValues"] == {"s3:ObjectCreationOperation": {"PutObject": "true", "UploadPart": "false"}}
    assert "s3:ObjectCreationOperation" not in service["request"]
    monkeypatch.setitem(r.SERVICES, "s3", service)
    assert r.page_reads("s3", "s3:ObjectCreationOperation", "UploadPart")
    assert not r.page_reads("s3", "s3:ObjectCreationOperation", "UploadPartCopy")
    reference = {"Actions": [{"Name": "PutObject", "ActionConditionKeys": ["s3:ObjectCreationOperation"]},
                             {"Name": "GetObject", "ActionConditionKeys": []}]}
    assert r.action_keys("s3", reference) == {"s3:PutObject": ["s3:ObjectCreationOperation"]}


def test_the_vendored_table_reads_the_payment_cryptography_keys_a_key_exchange_carries():
    document = json.loads(OUTPUT.read_text())
    members = document["members"]
    # A member the row names is read in each member of the request's key material holding one, a request giving one.
    assert members["payment-cryptography:ImportKey"]["payment-cryptography:WrappingKeyIdentifier"] == [
        "KeyMaterial.As2805KeyCryptogram.WrappingKeyIdentifier", "KeyMaterial.Tr31KeyBlock.WrappingKeyIdentifier",
        "KeyMaterial.Tr34KeyBlock.WrappingKeyIdentifier"]
    assert members["payment-cryptography:ExportKey"]["payment-cryptography:WrappingKeyIdentifier"] == [
        "KeyMaterial.As2805KeyCryptogram.WrappingKeyIdentifier", "KeyMaterial.Tr31KeyBlock.WrappingKeyIdentifier"]
    assert members["payment-cryptography:ExportKey"]["payment-cryptography:CertificateAuthorityPublicKeyIdentifier"] \
        == ["KeyMaterial.DiffieHellmanTr31KeyBlock.CertificateAuthorityPublicKeyIdentifier",
            "KeyMaterial.KeyCryptogram.CertificateAuthorityPublicKeyIdentifier",
            "KeyMaterial.Tr34KeyBlock.CertificateAuthorityPublicKeyIdentifier"]
    assert members["payment-cryptography:ExportKey"]["payment-cryptography:SigningKeyIdentifier"] == [
        "KeyMaterial.Tr34KeyBlock.SigningKeyIdentifier"]
    assert members["payment-cryptography:CreateKey"]["payment-cryptography:KeyUsage"] == ["KeyAttributes.KeyUsage"]
    # A row bracketing the names of the key material's members gives the name of the one a request gives.
    assert members["payment-cryptography:ImportKey"]["payment-cryptography:ImportKeyMaterial"] == ["KeyMaterial.*()"]
    assert members["payment-cryptography:ExportKey"]["payment-cryptography:ExportKeyMaterial"] == ["KeyMaterial.*()"]
    assert document["memberNames"]["payment-cryptography:ExportKeyMaterial"] == [
        "Tr34KeyBlock", "Tr31KeyBlock", "DiffieHellmanTr31KeyBlock", "As2805KeyCryptogram", "KeyCryptogram"]
    # The key of whether an export is of a DUKPT initial key is true where it carries the member the user guide's
    # sample of one does, and holds nothing for another member of its export attributes.
    assert members["payment-cryptography:ExportKey"]["payment-cryptography:ExportDukptInitialKey"] == [
        "ExportAttributes.*()"]
    assert document["memberNames"]["payment-cryptography:ExportDukptInitialKey"] == ["ExportDukptInitialKey"]
    assert document["memberValues"]["payment-cryptography:ExportKey"]["payment-cryptography:ExportDukptInitialKey"] \
        == {"ExportDukptInitialKey": "true"}
    # The row naming no member of the request is not read.
    for action in ("payment-cryptography:EncryptData", "payment-cryptography:ExportKey"):
        assert "payment-cryptography:RequestAlias" not in members.get(action, {})


def test_the_vendored_table_gives_each_s3_object_creation_operation_the_value_the_conditional_writes_page_does():
    # The page exempts the multipart operations that carry no conditional header, and binds the creations that do.
    document = json.loads(OUTPUT.read_text())
    defaults = document["memberDefaults"]
    for operation, value in (("PutObject", "true"), ("CompleteMultipartUpload", "true"), ("CopyObject", "true"),
                             ("CreateMultipartUpload", "false"), ("UploadPart", "false"),
                             ("UploadPartCopy", "false")):
        assert defaults[f"s3:{operation}"]["s3:ObjectCreationOperation"] == value
        assert "s3:ObjectCreationOperation" in document["actions"][f"s3:{operation}"]
        assert "s3:ObjectCreationOperation" not in document["members"].get(f"s3:{operation}", {})


def test_a_page_s_value_on_each_request_of_one_client_is_taken_by_the_actions_that_client_is_authorized_as(
        monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    page = tmp_path / "keys.json"
    page.write_text(json.dumps({"keys": [{"key": "ses:ApiVersion", "apiValue": "2", "client": "sesv2"}]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "ses", [{"model": "sesv2", "source": page}])
    service = r.vendored_service("ses")
    assert service["apiValues"] == {"ses:ApiVersion": {"sesv2": "2"}}
    assert service["models"] == {"ses:ApiVersion": "sesv2"}
    assert "ses:ApiVersion" not in service["request"]
    monkeypatch.setitem(r.SERVICES, "ses", service)
    # The key is the page's on every operation, so no member named as it gives it.
    assert r.page_reads("ses", "ses:ApiVersion", "SendBounce")
    reference = {
        "Actions": [{"Name": name, "ActionConditionKeys": ["ses:ApiVersion"]}
                    for name in ("SendEmail", "SendRawEmail", "SendBounce", "TagResource", "GetAccount")]
        + [{"Name": "ListIngressPoints", "ActionConditionKeys": []}],
        "Operations": [
            {"Name": "SendEmail", "SDK": [{"Name": "ses"}, {"Name": "sesv2"}],
             "AuthorizedActions": [{"Name": "SendEmail", "Service": "ses"},
                                   {"Name": "SendRawEmail", "Service": "ses"}]},
            {"Name": "SendBounce", "SDK": [{"Name": "ses"}],
             "AuthorizedActions": [{"Name": "SendBounce", "Service": "ses"}]},
            {"Name": "CreateConfigurationSet", "SDK": [{"Name": "sesv2"}],
             "AuthorizedActions": [{"Name": "TagResource", "Service": "ses"}, {"Name": "PassRole", "Service": "iam"}]},
            {"Name": "ListIngressPoints", "SDK": [{"Name": "mailmanager"}, {"Name": "sesv2"}],
             "AuthorizedActions": [{"Name": "ListIngressPoints", "Service": "ses"}]}]}
    assert r.client_actions("ses", reference, "sesv2") == {"SendEmail", "SendRawEmail", "TagResource",
                                                           "ListIngressPoints"}
    # An action the reference lists no key on takes none, and one no operation of the client is authorized as none.
    assert r.action_keys("ses", reference) == {"ses:SendEmail": ["ses:ApiVersion"],
                                               "ses:SendRawEmail": ["ses:ApiVersion"],
                                               "ses:TagResource": ["ses:ApiVersion"]}


def test_page_values_of_two_clients_are_each_taken_by_the_actions_that_client_is_authorized_as(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    page = tmp_path / "keys.json"
    page.write_text(json.dumps({"keys": [{"key": "ses:ApiVersion", "apiValue": "1", "client": "ses"},
                                         {"key": "ses:ApiVersion", "apiValue": "2", "client": "sesv2"}]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "ses", [{"model": "sesv2", "source": page}])
    service = r.vendored_service("ses")
    assert service["apiValues"] == {"ses:ApiVersion": {"ses": "1", "sesv2": "2"}}
    monkeypatch.setitem(r.SERVICES, "ses", service)
    reference = {
        "Actions": [{"Name": name, "ActionConditionKeys": ["ses:ApiVersion"]}
                    for name in ("SendEmail", "SendBounce", "GetAccount", "CreateIngressPoint")],
        "Operations": [
            {"Name": "SendBounce", "SDK": [{"Name": "ses"}],
             "AuthorizedActions": [{"Name": "SendBounce", "Service": "ses"}]},
            {"Name": "GetAccount", "SDK": [{"Name": "sesv2"}],
             "AuthorizedActions": [{"Name": "GetAccount", "Service": "ses"}]},
            {"Name": "CreateIngressPoint", "SDK": [{"Name": "mailmanager"}],
             "AuthorizedActions": [{"Name": "CreateIngressPoint", "Service": "ses"}]}]}
    # An action either client is authorized as takes the key; one only another client is authorized as, none.
    assert r.action_keys("ses", reference) == {"ses:SendBounce": ["ses:ApiVersion"],
                                               "ses:GetAccount": ["ses:ApiVersion"]}


def test_the_vendored_table_gives_ses_api_version_1_on_a_request_of_the_v1_api_and_2_on_one_of_v2():
    # The developer guide gives "the SES actions of API version 2" the value 2, and names version 2 by the sesv2
    # client; a published measurement has the ses client's SendEmail alone pass a policy on 1, and both clients'
    # refused where the key is absent.
    document = json.loads(OUTPUT.read_text())
    values = document["apiValues"]
    for action in ("ses:SendEmail", "ses:SendRawEmail", "ses:SendTemplatedEmail", "ses:SendBulkTemplatedEmail",
                   "ses:TagResource", "ses:CreateEmailIdentity"):
        assert values[action] == {"ses:ApiVersion": {"query/2010-12-01": "1", "rest-json/2019-09-27": "2"}}
        assert "ses:ApiVersion" in document["actions"][action]
        assert "ses:ApiVersion" not in document["members"].get(action, {})
    for action in ("ses:CloneReceiptRuleSet", "ses:GetSendQuota"):
        assert values[action]["ses:ApiVersion"]["query/2010-12-01"] == "1"
    # The Service Reference lists the key on neither SendBounce nor Mail Manager's actions.
    for action in ("ses:SendBounce", "ses:CreateIngressPoint"):
        assert action not in values
        assert "ses:ApiVersion" not in document["actions"].get(action, [])
    assert {key for read in values.values() for key in read} == {"ses:ApiVersion"}


def inventory_model(protocol: str) -> dict:
    """A request whose whole body is a configuration (`payload`) listing optional fields, each its own element."""
    return {"metadata": {"protocol": protocol},
            "operations": {"PutBucketInventoryConfiguration": {"input": {"shape": "PutInput"}}}, "shapes": {
                "PutInput": {"type": "structure", "payload": "InventoryConfiguration", "members": {
                    "Bucket": {"shape": "String", "location": "uri", "locationName": "Bucket"},
                    "InventoryConfiguration": {"shape": "Configuration", "locationName": "InventoryConfiguration"}}},
                "Configuration": {"type": "structure", "members": {"Id": {"shape": "String"},
                                                                   "OptionalFields": {"shape": "Fields"}}},
                "Fields": {"type": "list", "member": {"shape": "Field", "locationName": "Field"}},
                "Field": {"type": "string"}, "String": {"type": "string"}}}


@pytest.mark.parametrize("protocol, carried", [("rest-xml", "OptionalFields.Field"),
                                               ("rest-json", "OptionalFields.*")])
def test_a_page_s_member_in_a_body_a_member_is_the_whole_of_is_read_below_it(monkeypatch, tmp_path, protocol,
                                                                             carried):
    # The reader steps over the body's outermost element or object, and reads each value of a list: in an XML body
    # each element botocore names the list's own by.
    import regen_request_condition_keys as r
    page = tmp_path / "keys.json"
    page.write_text(json.dumps({"keys": [{"key": "s3:InventoryAccessibleOptionalFields", "member": "OptionalFields",
                                          "operations": ["PutBucketInventoryConfiguration"]}]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "s3", [{"model": "s3", "source": page}])
    monkeypatch.setitem(r.SERVICES, "s3", r.vendored_service("s3"))
    actions = {"s3:PutBucketInventoryConfiguration": ["s3:InventoryAccessibleOptionalFields"]}
    assert r.request_members("s3", inventory_model(protocol), actions) == {
        "s3:PutBucketInventoryConfiguration": {"s3:InventoryAccessibleOptionalFields": [carried]}}


def test_the_vendored_table_reads_s3_inventory_accessible_optional_fields_from_the_configuration_s_fields():
    # The example bucket policies page names the key for s3:PutInventoryConfiguration and links the OptionalFields of
    # PutBucketInventoryConfiguration's request; the deletion AWS also authorizes as that action carries none.
    import regen_request_condition_keys as r
    document = json.loads(OUTPUT.read_text())
    source = json.loads(r.CONDITION_SOURCES["s3"][0]["source"].read_text())
    vendored = next(entry for entry in source["keys"] if entry["key"] == "s3:InventoryAccessibleOptionalFields")
    assert {r.authorized_as()["s3"][operation] for operation in vendored["operations"]} == {vendored["action"]}
    assert document["members"]["s3:PutBucketInventoryConfiguration"] == {
        "s3:InventoryAccessibleOptionalFields": ["OptionalFields.Field"]}
    assert document["actions"]["s3:DeleteBucketInventoryConfiguration"] == []
    assert r.authorized_as()["s3"]["DeleteBucketInventoryConfiguration"] == vendored["action"]


def test_the_vendored_table_gives_kms_multi_region_key_type_primary_on_a_create_key_making_a_multi_region_key():
    # The guide's page on creating multi-Region primary keys: CreateKey with MultiRegion True makes one, its sample
    # answers PRIMARY. The key is read from MultiRegion, true as the reader reads a boolean, and only on CreateKey.
    import regen_request_condition_keys as r
    document = json.loads(OUTPUT.read_text())
    assert "kms:MultiRegionKeyType" in document["actions"]["kms:CreateKey"]
    assert document["members"]["kms:CreateKey"]["kms:MultiRegionKeyType"] == ["MultiRegion"]
    assert document["memberValues"]["kms:CreateKey"] == {"kms:MultiRegionKeyType": {"true": "PRIMARY"}}
    assert [action for action, keys in document["memberValues"].items() if "kms:MultiRegionKeyType" in keys] == [
        "kms:CreateKey"]
    assert not any("kms:MultiRegionKeyType" in keys for action, keys in document["members"].items()
                   if action != "kms:CreateKey")
    assert r.member_value("kms:CreateKey", "kms:MultiRegionKeyType", "True", {"boolean"}) == "true"
    assert r.member_value("kms:CreateKey", "kms:MultiRegionKeyType", "False", {"boolean"}) == "false"
    assert r.member_value("svc:Op", "svc:Key", "Given", {"string"}) == "Given"
    with pytest.raises(ValueError, match="which is no boolean"):
        r.member_value("kms:CreateKey", "kms:MultiRegionKeyType", "Yes", {"boolean"})
    # A table whose values name a key no member gives, or give no value, is refused.
    for broken in ({"kms:CreateKey": {"kms:Missing": {"true": "PRIMARY"}}},
                   {"kms:CreateKey": {"kms:MultiRegionKeyType": {}}},
                   {"kms:CreateKey": {"kms:MultiRegionKeyType": {"true": "REPLICA"}}}):
        assert any("kms:MultiRegionKeyType" in problem or "memberValues" in problem
                   for problem in r.validate({**document, "memberValues": broken}))
    assert not r.validate(document)


def test_a_key_a_page_gives_for_its_operations_is_read_by_name_on_the_others():
    # Lambda's guide gives lambda:FunctionUrlAuthType the AuthType of the two requests configuring a URL; AddPermission's
    # request names it FunctionUrlAuthType, which is read by name.
    import regen_request_condition_keys as r
    assert r.page_reads("lambda", "lambda:FunctionUrlAuthType", "CreateFunctionUrlConfig")
    assert not r.page_reads("lambda", "lambda:FunctionUrlAuthType", "AddPermission")
    assert named_candidates("lambda", {"Name": "AddPermission", "ActionConditionKeys": [
        "lambda:FunctionUrlAuthType", "lambda:Principal"]}) == ["lambda:FunctionUrlAuthType", "lambda:Principal"]
    assert named_candidates("lambda", {"Name": "UpdateFunctionUrlConfig", "ActionConditionKeys": [
        "lambda:FunctionUrlAuthType", "lambda:Principal"]}) == ["lambda:Principal"]
    # The guide gives lambda:FunctionArn what the resource is associated with, so it is read by name on none.
    assert r.page_reads("lambda", "lambda:FunctionArn", "CreateEventSourceMapping")
    assert named_candidates("lambda", {"Name": "GetFunctionUrlConfig", "ActionConditionKeys": [
        "lambda:FunctionArn", "lambda:Principal"]}) == ["lambda:Principal"]
    # So in every namespace: EventBridge's page gives events:source PutRule's event pattern and PutEvents' entries, and
    # CreateEventSource, which takes it too, is left to the name reading, which finds no member of its name there.
    assert r.page_reads("events", "events:source", "PutRule")
    assert not r.page_reads("events", "events:source", "CreateEventSource")
    assert named_candidates("events", {"Name": "CreateEventSource", "ActionConditionKeys": ["events:source"]}) \
        == ["events:source"]
    assert "events:CreateEventSource" not in json.loads(OUTPUT.read_text())["members"]


FUNCTION_ARN = "arn:${Partition}:lambda:${Region}:${Account}:function:${FunctionName}"


def test_the_vendored_table_reads_a_function_url_s_auth_type():
    document = json.loads(OUTPUT.read_text())
    for action in ("lambda:CreateFunctionUrlConfig", "lambda:UpdateFunctionUrlConfig"):
        assert document["members"][action] == {"lambda:FunctionUrlAuthType": ["AuthType"]}
    assert document["members"]["lambda:AddPermission"]["lambda:FunctionUrlAuthType"] == ["FunctionUrlAuthType"]
    # GetFunctionUrlConfig and DeleteFunctionUrlConfig take the key, and their requests carry no auth type: it is the
    # one the URL has.
    held = {"lambda:FunctionUrlAuthType": [{"arn": FUNCTION_ARN, "member": "AuthType"}]}
    recorded = {action: keys for action, keys in document["recordKeys"].items() if action.startswith("lambda:")}
    assert recorded == {"lambda:DeleteFunctionUrlConfig": held, "lambda:GetFunctionUrlConfig": held}
    for action in recorded:
        assert "lambda:FunctionUrlAuthType" in document["actions"][action]
        assert action not in document["members"]


def _described_model(**changed) -> dict:
    """A model of a thing's Create, Get and Delete on one path, and a List on another."""
    def on(path: str, **spec) -> dict:
        return {"http": {"requestUri": path}, **spec}
    operations = {"CreateThing": on("/things/{Name}", input={"shape": "Thing"}, output={"shape": "Thing"}),
                  "GetThing": on("/things/{Name}", output={"shape": "Thing"}), "DeleteThing": on("/things/{Name}"),
                  "PingThing": on("/things/{Name}"), "ListThings": on("/things", output={"shape": "Thing"})}
    return {"metadata": {"protocol": "rest-json"}, "operations": {**operations, **changed}, "shapes": {
        "Thing": {"type": "structure", "members": {"Mode": {"shape": "String"}}},
        "Other": {"type": "structure", "members": {"Size": {"shape": "String"}}}, "String": {"type": "string"}}}


def test_a_key_describing_what_a_resource_has_is_read_from_its_record_where_the_request_sets_none(monkeypatch, tmp_path):
    # The function URL page: "Defines an enum value describing the auth type that your function URL uses."
    import regen_request_condition_keys as r
    key, setting = "svc:ThingMode", {"CreateThing": "Mode"}
    monkeypatch.setattr(r, "SERVICES", {"svc": {**r.NO_SERVICE, "models": {key: "svc"}, "described": {key: "thing"},
                                                "request": {key: setting}}})
    actions = {f"svc:{operation}": [key] for operation in ("CreateThing", "GetThing", "DeleteThing", "ListThings")}

    def reading(model: dict, types: list[str] = ("cluster",)) -> dict:
        table = tmp_path / f"{len(list(tmp_path.iterdir()))}"
        table.mkdir()
        monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(table, {
            action: {"types": list(types)} for action in actions}))
        monkeypatch.setattr(r, "_model", lambda data, client: model)
        return r.record_keys(actions, tmp_path)

    # Not the operation setting it, one on another path, nor one the reference does not list the key on (PingThing).
    held = {key: [{"arn": "arn:${Partition}:svc:${Region}:${Account}:cluster/${ClusterName}", "member": "Mode"}]}
    assert reading(_described_model()) == {"svc:DeleteThing": held, "svc:GetThing": held}
    with pytest.raises(ValueError, match="svc:DeleteThing takes svc:ThingMode from the thing it is on, but is checked "
                                         "on no resource type"):
        reading(_described_model(), [])
    with pytest.raises(ValueError, match="no operation reading one answers with its Mode"):
        reading(_described_model(GetThing={"http": {"requestUri": "/things/{Name}"}, "output": {"shape": "Other"}}))
    # Every request of a protocol without a path of its own is sent to the same one.
    with pytest.raises(ValueError, match="set at no one path and member"):
        reading({**_described_model(), "metadata": {"protocol": "json"}})
    setting["PutThing"] = "Mode"
    with pytest.raises(ValueError, match="CreateThing, PutThing set at no one path and member"):
        reading(_described_model(PutThing={"http": {"requestUri": "/thing-modes/{Name}"}}))


def test_a_key_a_page_gives_from_the_stored_resource_is_read_there_on_the_operations_it_names(monkeypatch, tmp_path):
    # The ACM user guide: "For RequestCertificate, the value is always AWS_MANAGED. For AddTagsToCertificate and
    # RevokeCertificate, the value is read from the existing certificate."
    import regen_request_condition_keys as r
    key, operations = "svc:Origin", ("CreateThing", "GetThing", "DeleteThing")
    entry = {"key": key, "operationValues": {"CreateThing": "MANAGED"},
             "recorded": {"type": "cluster", "member": "Origin", "operations": ["DeleteThing", "PingThing"]}}
    source = tmp_path / "svc-condition-keys.json"
    source.write_text(json.dumps({"keys": [entry]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "svc", [{"model": "svc", "source": source}])
    service = r.vendored_service("svc")
    monkeypatch.setattr(r, "SERVICES", {"svc": {**r.NO_SERVICE, **service}})
    assert [operation for operation in (*operations, "PingThing") if r.page_reads("svc", key, operation)] \
        == ["CreateThing", "DeleteThing", "PingThing"]
    reference = {"Actions": [{"Name": operation, "ActionConditionKeys": [key]} for operation in operations]}
    actions = r.action_keys("svc", reference, {"svc": _described_model()})
    assert actions == {"svc:CreateThing": [key], "svc:DeleteThing": [key]}

    def reading(*types: str) -> dict:
        table = tmp_path / "-".join(types)
        table.mkdir()
        monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(table, {
            action: {"types": list(types)} for action in actions}))
        return r.record_keys(actions, tmp_path)

    # Not PingThing, which the reference lists no key on.
    assert reading("cluster") == {"svc:DeleteThing": {key: [
        {"arn": "arn:${Partition}:svc:${Region}:${Account}:cluster/${ClusterName}", "member": "Origin"}]}}
    with pytest.raises(ValueError, match="svc:DeleteThing takes svc:Origin from the cluster it is on, but is checked"):
        reading("cluster", "service")


def test_the_vendored_table_reads_the_acm_keys_from_the_request_and_the_stored_certificate():
    document = json.loads(OUTPUT.read_text())
    request, update = "acm:RequestCertificate", "acm:UpdateCertificateOptions"
    assert document["members"][request] == {
        "acm:CertificateAuthority": ["CertificateAuthorityArn"],
        "acm:CertificateTransparencyLogging": ["Options.CertificateTransparencyLoggingPreference"],
        "acm:DomainNames": ["DomainName", "SubjectAlternativeNames.*"], "acm:Export": ["Options.Export"],
        "acm:KeyAlgorithm": ["KeyAlgorithm"], "acm:ValidationMethod": ["ValidationMethod"]}
    assert document["members"][update] == {"acm:ValidationMethod": ["Options.ValidationMethod"]}
    assert document["memberDefaults"][request] == {
        "acm:CertificateKeyPairOrigin": "AWS_MANAGED", "acm:CertificateTransparencyLogging": "ENABLED",
        "acm:ValidationMethod": "EMAIL"}
    held = {"acm:CertificateKeyPairOrigin": [{
        "arn": "arn:${Partition}:acm:${Region}:${Account}:certificate/${CertificateId}",
        "member": "CertificateKeyPairOrigin"}]}
    assert {action: keys for action, keys in document["recordKeys"].items() if action.startswith("acm:")} \
        == {f"acm:{operation}": held for operation in ("AddTagsToCertificate", "DeleteCertificate",
                                                       "RevokeCertificate")}


def test_the_vendored_table_reads_a_listeners_protocol_and_policy_from_the_request_of_either_api():
    document = json.loads(OUTPUT.read_text())
    protocol, policy = "elasticloadbalancing:ListenerProtocol", "elasticloadbalancing:SecurityPolicy"
    for operation in ("CreateListener", "ModifyListener"):
        assert document["members"][f"elasticloadbalancing:{operation}"] == {
            protocol: ["Protocol"], policy: ["SslPolicy"]}
    for operation in ("CreateLoadBalancer", "CreateLoadBalancerListeners"):
        assert document["members"][f"elasticloadbalancing:{operation}"][protocol] == ["Listeners.member.*.Protocol"]
    # No page says what of these requests the key holds.
    for operation in ("CreateLoadBalancerPolicy", "SetLoadBalancerPoliciesOfListener"):
        assert document["actions"][f"elasticloadbalancing:{operation}"] == [policy]
        assert f"elasticloadbalancing:{operation}" not in document["members"]
    assert {"HTTP", "HTTPS", "TCP", "SSL", "TLS", "TCP_UDP"} <= set(document["keyValues"][protocol])
    assert policy not in document["keyValues"]


def test_the_vendored_table_reads_what_an_auto_scaling_group_is_made_with():
    document = json.loads(OUTPUT.read_text())
    specified, forced = "autoscaling:LaunchTemplateVersionSpecified", "autoscaling:ForceDelete"
    for operation in ("CreateAutoScalingGroup", "UpdateAutoScalingGroup"):
        members = document["members"][f"autoscaling:{operation}"]
        assert members["autoscaling:InstanceTypes"] == [
            "MixedInstancesPolicy.LaunchTemplate.Overrides.member.*.InstanceType"]
        assert len(members[specified]) == 9
        cases = document["memberCases"][f"autoscaling:{operation}"][specified]
        assert [case["value"] for case in cases] == ["true", "true", "false"]
        # No page says that it holds the image of an override.
        assert "autoscaling:ImageId" not in members
    assert document["memberDefaults"]["autoscaling:DeleteAutoScalingGroup"] == {forced: "false"}


def test_api_gateway_s_resource_keys_are_read_from_what_an_update_or_a_deletion_is_on():
    # list_apigateway.html: "Filters access by access log destination of the current Stage resource. Available during
    # the UpdateStage and DeleteStage operations".
    recorded = json.loads(OUTPUT.read_text())["recordKeys"]
    api = "arn:${Partition}:apigateway:${Region}::"
    stages = [{"arn": f"{api}/apis/${{apiId}}/stages/${{stageName}}", "member": "AccessLogSettings.DestinationArn"},
              {"arn": f"{api}/restapis/${{restapi_id}}/stages/${{stage_name}}",
               "member": "accessLogSettings.destinationArn"}]
    held = {method: recorded[f"apigateway:{method}"] for method in ("DELETE", "PATCH", "PUT")}
    for method in ("DELETE", "PATCH"):
        assert held[method]["apigateway:Resource/AccessLoggingDestination"] == stages
        # Both APIs are on one domain name, which v1 names the members of; v2 answers with a list of configurations.
        assert held[method]["apigateway:Resource/SecurityPolicy"] == [
            {"arn": f"{api}/domainnames/${{domain_name}}", "member": "securityPolicy"},
            {"arn": f"{api}/restapis/${{restapi_id}}", "member": "securityPolicy"}]
    # A REST API's method is replaced by PutMethod, and UpdateMethod is not in the row; an HTTP API's route is updated.
    method_arn = f"{api}/restapis/${{restapi_id}}/resources/${{resource_id}}/methods/${{http_method}}"
    route = {"arn": f"{api}/apis/${{apiId}}/routes/${{routeId}}", "member": "AuthorizationType"}
    method = {"arn": method_arn, "member": "authorizationType"}
    assert {name: keys["apigateway:Resource/RouteAuthorizationType"] for name, keys in held.items()} == {
        "DELETE": [route, method], "PATCH": [route], "PUT": [method]}
    # The guide's policy for private REST APIs conditions apigateway:PUT on the endpoint type the API has.
    assert set(held["PUT"]) == {"apigateway:Resource/ApiKeyRequired", "apigateway:Resource/EndpointType",
                                "apigateway:Resource/RouteAuthorizationType"}
    # No request carries a routing rule's update under the row's name.
    assert not {key for keys in held.values() for key in keys if key.endswith(("/ConditionBasePaths", "/Priority"))}
    assert set(recorded) == {*(f"apigateway:{name}" for name in held), "lambda:DeleteFunctionUrlConfig",
                             "lambda:GetFunctionUrlConfig", "acm:AddTagsToCertificate", "acm:DeleteCertificate",
                             "acm:RevokeCertificate"}


@pytest.mark.parametrize("entry", [
    {}, {"lambda:FunctionUrlAuthType": []}, {"lambda:FunctionUrlAuthType": [{"arn": FUNCTION_ARN}]},
    {"lambda:Principal": [{"arn": FUNCTION_ARN, "member": "P"}]},
    {"lambda:FunctionUrlAuthType": [{"arn": FUNCTION_ARN, "member": "AuthType", "own": True}]},
    {"lambda:FunctionUrlAuthType": [{"arn": FUNCTION_ARN, "member": ["AuthType"]}]},
    {"lambda:FunctionUrlAuthType": [{"arn": FUNCTION_ARN, "member": "Urls.*.AuthType"}]},
    {"lambda:FunctionUrlAuthType": [{"arn": FUNCTION_ARN, "member": "AuthType"},
                                    {"arn": FUNCTION_ARN, "member": "InvokeMode"}]}])
def test_a_record_key_is_a_resource_and_a_member_of_a_key_the_action_takes(entry):
    import regen_request_condition_keys as r
    document = json.loads(OUTPUT.read_text())

    def problems(action: str, given: dict) -> list[str]:
        return r.validate({**document, "recordKeys": {**document["recordKeys"], action: given}})

    assert any("recordKeys is not" in problem for problem in problems("lambda:GetFunctionUrlConfig", entry))
    # A request setting the value gives the key itself.
    held = document["recordKeys"]["lambda:GetFunctionUrlConfig"]
    assert any("recordKeys is not" in problem for problem in problems("lambda:CreateFunctionUrlConfig", held))
    unread = {action: keys for action, keys in document["recordKeys"].items() if action != "lambda:GetFunctionUrlConfig"}
    assert any("do not give lambda:FunctionUrlAuthType the AuthType" in problem
               for problem in r.validate({**document, "recordKeys": unread}))
    unread = {action: keys for action, keys in document["recordKeys"].items() if action != "apigateway:PUT"}
    assert any("do not give apigateway:Resource/EndpointType the endpoint types" in problem
               for problem in r.validate({**document, "recordKeys": unread}))


UNSIGNED = {"authtype": "none", "auth": ["smithy.api#noAuth"]}
STS = {"metadata": {"protocol": "query"}, "operations": {
    "AssumeRole": {"input": {"shape": "AssumeRoleRequest"}},
    # It carries a member of the key's name, and the other carries none: neither is read, nor refused.
    "AssumeRoleWithWebIdentity": {"input": {"shape": "AssumeRoleWithWebIdentityRequest"}, **UNSIGNED},
    "AssumeRoleWithSAML": {"input": {"shape": "AssumeRoleWithSAMLRequest"}, **UNSIGNED}}, "shapes": {
    "AssumeRoleRequest": {"members": {"RoleSessionName": {"shape": "String"}}},
    "AssumeRoleWithWebIdentityRequest": {"members": {"RoleSessionName": {"shape": "String"}}},
    "AssumeRoleWithSAMLRequest": {"members": {"SAMLAssertion": {"shape": "String"}}},
    "String": {"type": "string"}}}


LAMBDA = {"metadata": {"protocol": "rest-json"}, "operations": {
    "CreateFunction": {"input": {"shape": "CreateFunctionRequest"}},
    "PublishLayer": {"input": {"shape": "PublishLayerRequest"}},
    "PutLayer": {"input": {"shape": "PutLayerRequest"}},
    "TagLayer": {"input": {"shape": "TagLayerRequest"}}}, "shapes": {
    "CreateFunctionRequest": {"type": "structure", "members": {"Layers": {"shape": "LayerList"}}},
    # A value of the plural name, deeper in, names nothing beside the list of that name.
    "PublishLayerRequest": {"type": "structure", "members": {"Layers": {"shape": "LayerList"},
                                                             "Content": {"shape": "LayerContent"}}},
    "LayerContent": {"type": "structure", "members": {"Layers": {"shape": "String"}}},
    # A member of the key's own name is read in place of the list of its plural name.
    "PutLayerRequest": {"type": "structure", "members": {"Layer": {"shape": "String"},
                                                         "Layers": {"shape": "LayerList"}}},
    # A member of the plural name that is no list names nothing.
    "TagLayerRequest": {"type": "structure", "members": {"Layers": {"shape": "String"}}},
    "LayerList": {"type": "list", "member": {"shape": "String"}}, "String": {"type": "string"}}}


def test_a_key_holding_a_list_is_read_from_the_list_named_as_it_is_in_the_plural():
    import regen_request_condition_keys as r
    models = {"lambda": LAMBDA}
    assert r.listed(["ArrayOfString"]) and r.listed(["ArrayOfARN"])
    assert not r.listed(["String"]) and not r.listed(["ArrayOfString", "String"]) and not r.listed(None)
    assert named_member("lambda:CreateFunction", "lambda:Layer", models, True) == ("lambda", "Layers")
    # A key the reference types as one value is named by no list of its plural name.
    assert named_member("lambda:CreateFunction", "lambda:Layer", models) is None
    assert named_member("lambda:PublishLayer", "lambda:Layer", models, True) == ("lambda", "Layers")
    assert named_member("lambda:PutLayer", "lambda:Layer", models, True) == ("lambda", "Layer")
    assert named_member("lambda:TagLayer", "lambda:Layer", models, True) is None


def test_the_vendored_table_reads_a_list_key_from_its_plural_member():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["lambda:CreateFunction"]["lambda:Layer"] == ["Layers.*"]
    assert document["members"]["ecs:CreateService"]["ecs:subnet"] == [
        "networkConfiguration.awsvpcConfiguration.subnets.*"]
    assert document["members"]["elasticloadbalancing:CreateLoadBalancer"]["elasticloadbalancing:SecurityGroup"] == [
        "SecurityGroups.member.*"]


EITHER = "<p>The IDs of the subnets. You must specify either subnets or subnet mappings, but not both.</p>"


def balancers(either: str | None = EITHER, other: str | None = EITHER, fields: dict | None = None) -> dict:
    """The model of one API whose CreateLoadBalancer takes `Subnets` or `SubnetMappings`, each so documented."""
    def member(shape: str, documentation: str | None) -> dict:
        return {"shape": shape, **({"documentation": documentation} if documentation else {})}
    return {"metadata": {"protocol": "query", "apiVersion": "2015-12-01"}, "operations": {
        "CreateLoadBalancer": {"input": {"shape": "Input"}}, "DeleteLoadBalancer": {}}, "shapes": {
        "Input": {"type": "structure", "members": {
            "Subnets": member("Subnets", either), "SubnetMappings": member("SubnetMappings", other),
            "Tags": member("SubnetMappings", None), "Name": member("String", either)}},
        "Subnets": {"type": "list", "member": {"shape": "SubnetId"}},
        "SubnetMappings": {"type": "list", "member": {"shape": "SubnetMapping"}},
        "SubnetMapping": {"type": "structure", "members": fields or {
            "SubnetId": {"shape": "SubnetId"}, "AllocationId": {"shape": "String"}}},
        "SubnetId": {"type": "string"}, "String": {"type": "string"}}}


def test_a_list_given_in_place_of_a_keys_own_names_the_key_by_its_field_of_the_same_shape():
    def alternates(model: dict, path: str = "Subnets", operation: str = "CreateLoadBalancer") -> dict:
        return r.alternate_members(operation, path, {"elbv2": model})
    assert alternates(balancers()) == {"SubnetMappings.*.SubnetId": "elbv2"}
    assert alternates(balancers(EITHER.replace(", but not both", ""))) == {"SubnetMappings.*.SubnetId": "elbv2"}
    # Both have to be documented so, naming the two, and one field has to be of the values' shape.
    assert alternates(balancers(other="<p>The IDs of the subnets.</p>")) == {}
    assert alternates(balancers(either=None)) == {}
    assert alternates(balancers(other=EITHER.replace("subnet mappings", "zones"))) == {}
    assert alternates(balancers(fields={"AllocationId": {"shape": "String"}})) == {}
    assert alternates(balancers(fields={"From": {"shape": "SubnetId"}, "To": {"shape": "SubnetId"}})) == {}
    # A key read from one value, a member the request has not, and an operation taking no input have none.
    assert alternates(balancers(), "Name") == {}
    assert alternates(balancers(), "Zones") == {}
    assert alternates(balancers(), operation="DeleteLoadBalancer") == {}


def test_a_member_one_of_two_apis_has_is_read_for_it_alone():
    classic = balancers()
    classic["metadata"] = {"protocol": "query", "apiVersion": "2012-06-01"}
    del classic["shapes"]["Input"]["members"]["SubnetMappings"]
    paths = {"Subnets.member.*": "Subnets", "SubnetMappings.member.*.SubnetId": "SubnetMappings.*.SubnetId"}
    assert r.apis_carrying("CreateLoadBalancer", paths, {"elb": classic, "elbv2": balancers()}) == {
        "Subnets.member.*": ["query/2012-06-01", "query/2015-12-01"],
        "SubnetMappings.member.*.SubnetId": ["query/2015-12-01"]}
    # Where every API serving the operation has each, a request is read for them all.
    assert r.apis_carrying("CreateLoadBalancer", paths, {"elbv2": balancers()}) == {}


def test_the_vendored_table_reads_a_load_balancers_subnets_from_its_subnet_mappings_too():
    document = json.loads(OUTPUT.read_text())
    subnets = ["Subnets.member.*", "SubnetMappings.member.*.SubnetId"]
    alternated = {(action, key) for action, keys in document["members"].items() for key, paths in keys.items()
                  if paths == subnets}
    assert alternated == {("elasticloadbalancing:CreateLoadBalancer", "elasticloadbalancing:Subnet"),
                          ("elasticloadbalancing:SetSubnets", "elasticloadbalancing:Subnet")}
    # The Classic API serves CreateLoadBalancer too, and its request has no mappings.
    apis = document["memberApis"]["elasticloadbalancing:CreateLoadBalancer"]
    assert apis["SubnetMappings.member.*.SubnetId"] == ["query/2015-12-01"]
    assert apis["Subnets.member.*"] == ["query/2012-06-01", "query/2015-12-01"]
    assert "elasticloadbalancing:SetSubnets" not in document["memberApis"]


def test_an_operation_botocore_serves_without_credentials_is_read_for_no_key():
    assert named_member("sts:AssumeRole", "sts:RoleSessionName", {"sts": STS}) == ("sts", "RoleSessionName")
    assert named_member("sts:AssumeRoleWithWebIdentity", "sts:RoleSessionName", {"sts": STS}) is None
    assert named_member("sts:AssumeRoleWithSAML", "sts:RoleSessionName", {"sts": STS}) is None


def json_model(members: dict, protocol: str = "json", payload: str | None = None) -> dict:
    """A request of one operation, CreateThing, with `members`, its nested structure Settings holding Mode."""
    return {"metadata": {"protocol": protocol}, "operations": {"CreateThing": {"input": {"shape": "Input"}}},
            "shapes": {"Input": {"members": members, **({"payload": payload} if payload else {})},
                       "Settings": {"type": "structure", "members": {"Mode": {"shape": "String"}}},
                       "Names": {"type": "list", "member": {"shape": "String"}},
                       "Document": {"type": "string", "jsonvalue": True},
                       "String": {"type": "string"}}}


def test_a_key_is_read_from_the_one_member_of_its_name_at_any_depth_letter_case_aside():
    model = json_model({"Settings": {"shape": "Settings"}, "Name": {"shape": "String"}})
    assert named_member("svc:CreateThing", "svc:mode", {"svc": model}) == ("svc", "Settings.Mode")
    assert named_member("svc:CreateThing", "svc:Name", {"svc": model}) == ("svc", "Name")
    assert named_member("svc:CreateThing", "svc:Other", {"svc": model}) is None
    assert named_member("svc:DeleteThing", "svc:Name", {"svc": model}) is None


def test_a_hyphenated_key_of_a_namespace_that_spells_its_keys_so_is_read_from_the_member_spelled_without_hyphens():
    model = json_model({"taskDefinition": {"shape": "String"}, "enableExecuteCommand": {"shape": "String"}})
    assert named_member("ecs:CreateThing", "ecs:task-definition", {"ecs": model}) == ("ecs", "taskDefinition")
    assert named_member("ecs:CreateThing", "ecs:enable-execute-command", {"ecs": model}) == (
        "ecs", "enableExecuteCommand")
    scaling = json_model({"ServiceNamespace": {"shape": "String"}, "ScalableDimension": {"shape": "String"}})
    for key, member in (("service-namespace", "ServiceNamespace"), ("scalable-dimension", "ScalableDimension")):
        assert named_member("application-autoscaling:CreateThing", f"application-autoscaling:{key}",
                            {"application-autoscaling": scaling}) == ("application-autoscaling", member)
    # Another namespace's hyphenated key is read from a member of its own spelling alone.
    assert named_member("svc:CreateThing", "svc:task-definition", {"svc": model}) is None
    assert named_member("svc:CreateThing", "svc:taskDefinition", {"svc": model}) == ("svc", "taskDefinition")


def test_a_key_several_members_are_named_as_is_not_read():
    model = json_model({"Settings": {"shape": "Settings"}, "Mode": {"shape": "String"}})
    assert named_member("svc:CreateThing", "svc:Mode", {"svc": model}) is None


def test_a_shape_two_members_share_names_the_key_under_each_so_it_is_not_read():
    # Current and Next both hold a Settings, so Mode is named twice: Current.Mode and Next.Mode.
    model = json_model({"Current": {"shape": "Settings"}, "Next": {"shape": "Settings"}})
    assert named_member("svc:CreateThing", "svc:Mode", {"svc": model}) is None
    assert named_member("svc:CreateThing", "svc:Mode", {"svc": json_model({"Current": {"shape": "Settings"}})}) == (
        "svc", "Current.Mode")


@pytest.mark.parametrize("member, protocol, payload", [
    # A member of the path, for a namespace PATH_MEMBER_NAMESPACES does not grant.
    ({"shape": "String", "location": "uri", "locationName": "Mode"}, "rest-json", None),
    # A map of the headers a prefix names, a list in a header, joined by commas, and a JSON document in one.
    ({"shape": "String", "location": "headers", "locationName": "x-mode-"}, "rest-json", None),
    ({"shape": "Names", "location": "header", "locationName": "x-mode"}, "rest-json", None),
    ({"shape": "Document", "location": "header", "locationName": "x-mode"}, "rest-json", None),
    # The member that is the whole body, which is no value of it.
    ({"shape": "String"}, "rest-json", "Mode"),
    # A JSON body sends a member under its locationName.
    ({"shape": "String", "locationName": "mode"}, "json", None),
    # EC2's form sends a member under its queryName.
    ({"shape": "String", "queryName": "ModeName"}, "ec2", None),
])
def test_a_member_the_reader_does_not_read_as_named_is_not_read(member, protocol, payload):
    model = json_model({"Mode": member}, protocol, payload)
    assert named_member("svc:CreateThing", "svc:Mode", {"svc": model}) is None


def test_a_member_of_the_query_string_and_a_list_in_a_json_body_are_read():
    query = json_model({"Mode": {"shape": "String", "location": "querystring", "locationName": "mode"}}, "rest-json")
    assert named_member("svc:CreateThing", "svc:Mode", {"svc": query}) == ("svc", "Mode")
    listed = json_model({"Names": {"shape": "Names"}})
    assert named_member("svc:CreateThing", "svc:Names", {"svc": listed}) == ("svc", "Names")


def with_get_object(model: dict, location: str = "querystring") -> dict:
    """`model` with S3's GetObject, which the S3 user guide's example of a key given by the request member of its name
    names: botocore sends its VersionId in the query string as `versionId`."""
    model["operations"]["GetObject"] = {"input": {"shape": "GetInput"}}
    model["shapes"]["GetInput"] = {"members": {
        "VersionId": {"shape": "String", "location": location, "locationName": "versionId"}}}
    return model


def s3_listing_model() -> dict:
    """S3's ListObjectsV2 and HeadBucket, as botocore gives them: the listing sends MaxKeys and Prefix in the query
    string as `max-keys` and `prefix`, and HeadBucket names the bucket alone."""
    return with_get_object({"metadata": {"protocol": "rest-xml"},
                            "operations": {"ListObjectsV2": {"input": {"shape": "ListInput"}},
                                           "HeadBucket": {"input": {"shape": "HeadInput"}}},
                            "shapes": {"ListInput": {"members": {
                                "Bucket": {"shape": "String", "location": "uri", "locationName": "Bucket"},
                                "MaxKeys": {"shape": "Integer", "location": "querystring", "locationName": "max-keys"},
                                "Prefix": {"shape": "String", "location": "querystring", "locationName": "prefix"}}},
                                "HeadInput": {"members": {
                                    "Bucket": {"shape": "String", "location": "uri", "locationName": "Bucket"}}},
                                "Integer": {"type": "integer"}, "String": {"type": "string"}}})


def test_an_s3_key_is_read_from_the_query_member_sent_under_its_name_in_the_operations_authorized_as_it(monkeypatch):
    # s3:ListBucket names no operation: its keys are read in the requests of the operations AWS authorizes as it, and
    # s3:max-keys from MaxKeys, which botocore sends as `max-keys`. Each operation's own entry carries its members, and
    # HeadBucket, authorized the same, carries none.
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "SERVICES", {})
    monkeypatch.setattr(r, "authorized_as", lambda: {"s3": {"ListObjectsV2": "s3:ListBucket",
                                                            "HeadBucket": "s3:ListBucket"}})
    models = {"s3": s3_listing_model()}
    assert r.request_operations("s3:ListBucket", models["s3"]) == ["HeadBucket", "ListObjectsV2"]
    assert named_member("s3:ListBucket", "s3:max-keys", models) == ("s3", "MaxKeys")
    assert named_member("s3:ListObjectsV2", "s3:max-keys", models) == ("s3", "MaxKeys")
    assert named_carried(models["s3"], "ListInput", "MaxKeys") == ("?max-keys", "Integer")
    assert named_member("s3:HeadBucket", "s3:max-keys", models) is None
    actions = {"s3:ListBucket": ["s3:max-keys", "s3:prefix"]}
    assert r.operation_entries(actions, {}, lambda namespace: models) == {
        "s3:HeadBucket": [], "s3:ListObjectsV2": ["s3:max-keys", "s3:prefix"]}


def s3_copy_model() -> dict:
    """PutObject and CopyObject as botocore models them, each header under its own name."""
    def header(name: str) -> dict:
        return {"shape": "String", "location": "header", "locationName": name}
    return with_get_object({"metadata": {"protocol": "rest-xml"},
                            "operations": {"PutObject": {"input": {"shape": "PutInput"}},
                                           "CopyObject": {"input": {"shape": "CopyInput"}}},
                            "shapes": {"PutInput": {"members": {"ACL": header("x-amz-acl")}},
                                       "CopyInput": {"members": {"ACL": header("x-amz-acl"),
                                                                 "CopySource": header("x-amz-copy-source"),
                                                                 "MetadataDirective": header(
                                                                     "x-amz-metadata-directive")}},
                                       "String": {"type": "string"}}})


def test_an_s3_key_is_read_from_the_header_sent_under_its_name(monkeypatch):
    # s3:x-amz-acl is read from PutObject's ACL, which botocore sends as the x-amz-acl header. s3:PutObject also takes
    # s3:x-amz-copy-source, which only CopyObject's request sends: CopyObject, authorized as s3:PutObject, takes it in
    # its own entry, and PutObject's own request is not read for it.
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "SERVICES", {})
    monkeypatch.setattr(r, "authorized_as", lambda: {"s3": {"CopyObject": "s3:PutObject"}})
    models = {"s3": s3_copy_model()}
    assert named_member("s3:PutObject", "s3:x-amz-acl", models) == ("s3", "ACL")
    assert named_carried(models["s3"], "PutInput", "ACL") == ("^x-amz-acl", "String")
    assert named_member("s3:PutObject", "s3:x-amz-copy-source", models) is None
    assert named_member("s3:CopyObject", "s3:x-amz-copy-source", models) == ("s3", "CopySource")
    actions = {"s3:PutObject": ["s3:x-amz-acl"]}
    candidates = {"s3:PutObject": {"s3:x-amz-acl", "s3:x-amz-copy-source", "s3:x-amz-metadata-directive",
                                   "s3:x-amz-storage-class"}}
    assert r.operation_entries(actions, {}, lambda namespace: models, candidates) == {
        "s3:CopyObject": ["s3:x-amz-acl", "s3:x-amz-copy-source", "s3:x-amz-metadata-directive"]}
    assert r.operation_entries(actions, {}, lambda namespace: models) == {"s3:CopyObject": ["s3:x-amz-acl"]}


def test_another_namespace_reads_no_key_from_a_header_by_its_name(monkeypatch):
    # A namespace no vendored page says every key of is given by the member of its name reads no member under its
    # header's name.
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "SERVICES", {})
    assert named_member("svc:PutObject", "svc:x-amz-acl", {"svc": s3_copy_model()}) is None
    assert named_member("svc:PutObject", "svc:acl", {"svc": s3_copy_model()}) == ("svc", "ACL")


def test_the_vendored_table_reads_s3_keys_from_their_headers():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["s3:PutObjectAcl"]["s3:x-amz-acl"] == ["^x-amz-acl"]
    assert document["members"]["s3:PutBucketAcl"]["s3:x-amz-grant-read"] == ["^x-amz-grant-read"]
    assert document["members"]["s3:CopyObject"]["s3:x-amz-copy-source"] == ["^x-amz-copy-source"]
    assert document["members"]["s3:CopyObject"]["s3:x-amz-metadata-directive"] == ["^x-amz-metadata-directive"]
    assert "s3:x-amz-copy-source" not in document["members"].get("s3:PutObject", {})


def test_another_namespace_reads_a_key_under_its_members_own_name_alone(monkeypatch):
    # A namespace no vendored page says every key of is given by the member of its name reads no member under its
    # query string name, and no action through the operations authorized as it.
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "authorized_as", lambda: {"svc": {"ListObjectsV2": "svc:ListBucket"}})
    model = s3_listing_model()
    assert r.request_operations("svc:ListBucket", model) == []
    assert named_member("svc:ListObjectsV2", "svc:max-keys", {"svc": model}) is None
    assert named_member("svc:ListObjectsV2", "svc:prefix", {"svc": model}) == ("svc", "Prefix")


def test_the_s3_page_reads_every_key_from_the_header_and_the_query_parameter_of_its_name():
    # The page's sentence names the header, and its example the versionId query parameter of the request AWS authorizes
    # as s3:GetObjectVersion, GetObject's, which botocore sends in the query string.
    import regen_request_condition_keys as r
    assert r.same_name()["s3"]["example"]["action"] == "s3:GetObjectVersion"
    assert r.same_name_locations("s3", {"s3": s3_listing_model()}) == {"header", "querystring"}
    assert r.same_name_locations("svc", {"svc": s3_listing_model()}) == frozenset()


def test_a_version_action_is_read_from_the_requests_of_the_operations_checked_as_it_with_a_version(monkeypatch):
    # s3:GetObjectVersion names no operation: GetObject naming a versionId is checked as it, so its s3:versionid is
    # GetObject's versionId, as the page's example sets it "in a GET Object request". s3:GetObject's own request is
    # GetObject's.
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "SERVICES", {})
    monkeypatch.setattr(r, "authorized_as", lambda: {"s3": {}})
    monkeypatch.setattr(r, "versioned", lambda: {"s3": {"GetObject": {
        "parameter": "versionId", "without": "s3:GetObject", "with": "s3:GetObjectVersion"}}})
    models = {"s3": s3_listing_model()}
    assert r.request_operations("s3:GetObjectVersion", models["s3"]) == ["GetObject"]
    assert r.versioned_operations("s3:GetObjectVersion", models["s3"]) == ["GetObject"]
    assert r.versioned_operations("s3:GetObject", models["s3"]) == []
    assert named_member("s3:GetObjectVersion", "s3:versionid", models) == ("s3", "VersionId")
    assert named_carried(models["s3"], "GetInput", "VersionId") == ("?versionId", "String")


def test_the_vendored_table_reads_each_version_action_s_versionid_from_its_query():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["s3:GetObjectVersion"]["s3:versionid"] == ["?versionId"]
    assert document["members"]["s3:PutObjectVersionAcl"]["s3:versionid"] == ["?versionId"]
    assert document["members"]["s3:PutObjectVersionAcl"]["s3:x-amz-acl"] == ["^x-amz-acl"]
    assert "s3:versionid" not in document["members"].get("s3:PutObjectAcl", {})


def test_an_s3_page_whose_example_botocore_does_not_send_in_one_place_is_refused():
    import regen_request_condition_keys as r
    listing = s3_listing_model()
    del listing["operations"]["GetObject"]
    with pytest.raises(ValueError, match="not in one place"):
        r.same_name_locations("s3", {"s3": listing})
    with pytest.raises(ValueError, match="not in one place"):
        r.same_name_locations("s3", {"s3": s3_listing_model(), "other": with_get_object(s3_copy_model(), "header")})


@pytest.mark.parametrize("protocol", ["rest-json", "rest-xml"])
def test_a_member_in_a_header_holding_one_value_is_read_from_the_header_in_any_protocol(protocol):
    model = json_model({"Mode": {"shape": "String", "location": "header", "locationName": "X-Amzn-Mode"}}, protocol)
    assert named_member("svc:CreateThing", "svc:Mode", {"svc": model}) == ("svc", "Mode")
    assert named_carried(model, "Input", "Mode") == ("^X-Amzn-Mode", "String")


@pytest.mark.parametrize("protocol, carried", [("rest-json", "Mode"), ("rest-xml", "Mode")])
def test_a_member_of_the_member_that_is_the_whole_body_is_read_as_the_bodys_own(protocol, carried):
    model = json_model({"Settings": {"shape": "Settings"}}, protocol, payload="Settings")
    assert named_member("svc:CreateThing", "svc:Mode", {"svc": model}) == ("svc", "Settings.Mode")
    assert named_carried(model, "Input", "Settings.Mode") == (carried, "String")


def test_a_list_is_read_value_by_value_as_each_protocol_carries_it():
    xml = json_model({"Names": {"shape": "Names"}}, "rest-xml")
    assert named_carried(xml, "Input", "Names") == ("Names.member", "String")
    query = json_model({"Names": {"shape": "Names", "location": "querystring", "locationName": "name"}}, "rest-json")
    assert named_carried(query, "Input", "Names") == ("?name", "Names")
    assert named_carried(json_model({"Names": {"shape": "Names"}}), "Input", "Names") == ("Names.*", "String")


@pytest.mark.parametrize("protocol, names, carried", [
    # A Query form numbers a list's values under its member's name, `member` unless botocore names one.
    ("query", {"type": "list", "member": {"shape": "String"}}, "Names.member.*"),
    ("query", {"type": "list", "member": {"shape": "String", "locationName": "Name"}}, "Names.Name.*"),
    # A flattened list numbers them under its member's name alone, or the list's.
    ("query", {"type": "list", "member": {"shape": "String", "locationName": "Name"}, "flattened": True}, "Name.*"),
    ("query", {"type": "list", "member": {"shape": "String"}, "flattened": True}, "Names.*"),
    # EC2's form numbers them under the list's own name.
    ("ec2", {"type": "list", "member": {"shape": "String", "locationName": "Name"}}, "Names.*"),
])
def test_a_top_level_list_of_a_flat_form_is_read_as_its_numbered_values(protocol, names, carried):
    model = json_model({"Names": {"shape": "Names"}}, protocol)
    model["shapes"]["Names"] = names
    assert named_member("svc:CreateThing", "svc:Names", {"svc": model}) == ("svc", "Names")
    assert named_carried(model, "Input", "Names") == (carried, "String")


def test_a_list_of_structures_in_a_flat_form_is_not_read():
    model = json_model({"Names": {"shape": "Names"}}, "query")
    model["shapes"]["Names"] = {"type": "list", "member": {"shape": "Settings"}}
    assert named_member("svc:CreateThing", "svc:Names", {"svc": model}) is None


def test_a_nested_member_of_a_flat_form_is_not_read():
    model = json_model({"Settings": {"shape": "Settings"}}, "query")
    assert named_member("svc:CreateThing", "svc:Mode", {"svc": model}) is None


def test_a_member_two_clients_send_in_two_protocols_is_not_read():
    first, second = json_model({"Mode": {"shape": "String"}}), json_model({"Mode": {"shape": "String"}}, "query")
    assert named_member("svc:CreateThing", "svc:Mode", {"a": first, "b": second}) is None
    assert named_member("svc:CreateThing", "svc:Mode", {"a": first, "b": json_model({"Mode": {"shape": "String"}})}) \
        == ("a", "Mode")


def test_the_keys_a_request_may_name_by_their_own_names():
    action = {"Name": "UpdateWebFunctionEndpoint", "ActionConditionKeys": [
        "lambda:Request/WebFunctionAuthType", "lambda:Principal", "lambda:RequestTag/${TagKey}", "aws:TagKeys",
        "iam:PassedToService"]}
    assert named_candidates("lambda", action) == ["lambda:Principal"]
    # A tag key is one by its own name: a key that only holds tag keys in its name is read by name.
    assert named_candidates("sts", {"Name": "AssumeRole", "ActionConditionKeys": [
        "sts:TransitiveTagKeys", "sts:TagKeys", "sts:RequestTag/${TagKey}", "sts:ResourceTag/${TagKey}"]}) == [
        "sts:TransitiveTagKeys"]
    # A key another condition key table gives for the action is left to it.
    assert named_candidates("iam", {"Name": "AttachRolePolicy", "ActionConditionKeys": ["iam:PolicyARN"]}) == []
    assert named_candidates("dynamodb", {"Name": "Query", "ActionConditionKeys": ["dynamodb:Select"]}) == []
    # A key `SERVICES` reads is not read by name.
    assert named_candidates("route53", {"Name": "ChangeResourceRecordSets", "ActionConditionKeys": [
        "route53:ChangeResourceRecordSetsActions",
                                                                "route53:Other"]}) == ["route53:Other"]


def xml_model(location=None, flattened=False):
    """A REST-XML request whose list names its elements, as Route 53's change batch does."""
    batch = {"shape": "Batch", **({"location": location} if location else {})}
    return {"metadata": {"protocol": "rest-xml"},
            "operations": {"ChangeResourceRecordSets": {"input": {"shape": "Input"}}}, "shapes": {
                "Input": {"members": {"ChangeBatch": batch}},
                "Batch": {"members": {"Changes": {"shape": "Changes"}}},
                "Changes": {"type": "list", "member": {"shape": "Change", "locationName": "Change"},
                            **({"flattened": True} if flattened else {})},
                "Change": {"members": {"Action": {"shape": "ChangeAction"},
                                       "ResourceRecordSet": {"shape": "Record"}}},
                "Record": {"members": {"Name": {"shape": "DNSName"}, "Type": {"shape": "RRType"}}},
                "ChangeAction": {}, "DNSName": {}, "RRType": {}}}


ROUTE53_ACTIONS = {"route53:ChangeResourceRecordSets": ["route53:ChangeResourceRecordSetsActions",
                                                        "route53:ChangeResourceRecordSetsNormalizedRecordNames",
                                                        "route53:ChangeResourceRecordSetsRecordTypes"]}


def test_an_xml_member_is_carried_by_its_elements_with_its_shape():
    assert request_members("route53", xml_model(), ROUTE53_ACTIONS) == {"route53:ChangeResourceRecordSets": {
        "route53:ChangeResourceRecordSetsActions": ["ChangeBatch.Changes.Change.Action"],
        "route53:ChangeResourceRecordSetsNormalizedRecordNames": ["ChangeBatch.Changes.Change.ResourceRecordSet.Name"],
        "route53:ChangeResourceRecordSetsRecordTypes": ["ChangeBatch.Changes.Change.ResourceRecordSet.Type"]}}
    assert member_shapes("route53", xml_model(), ROUTE53_ACTIONS) == {"route53:ChangeResourceRecordSets": {
        "ChangeBatch.Changes.Change.Action": "ChangeAction",
        "ChangeBatch.Changes.Change.ResourceRecordSet.Name": "DNSName",
        "ChangeBatch.Changes.Change.ResourceRecordSet.Type": "RRType"}}


def test_a_json_member_keeps_its_member_names_and_has_a_shape():
    model = {"metadata": {"protocol": "rest-json"},
             "operations": {"CreateWebFunctionEndpoint": {"input": {"shape": "Input"}}},
             "shapes": {"Input": {"members": {"authType": {"shape": "AuthType"}}}, "AuthType": {}}}
    assert member_shapes("lambda", model, {"lambda:CreateWebFunctionEndpoint": [
        "lambda:Request/WebFunctionAuthType"]}) == {"lambda:CreateWebFunctionEndpoint": {"authType": "AuthType"}}


def test_a_member_of_the_uri_s_path_is_read_from_its_label_where_its_namespace_is_granted(monkeypatch):
    # A request carries a member in its path at the top level, which the reader takes from the label of the route the
    # request matches: `/` and the label, as `?` and the parameter name spell one of its query string.
    import regen_request_condition_keys as r
    model = json_model({"Mode": {"shape": "String", "location": "uri", "locationName": "mode"}}, "rest-json")
    assert named_member("svc:CreateThing", "svc:Mode", {"svc": model}) is None
    monkeypatch.setattr(r, "PATH_MEMBER_NAMESPACES", ("svc",))
    assert named_member("svc:CreateThing", "svc:Mode", {"svc": model}) == ("svc", "Mode")
    assert carried_member(model, "Input", "Mode", False) == ("/mode", "String")
    assert named_carried(model, "Input", "Mode") == ("/mode", "String")


def test_a_key_of_another_prefix_its_namespace_defines_is_read_by_name(monkeypatch):
    # The IoT Jobs data plane defines iot:JobId, the jobId its DescribeJobExecution carries in its path.
    import regen_request_condition_keys as r
    reference = {"Name": "svc", "ConditionKeys": [{"Name": "other:JobId", "Types": ["String"]}],
                 "Actions": [{"Name": "CreateThing", "ActionConditionKeys": ["other:JobId", "other:Mode"]}]}
    model = json_model({"jobId": {"shape": "String", "location": "uri", "locationName": "jobId"},
                        "Mode": {"shape": "String"}}, "rest-json")
    monkeypatch.setattr(r, "PATH_MEMBER_NAMESPACES", ("svc",))
    # other:Mode, which the namespace does not define, is the other service's to fill.
    assert action_keys("svc", reference, {"svc": model}) == {"svc:CreateThing": ["other:JobId"]}
    assert named_candidates("svc", reference["Actions"][0], frozenset({"other:jobid"})) == ["other:JobId"]
    assert named_member("svc:CreateThing", "other:JobId", {"svc": model}) == ("svc", "jobId")


def test_a_key_named_as_the_arn_of_a_type_is_read_from_the_member_of_its_name(monkeypatch, tmp_path):
    # iot:thingArn is the ARN of a thing, whose one variable AttachThingPrincipal's path gives as its thingName.
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(tmp_path, {}))

    def model(pattern: str | None, **more) -> dict:
        found = json_model({"clusterName": {"shape": "Name"}, **more}, "rest-json")
        found["shapes"]["Name"] = {"type": "string", **({"pattern": pattern} if pattern else {})}
        return found

    name = model("[a-zA-Z0-9:_-]+")
    assert named_member("svc:CreateThing", "svc:clusterArn", {"svc": name}) == ("svc", "clusterName")
    assert named_member("svc:CreateThing", "svc:TaskArn", {"svc": name}) is None
    # A type of two variables, which the name alone gives no ARN of.
    assert r.named_arn_type("svc", "svc:serviceArn") is None
    assert r.named_arn_type("svc", "other:clusterArn") is None
    # A member that may give an ARN as well, or whose model does not say, is none of a name alone. Lambda's
    # FunctionName spells out the partitions, Regions and accounts its ARNs have.
    for pattern in ("[a-zA-Z0-9:/_-]+", None,
                    r"(arn:(aws[a-zA-Z-]*)?:svc:[a-z]{2}-[a-z]+-\d{1}:\d{12}:cluster/)?[a-zA-Z0-9_-]+"):
        assert named_member("svc:CreateThing", "svc:clusterArn", {"svc": model(pattern)}) is None
    # A member of the key's own name is read in its place.
    assert named_member("svc:CreateThing", "svc:clusterArn", {"svc": model(
        "[a-z]+", clusterArn={"shape": "String"})}) == ("svc", "clusterArn")

    # The key holds the ARN of the resource of that name, where the reference gives it one.
    members = {"svc:CreateThing": {"svc:clusterArn": ["/clusterName"]},
               "svc:DeleteThing": {"svc:clusterArn": ["clusterArn"]}}
    assert r.arn_key_resources(members, {"svc:clusterArn": ["ARN"]}) == {
        "svc:CreateThing": {"svc:clusterArn": {"type": "cluster", "name": "/clusterName"}}}
    with pytest.raises(ValueError, match="gives the key no ARN"):
        r.arn_key_resources(members, {"svc:clusterArn": ["String"]})


def test_a_key_named_as_the_arn_of_the_resource_checked_is_read_from_the_members_giving_it(monkeypatch, tmp_path):
    # A Cloud Map RegisterInstance is checked on the service its ServiceId gives by its ID or its ARN, and a
    # CreateService on the namespace its NamespaceId gives, or else its DnsConfig.NamespaceId.
    import regen_request_condition_keys as r
    row = {"type": "template", "fill": {"TemplateId": "TemplateId"}, "apis": ["json/2014-11-13"]}
    first = {**row, "unless": {"TemplateId": [None]}}
    second = {**row, "fill": {"TemplateId": "Spec.TemplateId"}, "when": {"TemplateId": [None]}}
    made = {"type": "service", "fill": {}, "made": True}
    monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(tmp_path, {
        "svc:One": {"resources": [row]}, "svc:Two": {"resources": [first, second, made]},
        "svc:Partial": {"resources": [{**row, "partialArn": True}]},
        "svc:Apart": {"resources": [row], "located": {"TemplateId": "{TemplateId}"}},
        "svc:Either": {"resources": [row, {**row, "fill": {"TemplateId": "Other"}}]},
        "svc:Unordered": {"resources": [first, {**second, "when": {"Other": [None]}}]},
        "svc:Unlisted": {"resources": [made]}}))
    key = "svc:TemplateArn"
    assert r.resource_members("svc:One", key) == ["TemplateId"]
    assert r.resource_members("svc:Two", key) == ["TemplateId", "Spec.TemplateId"]
    # Read another way, from outside the body, from two members in no order, or not at all.
    for action in ("Partial", "Apart", "Either", "Unordered", "Unlisted", "Missing"):
        assert r.resource_members(f"svc:{action}", key) == []
    assert r.resource_members("svc:One", "svc:serviceArn") == []

    model = {"operations": {"One": {}}}
    assert r.resource_member_paths("svc:One", key, {"svc": model}) == ("svc", ["TemplateId"])
    assert r.resource_member_paths("svc:One", key, {"svc": model, "svcv2": model}) is None
    assert r.resource_member_paths("svc:Two", key, {"svc": model}) is None

    members = {"svc:One": {key: ["TemplateId"]}, "svc:Two": {key: ["TemplateId", "Spec.TemplateId"]}}
    assert r.arn_key_resources(members, {key: ["ARN"]}) == {
        "svc:One": {key: {"type": "template", "ids": ["TemplateId"]}},
        "svc:Two": {key: {"type": "template", "ids": ["TemplateId", "Spec.TemplateId"]}}}
    with pytest.raises(ValueError, match="gives the key no ARN"):
        r.arn_key_resources(members, {key: ["String"]})


def test_the_vendored_table_gives_cloud_map_requests_the_arn_of_their_namespace_or_service():
    document = json.loads(OUTPUT.read_text())
    given = {f"servicediscovery:{operation}": ("servicediscovery:ServiceArn", "service", ["ServiceId"])
             for operation in ("DeregisterInstance", "GetInstance", "GetInstancesHealthStatus", "ListInstances",
                               "RegisterInstance", "UpdateInstanceCustomHealthStatus")}
    given["servicediscovery:CreateService"] = ("servicediscovery:NamespaceArn", "namespace",
                                               ["NamespaceId", "DnsConfig.NamespaceId"])
    for action, (key, type_, members) in given.items():
        assert document["keyTypes"][key] == ["ARN"]
        assert document["members"][action] == {key: members}
        assert document["arnKeyResources"][action] == {key: {"type": type_, "ids": members}}


def test_the_vendored_table_gives_the_arn_of_a_resource_given_by_its_name_alone():
    document = json.loads(OUTPUT.read_text())
    assert document["arnKeyResources"]["sagemaker:CreateTransformJob"] == {
        "sagemaker:ModelArn": {"type": "model", "each": ["ModelName"]},
        **{key: {"namespace": "kms", "type": "key"}
           for key in ("sagemaker:OutputKmsKeyArn", "sagemaker:VolumeKmsKeyArn")}}
    assert document["arnKeyResources"]["ses:CreateAddonInstance"] == {
        "ses:AddonSubscriptionArn": {"type": "addon-subscription", "name": "AddonSubscriptionId"}}


def test_the_vendored_table_gives_a_thing_principals_requests_the_arn_of_their_thing():
    document = json.loads(OUTPUT.read_text())
    assert document["keyTypes"]["iot:thingArn"] == ["ARN"]
    for action in ("iot:AttachThingPrincipal", "iot:DetachThingPrincipal"):
        assert document["actions"][action] == ["iot:thingArn"]
        assert document["members"][action] == {"iot:thingArn": ["/thingName"]}
        assert document["inputMembers"][action] == {"/thingName": "thingName"}
        assert document["arnKeyResources"][action] == {"iot:thingArn": {"type": "thing", "name": "/thingName"}}
        # The certificate stays what the request is checked on.
        assert json.loads(m.REQUEST_RESOURCES.read_text())["operations"][action]["types"] == ["cert"]


def test_the_vendored_table_reads_the_iot_jobs_data_planes_job_id_from_its_path():
    document = json.loads(OUTPUT.read_text())
    for action in ("iotjobsdata:DescribeJobExecution", "iotjobsdata:UpdateJobExecution"):
        assert document["actions"][action] == ["iot:JobId"]
        assert document["members"][action] == {"iot:JobId": ["/jobId"]}


def test_the_vendored_table_reads_the_db_instance_an_rds_request_asks_for():
    document = json.loads(OUTPUT.read_text())
    members, defaults = document["members"], document["memberDefaults"]
    assert members["rds:CreateDBInstance"]["rds:Piops"] == ["Iops"]
    assert members["rds:ModifyDBCluster"]["rds:DatabaseClass"] == ["DBClusterInstanceClass"]
    assert members["rds:CreateBlueGreenDeployment"]["rds:StorageSize"] == ["TargetAllocatedStorage"]
    # What a request leaves out has the value AWS's pages give a CreateDBInstance, and, where AWS's emulator gives the
    # resource a literal, a restore or a read replica; no modify.
    assert defaults["rds:CreateDBInstance"] == {"rds:MultiAz": "false", "rds:Piops": "0",
                                                "rds:StorageEncrypted": "false", "rds:Vpc": "true"}
    assert defaults["rds:ModifyDBInstance"] == {"rds:Vpc": "true"}
    assert defaults["rds:RestoreDBInstanceFromDBSnapshot"] == defaults["rds:CreateDBInstanceReadReplica"] == {
        "rds:MultiAz": "false", "rds:Vpc": "true"}
    # The engine a modify gives is one to convert to, not the instance's.
    assert "rds:DatabaseEngine" not in members["rds:ModifyDBInstance"]
    # The guide's policies need four keys on every resource of a create; the others are the DB instance's alone.
    assert document["keyResourceTypes"]["rds:CreateDBInstance"] == {
        key: ["db"] for key in ("rds:DatabaseName", "rds:StorageEncrypted", "rds:StorageSize", "rds:Vpc")}
    assert document["keyResourceTypes"]["rds:AddTagsToResource"] == {"rds:Vpc": ["db"]}


def test_the_vendored_table_reads_every_agentcore_memory_key_a_request_carries():
    members = json.loads(OUTPUT.read_text())["members"]
    read = {action.split(":", 1)[1]: {key.split(":", 1)[1]: paths for key, paths in keys.items()}
            for action, keys in members.items() if action.startswith("bedrock-agentcore:")}
    in_path = {"actorId": ["/actorId"], "sessionId": ["/sessionId"]}
    for operation in ("GetEvent", "DeleteEvent", "ListEvents"):
        assert read[operation] == in_path
    assert read["ListSessions"] == {"actorId": ["/actorId"]}
    for operation in ("CreateEvent", "IngestData"):
        assert read[operation] == {"actorId": ["actorId"], "sessionId": ["sessionId"],
                                   "namespaceVariable/${VariableName}": ["extractionConfig.namespaceVariables.*()"]}
    assert read["BatchCreateMemoryRecords"] == {"namespace": ["records.*.namespaces.*"]}
    assert read["BatchUpdateMemoryRecords"] == {"namespace": ["records.*.namespaces.*"],
                                                "sourceNamespace": ["records.*.sourceNamespaces.*"]}
    # The operations the page does not name for the key read it by its own name.
    assert read["BatchDeleteMemoryRecords"] == {"namespace": ["records.*.namespace"]}
    assert read["GetMemoryRecord"] == {"namespace": ["?namespace"]}
    assert read["ListMemoryRecords"]["strategyId"] == ["memoryStrategyId"]
    assert read["RetrieveMemoryRecords"]["strategyId"] == ["searchCriteria.memoryStrategyId"]
    # Its request gives a job by its ID alone, so it carries no strategy.
    assert "StartMemoryExtractionJob" not in read


def test_the_vendored_table_reads_memorydb_tls_where_a_request_gives_it_and_true_elsewhere():
    document = json.loads(OUTPUT.read_text())
    members, defaults = document["members"], document["memberDefaults"]
    # A create reads the member, or true where it gives none, as the key's row says.
    for create in ("memorydb:CreateCluster", "memorydb:CreateMultiRegionCluster"):
        assert members[create]["memorydb:TLSEnabled"] == ["TLSEnabled"]
        assert defaults[create] == {"memorydb:TLSEnabled": "true"}
    # An action on a multi-Region cluster, whose request has no such parameter, holds true, on that cluster alone.
    assert "memorydb:TLSEnabled" not in members.get("memorydb:DeleteMultiRegionCluster", {})
    assert defaults["memorydb:DeleteMultiRegionCluster"] == {"memorydb:TLSEnabled": "true"}
    assert document["keyResourceTypes"]["memorydb:DeleteCluster"] == {"memorydb:TLSEnabled": ["multiregioncluster"]}
    # A user's authentication mode is the type of the request's mode.
    for action in ("memorydb:CreateUser", "memorydb:UpdateUser"):
        assert members[action] == {"memorydb:UserAuthenticationMode": ["AuthenticationMode.Type"]}


def test_a_key_given_a_value_on_some_operations_is_read_from_its_member_on_the_others(monkeypatch):
    service = {**r.NO_SERVICE, "request": {"memorydb:TLSEnabled": {"CreateCluster": "TLSEnabled"}},
               "operations": {"memorydb:TLSEnabled": frozenset({"CreateCluster"})},
               "operationValues": {"memorydb:TLSEnabled": {"DeleteCluster": "true"}}}
    monkeypatch.setitem(r.SERVICES, "memorydb", service)
    assert r.page_reads("memorydb", "memorydb:TLSEnabled", "CreateCluster")
    assert r.page_reads("memorydb", "memorydb:TLSEnabled", "DeleteCluster")
    assert not r.page_reads("memorydb", "memorydb:TLSEnabled", "DescribeClusters")


def test_an_agentcore_memory_record_has_at_most_one_namespace_of_each_kind():
    """The keys are single-valued and read from lists: each record's holds one value, as botocore bounds them."""
    shapes = r._models(r.resolve_botocore_data(None)[0], "bedrock-agentcore")["bedrock-agentcore"]["shapes"]
    for record, members in (("MemoryRecordCreateInput", ["namespaces"]),
                            ("MemoryRecordUpdateInput", ["namespaces", "sourceNamespaces"])):
        for member in members:
            assert shapes[shapes[record]["members"][member]["shape"]]["max"] == 1


def test_the_vendored_table_reads_each_marketplace_changes_type():
    document = json.loads(OUTPUT.read_text())
    assert "catalog:ChangeType" in document["actions"]["aws-marketplace:StartChangeSet"]
    assert document["members"]["aws-marketplace:StartChangeSet"]["catalog:ChangeType"] == ["ChangeSet.*.ChangeType"]


def test_an_xml_member_the_body_does_not_nest_fails():
    with pytest.raises(ValueError, match="a map or a flattened list"):
        request_members("route53", xml_model(flattened=True), ROUTE53_ACTIONS)


def test_an_xml_member_outside_the_body_carries_no_value():
    assert request_members("route53", xml_model(location="uri"), ROUTE53_ACTIONS) == {}


def test_a_key_on_what_a_resource_is_configured_with_names_the_stored_member():
    assert json.loads(OUTPUT.read_text())["storedMembers"] == {
        "lambda:Resource/WebFunctionAuthType": {"resource": "web function endpoint", "member": "authType"}}


def test_the_vendored_table_covers_its_namespaces():
    document = json.loads(OUTPUT.read_text())
    assert validate(document) == []
    assert document["actions"]["lambda:UpdateWebFunctionEndpoint"] == [
        "lambda:Request/WebFunctionAuthType", "lambda:Resource/WebFunctionAuthType"]
    assert document["members"]["lambda:CreateWebFunction"] == {
        "lambda:Request/WebFunctionAuthType": ["endpointConfig.authType"]}
    # CreateClusterUser has no operation of its own: GetClusterCredentials is checked as it too, where its AutoCreate
    # asks for it, and its request names the DbUser.
    assert document["members"]["redshift:CreateClusterUser"] == {"redshift:DbUser": ["DbUser"]}
    assert document["members"]["redshift:GetClusterCredentials"]["redshift:DbUser"] == ["DbUser"]
    assert document["actions"]["route53:ChangeResourceRecordSets"] == ROUTE53_ACTIONS[
        "route53:ChangeResourceRecordSets"]
    assert document["memberShapes"]["route53:ChangeResourceRecordSets"][
        "ChangeBatch.Changes.Change.ResourceRecordSet.Name"] == "DNSName"
    assert document["members"]["cloudwatch:UpdateResourceMetricsConfiguration"] == {
        "cloudwatch:ResourceArn": ["ResourceArn"]}
    # A boolean member is typed as one, so it is read as a handler reads one; each key has the reference's types,
    # looked up letter case aside.
    assert document["memberTypes"]["ecs:RegisterTaskDefinition"] == {"containerDefinitions.*.privileged": "boolean"}
    assert document["keyTypes"]["ecs:cluster"] == ["ARN"]
    assert document["keyTypes"]["ec2-instance-connect:MaxTunnelDuration"] == ["Numeric"]
    assert set(document["memberTypes"]) == set(document["memberShapes"])
    # Each action is read in the protocol of the client whose model gives its members; OpenTunnel's WebSocket upgrade
    # has no model, and its handler reads its parameters itself.
    assert set(document["protocols"]) == set(document["members"]) - {
        "ec2-instance-connect:OpenTunnel", "airflow:AccessAirflowResource"}
    assert {document["protocols"][action] for action in ("cloudwatch:UpdateResourceMetricsConfiguration",
                                                         "eks:CreateCluster", "events:PutRule",
                                                         "lambda:CreateWebFunction", "redshift:GetClusterCredentials",
                                                         "route53:ChangeResourceRecordSets", "sts:AssumeRole")} == {
        "smithy-rpc-v2-cbor", "rest-json", "json", "query", "rest-xml"}
    assert document["protocols"]["cloudformation:CreateStack"] == "query"


@pytest.mark.parametrize("changed", [
    "src/main/resources/aws/request-condition-keys.json",
    "tools/aws/regen_request_condition_keys.py",
    "tools/aws/test_regen_request_condition_keys.py",
    "tools/aws/regen_dynamodb_condition_keys.py",
    "tools/aws/regen_iam_tag_on_create.py",
    "tools/aws/sources/eventbridge-condition-keys.json",
    "tools/aws/fetch_eventbridge_conditions.py",
    "tools/aws/test_fetch_eventbridge_conditions.py",
    "tools/aws/sources/eks-condition-keys.json",
    "tools/aws/fetch_eks_conditions.py",
    "tools/aws/test_fetch_eks_conditions.py",
    "tools/aws/sources/route53-condition-keys.json",
    "tools/aws/fetch_route53_conditions.py",
    "tools/aws/test_fetch_route53_conditions.py",
    "tools/aws/sources/sts-source-identity.json",
    "tools/aws/fetch_sts_source_identity.py",
    "tools/aws/test_fetch_sts_source_identity.py",
    "tools/aws/sources/sts-condition-keys.json",
    "tools/aws/fetch_sts_conditions.py",
    "tools/aws/test_fetch_sts_conditions.py",
    "tools/aws/sources/lambda-condition-keys.json",
    "tools/aws/fetch_lambda_conditions.py",
    "tools/aws/test_fetch_lambda_conditions.py",
    "tools/aws/sources/apigateway-condition-keys.json",
    "tools/aws/fetch_apigateway_conditions.py",
    "tools/aws/test_fetch_apigateway_conditions.py",
    "tools/aws/sources/ec2-instance-connect-tunnel-parameters.json",
    "tools/aws/fetch_eic_tunnel_parameters.py",
    "tools/aws/test_fetch_eic_tunnel_parameters.py",
    "tools/aws/sources/mwaa-airflow-access.json",
    "tools/aws/fetch_mwaa_airflow_access.py",
    "tools/aws/test_fetch_mwaa_airflow_access.py",
    "tools/aws/sources/bedrock-guardrail-condition-keys.json",
    "tools/aws/fetch_bedrock_guardrail_conditions.py",
    "tools/aws/test_fetch_bedrock_guardrail_conditions.py",
    # The tables whose namespaces are read by name, and whose keys are left to them, and the one giving the action an
    # operation a vendored page names is authorized as.
    "src/main/resources/aws/iam-request-resources.json",
    "src/main/resources/aws/iam-condition-keys.json",
    "src/main/resources/aws/dynamodb-condition-keys.json",
    "src/main/resources/aws/iam-authorized-actions.json",
    "tools/aws/regen_iam_passed_roles.py",
    "tools/aws/regen_partitions.py",
    "tools/aws/regen_query_services.py",
    "",
])
def test_aggregate_gate_checks_the_table_and_its_imports(tmp_path, changed):
    result = run_aggregate_gate(tmp_path, changed, fail=True)
    assert "checked:request-condition-keys-verify" in result.stdout
    assert result.returncode != 0
    assert "the request condition key table" in result.stdout


@pytest.mark.parametrize("changed", [
    "docs/services/lambda-web-functions.md",
    "docs/services/redshift.md",
    "src/main/resources/aws/s3control-tag-condition-keys.json",
    "src/main/resources/aws/request-condition-keys.json.bak",
])
def test_aggregate_gate_does_not_check_unrelated_data(tmp_path, changed):
    result = run_aggregate_gate(tmp_path, changed, fail=True)
    assert "checked:request-condition-keys-verify" not in result.stdout
    assert result.returncode == 0


def test_aggregate_gate_accepts_a_successful_check(tmp_path):
    result = run_aggregate_gate(tmp_path, "src/main/resources/aws/request-condition-keys.json", fail=False)
    assert "checked:request-condition-keys-verify" in result.stdout
    assert result.returncode == 0


def run_aggregate_gate(tmp_path, changed, fail):
    recursive_make = tmp_path / "check-gate"
    recursive_make.write_text(
        '#!/bin/sh\nprintf "checked:%s\\n" "$2"\n'
        + ('[ "$2" != request-condition-keys-verify ]\n' if fail else 'exit 0\n'))
    recursive_make.chmod(0o700)
    return subprocess.run(
        ["make", "--no-print-directory", "iam-data-verify", "CHANGED=" + changed,
         "MAKE=" + str(recursive_make)],
        cwd=OUTPUT.parents[4], capture_output=True, text=True, check=False)


def test_eks_cluster_request_members_and_create_only_bootstrap_key():
    document = json.loads(OUTPUT.read_text())
    create = document["members"]["eks:CreateCluster"]
    # Each key named as its one request member, at any depth.
    assert create == {
        "eks:authenticationMode": ["accessConfig.authenticationMode"],
        "eks:bootstrapClusterCreatorAdminPermissions": ["accessConfig.bootstrapClusterCreatorAdminPermissions"],
        "eks:bootstrapSelfManagedAddons": ["bootstrapSelfManagedAddons"],
        "eks:controlPlaneEgressMode": ["resourcesVpcConfig.controlPlaneEgressMode"],
        "eks:deletionProtection": ["deletionProtection"],
        "eks:endpointPrivateAccess": ["resourcesVpcConfig.endpointPrivateAccess"],
        "eks:endpointPublicAccess": ["resourcesVpcConfig.endpointPublicAccess"],
        "eks:supportType": ["upgradePolicy.supportType"],
        # Whether the request has the control plane configuration of the key's name, read from the request's own
        # members (`*()`), true where it has it.
        "eks:kubeApiServerConfig": ["*()"],
        "eks:kubeControllerManagerConfig": ["*()"],
        "eks:kubeSchedulerConfig": ["*()"],
    }
    assert document["memberNames"]["eks:kubeSchedulerConfig"] == ["kubeSchedulerConfig"]
    assert document["memberValues"]["eks:CreateCluster"]["eks:kubeApiServerConfig"] == {"kubeApiServerConfig": "true"}
    assert document["keyTypes"]["eks:kubeControllerManagerConfig"] == ["Bool"]
    assert document["members"]["eks:UpdateClusterConfig"] == {
        key: paths for key, paths in create.items()
        if key not in ("eks:bootstrapClusterCreatorAdminPermissions", "eks:bootstrapSelfManagedAddons")
    }
    assert "eks:DescribeCluster" not in document["actions"]


def test_assume_role_reads_its_session_name_external_id_source_identity_and_transitive_tag_keys():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["sts:AssumeRole"] == {
        "sts:ExternalId": ["ExternalId"], "sts:RoleSessionName": ["RoleSessionName"],
        "sts:SourceIdentity": ["SourceIdentity"], "sts:TransitiveTagKeys": ["TransitiveTagKeys.member.*"]}
    assert document["memberTypes"]["sts:AssumeRole"]["TransitiveTagKeys.member.*"] == "string"
    # CloudFormation's ResourceTypes, a list in a Query form as well.
    for action in ("cloudformation:CreateStack", "cloudformation:UpdateStack", "cloudformation:CreateChangeSet"):
        assert document["members"][action]["cloudformation:ResourceTypes"] == ["ResourceTypes.member.*"], action
    # The federated operations take the reference's keys, but botocore marks both served without credentials, so no
    # identity-based policy is checked with their requests' members, and neither is read by name: only the source
    # identity page's key stays listed for them.
    assert document["actions"]["sts:AssumeRoleWithSAML"] == ["sts:SourceIdentity"]
    assert document["actions"]["sts:AssumeRoleWithWebIdentity"] == ["sts:SourceIdentity"]
    assert "sts:AssumeRoleWithSAML" not in document["members"]
    assert "sts:AssumeRoleWithWebIdentity" not in document["members"]
    assert "sts:GetCallerIdentity" not in document["actions"]


def test_a_web_identity_token_reads_its_audiences_each_scope_and_the_subject_mode_it_gets():
    document = json.loads(OUTPUT.read_text())
    token = "sts:GetWebIdentityToken"
    assert document["members"][token] == {
        "sts:DurationSeconds": ["DurationSeconds"], "sts:IdentityTokenAudience": ["Audience.*"],
        "sts:IdentityTokenScope": ["Scope"], "sts:SigningAlgorithm": ["SigningAlgorithm"],
        "sts:SubjectMode": ["SubjectMode"], "sts:TokenType": ["TokenType"]}
    assert document["memberSeparators"][token] == {"Scope": " "}
    # "If you omit the SubjectMode parameter, AWS STS sets the sts:SubjectMode condition key to AWSIdentity", on "every
    # GetWebIdentityToken request except a request that sets the TokenType parameter to JWT_SVID".
    assert document["memberDefaults"][token] == {"sts:SubjectMode": "AWSIdentity"}
    assert document["defaultExceptions"] == {token: {"sts:SubjectMode": {"TokenType": "JWT_SVID"}}}
    assert document["members"]["sts:AssumeRoot"] == {"sts:TaskPolicyArn": ["TaskPolicyArn.arn"]}


def test_an_exception_to_a_default_that_the_request_cannot_give_is_refused():
    model = {"operations": {"GetWebIdentityToken": {"input": {"shape": "Request"}}}, "shapes": {
        "Request": {"type": "structure", "members": {"TokenType": {"shape": "Kind"}, "Scope": {"shape": "Text"}}},
        "Kind": {"type": "string", "enum": ["JWT", "JWT_SVID"]}, "Text": {"type": "string"}}}
    read = ("sts:GetWebIdentityToken", "sts:SubjectMode", model)
    assert m.default_exception(*read, {"member": "TokenType", "value": "JWT_SVID"}) == {"TokenType": "JWT_SVID"}
    for unless in ({"member": "TokenType", "value": "SVID"}, {"member": "Scope", "value": "JWT_SVID"},
                   {"member": "Kind", "value": "JWT_SVID"}):
        with pytest.raises(ValueError, match="which a request for sts:GetWebIdentityToken cannot give"):
            m.default_exception(*read, unless)


def test_account_conditions_match_the_operations_on_a_region_and_on_an_alternate_contact_only():
    document = json.loads(OUTPUT.read_text())
    regions = {"account:" + operation: {"account:TargetRegion": ["RegionName"]}
               for operation in ("EnableRegion", "DisableRegion", "GetRegionOptStatus")}
    contacts = {"account:" + operation: {"account:AlternateContactTypes": ["AlternateContactType"]}
                for operation in ("DeleteAlternateContact", "GetAlternateContact", "PutAlternateContact")}
    expected = regions | contacts | {
        "account:PutMpaConfiguration": {"account:MpaApprovalTeamArn": ["MpaApprovalTeamArn"]}}
    assert {action: keys for action, keys in document["actions"].items()
            if action.startswith("account:")} == {action: list(keys) for action, keys in expected.items()}
    assert {action: keys for action, keys in document["members"].items()
            if action.startswith("account:")} == expected
    assert "account:ListRegions" not in document["actions"]
    assert "account:ListRegions" not in document["members"]


def test_account_condition_members_regenerate_with_the_current_service_schema(monkeypatch):
    import regen_request_condition_keys as generator

    model = {"metadata": {"protocol": "rest-json", "apiVersion": "2021-02-01"},
             "operations": {operation: {"input": {"shape": "Input"}}
                            for operation in ("EnableRegion", "DisableRegion", "GetRegionOptStatus")},
             "shapes": {"Input": {"type": "structure", "members": {"RegionName": {"shape": "String"}}},
                        "String": {"type": "string"}}}
    actions = {"account:" + operation: ["account:TargetRegion"] for operation in model["operations"]}
    monkeypatch.setattr(generator, "SERVICES", {"account": generator.SERVICES["account"]})
    monkeypatch.setattr(generator, "PARAMETER_SOURCES", {})
    monkeypatch.setattr(generator, "MEASURED_UPLOAD_KEYS", {})
    monkeypatch.setattr(generator, "resolve_botocore_data", lambda _: (None, "fixture"))
    monkeypatch.setattr(generator, "_model", lambda data, client: model)
    sections, provenance = generator._members(actions, None)
    assert provenance == "fixture"
    assert sections["members"] == {action: {"account:TargetRegion": ["RegionName"]} for action in actions}
    assert sections["memberShapes"] == {action: {"RegionName": "String"} for action in actions}
    assert sections["memberTypes"] == {action: {"RegionName": "string"} for action in actions}
    assert sections["protocols"] == {action: "rest-json" for action in actions}
    assert sections["omittedPlaces"] == {}


def test_account_condition_member_cannot_silently_drift_to_a_different_field():
    model = {"metadata": {"protocol": "rest-json"},
             "operations": {"EnableRegion": {"input": {"shape": "Input"}}},
             "shapes": {"Input": {"members": {"OtherRegion": {"shape": "String"}}},
                        "String": {"type": "string"}}}
    with pytest.raises(ValueError, match="account:TargetRegion from RegionName, which its request does not have"):
        request_members("account", model, {"account:EnableRegion": ["account:TargetRegion"]})


EVENTS = {"metadata": {"protocol": "json"}, "operations": {
    "PutRule": {"input": {"shape": "PutRuleRequest"}}, "PutTargets": {"input": {"shape": "PutTargetsRequest"}},
    "PutEvents": {"input": {"shape": "PutEventsRequest"}}}, "shapes": {
    "PutRuleRequest": {"type": "structure", "members": {"Name": {"shape": "RuleName"},
                                                        "EventPattern": {"shape": "EventPattern"}}},
    "PutTargetsRequest": {"type": "structure", "members": {"Rule": {"shape": "RuleName"},
                                                           "Targets": {"shape": "TargetList"}}},
    "TargetList": {"type": "list", "member": {"shape": "Target"}},
    "Target": {"type": "structure", "members": {"Arn": {"shape": "TargetArn"},
                                                "DeadLetterConfig": {"shape": "DeadLetterConfig"}}},
    "DeadLetterConfig": {"type": "structure", "members": {"Arn": {"shape": "ResourceArn"}}},
    "PutEventsRequest": {"type": "structure", "members": {"Entries": {"shape": "Entries"}}},
    "Entries": {"type": "list", "member": {"shape": "Entry"}},
    "Entry": {"type": "structure", "members": {"Source": {"shape": "String"}}},
    "RuleName": {"type": "string"}, "EventPattern": {"type": "string"}, "TargetArn": {"type": "string"},
    "ResourceArn": {"type": "string"}, "String": {"type": "string"}}}


def test_a_vendored_key_is_read_from_its_member_in_each_operation_its_page_names():
    # EventBridge's user guide reads events:source from the field of PutRule's event pattern, a JSON document the
    # string member holds, from each of PutEvents' entries' Source, and events:TargetArn from each target's own ARN,
    # not its dead-letter queue's; CreateEventSource takes events:source too, which the pages do not describe, so it is
    # not read there.
    actions = {"events:PutRule": ["events:source"], "events:PutTargets": ["events:TargetArn"],
               "events:PutEvents": ["events:source"], "events:CreateEventSource": ["events:source"]}
    assert request_members("events", EVENTS, actions) == {
        "events:PutRule": {"events:source": ["EventPattern#source.*"]},
        "events:PutTargets": {"events:TargetArn": ["Targets.*.Arn"]},
        "events:PutEvents": {"events:source": ["Entries.*.Source"]}}
    assert member_shapes("events", EVENTS, actions)["events:PutRule"] == {"EventPattern#source.*": "EventPattern"}


def test_a_vendored_member_its_request_does_not_have_or_a_document_that_is_no_string_fails(monkeypatch):
    import regen_request_condition_keys as r
    entry = r.SERVICES["events"]
    monkeypatch.setitem(r.SERVICES, "events", {**entry, "request": {**entry["request"], "events:TargetArn":
                                                                    {"PutTargets": "Targets.*.Missing"}}})
    with pytest.raises(ValueError, match="Targets.*.Missing, which its request does not have"):
        request_members("events", EVENTS, {"events:PutTargets": ["events:TargetArn"]})
    monkeypatch.setitem(r.SERVICES, "events", {**entry, "request": {**entry["request"], "events:source":
                                                                    {"PutRule": "Targets#source.*"}}})
    with pytest.raises(ValueError, match="not a string"):
        request_members("events", {**EVENTS, "operations": {"PutRule": {"input": {"shape": "PutTargetsRequest"}}}},
                        {"events:PutRule": ["events:source"]})


def test_the_vendored_table_reads_eventbridge_rules_targets_and_published_events():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["events:PutRule"]["events:source"] == ["EventPattern#source.*"]
    assert document["members"]["events:PutRule"]["events:detail.service"] == ["EventPattern#detail.service.*"]
    assert document["members"]["events:PutTargets"] == {"events:TargetArn": ["Targets.*.Arn"]}
    # Each entry's source and detail type, as the guide supplies the keys on PutEvents.
    assert document["members"]["events:PutEvents"] == {"events:detail-type": ["Entries.*.DetailType"],
                                                       "events:source": ["Entries.*.Source"]}
    assert "events:CreateEventSource" not in document["members"]


EKS = {"metadata": {"protocol": "rest-json"}, "operations": {
    "CreateAccessEntry": {"input": {"shape": "Create"}}, "UpdateAccessEntry": {"input": {"shape": "Update"}},
    "AssociateAccessPolicy": {"input": {"shape": "Associate"}},
    "DisassociateAccessPolicy": {"input": {"shape": "Disassociate"}}}, "shapes": {
    "Create": {"type": "structure", "members": {"principalArn": {"shape": "String"},
                                                "kubernetesGroups": {"shape": "Groups"}}},
    "Update": {"type": "structure", "members": {"principalArn": {"shape": "String", "location": "uri"},
                                                "kubernetesGroups": {"shape": "Groups"}}},
    "Associate": {"type": "structure", "members": {"policyArn": {"shape": "String"},
                                                   "accessScope": {"shape": "Scope"}}},
    "Disassociate": {"type": "structure", "members": {"policyArn": {"shape": "String", "location": "uri"}}},
    "Scope": {"type": "structure", "members": {"type": {"shape": "String"}, "namespaces": {"shape": "Groups"}}},
    "Groups": {"type": "list", "member": {"shape": "String"}}, "String": {"type": "string"}}}


def test_a_vendored_key_is_read_where_the_request_carries_its_member_in_the_body():
    # The Service Authorization Reference gives EKS's access entry keys as what the requests carry: a list's values
    # are read each, a member in the URI's path from its label, and a structure, which the page does not say which
    # value of holds the key, is not read.
    actions = {"eks:CreateAccessEntry": ["eks:kubernetesGroups", "eks:principalArn"],
               "eks:AssociateAccessPolicy": ["eks:accessScope", "eks:namespaces", "eks:policyArn"],
               "eks:DisassociateAccessPolicy": ["eks:accessScope", "eks:namespaces", "eks:policyArn"]}
    assert request_members("eks", EKS, actions) == {
        "eks:CreateAccessEntry": {"eks:kubernetesGroups": ["kubernetesGroups.*"], "eks:principalArn": ["principalArn"]},
        "eks:AssociateAccessPolicy": {"eks:namespaces": ["accessScope.namespaces.*"], "eks:policyArn": ["policyArn"]},
        "eks:DisassociateAccessPolicy": {"eks:policyArn": ["/policyArn"]}}


def eks_entry_model(type_documentation: str) -> dict:
    """EKS's model, its CreateAccessEntry carrying the access entry's type, documented as given, and the Kubernetes
    username, as botocore documents it."""
    model = json.loads(json.dumps(EKS))
    model["shapes"]["Create"]["members"].update({
        "type": {"shape": "String", "documentation": type_documentation},
        "username": {"shape": "String", "documentation": "<p>The username to authenticate to Kubernetes with.</p>"}})
    return model


def test_a_member_a_page_names_in_words_is_read_where_botocore_documents_it_as_the_words_say():
    # The Service Authorization Reference gives eks:accessEntryType as "the access entry type" and eks:username as "the
    # Kubernetes username" present in the access entry requests: the member the last word names, which botocore
    # documents as "The type of the new access entry" and "The username to authenticate to Kubernetes with".
    actions = {"eks:CreateAccessEntry": ["eks:accessEntryType", "eks:username"]}
    assert request_members("eks", eks_entry_model("<p>The type of the new access entry.</p>"), actions) == {
        "eks:CreateAccessEntry": {"eks:accessEntryType": ["type"], "eks:username": ["username"]}}
    # A member of the name botocore documents as something else is not the one the page names.
    with pytest.raises(ValueError, match="as the access entry type, but botocore documents eks:CreateAccessEntry's "
                                         "type as no access entry's"):
        request_members("eks", eks_entry_model("<p>The type of the cluster.</p>"), actions)
    # Words naming a member no request taking the key has name none.
    model = eks_entry_model("<p>The type of the new access entry.</p>")
    del model["shapes"]["Create"]["members"]["type"]
    with pytest.raises(ValueError, match="after 'access entry', which no request of an action taking "
                                         "eks:accessEntryType has"):
        request_members("eks", model, actions)


BEDROCK = {"metadata": {"protocol": "rest-json"}, "operations": {
    "InvokeModel": {"input": {"shape": "Invoke"}}, "Converse": {"input": {"shape": "Converse"}},
    "StartAsyncInvoke": {"input": {"shape": "StartAsync"}}}, "shapes": {
    "Invoke": {"type": "structure", "members": {
        "guardrailIdentifier": {"shape": "String", "location": "header",
                                "locationName": "X-Amzn-Bedrock-GuardrailIdentifier"},
        "guardrailVersion": {"shape": "String", "location": "header",
                             "locationName": "X-Amzn-Bedrock-GuardrailVersion"},
        "serviceTier": {"shape": "String", "location": "header", "locationName": "X-Amzn-Bedrock-Service-Tier"},
        "body": {"shape": "Blob"}}, "payload": "body"},
    "Converse": {"type": "structure", "members": {"guardrailConfig": {"shape": "Config"},
                                                  "serviceTier": {"shape": "ServiceTier"}}},
    "Config": {"type": "structure", "members": {"guardrailIdentifier": {"shape": "String"},
                                                "guardrailVersion": {"shape": "String"}}},
    "ServiceTier": {"type": "structure", "members": {"type": {"shape": "String"}}},
    "StartAsync": {"type": "structure", "members": {"modelId": {"shape": "String"}}},
    "Blob": {"type": "blob"}, "String": {"type": "string"}}}


def test_a_vendored_key_of_a_versioned_member_is_its_format_leaving_out_the_unversioned(monkeypatch):
    # The Bedrock pages give bedrock:GuardrailIdentifier as the guardrail's ARN, followed by ':' and its version for a
    # numeric one, and alone for DRAFT: read from InvokeModel's headers, and from Converse's guardrailConfig, which
    # AWS authorizes as bedrock:InvokeModel, under Converse's own name.
    import regen_request_condition_keys as r
    service = {"model": "bedrock-runtime", "request": {"bedrock:GuardrailIdentifier": {
                   operation: "{guardrailIdentifier}:{guardrailVersion}" for operation in ("InvokeModel", "Converse")}},
               "stored": (), "operations": {"bedrock:GuardrailIdentifier": frozenset({"InvokeModel", "Converse"})},
               "omitted": {"bedrock:GuardrailIdentifier": {"guardrailVersion": ["DRAFT"]}},
               "vendored": frozenset({"bedrock:GuardrailIdentifier"})}
    monkeypatch.setitem(r.SERVICES, "bedrock", service)
    monkeypatch.setattr(r, "authorized_as", lambda: {"bedrock": {"Converse": "bedrock:InvokeModel"}})
    actions = {"bedrock:InvokeModel": ["bedrock:GuardrailIdentifier"]}
    actions.update(r.operation_entries(actions, {}, lambda namespace: {"bedrock-runtime": BEDROCK}))
    assert actions["bedrock:Converse"] == ["bedrock:GuardrailIdentifier"]
    assert request_members("bedrock", BEDROCK, actions) == {
        "bedrock:InvokeModel": {"bedrock:GuardrailIdentifier": [
            "{^X-Amzn-Bedrock-GuardrailIdentifier}:{^X-Amzn-Bedrock-GuardrailVersion}"]},
        "bedrock:Converse": {"bedrock:GuardrailIdentifier": [
            "{guardrailConfig.guardrailIdentifier}:{guardrailConfig.guardrailVersion}"]}}
    assert r.omitted_places("bedrock", BEDROCK, actions) == {
        "bedrock:InvokeModel": {"^X-Amzn-Bedrock-GuardrailVersion": ["DRAFT"]},
        "bedrock:Converse": {"guardrailConfig.guardrailVersion": ["DRAFT"]}}
    # An operation authorized under its own name, or under an action not taking the key, gets no entry of its own.
    monkeypatch.setattr(r, "authorized_as", lambda: {"bedrock": {"Converse": "bedrock:ApplyGuardrail"}})
    assert r.operation_entries({"bedrock:InvokeModel": ["bedrock:GuardrailIdentifier"]}, {},
                               lambda namespace: {"bedrock-runtime": BEDROCK}) == {}


def test_an_operation_authorized_under_another_action_takes_the_keys_its_own_request_names(monkeypatch):
    # Converse, authorized as bedrock:InvokeModel, carries the tier InvokeModel sends as its X-Amzn-Bedrock-Service-
    # Tier header in its serviceTier, a structure of one type; StartAsyncInvoke, authorized the same, carries none, so
    # its own entry takes no key and InvokeModel's header is not read for it.
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "SERVICES", {})
    monkeypatch.setattr(r, "authorized_as", lambda: {"bedrock": {"Converse": "bedrock:InvokeModel",
                                                                 "StartAsyncInvoke": "bedrock:InvokeModel"}})
    actions = {"bedrock:InvokeModel": ["bedrock:ServiceTier"]}
    entries = r.operation_entries(actions, {"bedrock:servicetier": ["String"]},
                                  lambda namespace: {"bedrock-runtime": BEDROCK})
    assert entries == {"bedrock:Converse": ["bedrock:ServiceTier"], "bedrock:StartAsyncInvoke": []}
    models = {"bedrock-runtime": BEDROCK}
    assert named_carried(BEDROCK, "Invoke", named_member("bedrock:InvokeModel", "bedrock:ServiceTier", models)[1])[0] \
        == "^X-Amzn-Bedrock-Service-Tier"
    assert named_carried(BEDROCK, "Converse", named_member("bedrock:Converse", "bedrock:ServiceTier", models)[1])[0] \
        == "serviceTier.type"
    assert named_member("bedrock:StartAsyncInvoke", "bedrock:ServiceTier", models) is None


def test_an_operation_a_vendored_page_names_that_no_action_reads_is_reported(monkeypatch):
    # A page misspelling an operation, or naming one AWS renamed, would leave its key unread there without a word.
    import regen_request_condition_keys as r
    actions = {"bedrock:InvokeModel": ["bedrock:GuardrailIdentifier"],
               "bedrock:Converse": ["bedrock:GuardrailIdentifier"]}
    service = {**r.SERVICES["bedrock"], "operations": {"bedrock:GuardrailIdentifier": frozenset({"InvokeModel",
                                                                                                  "Converse"})}}
    monkeypatch.setattr(r, "SERVICES", {"bedrock": service})
    assert r.unread_operations(actions) == []
    service["operations"] = {"bedrock:GuardrailIdentifier": frozenset({"InvokeModel", "Convers"})}
    assert r.unread_operations(actions) == ["bedrock:GuardrailIdentifier on bedrock:Convers"]


def test_the_vendored_page_reads_a_versioned_member_as_its_format():
    import regen_request_condition_keys as r
    service = r.SERVICES["bedrock"]
    assert set(service["request"]["bedrock:GuardrailIdentifier"].values()) == {
        "{guardrailIdentifier}:{guardrailVersion}"}
    assert service["omitted"]["bedrock:GuardrailIdentifier"] == {"guardrailVersion": ["DRAFT"]}
    assert service["operations"]["bedrock:GuardrailIdentifier"] == {
        "Converse", "ConverseStream", "InvokeModel", "InvokeModelWithResponseStream"}


def test_a_page_naming_a_key_the_reference_lists_by_a_variable_gives_it_to_the_operation_it_names(monkeypatch):
    key = "thing:Path/${Path}"
    monkeypatch.setitem(r.SERVICES, "thing", {
        **r.NO_SERVICE, "request": {"thing:Path/A.B": {"Update": "A.B"}, "thing:Path/C": {"Other": "C"}},
        "operations": {"thing:Path/A.B": frozenset({"Update"}), "thing:Path/C": frozenset({"Other"})},
        "vendored": frozenset({"thing:Path/A.B", "thing:Path/C"})})
    reference = {"Actions": [{"Name": "Update", "ActionConditionKeys": [key]}, {"Name": "Other"}],
                 "ConditionKeys": [{"Name": key, "Types": ["String"]}]}
    # Other's request has the field, but the reference gives the action no such key.
    assert r.action_keys("thing", reference) == {"thing:Update": ["thing:Path/A.B"]}


def test_the_vendored_table_reads_each_field_a_security_hub_request_gives():
    document = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert document["members"]["securityhub:BatchImportFindings"] == {
        "securityhub:TargetAccount": ["Findings.*.AwsAccountId"]}
    updated = document["members"]["securityhub:BatchUpdateFindings"]
    assert updated["securityhub:ASFFSyntaxPath/Workflow.Status"] == ["Workflow.Status"]
    assert updated["securityhub:ASFFSyntaxPath/UserDefinedFields"] == ["UserDefinedFields.*"]
    # A parent-level field has no key: "include one or more specific ASFF fields [...] rather than a parent-level field".
    assert not {"Workflow", "Severity", "Note", "RelatedFindings"} & {key.split("/")[1] for key in updated}
    assert document["keyTypes"]["securityhub:ASFFSyntaxPath/Workflow.Status"] == ["String"]


def test_the_vendored_table_reads_bedrock_guardrails_and_sagemaker_target_models():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["bedrock:InvokeModel"]["bedrock:GuardrailIdentifier"] == [
        "{^X-Amzn-Bedrock-GuardrailIdentifier}:{^X-Amzn-Bedrock-GuardrailVersion}"]
    assert document["members"]["bedrock:Converse"]["bedrock:GuardrailIdentifier"] == [
        "{guardrailConfig.guardrailIdentifier}:{guardrailConfig.guardrailVersion}"]
    assert document["omittedPlaces"]["bedrock:ConverseStream"] == {"guardrailConfig.guardrailVersion": ["DRAFT"]}
    assert document["members"]["sagemaker:InvokeEndpoint"] == {
        "sagemaker:TargetModel": ["^X-Amzn-SageMaker-Target-Model"]}


INLINE_AGENT = {"metadata": {"protocol": "rest-json"},
                "operations": {"InvokeInlineAgent": {"input": {"shape": "Input"}}},
                "shapes": {"Input": {"members": {"agentName": {"shape": "Name"},
                                                 "collaborators": {"shape": "Collaborators"}}},
                           "Collaborators": {"type": "list", "member": {"shape": "Collaborator"}},
                           "Collaborator": {"type": "structure", "members": {"agentName": {"shape": "Name"}}},
                           "Name": {"type": "string"}}}


def test_a_vendored_member_given_by_its_path_is_read_at_that_path_alone(monkeypatch):
    # InvokeInlineAgent's page gives the agent's name as its request's own agentName; each collaborator it names
    # carries an agentName too, which a member given by its name alone would also read.
    import regen_request_condition_keys as r
    actions = {"bedrock:InvokeInlineAgent": ["bedrock:InlineAgentName"]}
    assert request_members("bedrock", INLINE_AGENT, actions) == {
        "bedrock:InvokeInlineAgent": {"bedrock:InlineAgentName": ["agentName"]}}
    monkeypatch.setitem(r.SERVICES, "bedrock", {**r.SERVICES["bedrock"], "paths": frozenset()})
    assert request_members("bedrock", INLINE_AGENT, actions) == {
        "bedrock:InvokeInlineAgent": {"bedrock:InlineAgentName": ["agentName", "collaborators.*.agentName"]}}


def test_a_vendored_path_its_request_does_not_have_fails(monkeypatch):
    import regen_request_condition_keys as r
    service = r.SERVICES["bedrock"]
    monkeypatch.setitem(r.SERVICES, "bedrock", {
        **service, "request": {**service["request"], "bedrock:InlineAgentName": {"InvokeInlineAgent": "name"}},
        "paths": service["paths"] | {("bedrock:InlineAgentName", "name")}})
    with pytest.raises(ValueError, match="from name, which its request does not have"):
        request_members("bedrock", INLINE_AGENT, {"bedrock:InvokeInlineAgent": ["bedrock:InlineAgentName"]})


def test_the_bedrock_pages_give_their_keys_by_path_in_their_own_clients_models():
    import regen_request_condition_keys as r
    service = r.SERVICES["bedrock"]
    assert {key: service["models"][key] for key in ("bedrock:DataRetentionMode", "bedrock:TrustedAccessProgramOptIn",
                                                    "bedrock:InlineAgentName", "bedrock:GuardrailIdentifier")} == {
        "bedrock:DataRetentionMode": "bedrock", "bedrock:TrustedAccessProgramOptIn": "bedrock",
        "bedrock:InlineAgentName": "bedrock-agent-runtime", "bedrock:GuardrailIdentifier": "bedrock-runtime"}
    assert service["request"]["bedrock:DataRetentionMode"] == {
        "CreateProject": "dataRetention.mode", "PutAccountDataRetention": "mode", "UpdateProject": "dataRetention.mode"}
    assert {("bedrock:InlineAgentName", "agentName"), ("bedrock:DataRetentionMode", "mode"),
            ("bedrock:TrustedAccessProgramOptIn", "optIn")} <= service["paths"]


def test_the_vendored_table_reads_bedrock_retention_modes_opt_ins_and_inline_agent_names():
    members = json.loads(OUTPUT.read_text())["members"]
    assert members["bedrock:PutAccountDataRetention"] == {"bedrock:DataRetentionMode": ["mode"]}
    for operation in ("CreateProject", "UpdateProject"):
        assert members[f"bedrock:{operation}"] == {"bedrock:DataRetentionMode": ["dataRetention.mode"]}
    for scope in ("Account", "Organization", "Project"):
        assert members[f"bedrock:PutTrustedAccessProgram{scope}Enrollment"] == {
            "bedrock:TrustedAccessProgramOptIn": ["optIn"]}
    assert members["bedrock:InvokeInlineAgent"] == {"bedrock:InlineAgentName": ["agentName"]}


def test_a_vendored_key_on_a_resource_type_alone_is_not_read_from_the_request():
    # eks:kubernetesGroups is the access entry's own on UpdateAccessEntry, which takes it from its resource type
    # alone, not what the update asks for.
    reference = {"Name": "eks", "Resources": [{"Name": "access-entry", "ConditionKeys": ["eks:kubernetesGroups"]}],
                 "Actions": [{"Name": "UpdateAccessEntry", "Resources": [{"Name": "access-entry"}]},
                             {"Name": "CreateAccessEntry", "ActionConditionKeys": ["eks:kubernetesGroups"],
                              "Resources": [{"Name": "cluster"}]}]}
    assert action_keys("eks", reference) == {"eks:CreateAccessEntry": ["eks:kubernetesGroups"]}


def test_a_vendored_key_on_a_resource_type_is_read_from_the_request_of_an_operation_its_page_names():
    # SES's guide gives CreateIngressPoint the type it selects, a key the reference lists on the ingress point alone;
    # UpdateIngressPoint, which the guide does not name for it, does not read it from its request.
    reference = {"Name": "ses", "Resources": [{"Name": "mailmanager-ingress-point",
                                               "ConditionKeys": ["ses:MailManagerIngressPointType"]}],
                 "Actions": [{"Name": "CreateIngressPoint", "Resources": [{"Name": "mailmanager-ingress-point"}]},
                             {"Name": "UpdateIngressPoint", "Resources": [{"Name": "mailmanager-ingress-point"}]}]}
    assert action_keys("ses", reference) == {"ses:CreateIngressPoint": ["ses:MailManagerIngressPointType"]}


def test_the_vendored_table_reads_ses_mail_manager_ingress_points():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["ses:CreateIngressPoint"] == {
        "ses:MailManagerIngressPointType": ["Type"], "ses:MailManagerRuleSetArn": ["RuleSetId"],
        "ses:MailManagerTrafficPolicyArn": ["TrafficPolicyId"]}
    assert document["members"]["ses:UpdateIngressPoint"] == {
        "ses:MailManagerRuleSetArn": ["RuleSetId"], "ses:MailManagerTrafficPolicyArn": ["TrafficPolicyId"]}


def test_the_vendored_table_reads_the_endpoint_a_v2_send_uses():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["ses:SendEmail"]["ses:MultiRegionEndpointId"] == ["EndpointId"]
    assert document["members"]["ses:SendBulkEmail"]["ses:MultiRegionEndpointId"] == ["EndpointId"]
    assert document["memberApis"]["ses:SendEmail"]["EndpointId"] == ["rest-json/2019-09-27"]


def test_the_vendored_table_reads_eks_access_entries_and_policies():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["eks:CreateAccessEntry"] == {
        "eks:accessEntryType": ["type"], "eks:kubernetesGroups": ["kubernetesGroups.*"],
        "eks:principalArn": ["principalArn"], "eks:username": ["username"]}
    assert document["members"]["eks:AssociateAccessPolicy"] == {
        "eks:namespaces": ["accessScope.namespaces.*"], "eks:policyArn": ["policyArn"]}
    assert document["members"]["eks:DisassociateAccessPolicy"] == {"eks:policyArn": ["/policyArn"]}
    assert "eks:UpdateAccessEntry" not in document["actions"]


S3TABLES = {"metadata": {"protocol": "rest-json"}, "operations": {
    "RenameTable": {"input": {"shape": "Rename"}}, "GetTable": {"input": {"shape": "Get"}}}, "shapes": {
    "Rename": {"type": "structure", "members": {
        "namespace": {"shape": "String", "location": "uri", "locationName": "namespace"},
        "name": {"shape": "String", "location": "uri", "locationName": "name"},
        "newName": {"shape": "String"}}},
    "Get": {"type": "structure", "members": {
        "name": {"shape": "String", "location": "querystring", "locationName": "name"}}},
    "String": {"type": "string"}}}


def test_a_vendored_key_of_a_namespace_granted_path_members_is_read_from_the_label_or_query_carrying_it():
    # The Service Authorization Reference gives s3tables:tableName as the name of the tables, which RenameTable
    # carries in its path and GetTable in its query; GetTableData, a permission of no request of its own, which the
    # reference lists the key on, carries none.
    actions = {"s3tables:RenameTable": ["s3tables:tableName"], "s3tables:GetTable": ["s3tables:tableName"],
               "s3tables:GetTableData": ["s3tables:tableName"]}
    assert request_members("s3tables", S3TABLES, actions) == {
        "s3tables:RenameTable": {"s3tables:tableName": ["/name"]},
        "s3tables:GetTable": {"s3tables:tableName": ["?name"]}}


@pytest.mark.parametrize("changed", [
    # An operation a vendored page names for the key.
    {"operations": {"s3tables:tableName": frozenset({"GetTableData"})}},
    # A key read otherwise than from a vendored page.
    {"vendored": frozenset()},
])
def test_an_operation_taking_a_key_has_to_be_botocore_s_unless_a_page_names_its_member_for_every_one(monkeypatch,
                                                                                                    changed):
    import regen_request_condition_keys as r
    monkeypatch.setitem(r.SERVICES, "s3tables", {**r.SERVICES["s3tables"], **changed})
    with pytest.raises(ValueError, match="botocore has no request for it"):
        request_members("s3tables", S3TABLES, {"s3tables:GetTableData": ["s3tables:tableName"]})


def test_the_vendored_table_reads_s3tables_namespaces_and_table_names():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["s3tables:RenameTable"] == {"s3tables:namespace": ["/namespace"],
                                                          "s3tables:tableName": ["/name"]}
    assert document["members"]["s3tables:GetTable"] == {"s3tables:namespace": ["?namespace"],
                                                       "s3tables:tableName": ["?name"]}
    assert document["members"]["s3tables:CreateTable"]["s3tables:namespace"] == ["/namespace"]
    assert "s3tables:GetTableData" not in document["members"]


ROUTE53 = {"metadata": {"protocol": "rest-xml"}, "operations": {
    "AssociateVPCWithHostedZone": {"input": {"shape": "Associate"}},
    "ListHostedZonesByVPC": {"input": {"shape": "ByVpc"}}}, "shapes": {
    "Associate": {"type": "structure", "members": {"HostedZoneId": {"shape": "String", "location": "uri"},
                                                   "VPC": {"shape": "VPC"}}},
    "VPC": {"type": "structure", "members": {"VPCRegion": {"shape": "String"}, "VPCId": {"shape": "String"}}},
    "ByVpc": {"type": "structure", "members": {
        "VPCId": {"shape": "String", "location": "querystring", "locationName": "vpcid"},
        "VPCRegion": {"shape": "String", "location": "querystring", "locationName": "vpcregion"}}},
    "String": {"type": "string"}}}


def test_a_vendored_format_composes_the_members_each_request_carries():
    # Route 53's developer guide gives route53:VPCs "in the format of VPCId=<vpc-id>,VPCRegion=<region>": each member's
    # place holds where the request carries it, in an XML body or in the query string.
    actions = {"route53:AssociateVPCWithHostedZone": ["route53:VPCs"], "route53:ListHostedZonesByVPC": ["route53:VPCs"]}
    assert request_members("route53", ROUTE53, actions) == {
        "route53:AssociateVPCWithHostedZone": {"route53:VPCs": ["VPCId={VPC.VPCId},VPCRegion={VPC.VPCRegion}"]},
        "route53:ListHostedZonesByVPC": {"route53:VPCs": ["VPCId={?vpcid},VPCRegion={?vpcregion}"]}}
    assert member_shapes("route53", ROUTE53, actions) == {}


def test_the_vendored_table_reads_route53_vpcs():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["route53:CreateHostedZone"] == {
        "route53:VPCs": ["VPCId={VPC.VPCId},VPCRegion={VPC.VPCRegion}"]}
    assert document["members"]["route53:ListHostedZonesByVPC"] == {
        "route53:VPCs": ["VPCId={?vpcid},VPCRegion={?vpcregion}"]}


def test_a_table_giving_a_key_no_types_is_refused():
    document = json.loads(OUTPUT.read_text())
    del document["keyTypes"]["ecs:cluster"]
    assert validate(document) == ["keyTypes gives no types for ecs:cluster"]


def path_model(protocol: str = "json") -> dict:
    """A request of CreateThing holding a structure, a map of strings and a list of structures each with an
    identifier."""
    return {"metadata": {"protocol": protocol}, "operations": {"CreateThing": {"input": {"shape": "Input"}}},
            "shapes": {"Input": {"type": "structure", "members": {
                "Settings": {"shape": "Settings"}, "Context": {"shape": "Context"}, "Sources": {"shape": "Sources"}}},
                "Settings": {"type": "structure", "members": {"Mode": {"shape": "String"},
                                                              "Names": {"shape": "Names"}}},
                "Context": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}},
                "Sources": {"type": "list", "member": {"shape": "Source"}},
                "Source": {"type": "structure", "members": {"sourceIdentifier": {"shape": "String"},
                                                            "location": {"shape": "String"},
                                                            "insecure": {"shape": "Boolean"}}},
                "Names": {"type": "list", "member": {"shape": "String"}},
                "String": {"type": "string"}, "Boolean": {"type": "boolean"}}}


def test_a_key_naming_a_path_is_read_from_the_top_of_the_request_where_its_namespace_is_granted(monkeypatch):
    import regen_request_condition_keys as r
    model = path_model()
    assert named_member("svc:CreateThing", "svc:Settings.Mode", {"svc": model}) is None
    monkeypatch.setattr(r, "PATH_KEY_NAMESPACES", ("svc",))
    assert named_member("svc:CreateThing", "svc:settings.mode", {"svc": model}) == ("svc", "Settings.Mode")
    # A list on the way is stepped into, and one where the path ends is read value by value.
    assert named_member("svc:CreateThing", "svc:Sources.location", {"svc": model}) == ("svc", "Sources.*.location")
    assert named_member("svc:CreateThing", "svc:Settings.Names", {"svc": model}) == ("svc", "Settings.Names")
    assert named_carried(model, "Input", "Settings.Names") == ("Settings.Names.*", "String")
    # Each step is a member of the one before, from the top: no step is skipped.
    assert named_member("svc:CreateThing", "svc:Mode.Other", {"svc": model}) is None
    assert named_member("svc:CreateThing", "svc:Input.Settings.Mode", {"svc": model}) is None


def test_a_variable_is_filled_from_each_entry_of_a_map_or_element_of_a_list(monkeypatch):
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "PATH_KEY_NAMESPACES", ("svc",))
    model = path_model()
    assert named_member("svc:CreateThing", "svc:Context:${ContextKey}", {"svc": model}) == ("svc", "Context.*()")
    assert named_member("svc:CreateThing", "svc:Sources/${sourceIdentifier}.location", {"svc": model}) == (
        "svc", "Sources.*(sourceIdentifier).location")
    assert named_carried(model, "Input", "Sources.*(sourceIdentifier).location") == (
        "Sources.*(sourceIdentifier).location", "String")
    assert named_carried(model, "Input", "Context.*()") == ("Context.*()", "String")
    # A list whose elements have no member of the variable's name, or a structure, fills none.
    assert named_member("svc:CreateThing", "svc:Sources/${id}.location", {"svc": model}) is None
    assert named_member("svc:CreateThing", "svc:Settings/${id}.Mode", {"svc": model}) is None
    # A variable is read in a JSON or CBOR body alone; a path without one in any body.
    assert named_member("svc:CreateThing", "svc:Context:${ContextKey}", {"svc": path_model("smithy-rpc-v2-cbor")}) \
        == ("svc", "Context.*()")
    assert named_member("svc:CreateThing", "svc:Context:${ContextKey}", {"svc": path_model("rest-xml")}) is None
    assert named_member("svc:CreateThing", "svc:Settings.Mode", {"svc": path_model("rest-xml")}) == (
        "svc", "Settings.Mode")


def test_a_key_holding_a_variable_is_named_by_its_request_where_its_namespace_is_granted():
    keys = ["sagemaker:CustomerMetadataProperties/${MetadataKey}", "sagemaker:ModelApprovalStatus",
            "sagemaker:RequestTag/${TagKey}"]
    assert named_candidates("sagemaker", {"Name": "CreateModelPackage", "ActionConditionKeys": keys}) == [
        "sagemaker:CustomerMetadataProperties/${MetadataKey}", "sagemaker:ModelApprovalStatus"]
    # What fetch_codebuild_conditions.py reads is not named again.
    keys = ["codebuild:scopeConfiguration.scope", "codebuild:secondarySources/${sourceIdentifier}.location"]
    assert named_candidates("codebuild", {"Name": "CreateProject", "ActionConditionKeys": keys[1:]}) == []
    assert named_candidates("codebuild", {"Name": "CreateWebhook", "ActionConditionKeys": keys[:1]}) == keys[:1]
    assert named_candidates("events", {"Name": "PutRawEvents", "ActionConditionKeys": [
        "events:Metadata/${MetadataKey}"]}) == []


def test_a_key_typed_as_a_boolean_is_read_only_from_a_boolean_member(monkeypatch):
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "PATH_KEY_NAMESPACES", ("svc",))
    keys = {"svc:Settings.Mode": ["Bool"], "svc:Sources/${sourceIdentifier}.insecure": ["Bool"],
            "svc:Sources/${sourceIdentifier}.location": ["String"]}
    reference = {"Name": "svc", "Resources": [],
                 "Actions": [{"Name": "CreateThing", "ActionConditionKeys": list(keys)}],
                 "ConditionKeys": [{"Name": key, "Types": types} for key, types in keys.items()]}
    assert action_keys("svc", reference, {"svc": path_model()}) == {"svc:CreateThing": [
        "svc:Sources/${sourceIdentifier}.insecure", "svc:Sources/${sourceIdentifier}.location"]}


def test_the_vendored_table_reads_codebuild_paths_and_kms_encryption_context_pairs():
    document = json.loads(OUTPUT.read_text())
    project = document["members"]["codebuild:CreateProject"]
    assert project["codebuild:vpcConfig.vpcId"] == ["vpcConfig.vpcId"]
    assert project["codebuild:secondarySources/${sourceIdentifier}.location"] == [
        "secondarySources.*(sourceIdentifier).location"]
    assert document["memberTypes"]["codebuild:CreateProject"][
        "secondarySources.*(sourceIdentifier).insecureSsl"] == "boolean"
    # CodeBuild types its buildspec keys as booleans, of a string member: "It doesn't evaluate the content of the
    # buildspec."
    assert {key: paths for key, paths in project.items() if "buildspec" in key} == {
        "codebuild:secondarySources.buildspec": ["secondarySources.*.buildspec.given()"],
        "codebuild:secondarySources/${sourceIdentifier}.buildspec": [
            "secondarySources.*(sourceIdentifier).buildspec.given()"],
        "codebuild:source.buildspec": ["source.buildspec.given()"]}
    assert document["members"]["kms:Decrypt"]["kms:EncryptionContext:${EncryptionContextKey}"] == [
        "EncryptionContext.*()"]
    assert document["members"]["sagemaker:CreateModelPackage"][
        "sagemaker:CustomerMetadataProperties/${MetadataKey}"] == ["CustomerMetadataProperties.*()"]


def test_a_table_reading_a_key_typed_as_a_boolean_from_another_member_is_refused():
    document = json.loads(OUTPUT.read_text())
    document["keyTypes"]["codebuild:vpcConfig.vpcId"] = ["Bool"]
    assert validate(document) == ["a key typed as a boolean is read from a member that holds none, nor takes a "
                                  "boolean for its value: "
                                  "codebuild:CreateFleet codebuild:vpcConfig.vpcId, "
                                  "codebuild:CreateProject codebuild:vpcConfig.vpcId, "
                                  "codebuild:UpdateFleet codebuild:vpcConfig.vpcId, "
                                  "codebuild:UpdateProject codebuild:vpcConfig.vpcId"]


def test_sdk_input_members_retain_xml_lists_without_wire_element_names():
    assert input_members("route53", xml_model(), ROUTE53_ACTIONS) == {
        "route53:ChangeResourceRecordSets": {
            "ChangeBatch.Changes.Change.Action": "ChangeBatch.Changes.*.Action",
            "ChangeBatch.Changes.Change.ResourceRecordSet.Name": "ChangeBatch.Changes.*.ResourceRecordSet.Name",
            "ChangeBatch.Changes.Change.ResourceRecordSet.Type": "ChangeBatch.Changes.*.ResourceRecordSet.Type"}}


def test_sdk_input_members_keep_the_model_name_of_a_path_parameter():
    assert input_members("eks", EKS, {"eks:DisassociateAccessPolicy": ["eks:policyArn"]}) == {
        "eks:DisassociateAccessPolicy": {"/policyArn": "policyArn"}}


def test_sdk_input_members_keep_the_model_names_of_compound_query_values():
    model = {"metadata": {"protocol": "rest-xml"},
             "operations": {"ListHostedZonesByVPC": {"input": {"shape": "Input"}}},
             "shapes": {"Input": {"members": {
                 "VPCId": {"shape": "String", "location": "querystring", "locationName": "vpcid"},
                 "VPCRegion": {"shape": "String", "location": "querystring", "locationName": "vpcregion"}}},
                 "String": {"type": "string"}}}
    assert input_members("route53", model, {"route53:ListHostedZonesByVPC": ["route53:VPCs"]}) == {
        "route53:ListHostedZonesByVPC": {"?vpcid": "VPCId", "?vpcregion": "VPCRegion"}}


def test_sdk_input_members_keep_header_names_apart_from_model_members():
    actions = {"bedrock:InvokeModel": ["bedrock:GuardrailIdentifier"],
               "bedrock:Converse": ["bedrock:GuardrailIdentifier"]}
    assert input_members("bedrock", BEDROCK, actions) == {"bedrock:InvokeModel": {
        "^X-Amzn-Bedrock-GuardrailIdentifier": "guardrailIdentifier",
        "^X-Amzn-Bedrock-GuardrailVersion": "guardrailVersion"}}


def test_the_generated_input_table_also_maps_generically_discovered_headers():
    document = json.loads(OUTPUT.read_text())
    assert document["inputMembers"]["bedrock:InvokeModel"] == {
        "^X-Amzn-Bedrock-GuardrailIdentifier": "guardrailIdentifier",
        "^X-Amzn-Bedrock-GuardrailVersion": "guardrailVersion",
        "^X-Amzn-Bedrock-Service-Tier": "serviceTier"}


def test_a_table_giving_a_member_no_sdk_input_path_is_refused():
    document = json.loads(OUTPUT.read_text())
    document["inputMembers"]["s3:PutObject"]["^x-amz-acl"] = ""
    assert validate(document) == ["inputMembers is not a map of wire names to SDK input paths"]


def test_a_key_typed_as_a_boolean_may_take_a_boolean_the_table_gives_for_a_member_holding_none():
    document = json.loads(OUTPUT.read_text())
    assert validate(document) == []
    exported = document["memberValues"]["payment-cryptography:ExportKey"]
    exported["payment-cryptography:ExportDukptInitialKey"] = {"ExportDukptInitialKey": "yes"}
    assert validate(document) == ["a key typed as a boolean is read from a member that holds none, nor takes a "
                                  "boolean for its value: payment-cryptography:ExportKey "
                                  "payment-cryptography:ExportDukptInitialKey"]


@pytest.mark.parametrize("malformed, key", [
    ([], "eks:CreateCluster eks:kubeApiServerConfig"),
    ({"payment-cryptography:ExportKey": None}, "payment-cryptography:ExportDukptInitialKey"),
    ({"payment-cryptography:ExportKey": {"payment-cryptography:ExportDukptInitialKey": None}},
     "payment-cryptography:ExportDukptInitialKey")])
def test_a_table_whose_member_values_are_malformed_is_refused_not_crashed_on(malformed, key):
    document = json.loads(OUTPUT.read_text())
    # A malformed table, or one malformed for one action, the other actions' mappings kept.
    document["memberValues"] = malformed if isinstance(malformed, list) else {**document["memberValues"], **malformed}
    problems = validate(document)
    assert "memberValues is not the value each key read from a member takes for a value of it" in problems
    # The key read through the malformed mapping is checked by its member's type, which holds no boolean.
    assert any(problem.startswith("a key typed as a boolean is read from a member that holds none")
               and key in problem for problem in problems)


def test_a_page_s_names_may_give_the_key_a_value_where_the_request_has_one_of_them(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    page = tmp_path / "keys.json"
    entry = {"key": "payment-cryptography:ExportDukptInitialKey", "names": ["ExportDukptInitialKey"],
             "given": "ExportDukptInitialKey", "value": "true", "operations": ["ExportKey"]}
    page.write_text(json.dumps({"keys": [entry]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "payment-cryptography", [{"model": "payment-cryptography",
                                                                       "source": page}])
    service = r.vendored_service("payment-cryptography")
    assert service["names"] == {"payment-cryptography:ExportDukptInitialKey": ["ExportDukptInitialKey"]}
    assert service["values"] == {"payment-cryptography:ExportDukptInitialKey": {"given": "ExportDukptInitialKey",
                                                                               "value": "true"}}
    page.write_text(json.dumps({"keys": [{**entry, "given": "KeyCheckValueAlgorithm"}]}))
    with pytest.raises(ValueError, match="KeyCheckValueAlgorithm, which is not one of the names"):
        r.vendored_service("payment-cryptography")


def test_the_names_a_request_holds_itself_are_read_from_its_own_members():
    import regen_request_condition_keys as r
    model = {"operations": {"CreateCluster": {"input": {"shape": "Create"}},
                            "ExportKey": {"input": {"shape": "Export"}}},
             "metadata": {"protocol": "rest-json"},
             "shapes": {"Create": {"type": "structure", "members": {"name": {"shape": "String"},
                                                                    "kubeApiServerConfig": {"shape": "Config"}}},
                        "Export": {"type": "structure", "members": {"ExportAttributes": {"shape": "Attributes"}}},
                        "Attributes": {"type": "structure", "members": {"ExportDukptInitialKey": {"shape": "Config"}}},
                        "Config": {"type": "structure", "members": {}}, "String": {"type": "string"}}}
    # EKS's CreateCluster holds the kubeApiServerConfig eks:kubeApiServerConfig is whether it has, read at the top.
    assert r.names_member("eks:CreateCluster", model, ["kubeApiServerConfig"]) == ""
    # Payment Cryptography's ExportKey holds ExportDukptInitialKey in its ExportAttributes.
    assert r.names_member("payment-cryptography:ExportKey", model, ["ExportDukptInitialKey"]) == "ExportAttributes"
    with pytest.raises(ValueError, match="has 0 members holding kubeSchedulerConfig, not one"):
        r.names_member("eks:CreateCluster", model, ["kubeSchedulerConfig"])


def test_a_key_a_page_gives_as_an_aws_cli_flag_is_read_from_the_member_the_cli_spells_as_it(monkeypatch):
    import regen_request_condition_keys as r
    model = {"operations": {"RunTask": {"input": {"shape": "Run"}}, "StopTask": {"input": {"shape": "Stop"}}},
             "metadata": {"protocol": "json"},
             "shapes": {"Run": {"type": "structure", "members": {"enableExecuteCommand": {"shape": "Boolean"},
                                                                 "overrides": {"shape": "Overrides"}}},
                        "Overrides": {"type": "structure", "members": {"enableExecuteCommand": {"shape": "Boolean"}}},
                        "Stop": {"type": "structure", "members": {"task": {"shape": "String"}}},
                        "Boolean": {"type": "boolean"}, "String": {"type": "string"}}}
    # The AWS CLI takes the request's top level as flags, spelled with hyphens: a member deeper down is none.
    assert r._flagged(model, "Run", "enable-execute-command") == ["enableExecuteCommand"]
    assert r._flagged(model, "Stop", "enable-execute-command") == []
    service = {**r.NO_SERVICE, "request": {"ecs:enable-execute-command": {"RunTask": "--enable-execute-command"}},
               "operations": {"ecs:enable-execute-command": frozenset({"RunTask"})}}
    monkeypatch.setitem(r.SERVICES, "ecs", service)
    assert r.request_members("ecs", model, {"ecs:RunTask": ["ecs:enable-execute-command"]}) == {
        "ecs:RunTask": {"ecs:enable-execute-command": ["enableExecuteCommand"]}}
    # A request the page names the flag on but botocore gives no member of that spelling is refused.
    service["request"]["ecs:enable-execute-command"]["StopTask"] = "--enable-execute-command"
    service["operations"]["ecs:enable-execute-command"] = frozenset({"RunTask", "StopTask"})
    with pytest.raises(ValueError, match="StopTask takes ecs:enable-execute-command but its request has no "
                                         "--enable-execute-command member"):
        r.request_members("ecs", model, {"ecs:StopTask": ["ecs:enable-execute-command"]})


def test_the_vendored_table_reads_the_ecs_keys_whose_members_its_sources_name():
    import regen_request_condition_keys as r
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    members, defaults = table["members"], table["memberDefaults"]
    for action in ("RunTask", "StartTask", "CreateService", "UpdateService"):
        assert members[f"ecs:{action}"]["ecs:enable-execute-command"] == ["enableExecuteCommand"]
    # A request leaving the flag out has ECS Exec off where botocore's member is not boxed, and keeps the service's
    # value on an UpdateService, whose member is.
    for action in ("RunTask", "StartTask", "CreateService"):
        assert defaults[f"ecs:{action}"] == {"ecs:enable-execute-command": "false"}
    assert "ecs:UpdateService" not in defaults
    for action in ("CreateService", "UpdateService", "CreateDaemon", "UpdateDaemon"):
        assert members[f"ecs:{action}"]["ecs:enable-ecs-managed-tags"] == ["enableECSManagedTags"]
    for action in ("CreateCluster", "UpdateCluster"):
        assert members[f"ecs:{action}"]["ecs:fargate-ephemeral-storage-kms-key"] == [
            "configuration.managedStorageConfiguration.fargateEphemeralStorageKmsKeyId"]
    # The ECS Exec page names no daemon command, whose member the key's own spelling gives, with no value for a request
    # leaving it out, and a gateway's request has no enableECSManagedTags.
    assert members["ecs:CreateDaemon"]["ecs:enable-execute-command"] == ["enableExecuteCommand"]
    assert "ecs:CreateDaemon" not in defaults
    assert "ecs:enable-ecs-managed-tags" not in members.get("ecs:CreateGateway", {})


FORMULAS = [{"member": "KeyCreationDate", "used": False, "created": "on or after", "than": "TrackingStartDate"},
            {"member": "TrackingStartDate", "used": False, "created": "before", "than": "TrackingStartDate"},
            {"member": "KeyLastUsage.Timestamp", "used": True}]
TRACKED = {"operations": ["Decrypt", "ReEncrypt"], "twoKeys": {"ReEncrypt": "Recorded for both keys."}}


def usage_model() -> dict:
    """A model in botocore's shape of a record of a key's last usage, and two operations whose use it records."""
    def output(*members):
        return {"type": "structure", "members": {member: {"shape": "KeyIdType"} for member in members}}
    return {"metadata": {"protocol": "json"}, "operations": {
        "GetKeyLastUsage": {"input": {"shape": "UsageRequest"}, "output": {"shape": "UsageResponse"}},
        "Decrypt": {"input": {"shape": "UsageRequest"}, "output": {"shape": "DecryptResponse"}},
        "ReEncrypt": {"input": {"shape": "UsageRequest"}, "output": {"shape": "ReEncryptResponse"}}},
        "shapes": {
            "UsageRequest": {"type": "structure", "required": ["KeyId"], "members": {"KeyId": {"shape": "KeyIdType"}}},
            "UsageResponse": {"type": "structure", "members": {
                "KeyId": {"shape": "KeyIdType"}, "KeyLastUsage": {"shape": "UsageData"},
                "TrackingStartDate": {"shape": "DateType", "documentation": "<p>The date tracking began.</p>"},
                "KeyCreationDate": {"shape": "DateType",
                                    "documentation": "<p>The date and time when the KMS key was created.</p>"}}},
            "UsageData": {"type": "structure", "members": {
                "Operation": {"shape": "Tracked"},
                "Timestamp": {"shape": "DateType", "documentation": "<p>When the key was last used. Absent if the "
                                                                    "key has not been used since KMS began tracking."
                                                                    "</p>"}}},
            "Tracked": {"type": "string", "enum": ["Decrypt", "ReEncrypt"]},
            "DecryptResponse": output("KeyId"), "ReEncryptResponse": output("SourceKeyId", "KeyId"),
            "KeyIdType": {"type": "string"}, "DateType": {"type": "timestamp"}}}


def test_a_key_of_the_time_since_a_date_reads_the_one_record_of_every_member_its_formulas_name():
    import regen_request_condition_keys as r
    assert r.elapsed_record("kms:TrailingDaysWithoutKeyUsage", FORMULAS, TRACKED, usage_model()) == {
        "record": "GetKeyLastUsage", "created": "KeyCreationDate",
        # Each operation the usage page tracks records the keys its output names, ReEncrypt both of its own.
        "recordedBy": {"Decrypt": ["KeyId"], "ReEncrypt": ["KeyId", "SourceKeyId"]}}


def test_a_record_botocore_does_not_document_as_the_usage_page_tracks_it_is_refused():
    import regen_request_condition_keys as r
    key = "kms:TrailingDaysWithoutKeyUsage"
    with pytest.raises(ValueError, match="not one for a resource used"):
        r.elapsed_record(key, FORMULAS[:2], TRACKED, usage_model())
    model = usage_model()
    model["operations"]["DescribeUsage"] = model["operations"]["GetKeyLastUsage"]
    with pytest.raises(ValueError, match="2 operations give"):
        r.elapsed_record(key, FORMULAS, TRACKED, model)
    model = usage_model()
    model["shapes"]["UsageData"]["members"]["Timestamp"]["documentation"] = "<p>When the key was last used.</p>"
    with pytest.raises(ValueError, match="absent while the resource is unused"):
        r.elapsed_record(key, FORMULAS, TRACKED, model)
    model = usage_model()
    del model["shapes"]["UsageResponse"]["members"]["KeyCreationDate"]["documentation"]
    with pytest.raises(ValueError, match="0 members as when the resource was created"):
        r.elapsed_record(key, FORMULAS, TRACKED, model)
    with pytest.raises(ValueError, match="no enumeration of the operations"):
        r.elapsed_record(key, FORMULAS, {**TRACKED, "operations": ["Decrypt"]}, usage_model())
    model = usage_model()
    model["shapes"]["ReEncryptResponse"]["members"].pop("SourceKeyId")
    with pytest.raises(ValueError, match="ReEncrypt's output names 1 keys"):
        r.elapsed_record(key, FORMULAS, TRACKED, model)


def test_the_vendored_table_reads_the_trailing_days_without_key_usage_from_the_last_usage_record():
    elapsed = json.loads(OUTPUT.read_text())["elapsedKeys"]["kms:TrailingDaysWithoutKeyUsage"]
    assert elapsed["actions"] == ["kms:DisableKey", "kms:ScheduleKeyDeletion"]
    assert (elapsed["unit"], elapsed["rounding"], elapsed["record"], elapsed["created"]) == (
        "day", "down", "GetKeyLastUsage", "KeyCreationDate")
    assert sorted((formula["used"], formula.get("created"), formula["member"]) for formula in elapsed["formulas"]) == [
        (False, "before", "TrackingStartDate"), (False, "on or after", "KeyCreationDate"),
        (True, None, "KeyLastUsage.Timestamp")]
    assert len(elapsed["recordedBy"]) == 14
    assert elapsed["recordedBy"]["ReEncrypt"] == ["KeyId", "SourceKeyId"]
    assert {operation: keys for operation, keys in elapsed["recordedBy"].items() if keys != ["KeyId"]} == {
        "ReEncrypt": ["KeyId", "SourceKeyId"]}


def arn_key_table(tmp_path, operations, formats=None):
    table = tmp_path / "iam-request-resources.json"
    table.write_text(json.dumps({"arnFormats": {"svc": {
        "cluster": "arn:${Partition}:svc:${Region}:${Account}:cluster/${ClusterName}",
        "service": "arn:${Partition}:svc:${Region}:${Account}:service/${ClusterName}/${ServiceName}",
        "task-definition": "arn:${Partition}:svc:${Region}:${Account}:task-definition/${Family}:${Revision}",
        "template": "arn:${Partition}:svc:${Region}:${Account}:template/${TemplateId}",
        **(formats or {})}}, "operations": operations}))
    return table


SERVICE_ARN = "arn:${Partition}:svc:${Region}:${Account}:service/${ClusterName}/${ServiceName}"
SERVICE = {"type": "service", "fill": {"ClusterName": "cluster", "ServiceName": "service"},
           "arnOf": {"cluster": "cluster"}, "defaults": {"cluster": "cluster"}, "apis": ["json/2014-11-13"]}


def test_an_arn_key_takes_the_resource_whose_arn_ends_in_what_its_member_fills(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(tmp_path, {
        "svc:UpdateService": {"resources": [{**SERVICE, "made": True}]},
        "svc:ListTasks": {"resources": [{**SERVICE, "unless": {"service": [None]}}]},
        "svc:Validate": {"resources": [{**SERVICE, "action": "svc:Validate"},
                                       {**SERVICE, "action": "svc:Put", "arnOf": {}}]},
        "svc:RunTask": {"resources": [{"type": "task-definition", "fill": {}, "find": ["taskDefinition"]}]}}))
    members = {"svc:UpdateService": {"svc:cluster": ["cluster"], "svc:service": ["service"],
                                     "svc:name": ["service"]},
               "svc:ListTasks": {"svc:cluster": ["cluster"]},
               "svc:Validate": {"svc:service": ["service"]},
               "svc:RunTask": {"svc:cluster": ["cluster"], "svc:taskDefinition": ["taskDefinition"]},
               "svc:ListTaskSets": {"svc:service": ["service"]}}
    key_types = {"svc:cluster": ["ARN"], "svc:service": ["ARN"], "svc:name": ["String"],
                 "svc:taskDefinition": ["ArrayOfARN"]}
    cluster = {"type": "cluster", "fill": {"ClusterName": "cluster"}}
    service = {"type": "service", "fill": {"ClusterName": "cluster", "ServiceName": "service"},
               "arnOf": {"cluster": "cluster"}, "defaults": {"cluster": "cluster"}}
    # The service's own type for its name, the cluster's for the cluster it is in, whatever else the resource says of
    # when it is checked or for another part; RunTask, whose resources fill nothing from its cluster, the type every
    # one filling ClusterName from cluster gives; none for a key of another type, a member filling no variable at all,
    # or ListTaskSets' service, whose type the namespace's resources fill another variable of too.
    assert r.arn_key_resources(members, key_types) == {
        "svc:ListTasks": {"svc:cluster": cluster},
        "svc:RunTask": {"svc:cluster": cluster},
        "svc:UpdateService": {"svc:cluster": cluster, "svc:service": service},
        "svc:Validate": {"svc:service": service}}


def test_an_arn_key_named_for_a_type_the_table_finds_by_a_member_is_the_resource_its_service_finds_by_it(
        monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(tmp_path, {
        "svc:UpdateService": {"resources": [{**SERVICE, "made": True}]},
        "svc:RunTask": {"resources": [{"type": "task-definition", "fill": {}, "find": ["taskDefinition"]}]}}))
    members = {"svc:UpdateService": {"svc:cluster": ["cluster"], "svc:task-definition": ["taskDefinition"]},
               "svc:CreateTemplate": {"svc:template": ["source"]}}
    key_types = {"svc:cluster": ["ARN"], "svc:task-definition": ["ARN"], "svc:template": ["ARN"]}
    cluster = {"type": "cluster", "fill": {"ClusterName": "cluster"}}
    # A task definition's ARN has a family and a revision, which one member cannot fill, and the table finds it by the
    # member RunTask gives, so UpdateService's key takes it as its service finds it by that member; a template, which
    # the table finds by no member and the key's is not named for, is left no resource.
    assert r.arn_key_resources(members, key_types) == {
        "svc:UpdateService": {"svc:cluster": cluster,
                              "svc:task-definition": {"namespace": "svc", "type": "task-definition"}}}


def test_an_arn_key_named_for_a_type_its_member_is_named_for_too_is_the_resource_of_that_name(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(tmp_path, {"svc:RunTask": {"resources": []}}, {
        "capacity-provider": "arn:${Partition}:svc:${Region}:${Account}:capacity-provider/${CapacityProviderName}",
        "pool": "arn:${Partition}:svc:${Region}:${Account}:pool/${ClusterName}/${PoolName}"}))
    member = "capacityProviderStrategy.*.capacityProvider"
    members = {"svc:RunTask": {"svc:capacity-provider": [member], "svc:pool": ["pool"]},
               "svc:StartTask": {"svc:capacity-provider": ["provider"]}}
    # A pool's ARN has a cluster too, which its member does not give, and StartTask's member is not named for the type.
    assert r.arn_key_resources(members, {"svc:capacity-provider": ["ArrayOfARN"], "svc:pool": ["ARN"]}) == {
        "svc:RunTask": {"svc:capacity-provider": {"type": "capacity-provider",
                                                  "fill": {"CapacityProviderName":
                                                           "capacityProviderStrategy[].capacityProvider"}}}}


def test_an_arn_key_whose_member_names_two_resources_or_one_read_otherwise_is_refused(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    members = {"svc:UpdateService": {"svc:service": ["service"]}}
    key_types = {"svc:service": ["ARN"]}
    monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(tmp_path, {"svc:UpdateService": {"resources": [
        SERVICE, {**SERVICE, "arnOf": {}}]}}))
    with pytest.raises(ValueError, match="names svc:service's resource from service as each of"):
        r.arn_key_resources(members, key_types)
    monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(tmp_path, {"svc:UpdateService": {"resources": [
        {**SERVICE, "account": "owner"}]}}))
    with pytest.raises(ValueError, match=r"giving \['account'\], which no key's resource reads"):
        r.arn_key_resources(members, key_types)
    # An action's own resource naming the service with its cluster unfilled is refused, not left to the namespace.
    monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(tmp_path, {"svc:UpdateService": {"resources": [
        {"type": "service", "fill": {"ServiceName": "service"}}]}}))
    with pytest.raises(ValueError, match=r"only in \['service'\], none of whose ARN ends in what it fills"):
        r.arn_key_resources(members, key_types)


def test_a_vendored_page_gives_an_arn_key_the_resource_its_actions_own_resources_do_not(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    template = "arn:${Partition}:svc:${Region}:${Account}:template/${TemplateId}"
    monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(tmp_path, {
        "svc:UpdateService": {"resources": [SERVICE]}}))
    members = {"svc:StartJobRun": {"svc:TemplateArn": ["templateId"]}}
    key_types = {"svc:TemplateArn": ["ARN"], "svc:cluster": ["ARN"]}

    def paged(page):
        monkeypatch.setitem(r.SERVICES, "svc", {**r.NO_SERVICE, "resources": page})

    # The page's type, its one variable filled by the member, where the action's own resources read nothing from it.
    paged({"svc:TemplateArn": {"type": "template", "arn": template}})
    assert r.arn_key_resources(members, key_types) == {
        "svc:StartJobRun": {"svc:TemplateArn": {"type": "template", "fill": {"TemplateId": "templateId"}}}}
    # A page's ARN the table gives otherwise, or of a type of two variables the action's resources fill neither of, is
    # refused.
    paged({"svc:TemplateArn": {"type": "template", "arn": template.replace("template/", "templates/")}})
    with pytest.raises(ValueError, match="which the request resources table gives as"):
        r.arn_key_resources(members, key_types)
    paged({"svc:TemplateArn": {"type": "service", "arn": SERVICE_ARN}})
    with pytest.raises(ValueError, match="unfilled, not the one variable templateId fills"):
        r.arn_key_resources(members, key_types)
    # So is a page naming another resource than the action's own resources do.
    paged({"svc:cluster": {"type": "template", "arn": template}})
    with pytest.raises(ValueError, match="and a vendored page as"):
        r.arn_key_resources({"svc:UpdateService": {"svc:cluster": ["cluster"]}}, key_types)


def test_a_vendored_page_s_type_of_two_variables_takes_the_one_the_action_s_resources_fill_as_they_do(monkeypatch,
                                                                                                      tmp_path):
    import regen_request_condition_keys as r
    cluster = {"type": "cluster", "fill": {"ClusterName": "cluster"}, "arnOf": {"cluster": "cluster"},
               "defaults": {"cluster": "cluster"}, "apis": ["json/2014-11-13"]}
    monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(tmp_path, {
        "svc:RunTask": {"resources": [cluster]},
        "svc:TwoClusters": {"resources": [cluster, {**cluster, "fill": {"ClusterName": "other"}}]}}))
    key_types = {"svc:FromService": ["ARN"]}
    monkeypatch.setitem(r.SERVICES, "svc", {**r.NO_SERVICE, "resources": {
        "svc:FromService": {"type": "service", "arn": SERVICE_ARN}}})

    # The member fills the variable the action's own resources leave, the other filled from the member they fill it
    # from, with its arnOf and defaults (Elastic Beanstalk's FromApplicationVersion, a version in the request's
    # application).
    assert r.arn_key_resources({"svc:RunTask": {"svc:FromService": ["serviceName"]}}, key_types) == {
        "svc:RunTask": {"svc:FromService": {"type": "service",
                                            "fill": {"ClusterName": "cluster", "ServiceName": "serviceName"},
                                            "arnOf": {"cluster": "cluster"}, "defaults": {"cluster": "cluster"}}}}
    # A variable they fill from two members, or from the key's own member, is refused.
    with pytest.raises(ValueError, match="not from one member other than serviceName"):
        r.arn_key_resources({"svc:TwoClusters": {"svc:FromService": ["serviceName"]}}, key_types)
    with pytest.raises(ValueError, match="not from one member other than cluster"):
        r.arn_key_resources({"svc:RunTask": {"svc:FromService": ["cluster"]}}, key_types)


def test_a_vendored_page_gives_an_arn_key_the_type_of_another_service_that_finds_what_it_names(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    namespace = "arn:${Partition}:other:${Region}:${Account}:namespace/${NamespaceId}"
    table = arn_key_table(tmp_path, {"svc:UpdateService": {"resources": [SERVICE]}})
    formats = json.loads(table.read_text())
    formats["arnFormats"]["other"] = {"namespace": namespace}
    table.write_text(json.dumps(formats))
    monkeypatch.setattr(r, "REQUEST_RESOURCES", table)
    members = {"svc:ListServicesByNamespace": {"svc:namespace": ["namespace"]},
               "svc:CreateService": {"svc:namespace": ["serviceConnectConfiguration.namespace"]}}
    key_types = {"svc:namespace": ["ARN"], "svc:cluster": ["ARN"]}

    def paged(page):
        monkeypatch.setitem(r.SERVICES, "svc", {**r.NO_SERVICE, "resources": page})

    # The other service's type, with nothing filled from the member, which gives the resource as that service finds it.
    paged({"svc:namespace": {"type": "namespace", "arn": namespace, "namespace": "other"}})
    found = {"namespace": "other", "type": "namespace"}
    assert r.arn_key_resources(members, key_types) == {
        "svc:CreateService": {"svc:namespace": found}, "svc:ListServicesByNamespace": {"svc:namespace": found}}
    # A page's ARN the other service's table gives otherwise, or none of, is refused.
    paged({"svc:namespace": {"type": "namespace", "arn": namespace.replace("namespace/", "namespaces/"),
                             "namespace": "other"}})
    with pytest.raises(ValueError, match="which the request resources table gives as"):
        r.arn_key_resources(members, key_types)
    paged({"svc:namespace": {"type": "namespace", "arn": namespace, "namespace": "unknown"}})
    with pytest.raises(ValueError, match="gives as None"):
        r.arn_key_resources(members, key_types)
    # So is a member the action's own resources fill a variable from.
    paged({"svc:cluster": {"type": "namespace", "arn": namespace, "namespace": "other"}})
    with pytest.raises(ValueError, match="in its own resources, and a vendored page as other's namespace"):
        r.arn_key_resources({"svc:UpdateService": {"svc:cluster": ["cluster"]}}, key_types)


def test_a_vendored_page_gives_a_formatted_arn_key_the_type_whose_id_its_first_place_holds(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    template = "arn:${Partition}:svc:${Region}:${Account}:template/${TemplateId}"
    monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(tmp_path, {
        "svc:UpdateService": {"resources": [SERVICE]}}))
    members = {"svc:Invoke": {"svc:TemplateIdentifier": ["{config.templateIdentifier}:{config.templateVersion}"]},
               "svc:InvokeModel": {"svc:TemplateIdentifier": ["{^X-Template}:{^X-Template-Version}"]}}
    key_types = {"svc:TemplateIdentifier": ["ARN"]}

    def paged(page):
        monkeypatch.setitem(r.SERVICES, "svc", {**r.NO_SERVICE, "resources": page})

    # The page's type, in the format's first place, a body's member or a header, the resolver renders the ID it holds.
    paged({"svc:TemplateIdentifier": {"type": "template", "arn": template}})
    assert r.arn_key_resources(members, key_types) == {
        "svc:Invoke": {"svc:TemplateIdentifier": {"type": "template", "place": "config.templateIdentifier"}},
        "svc:InvokeModel": {"svc:TemplateIdentifier": {"type": "template", "place": "^X-Template"}}}
    # A page's ARN the table gives otherwise, or of a type of two variables, is refused.
    paged({"svc:TemplateIdentifier": {"type": "template", "arn": template.replace("template/", "templates/")}})
    with pytest.raises(ValueError, match="which the request resources table gives as"):
        r.arn_key_resources(members, key_types)
    paged({"svc:TemplateIdentifier": {"type": "service", "arn": SERVICE_ARN}})
    with pytest.raises(ValueError, match="not that ARN of one variable"):
        r.arn_key_resources(members, key_types)
    # So is a place the action's own resources fill a variable from.
    paged({"svc:cluster": {"type": "template", "arn": template}})
    with pytest.raises(ValueError, match="names svc:cluster's resource from cluster in its own resources"):
        r.arn_key_resources({"svc:UpdateService": {"svc:cluster": ["{cluster}:{version}"]}},
                            {"svc:cluster": ["ARN"]})


def test_a_vendored_page_giving_another_services_type_reads_the_member_botocore_names_as_the_key():
    import regen_request_condition_keys as r
    # The page names no member: the key is read from the one botocore names as it is, as any other key.
    ecs = r.vendored_service("ecs")
    assert ecs["resources"] == {"ecs:namespace": {
        "type": "namespace", "arn": "arn:${Partition}:servicediscovery:${Region}:${Account}:namespace/${NamespaceId}",
        "namespace": "servicediscovery"}}
    assert "ecs:namespace" not in ecs["request"]
    s3 = r.vendored_service("s3")
    assert s3["resources"] == {"s3:x-amz-server-side-encryption-aws-kms-key-id": {
        "type": "key", "arn": "arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}", "namespace": "kms"}}
    assert "s3:x-amz-server-side-encryption-aws-kms-key-id" not in s3["request"]


def test_a_vendored_page_giving_another_services_type_and_a_path_reads_the_member_there():
    import regen_request_condition_keys as r
    # Secrets Manager's KmsKeyArn names no member: the page gives the path of the one holding the key's ID or ARN.
    service = r.vendored_service("secretsmanager")
    assert service["resources"] == {"secretsmanager:KmsKeyArn": {
        "type": "key", "arn": "arn:${Partition}:kms:${Region}:${Account}:key/${KeyId}", "namespace": "kms"}}
    named = {"CreateSecret": "KmsKeyId", "UpdateSecret": "KmsKeyId"}
    assert service["request"] == {
        "secretsmanager:KmsKeyArn": named, "secretsmanager:KmsKeyId": named, "secretsmanager:AddReplicaRegions": {
            "CreateSecret": "AddReplicaRegions.*.Region", "ReplicateSecretToRegions": "AddReplicaRegions.*.Region"}}
    # A key of whether the request has a member is read from no member's value.
    assert service["present"] == {"secretsmanager:ModifyRotationRules": {
        "member": "RotationRules", "operations": {"RotateSecret"}}}
    assert r.page_reads("secretsmanager", "secretsmanager:ModifyRotationRules", "RotateSecret")


def test_the_vendored_table_reads_the_secrets_manager_keys_no_one_member_is_named_as():
    import regen_request_condition_keys as r
    document = json.loads(OUTPUT.read_text())
    members = document["members"]
    for operation in ("CreateSecret", "UpdateSecret"):
        for key in ("KmsKeyArn", "KmsKeyId"):
            assert members[f"secretsmanager:{operation}"][f"secretsmanager:{key}"] == ["KmsKeyId"]
    for operation in ("CreateSecret", "ReplicateSecretToRegions"):
        assert members[f"secretsmanager:{operation}"]["secretsmanager:AddReplicaRegions"] == [
            "AddReplicaRegions.*.Region"]
    assert document["presentMembers"] == {"secretsmanager:RotateSecret": {
        "secretsmanager:ModifyRotationRules": "RotationRules"}}
    assert "secretsmanager:ModifyRotationRules" in document["actions"]["secretsmanager:RotateSecret"]
    assert "secretsmanager:ModifyRotationRules" not in members["secretsmanager:RotateSecret"]
    unread = {**members, "secretsmanager:CreateSecret": {
        key: paths for key, paths in members["secretsmanager:CreateSecret"].items() if key != "secretsmanager:KmsKeyId"}}
    assert any("do not read secretsmanager:KmsKeyArn" in problem
               for problem in r.validate({**document, "members": unread}))
    for broken in ({}, {**document["presentMembers"], "secretsmanager:CreateSecret": {
            "secretsmanager:Name": "Name"}}):
        assert any("presentMembers is not" in problem
                   for problem in r.validate({**document, "presentMembers": broken}))


def test_a_key_of_whether_a_request_has_a_member_needs_that_member_in_its_json_body(monkeypatch):
    import regen_request_condition_keys as r
    key = "svc:ModifyRules"
    monkeypatch.setitem(r.SERVICES, "svc", {**r.NO_SERVICE, "models": {key: "svc"}, "operations": {},
                                            "present": {key: {"member": "Rules", "operations": {"Rotate"}}}})
    model = {"metadata": {"protocol": "json"}, "operations": {"Rotate": {"input": {"shape": "In"}}},
             "shapes": {"In": {"type": "structure", "members": {"Rules": {"shape": "Rules"}}},
                        "Rules": {"type": "structure", "members": {}}}}
    monkeypatch.setattr(r, "_model", lambda data, client: model)
    taken = {"svc:Rotate": [key]}
    assert r.present_members(taken, None) == {"svc:Rotate": {key: "Rules"}}
    # The action takes it only where the reference lists it and the page names its operation.
    assert r.action_keys("svc", {"Actions": [{"Name": "Rotate", "ActionConditionKeys": [key]},
                                             {"Name": "Other", "ActionConditionKeys": [key]},
                                             {"Name": "Unlisted", "ActionConditionKeys": []}]}) == taken
    assert "svc:ModifyRules on svc:Rotate" in r.unread_operations({})
    model["shapes"]["In"]["members"]["Rules"]["location"] = "querystring"
    with pytest.raises(ValueError, match="JSON body does not carry"):
        r.present_members(taken, None)
    model["shapes"]["In"]["members"] = {}
    with pytest.raises(ValueError, match="JSON body does not carry"):
        r.present_members(taken, None)


def test_the_vendored_table_gives_a_name_or_an_id_the_arn_of_what_it_names():
    import regen_request_condition_keys as r
    document = json.loads(OUTPUT.read_text())
    resources = document["arnKeyResources"]
    cluster = {"type": "cluster", "fill": {"ClusterName": "cluster"}}
    assert sorted({key for keys in resources.values() for key in keys}) == [
        "bedrock:GuardrailIdentifier", "ecs:capacity-provider", "ecs:cluster", "ecs:namespace", "ecs:service",
        "ecs:task", "ecs:task-definition", "elasticbeanstalk:FromApplicationVersion",
        "elasticbeanstalk:FromConfigurationTemplate", "elasticbeanstalk:FromSolutionStack",
        "emr-containers:JobTemplateArn", "iot:thingArn", "lambda:FunctionArn",
        "s3:x-amz-server-side-encryption-aws-kms-key-id",
        "s3express:x-amz-server-side-encryption-aws-kms-key-id", "sagemaker:DomainSharingOutputKmsKeyArn",
        "sagemaker:ModelArn", "sagemaker:NotebookInstanceLifecycleConfigArns", "sagemaker:OutputKmsKeyArn",
        "sagemaker:VolumeKmsKeyArn",
        "secretsmanager:KmsKeyArn", "secretsmanager:SecretId", "servicediscovery:NamespaceArn",
        "servicediscovery:ServiceArn", "ses:AddonSubscriptionArn", "ses:MailManagerRuleSetArn",
        "ses:MailManagerTrafficPolicyArn", "vpc-lattice:ResourceConfigurationArn", "vpc-lattice:ServiceArn",
        "vpc-lattice:ServiceNetworkArn"]
    assert sum(len(keys) for keys in resources.values()) == 134
    # The version and template an environment update names in its application, and the stack a template or an
    # environment is made on.
    assert resources["elasticbeanstalk:UpdateEnvironment"] == {
        "elasticbeanstalk:FromApplicationVersion": {"type": "applicationversion", "fill": {
            "ApplicationName": "ApplicationName", "VersionLabel": "VersionLabel"}},
        "elasticbeanstalk:FromConfigurationTemplate": {"type": "configurationtemplate", "fill": {
            "ApplicationName": "ApplicationName", "TemplateName": "TemplateName"}}}
    for action in ("elasticbeanstalk:CreateConfigurationTemplate", "elasticbeanstalk:CreateEnvironment"):
        assert resources[action] == {"elasticbeanstalk:FromSolutionStack": {
            "type": "solutionstack", "fill": {"SolutionStackName": "SolutionStackName"}}}
    # The rule set and traffic policy an ingress point request names by their IDs, as the guide pairs their keys.
    for action in ("ses:CreateIngressPoint", "ses:UpdateIngressPoint"):
        assert resources[action] == {
            "ses:MailManagerRuleSetArn": {"type": "mailmanager-rule-set", "fill": {"RuleSetId": "RuleSetId"}},
            "ses:MailManagerTrafficPolicyArn": {"type": "mailmanager-traffic-policy",
                                                "fill": {"TrafficPolicyId": "TrafficPolicyId"}}}
    # The KMS key a write encrypts with, which its header names by its ID, an alias or an ARN, as KMS finds it.
    sse_kms = "s3:x-amz-server-side-encryption-aws-kms-key-id"
    assert {action: keys[sse_kms] for action, keys in resources.items() if sse_kms in keys} == {
        action: {"namespace": "kms", "type": "key"}
        for action in ("s3:CopyObject", "s3:CreateMultipartUpload", "s3:PutObject")}
    assert document["members"]["s3:PutObject"][sse_kms] == ["^x-amz-server-side-encryption-aws-kms-key-id"]
    # The guardrail an inference request names by its ID or ARN ahead of its version, in a header or the body.
    assert {action: keys["bedrock:GuardrailIdentifier"] for action, keys in resources.items()
            if "bedrock:GuardrailIdentifier" in keys} == {
        **{action: {"type": "guardrail", "place": "guardrailConfig.guardrailIdentifier"}
           for action in ("bedrock:Converse", "bedrock:ConverseStream")},
        **{action: {"type": "guardrail", "place": "^X-Amzn-Bedrock-GuardrailIdentifier"}
           for action in ("bedrock:InvokeModel", "bedrock:InvokeModelWithResponseStream")}}
    # The Cloud Map namespace a Service Connect configuration, or ListServicesByNamespace, names by its name or ARN.
    assert {action: keys["ecs:namespace"] for action, keys in resources.items() if "ecs:namespace" in keys} == {
        action: {"namespace": "servicediscovery", "type": "namespace"}
        for action in ("ecs:CreateService", "ecs:ListServicesByNamespace", "ecs:UpdateService")}
    assert document["members"]["ecs:CreateService"]["ecs:namespace"] == ["serviceConnectConfiguration.namespace"]
    # The task definition a service or a task set runs, which a request names by its family, `family:revision` or ARN,
    # and ECS finds the revision of. CreateExpressGatewayService and UpdateExpressGatewayService, which AWS gives the
    # key too, name no task definition in their requests, so there is no member to read it from.
    assert {action: keys["ecs:task-definition"] for action, keys in resources.items()
            if "ecs:task-definition" in keys} == {
        action: {"namespace": "ecs", "type": "task-definition"}
        for action in ("ecs:CreateService", "ecs:CreateTaskSet", "ecs:UpdateService")}
    assert document["members"]["ecs:CreateService"]["ecs:task-definition"] == ["taskDefinition"]
    assert document["members"]["ecs:UpdateService"]["ecs:task-definition"] == ["taskDefinition"]
    assert document["members"]["ecs:CreateTaskSet"]["ecs:task-definition"] == ["taskDefinition"]
    # The capacity provider each item of a strategy gives the short name of.
    assert {action: keys["ecs:capacity-provider"] for action, keys in resources.items()
            if "ecs:capacity-provider" in keys} == {
        f"ecs:{operation}": {"type": "capacity-provider",
                             "fill": {"CapacityProviderName": f"{strategy}[].capacityProvider"}}
        for strategy, operations in {
            "capacityProviderStrategy": ("CreateService", "CreateTaskSet", "RunTask", "UpdateService"),
            "defaultCapacityProviderStrategy": ("CreateCluster", "PutClusterCapacityProviders")}.items()
        for operation in operations}
    assert document["members"]["s3:PutObject"].get("s3:object-lock-mode") is None
    # The job template StartJobRun's jobTemplateId gives by its ID, as the vendored reference names it.
    assert resources["emr-containers:StartJobRun"] == {"emr-containers:JobTemplateArn": {
        "type": "jobTemplate", "fill": {"JobTemplateId": "jobTemplateId"}}}
    assert document["members"]["emr-containers:StartJobRun"]["emr-containers:JobTemplateArn"] == ["jobTemplateId"]
    # The section is what the vendored pages and the request resources table give it now.
    assert r.arn_key_resources(document["members"], document["keyTypes"]) == resources
    assert {action for action, keys in resources.items() if keys.get("ecs:cluster") == cluster} >= {
        "ecs:RunTask", "ecs:StartTask", "ecs:ListServices", "ecs:ListTasks", "ecs:DescribeServices"}
    assert resources["ecs:CreateTaskSet"]["ecs:service"] == {
        "type": "service", "fill": {"ClusterName": "cluster", "ServiceName": "service"},
        "arnOf": {"cluster": "cluster"}}
    assert resources["ecs:ExecuteCommand"]["ecs:task"] == {
        "type": "task", "fill": {"ClusterName": "cluster", "TaskId": "task"}, "arnOf": {"cluster": "cluster"},
        "defaults": {"cluster": "cluster"}}
    # CreateSecret, whose secret has no ARN yet, takes no SecretId; it and UpdateSecret name the secret's KMS key.
    secrets = {action: keys for action, keys in resources.items() if action.startswith("secretsmanager:")}
    assert all(keys.get("secretsmanager:SecretId") == {"type": "Secret", "fill": {"SecretId": "SecretId"}}
               for action, keys in secrets.items() if action != "secretsmanager:CreateSecret")
    assert len(secrets) == 23
    assert {action for action, keys in secrets.items() if keys.get("secretsmanager:KmsKeyArn") == {
        "namespace": "kms", "type": "key"}} == {"secretsmanager:CreateSecret", "secretsmanager:UpdateSecret"}
    assert not r.validate(document)
    broken = {**resources, "ecs:RunTask": {}}
    assert any("ecs:RunTask's cluster" in problem for problem in r.validate({**document, "arnKeyResources": broken}))
    unread = {**resources, "ecs:RunTask": {"ecs:namespace": cluster}}
    assert any("arnKeyResources is not" in problem
               for problem in r.validate({**document, "arnKeyResources": unread}))
    misplaced = {**resources, "bedrock:Converse": {"bedrock:GuardrailIdentifier": {
        "type": "guardrail", "place": "^X-Amzn-Bedrock-GuardrailIdentifier"}}}
    assert any("arnKeyResources is not" in problem
               for problem in r.validate({**document, "arnKeyResources": misplaced}))
    # A key read from more than one member, which the resolver refuses to load, is refused here too.
    converse = document["members"]["bedrock:Converse"]
    two = {**document["members"], "bedrock:Converse": {**converse, "bedrock:GuardrailIdentifier": [
        *converse["bedrock:GuardrailIdentifier"], "guardrailConfig.guardrailIdentifier"]}}
    assert any("arnKeyResources is not" in problem for problem in r.validate({**document, "members": two}))
    unplaced = {**resources, "bedrock:Converse": {}}
    assert any("bedrock:Converse does not give" in problem
               for problem in r.validate({**document, "arnKeyResources": unplaced}))
    unfound = {**resources, "s3:PutObject": {}}
    assert any("s3:PutObject does not give" in problem
               for problem in r.validate({**document, "arnKeyResources": unfound}))


def _associated_model(sent: dict, held: dict, location: bool = False) -> dict:
    """A model of one operation, Act, taking `sent` and answering `held`, each a string."""
    def members(named):
        return {name: {"shape": "String", **({"location": "uri", "locationName": name} if location else {})}
                for name in named}
    return {"metadata": {"protocol": "rest-json"}, "operations": {
        "Act": {"input": {"shape": "In"}, "output": {"shape": "Out"}}}, "shapes": {
        "In": {"type": "structure", "members": members(sent)}, "Out": {"type": "structure", "members": members(held)},
        "String": {"type": "string"}}}


def test_a_key_on_what_a_resource_is_associated_with_is_read_from_the_request_and_the_resource(monkeypatch, tmp_path):
    # The policies page: "Event source mappings are always associated with a function. You can also use the
    # lambda:FunctionArn condition to restrict actions by associated function."
    import regen_request_condition_keys as r
    key = "svc:ClusterArn"
    monkeypatch.setitem(r.SERVICES, "svc", {**r.NO_SERVICE, "associated": {key: {
        "resource": "task definition", "with": "cluster"}}})

    def reading(types: list[str], model: dict, action: str = "svc:Act") -> dict | None:
        table = tmp_path / f"{len(list(tmp_path.iterdir()))}"
        table.mkdir()
        monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(table, {"svc:Act": {"types": types}}))
        return r.associated_reading(action, key, model)

    record = {"type": "task-definition", "member": "clusterArn"}
    both = _associated_model({"ClusterName", "Id"}, {"clusterArn", "Id"})
    assert reading(["task-definition"], both) == {"type": "cluster", "member": "ClusterName", "record": record}
    assert reading(["task-definition"], _associated_model({"Id"}, {"clusterArn"})) == {
        "type": "cluster", "record": record}
    assert reading([], both) == {"type": "cluster", "member": "ClusterName"}
    assert reading(["cluster"], both) == {"type": "cluster", "own": True}
    # Another table gives an operation botocore does not model its value.
    assert reading([], both, "svc:Unmodelled") is None
    with pytest.raises(ValueError, match="with no member named as svc:ClusterArn"):
        reading(["task-definition"], _associated_model({"ClusterName"}, {"Id"}))
    for unnamed in (_associated_model({"Id"}, {"clusterArn"}), _associated_model({"ClusterName"}, {}, location=True)):
        with pytest.raises(ValueError, match="neither its request nor the task-definition it acts on names a cluster"):
            reading([], unnamed)
    monkeypatch.setitem(r.SERVICES, "svc", {**r.NO_SERVICE, "associated": {key: {
        "resource": "task definition", "with": "capacity provider"}}})
    with pytest.raises(ValueError, match="names a capacity provider of svc, which names no resource type"):
        reading([], both)


def test_an_associated_resource_is_given_by_a_partial_arn_where_the_namespace_s_resources_are(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    key = "svc:ClusterArn"
    monkeypatch.setitem(r.SERVICES, "svc", {**r.NO_SERVICE, "associated": {key: {
        "resource": "task definition", "with": "cluster"}}})
    row = {"type": "cluster", "fill": {"ClusterName": "ClusterName"}}
    for number, (rows, partial) in enumerate(((([{**row, "partialArn": True}]), True), ([row], False),
                                              ([row, {**row, "partialArn": True}], False), ([], False))):
        table = tmp_path / str(number)
        table.mkdir()
        monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(table, {"svc:Other": {"resources": rows}}))
        assert r.arn_key_resources({"svc:Act": {key: ["ClusterName"]}}, {key: ["ARN"]}) == {
            "svc:Act": {key: {**row, **({"partialArn": True} if partial else {})}}}


def test_the_vendored_table_gives_an_event_source_mapping_and_a_function_url_the_arn_of_their_function():
    import regen_request_condition_keys as r
    key = "lambda:FunctionArn"
    document = json.loads(OUTPUT.read_text())
    named = {"type": "function", "fill": {"FunctionName": "FunctionName"}, "partialArn": True}
    stored = {"type": "function", "record": {"type": "eventSourceMapping", "member": "FunctionArn"}}
    assert document["keyTypes"][key] == ["ARN"]
    assert document["associatedKeys"] == {
        **{f"lambda:{operation}EventSourceMapping": {key: {"type": "function"} if operation == "Create" else stored}
           for operation in ("Create", "Delete", "Get", "Update")},
        **{f"lambda:{operation}FunctionUrlConfig": {key: {"type": "function", "own": True}}
           for operation in ("Create", "Delete", "Get", "Update")}}
    assert {action for action, keys in document["actions"].items() if key in keys} == {
        *document["associatedKeys"], "lambda:InvokeFunctionUrl"}
    assert {action: keys[key] for action, keys in document["members"].items() if key in keys} == {
        f"lambda:{operation}EventSourceMapping": ["FunctionName"] for operation in ("Create", "Update")}
    assert {action: keys[key] for action, keys in document["arnKeyResources"].items() if key in keys} == {
        f"lambda:{operation}EventSourceMapping": named for operation in ("Create", "Update")}

    def problems(action: str, entry: dict, section: str = "associatedKeys") -> list[str]:
        return r.validate({**document, section: {**document[section], action: entry}})

    update = "lambda:UpdateEventSourceMapping"
    assert not r.validate(document)
    for entry in ({"type": "function"}, {key: {}}, {key: {"type": "function", "own": True}},
                  {key: {**stored, "own": True}}, {key: {"type": "function", "record": {"type": "function"}}},
                  {key: {**stored, "member": "FunctionName"}}, {"lambda:Other": stored}, {}):
        assert any("associatedKeys is not" in problem for problem in problems(update, entry)), entry
    # A key given no place is read from a member of the request, which a read or a delete has none of.
    assert any("associatedKeys is not" in problem
               for problem in problems("lambda:GetEventSourceMapping", {key: {"type": "function"}}))
    assert any(f"{update} does not give" in problem for problem in problems(update, {key: {"type": "function"}}))
    assert any(f"{update} does not give" in problem for problem in problems(update, {
        key: {name: value for name, value in named.items() if name != "partialArn"}}, "arnKeyResources"))
    unread = {action: keys for action, keys in document["associatedKeys"].items() if action != update}
    assert any(f"{update} does not give" in problem
               for problem in r.validate({**document, "associatedKeys": unread}))


def _publishing_model(code_doc: str) -> dict:
    """A model whose Publish sends Entries, each with a Source, beside Tags, and answers each entry with a code
    documented `code_doc`."""
    shapes = {"String": {"type": "string"},
              "Entry": {"type": "structure", "members": {"Source": {"shape": "String"}}},
              "Entries": {"type": "list", "member": {"shape": "Entry"}},
              "Tag": {"type": "structure", "members": {"Key": {"shape": "String"}}},
              "Tags": {"type": "list", "member": {"shape": "Tag"}},
              "Result": {"type": "structure", "members": {"ErrorCode": {"shape": "String", "documentation": code_doc}}},
              "Results": {"type": "list", "member": {"shape": "Result"}},
              "PublishIn": {"type": "structure", "members": {"Entries": {"shape": "Entries"},
                                                             "Tags": {"shape": "Tags"}}},
              "PublishOut": {"type": "structure", "members": {"Entries": {"shape": "Results"}}}}
    return {"metadata": {"protocol": "json"}, "shapes": shapes,
            "operations": {"Publish": {"input": {"shape": "PublishIn"}, "output": {"shape": "PublishOut"}}}}


def test_a_list_whose_entries_are_refused_one_by_one_is_read_entry_by_entry(monkeypatch):
    # PutEvents' PutEventsResultEntry: "NotAuthorizedForSourceException You do not have permissions to publish events
    # with this source onto this event bus." Each entry is authorized on its own, so a key read from each entry's
    # field holds that entry's value alone.
    import regen_request_condition_keys as r
    refusing = _publishing_model("<p>NotAuthorizedForSourceException</p> <p>You do not have permissions to publish "
                                 "events with this source onto this event bus.</p>")
    monkeypatch.setattr(r, "_models", lambda data, namespace: {"svc": refusing})
    members = {"svc:Publish": {"svc:source": ["Entries.*.Source"], "svc:TagKeys": ["Tags.*.Key"]}}
    # One list only: two lists of structures read beside each other name no one list the entries are.
    assert r.entry_lists({"svc:Publish": {"svc:source": ["Entries.*.Source"]}}, None) == {"svc:Publish": "Entries"}
    assert r.entry_lists(members, None) == {}
    # A response giving each entry's failure without a refusal is one whose list's fields are a key's several values.
    failing = _publishing_model("<p>InternalFailure</p> <p>The request processing has failed.</p>")
    monkeypatch.setattr(r, "_models", lambda data, namespace: {"svc": failing})
    assert r.entry_lists({"svc:Publish": {"svc:source": ["Entries.*.Source"]}}, None) == {}
    # A key read from no list's fields names no entries.
    monkeypatch.setattr(r, "_models", lambda data, namespace: {"svc": refusing})
    assert r.entry_lists({"svc:Publish": {"svc:source": ["Source"]}}, None) == {}


def test_a_list_a_single_valued_key_is_read_from_is_read_entry_by_entry(monkeypatch):
    # IAM User Guide: "Single-valued condition context keys have at most one value in the request context", and
    # "Condition keys with the ArrayOf data type prefix are multivalued condition keys". A key the reference types as
    # one value, read from a field of each entry, is checked once for each entry, whatever the response gives.
    import regen_request_condition_keys as r
    failing = _publishing_model("<p>InternalFailure</p> <p>The request processing has failed.</p>")
    del failing["operations"]["Publish"]["output"]
    monkeypatch.setattr(r, "_models", lambda data, namespace: {"svc": failing})
    single = {"svc:Publish": {"svc:source": ["Entries.*.Source"]}}
    assert r.entry_lists(single, None, {"svc:source": ["String"]}) == {"svc:Publish": "Entries"}
    # A key the reference types as a list of values alone is one key's several values, as is a key of no type.
    assert r.entry_lists(single, None, {"svc:source": ["ArrayOfString"]}) == {}
    assert r.entry_lists(single, None, {}) == {}
    # The single-valued key's list is the entries, beside another list read for a list of values.
    both = {"svc:Publish": {"svc:source": ["Entries.*.Source"], "svc:TagKeys": ["Tags.*.Key"]}}
    assert r.entry_lists(both, None, {"svc:source": ["String"], "svc:TagKeys": ["ArrayOfString"]}) \
        == {"svc:Publish": "Entries"}
    # Single-valued keys read from the entries of two lists name no one list: the evaluator compares each value alone.
    assert r.entry_lists(both, None, {"svc:source": ["String"], "svc:TagKeys": ["Bool"]}) == {}


def test_entries_held_by_structures_are_read_one_by_one():
    # A job definition holds containers in structures and in lists of them, none in a list at its top level.
    import regen_request_condition_keys as r
    single = {"svc:Register": {"svc:image": ["container.image", "pod.containers.*.image",
                                             "ranges.nodes.*.container.image", "ranges.nodes.*.pod.containers.*.image"]}}
    entries = ["container", "pod.containers.*", "ranges.nodes.*", "ranges.nodes.*.container",
               "ranges.nodes.*.pod.containers.*"]
    assert r.nested_entries(single, {"svc:image": ["String"]}) == {"svc:Register": entries}
    # What a pod says for its containers is around them, and what a request says for all is no entry.
    around = {"svc:Register": {**single["svc:Register"], "svc:user": [
        "user", "pod.context.user", "pod.containers.*.context.user", "ranges.nodes.*.pod.context.user"],
        "svc:Names": ["other.names.*"]}}
    assert r.nested_entries(around, {"svc:image": ["String"], "svc:user": ["Numeric"], "svc:Names": ["ArrayOfString"]}) \
        == {"svc:Register": sorted([*entries, "pod", "ranges.nodes.*.pod"])}
    assert r.nested_entries(single, {"svc:image": ["ArrayOfString"]}) == {}
    assert r.nested_entries(single, {}) == {}
    # A list at the top level is `entry_lists`'s, or one of two whose values the evaluator compares each of.
    top = {"svc:Register": {"svc:image": ["pod.containers.*.image", "containers.*.image"]}}
    assert r.nested_entries(top, {"svc:image": ["String"]}) == {}
    # A list of values is no list of entries, nor is one in a document a member holds.
    values = {"svc:Register": {"svc:image": ["pod.images.*", "pod.document#containers.*.image"]}}
    assert r.nested_entries(values, {"svc:image": ["String"]}) == {}


JOBS = {"metadata": {"protocol": "rest-json"}, "operations": {"Register": {"input": {"shape": "Request"}}}, "shapes": {
    "Request": {"type": "structure", "members": {"container": {"shape": "Container"}, "pod": {"shape": "Pod"}}},
    "Pod": {"type": "structure", "members": {"containers": {"shape": "Containers"}, "image": {"shape": "String"},
                                             "parent": {"shape": "Pod"}}},
    "Containers": {"type": "list", "member": {"shape": "Container"}},
    "Container": {"type": "structure", "members": {"image": {"shape": "String"}, "options": {"shape": "Options"}}},
    "Options": {"type": "map", "key": {"shape": "String"}, "value": {"shape": "String"}},
    "String": {"type": "string"}}}


def test_a_key_given_by_the_data_types_holding_it_is_read_from_every_structure_of_them():
    import regen_request_condition_keys as r
    # The pod's own `image` is no container's.
    assert r.Everywhere((), {}, {"Container": "image"}).paths(JOBS, "Register") \
        == ("container.image", "pod.containers.*.image")
    named = r.Everywhere((), {}, {"Container": "options"}, "log-group").paths(JOBS, "Register")
    assert named == ("container.options.log-group", "pod.containers.*.options.log-group")
    assert [r.carried_member(JOBS, "Request", path, False) for path in named] == [(path, "String") for path in named]
    assert [r._input_path(JOBS, "Request", path) for path in named] == list(named)
    with pytest.raises(ValueError, match="gives Container the member user, which botocore does not"):
        r.Everywhere((), {}, {"Container": "user"}).paths(JOBS, "Register")


def test_the_vendored_table_reads_the_containers_of_a_batch_job_definition():
    document = json.loads(OUTPUT.read_text())
    members = document["members"]["batch:RegisterJobDefinition"]
    ranges = "nodeProperties.nodeRangeProperties.*."
    task = "ecsProperties.taskProperties.*.containers.*."
    assert members["batch:Image"] == ["containerProperties.image", f"{task}image", f"{ranges}container.image",
                                      f"{ranges}{task}image"]
    pod = "eksProperties.podProperties."
    assert members["batch:EKSImage"] == [f"{within}{pod}{containers}.*.image" for within in ("", ranges)
                                         for containers in ("containers", "initContainers")]
    assert members["batch:EKSNamespace"] == [f"{within}{pod}metadata.namespace" for within in ("", ranges)]
    assert members["batch:AWSLogsGroup"][0] == "containerProperties.logConfiguration.options.awslogs-group"
    # An option holds the text of a boolean where its key is one.
    types = document["memberTypes"]["batch:RegisterJobDefinition"]
    assert types["containerProperties.logConfiguration.options.awslogs-create-group"] == "boolean"
    assert types["containerProperties.logConfiguration.options.awslogs-group"] == "string"
    # What a job takes from its definition where it overrides nothing is not in its request.
    assert document["actions"]["batch:SubmitJob"] == ["batch:ShareIdentifier"]
    assert document["members"]["batch:SubmitServiceJob"]["batch:ShareIdentifier"] == ["shareIdentifier"]
    # The guide's policy needs the share on the queue and the definition a job is submitted with.
    assert "batch:SubmitJob" not in document["keyResourceTypes"]
    assert document["keyResourceTypes"]["batch:SubmitServiceJob"] == {"batch:ShareIdentifier": ["service-job"]}

    assert list(document["nestedEntries"]) == ["batch:RegisterJobDefinition"]
    pods = [pod.removesuffix("."), f"{pod}containers.*", f"{pod}initContainers.*"]
    tasks = ["ecsProperties.taskProperties.*", "ecsProperties.taskProperties.*.containers.*"]
    assert document["nestedEntries"]["batch:RegisterJobDefinition"] == sorted([
        "containerProperties", *tasks, *pods, ranges.removesuffix("."), f"{ranges}container",
        *(ranges + each for each in (*tasks, *pods))])
    broken = {**document, "nestedEntries": {}}
    assert any("each container of its job definition" in problem for problem in validate(broken))
    broken["nestedEntries"] = {"batch:RegisterJobDefinition":
                                  [*document["nestedEntries"]["batch:RegisterJobDefinition"], "tasks.containers"]}
    assert any("nestedEntries is not what" in problem for problem in validate(broken))


@pytest.mark.parametrize("path", ["container.given()", "container.image.given()", "pod.containers.given()",
                                  "pod.containers.*.image.given()"])
def test_a_path_may_ask_whether_a_request_gives_a_member_of_any_type(path):
    json_body = {**JOBS, "metadata": {"protocol": "json"}}
    carried, _ = r.named_carried(json_body, "Request", path)
    assert carried == r._input_path(json_body, "Request", path) == path
    with pytest.raises(ValueError, match="that no JSON or CBOR body carries"):
        r.named_carried({**JOBS, "metadata": {"protocol": "query"}}, "Request", path)


def test_a_key_on_whether_any_entry_gives_a_member_is_not_checked_entry_by_entry(monkeypatch):
    monkeypatch.setattr(r, "_models", lambda data, namespace: {})
    members = {"svc:Create": {"svc:source": ["Entries.*.Source.given()"]}}
    assert r.entry_lists(members, None, {"svc:source": ["Bool"]}) == {}


def test_a_key_a_page_gives_an_operation_is_added_where_the_reference_does_not_define_it(monkeypatch, tmp_path):
    source = tmp_path / "svc.json"
    source.write_text(json.dumps({"keys": [
        {"key": "svc:Groups", "request": {"Put": {"paths": ["Rule#Groups.*"]}}},
        {"key": "svc:GroupARNs", "request": {"Put": {"paths": ["Rule#GroupARNs.*"]}}, "undefined": ["ArrayOfString"]}]}))
    monkeypatch.setattr(r, "CONDITION_SOURCES", {"svc": [{"source": source}]})
    reference = {"ConditionKeys": [{"Name": "svc:Groups", "Types": ["ArrayOfString"]}],
                 "Actions": [{"Name": "Get"}, {"Name": "Put", "ActionConditionKeys": ["svc:Groups"]}]}
    given = r.with_undefined_keys("svc", reference)
    assert given["ConditionKeys"][1:] == [{"Name": "svc:GroupARNs", "Types": ["ArrayOfString"]}]
    assert [action.get("ActionConditionKeys") for action in given["Actions"]] == [[], ["svc:Groups", "svc:GroupARNs"]]
    assert r.with_undefined_keys("other", reference) is reference
    reference["ConditionKeys"].append({"Name": "svc:groupArns", "Types": ["ArrayOfARN"]})
    with pytest.raises(ValueError, match="defines svc:GroupARNs, which a vendored page says it does not"):
        r.with_undefined_keys("svc", reference)


def test_the_vendored_table_reads_the_log_groups_of_an_insight_rule_from_its_definition():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["cloudwatch:PutInsightRule"] == {
        "cloudwatch:requestInsightRuleLogGroupARNs": ["RuleDefinition#LogGroupARNs.*"],
        "cloudwatch:requestInsightRuleLogGroups": ["RuleDefinition#LogGroupNames.*"]}
    assert document["members"]["cloudwatch:PutManagedInsightRules"] == {
        "cloudwatch:requestManagedResourceARNs": ["ManagedRules.*.ResourceARN"]}
    assert not {"cloudwatch:PutInsightRule", "cloudwatch:PutManagedInsightRules"} & set(document["entryLists"])


def test_the_vendored_table_reads_a_build_from_what_it_overrides():
    document = json.loads(OUTPUT.read_text())
    for build in ("codebuild:StartBuild", "codebuild:StartBuildBatch"):
        members, types = document["members"][build], document["memberTypes"][build]
        assert members["codebuild:source.buildspec"] == ["buildspecOverride.given()"]
        assert types["buildspecOverride.given()"] == "boolean"
        assert members["codebuild:environment.image"] == ["imageOverride"]
        assert members["codebuild:serviceRole"] == ["serviceRoleOverride"]
        assert members["codebuild:environment.environmentVariables/${name}.value"] \
            == ["environmentVariablesOverride.*(name).value"]
        assert {"insecureSslOverride.given()", "sourceTypeOverride.given()"} < set(members["codebuild:source"])
        assert build not in document["entryLists"]
    project = document["members"]["codebuild:UpdateProject"]
    assert project["codebuild:source.buildspec"] == ["source.buildspec.given()"]
    assert project["codebuild:vpcConfig"] == ["vpcConfig.given()"]
    assert project["codebuild:serviceRole"] == ["serviceRole"]


def test_the_vendored_table_checks_each_decision_of_a_workflow_as_an_action_of_its_own():
    document = json.loads(OUTPUT.read_text())
    decided = document["pseudoActions"]["swf:RespondDecisionTaskCompleted"]
    assert list(document["pseudoActions"]) == ["swf:RespondDecisionTaskCompleted"] and len(decided["actions"]) == 12
    assert decided["actions"]["swf:ScheduleActivityTask"] == {
        "swf:activityType.name": "activityType.name", "swf:activityType.version": "activityType.version",
        "swf:taskList.name": "taskList.name"}
    assert decided["actions"]["swf:StartTimer"] == {}
    assert any("does not check each of its decisions" in problem
               for problem in validate({**document, "pseudoActions": {}}))
    for broken in ({"entries": "decisions", "actions": {}, "notCarried": []}, {**decided, "notCarried": ["swf:name"]},
                   {**decided, "actions": {"sns:Publish": {}}}):
        assert any("pseudoActions is not the entries" in problem for problem in validate(
            {**document, "pseudoActions": {"swf:RespondDecisionTaskCompleted": broken}}))


def test_the_vendored_table_checks_each_entry_of_a_list_with_its_own_keys():
    document = json.loads(OUTPUT.read_text())
    assert document["entryLists"] == {"acm-pca:BatchCreateCertificateAuthorityReplica": "Replicas",
                                      "aws-marketplace:StartChangeSet": "ChangeSet",
                                      "bedrock-agentcore:BatchCreateMemoryRecords": "records",
                                      "bedrock-agentcore:BatchDeleteMemoryRecords": "records",
                                      "bedrock-agentcore:BatchUpdateMemoryRecords": "records",
                                      "ecs:RegisterDaemonTaskDefinition": "containerDefinitions",
                                      "ecs:RegisterTaskDefinition": "containerDefinitions",
                                      "events:PutEvents": "Entries",
                                      "sagemaker:CreateHyperParameterTuningJob": "TrainingJobDefinitions",
                                      "sagemaker:CreateInferenceComponent": "Specifications",
                                      "sagemaker:CreateTrainingJob": "InputDataConfig",
                                      "securityhub:BatchImportFindings": "Findings",
                                      "securityhub:BatchUpdateFindings": "RelatedFindings"}
    broken = json.loads(json.dumps(document))
    broken["entryLists"] = {**document["entryLists"], "events:PutEvents": "Tags"}
    assert "entryLists is not the list of each action's request whose entries' fields its keys read" in validate(broken)
    broken["entryLists"] = {key: value for key, value in document["entryLists"].items() if key != "events:PutEvents"}
    assert "events:PutEvents does not authorize each of its Entries on its own" in validate(broken)
    broken["entryLists"] = {key: value for key, value in document["entryLists"].items()
                            if key != "ecs:RegisterTaskDefinition"}
    assert "ecs:RegisterTaskDefinition does not check each of its containerDefinitions on its own" in validate(broken)


def _attribute_model() -> dict:
    """An EC2 model whose ModifyThing request names its thing, carries a dry run flag and an idempotency token, and sets
    a primitive property, one sent under another name, an object holding only a `Value`, one holding two properties,
    and the `Attribute` property; its OtherThing request has none."""
    return {"metadata": {"protocol": "ec2", "apiVersion": "2016-11-15"},
            "operations": {"ModifyThing": {"input": {"shape": "ModifyThingRequest"}},
                           "OtherThing": {"input": {"shape": "OtherThingRequest"}}},
            "shapes": {
                "ModifyThingRequest": {"type": "structure", "members": {
                    "ThingId": {"shape": "String"}, "Context": {"shape": "String"},
                    "DryRun": {"shape": "Boolean", "documentation": "<p>Checks whether you have the required "
                               "permissions for the action, without actually making the request.</p>"},
                    "ClientToken": {"shape": "String", "idempotencyToken": True},
                    "Size": {"shape": "Integer"}, "Description": {"shape": "AttributeValue"},
                    "Permission": {"shape": "Permission"}, "Attribute": {"shape": "String"},
                    "DefaultVersion": {"shape": "String", "locationName": "SetDefaultVersion"}}},
                "OtherThingRequest": {"type": "structure", "members": {"Permission": {"shape": "Permission"}}},
                "AttributeValue": {"type": "structure", "members": {
                    "Value": {"shape": "String", "locationName": "value"}}},
                "Permission": {"type": "structure", "members": {"Add": {"shape": "String"},
                                                                "Remove": {"shape": "String"}}},
                "String": {"type": "string"}, "Integer": {"type": "integer"}, "Boolean": {"type": "boolean"}}}


def test_an_attribute_key_is_read_from_the_property_the_ec2_user_guide_says_it_filters_by():
    import regen_request_condition_keys as r
    model = _attribute_model()
    # A primitive property, one by the name it is sent under, an AttributeValue's only Value, and the key itself from
    # the primitive Attribute property; each as the path it is sent under and the shape of its value.
    assert r.attribute_member(model, "ModifyThing", "ec2:Attribute/Context") == ("Context", "String")
    assert r.attribute_member(model, "ModifyThing", "ec2:Attribute/Size") == ("Size", "Integer")
    assert r.attribute_member(model, "ModifyThing", "ec2:Attribute/SetDefaultVersion") == ("SetDefaultVersion",
                                                                                           "String")
    assert r.attribute_member(model, "ModifyThing", "ec2:Attribute/Description") == ("Description.Value", "String")
    assert r.attribute_member(model, "ModifyThing", "ec2:Attribute") == ("Attribute", "String")
    # The request's own properties are no attributes of the resource: the dry run, the idempotency token, the property
    # the key itself reads, and one naming the resource.
    for own in ("DryRun", "ClientToken", "Attribute"):
        assert r.attribute_member(model, "ModifyThing", "ec2:Attribute/" + own) is None, own
    assert r.attribute_member(model, "ModifyThing", "ec2:Attribute/ThingId") == ("ThingId", "String")
    assert r.attribute_member(model, "ModifyThing", "ec2:Attribute/ThingId", frozenset({"ThingId"})) is None
    # An object of several properties, a model name that is not the one sent, a missing one, and any other key: none.
    for none in ("ec2:Attribute/Permission", "ec2:Attribute/DefaultVersion", "ec2:Attribute/Missing", "ec2:Region"):
        assert r.attribute_member(model, "ModifyThing", none) is None, none
    assert r.attribute_member(model, "OtherThing", "ec2:Attribute") is None


def test_each_action_listing_the_attribute_key_on_a_resource_takes_one_key_per_property_carrying_it(monkeypatch):
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "_request_resource_rows", lambda: {
        "ec2:ModifyThing": [{"type": "thing", "fill": {"ThingId": "ThingId"}},
                            {"type": "other", "fill": {"OtherId": "Context"}}]})
    reference = {"Name": "ec2", "Actions": [
        {"Name": "ModifyThing", "Resources": [{"Name": "thing", "ConditionKeys": [
            "ec2:Attribute", "ec2:Attribute/${AttributeName}", "ec2:ResourceTag/${TagKey}"]},
            {"Name": "other", "ConditionKeys": ["ec2:ResourceTag/${TagKey}"]}]},
        {"Name": "OtherThing", "Resources": [{"Name": "thing", "ConditionKeys": ["ec2:Attribute/${AttributeName}"]}]},
        {"Name": "DescribeThing", "Resources": [{"Name": "thing", "ConditionKeys": ["ec2:ResourceTag/${TagKey}"]}]}]}
    # The member naming the thing the key is listed on is left out; one naming another type stays a property.
    assert r.attribute_keys("ec2", reference, {"ec2": _attribute_model()}) == {"ec2:ModifyThing": [
        "ec2:Attribute", "ec2:Attribute/Context", "ec2:Attribute/Description", "ec2:Attribute/SetDefaultVersion",
        "ec2:Attribute/Size"]}
    assert r.attribute_keys("s3", reference, {"ec2": _attribute_model()}) == {}


def test_the_attribute_key_holds_the_names_of_the_properties_a_managed_policy_compares_it_to(monkeypatch):
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "_request_resource_rows", lambda: {
        "ec2:ModifyThing": [{"type": "thing", "fill": {"ThingId": "ThingId"}}],
        "ec2:SetThing": [{"type": "thing", "fill": {"ThingId": "ThingId"}}]})
    model = _attribute_model()
    model["operations"]["SetThing"] = {"input": {"shape": "SetThingRequest"}}
    model["shapes"]["SetThingRequest"] = {"type": "structure", "members": {
        "ThingId": {"shape": "String"}, "Size": {"shape": "Integer"}, "Description": {"shape": "AttributeValue"}}}
    reference = {"Name": "ec2", "Actions": [
        {"Name": name, "Resources": [{"Name": "thing", "ConditionKeys": ["ec2:Attribute",
                                                                         "ec2:Attribute/${AttributeName}"]}]}
        for name in ("SetThing", "ModifyThing")]}
    # No policy compares the key on SetThing, whose request has no Attribute property: the key stays unread there.
    monkeypatch.setattr(r, "compared_values", lambda key: ())
    assert "ec2:Attribute" not in r.attribute_keys("ec2", reference, {"ec2": model})["ec2:SetThing"]
    # A policy comparing it to the names of SetThing's properties alone gives it them, the Value of an object holding
    # only that read under the object's name; one comparing it to another name, or on another action, gives nothing.
    monkeypatch.setattr(r, "compared_values", lambda key: (
        (("ec2:SetThing",), frozenset({"Description"})), (("ec2:Set*",), frozenset({"Size", "Description"})),
        (("ec2:SetThing",), frozenset({"Colour"})), (("ec2:OtherThing",), frozenset({"Size"}))))
    assert r.attribute_keys("ec2", reference, {"ec2": model})["ec2:SetThing"] == [
        "ec2:Attribute", "ec2:Attribute/Description", "ec2:Attribute/Size"]
    keys = ["ec2:Attribute", "ec2:Attribute/Description", "ec2:Attribute/Size"]
    assert r.property_names("ec2:SetThing", keys, model) == {
        "Description.Value": ("Description", "String"), "Size": ("Size", "Integer")}
    assert r.names_properties("ec2:SetThing", ["Description"])
    assert not r.names_properties("ec2:SetThing", ["Size"])
    assert not r.names_properties("ec2:ModifyThing", ["Size", "Description", "Colour"])
    # An action no policy names so keeps the key's reading from its Attribute property alone.
    assert r.property_names("ec2:ModifyThing", ["ec2:Attribute", "ec2:Attribute/Size"], model) == {}
    # Where the policies compare it to an object's name alone, a primitive property's name is not one it holds.
    monkeypatch.setattr(r, "compared_values", lambda key: ((("ec2:SetThing",), frozenset({"Description"})),))
    assert r.property_names("ec2:SetThing", keys, model) == {"Description.Value": ("Description", "String")}
    assert r.compared_properties("ec2:SetThing", ["Description", "Size"]) == {"Description"}
    assert r.property_names("ec2:SetThing", ["ec2:Attribute/Size"], model) == {}


def test_the_policies_aws_gives_compare_the_attribute_key_to_the_properties_of_three_actions():
    import regen_request_condition_keys as r
    compared = {(actions, values) for actions, values in r.compared_values("ec2:Attribute")}
    # The EC2 user guide's example, and two AWS managed policies.
    assert (("ec2:ModifyImageAttribute",), frozenset({"Description"})) in compared
    assert (("ec2:ModifyVpcAttribute",), frozenset({"EnableDnsSupport", "EnableDnsHostnames"})) in compared
    assert (("ec2:ModifyInstanceAttribute",), frozenset({"InstanceType"})) in compared
    # The guide's other example compares ec2:Attribute/Description, another key.
    assert not any("Production" in values for _, values in compared)
    document = json.loads(OUTPUT.read_text())
    # Each compares it to an object's name, so the primitive Value and OperationType are not names it holds.
    assert document["propertyNames"] == {
        "ec2:ModifyImageAttribute": {"ec2:Attribute": {
            "Description.Value": "Description", "ImdsSupport.Value": "ImdsSupport"}},
        "ec2:ModifyInstanceAttribute": {"ec2:Attribute": {
            f"{name}.Value": name for name in (
                "DisableApiStop", "DisableApiTermination", "EbsOptimized", "EnaSupport",
                "InstanceInitiatedShutdownBehavior", "InstanceType", "Kernel", "Ramdisk", "SourceDestCheck",
                "SriovNetSupport")}},
        "ec2:ModifyVpcAttribute": {"ec2:Attribute": {
            "EnableDnsHostnames.Value": "EnableDnsHostnames", "EnableDnsSupport.Value": "EnableDnsSupport",
            "EnableNetworkAddressUsageMetrics.Value": "EnableNetworkAddressUsageMetrics"}}}
    assert "ec2:Attribute" in document["actions"]["ec2:ModifyVpcAttribute"]
    assert document["members"]["ec2:ModifyVpcAttribute"]["ec2:Attribute"] == [
        "EnableDnsHostnames.Value", "EnableDnsSupport.Value", "EnableNetworkAddressUsageMetrics.Value"]
    # The Attribute property's value stays the key's where the request has it.
    assert document["members"]["ec2:ModifyInstanceAttribute"]["ec2:Attribute"][0] == "Attribute"
    broken = json.loads(json.dumps(document))
    broken["propertyNames"]["ec2:ModifyVpcAttribute"]["ec2:Attribute"]["VpcId"] = "VpcId"
    assert "propertyNames is not the name of the property each member a key reads is" in validate(broken)


def test_the_vendored_table_reads_a_fleets_and_an_images_attributes_from_their_requests():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["ec2:ModifyFleet"]["ec2:Attribute/ExcessCapacityTerminationPolicy"] == [
        "ExcessCapacityTerminationPolicy"]
    assert document["members"]["ec2:ModifyImageAttribute"]["ec2:Attribute/Description"] == ["Description.Value"]
    # The key itself is the Attribute property, and the name of each property set, as the guide's example reads it.
    assert document["members"]["ec2:ModifyImageAttribute"]["ec2:Attribute"] == [
        "Attribute", "Description.Value", "ImdsSupport.Value"]
    assert document["members"]["ec2:ModifyInstanceMetadataOptions"]["ec2:Attribute/HttpTokens"] == ["HttpTokens"]
    # A property sent under another name is read by it; the request's own dry run, token and ids are none.
    assert document["members"]["ec2:ModifyLaunchTemplate"] == {"ec2:Attribute/SetDefaultVersion": ["SetDefaultVersion"]}
    assert not {"ec2:Attribute/DryRun", "ec2:Attribute/ImageId", "ec2:Attribute/Attribute"} \
        & set(document["members"]["ec2:ModifyImageAttribute"])
    # The LaunchPermission object takes several properties, so no key reads it.
    assert "ec2:Attribute/LaunchPermission" not in document["members"]["ec2:ModifyImageAttribute"]
    assert document["protocols"]["ec2:ModifyFleet"] == "ec2"
    assert document["keyTypes"]["ec2:Attribute/ExcessCapacityTerminationPolicy"] == ["String"]


def test_a_key_listed_in_some_resource_rows_names_those_types(monkeypatch):
    # ModifyInstanceAttribute's ec2:Attribute keys are in its instance row, not in its security group's or volume's.
    import regen_request_condition_keys as r
    monkeypatch.setattr(r, "authorized_as", lambda: {"ec2": {"CopyThing": "ec2:ModifyInstanceAttribute"}})
    reference = {"Name": "ec2", "Resources": [{"Name": "volume", "ConditionKeys": ["ec2:Attribute"]}],
                 "Actions": [
                     {"Name": "ModifyInstanceAttribute", "ActionConditionKeys": ["ec2:Region"], "Resources": [
                         {"Name": "instance", "ConditionKeys": ["ec2:Attribute", "ec2:Attribute/${AttributeName}"]},
                         {"Name": "security-group", "ConditionKeys": ["aws:ResourceTag/${TagKey}"]},
                         {"Name": "subnet", "ConditionKeys": ["ec2:Attribute/${AttributeName}"]}]},
                     {"Name": "ModifyVpcAttribute", "Resources": [
                         {"Name": "vpc", "ConditionKeys": ["ec2:Attribute/${AttributeName}"]}]},
                     {"Name": "ModifyEverywhere", "ActionConditionKeys": ["ec2:Attribute"], "Resources": [
                         {"Name": "instance", "ConditionKeys": []}, {"Name": "vpc", "ConditionKeys": []}]},
                     {"Name": "ModifyVolume", "Resources": [{"Name": "instance", "ConditionKeys": ["ec2:Attribute"]},
                                                            {"Name": "volume"}]}]}
    actions = {"ec2:ModifyInstanceAttribute": ["ec2:Attribute", "ec2:attribute/instanceType", "ec2:Region"],
               "ec2:ModifyVpcAttribute": ["ec2:Attribute/EnableDnsHostnames"],
               "ec2:ModifyEverywhere": ["ec2:Attribute"], "ec2:ModifyVolume": ["ec2:Attribute"],
               "ec2:CopyThing": ["ec2:Attribute/Kernel"], "ec2:Unlisted": ["ec2:Attribute"]}
    # A key with a property's name is listed as the key with its variable, letter case aside; one listed on the action
    # itself, on its one row, or on every row (a row listing none takes its type's own keys) is in every check. An
    # operation AWS authorizes under another action's name takes that action's rows.
    assert r.key_resource_types(actions, {"ec2": reference}) == {"ec2:ModifyInstanceAttribute": {
        "ec2:Attribute": ["instance"], "ec2:Attribute/Kernel": ["instance", "subnet"],
        "ec2:attribute/instanceType": ["instance", "subnet"]}}


def test_a_key_given_resource_types_must_be_one_an_action_takes():
    import regen_request_condition_keys as r
    document = json.loads(OUTPUT.read_text(encoding="utf-8"))
    assert document["keyResourceTypes"]["ec2:ModifyInstanceAttribute"]["ec2:Attribute"] == ["instance"]
    assert not r.validate(document)
    for broken in ({"ec2:ModifyInstanceAttribute": {"ec2:Unknown": ["instance"]}},
                   {"ec2:ModifyInstanceAttribute": {"ec2:Attribute": []}},
                   {"ec2:ModifyInstanceAttribute": {"ec2:Attribute": ["volume", "instance"]}}):
        assert any("ec2:ModifyInstanceAttribute gives" in problem
                   for problem in r.validate({**document, "keyResourceTypes": broken}))
    # A key under an action that does not take it, or under a misspelled one, is refused, as is a missing section.
    for action in ("lambda:CreateWebFunctionEndpoint", "ec2:ModifyInstanceAtribute"):
        assert any(f"{action} gives ec2:Attribute" in problem for problem in r.validate(
            {**document, "keyResourceTypes": {action: {"ec2:Attribute": ["instance"]}}}))
    assert "keyResourceTypes is missing" in r.validate(
        {key: value for key, value in document.items() if key != "keyResourceTypes"})
    # The action an operation is authorized as takes that operation's keys: CopyObject's copy source, as s3:PutObject.
    assert not r.validate({**document, "keyResourceTypes": {"s3:PutObject": {"s3:x-amz-copy-source": ["object"]}},
                           "actionResourceTypes": {"s3:PutObject": ["object"]}})


def test_an_action_given_key_resource_types_gives_each_type_it_has_a_row_for():
    # A check on a resource of a type with no row of the action keeps its keys, the reference telling none of them:
    # PUT's rows name no Method, though PutMethod puts one.
    import regen_request_condition_keys as r
    reference = {"Name": "apigateway", "Actions": [
        {"Name": "PUT", "Resources": [{"Name": "RestApi"}, {"Name": "Api"}, {"Name": "DocumentationPart"}, "?"]},
        {"Name": "POST", "Resources": [{"Name": "Routes"}]}]}
    assert r.action_resource_types({"apigateway:PUT": {"apigateway:Request/ApiKeyRequired": ["Api", "RestApi"]}},
                                   {"apigateway": reference}) == {
        "apigateway:PUT": ["Api", "DocumentationPart", "RestApi"]}


def test_the_rows_of_an_action_must_hold_the_types_of_its_keys():
    import regen_request_condition_keys as r
    document = json.loads(OUTPUT.read_text(encoding="utf-8"))
    rows = document["actionResourceTypes"]
    assert rows.keys() == document["keyResourceTypes"].keys()
    assert document["keyResourceTypes"]["apigateway:PUT"]["apigateway:Request/ApiKeyRequired"] == ["Api", "Apis",
                                                                                                    "RestApi"]
    assert "DocumentationPart" in rows["apigateway:PUT"] and "Method" not in rows["apigateway:PUT"]
    # A missing, empty or unsorted list, or one without a type a key of the action is given, is refused.
    others = {action: types for action, types in rows.items() if action != "apigateway:PUT"}
    for broken in (others, {**others, "apigateway:PUT": []}, {**others, "apigateway:PUT": ["RestApi", "Api", "Apis"]},
                   {**others, "apigateway:PUT": ["Api", "Apis"]}):
        assert any("actionResourceTypes gives apigateway:PUT" in problem
                   for problem in r.validate({**document, "actionResourceTypes": broken}))
    assert "actionResourceTypes is missing" in r.validate(
        {key: value for key, value in document.items() if key != "actionResourceTypes"})


def apigateway_models() -> dict:
    """API Gateway's two clients in brief: CreateRestApi, UpdateRestApi and PutMethod in v1's, CreateRoute in v2's,
    CreateDeployment and CreateAuthorizer in both, v2's members sent under their camel-case `locationName`."""
    v1 = {"metadata": {"protocol": "rest-json", "apiVersion": "2015-07-09"}, "operations": {
        "CreateRestApi": {"http": {"method": "POST"}, "input": {"shape": "CreateRestApiRequest"}},
        "UpdateRestApi": {"http": {"method": "PATCH"}, "input": {"shape": "UpdateRestApiRequest"},
                          "output": {"shape": "RestApi"}},
        "PutMethod": {"http": {"method": "PUT"}, "input": {"shape": "PutMethodRequest"}},
        "CreateDeployment": {"http": {"method": "POST"}, "input": {"shape": "CreateDeploymentRequest"}},
        "CreateAuthorizer": {"http": {"method": "POST"}, "input": {"shape": "CreateAuthorizerRequest"}}}, "shapes": {
        "CreateRestApiRequest": {"type": "structure", "members": {
            "name": {"shape": "String"}, "disableExecuteApiEndpoint": {"shape": "Boolean"},
            "endpointConfiguration": {"shape": "EndpointConfiguration"}}},
        "UpdateRestApiRequest": {"type": "structure", "members": {
            "restApiId": {"shape": "String", "location": "uri", "locationName": "restapi_id"},
            "patchOperations": {"shape": "ListOfPatchOperation"}}},
        "RestApi": {"type": "structure", "members": {
            "id": {"shape": "String"}, "name": {"shape": "String"}, "disableExecuteApiEndpoint": {"shape": "Boolean"},
            "endpointConfiguration": {"shape": "EndpointConfiguration"}}},
        "EndpointConfiguration": {"type": "structure", "members": {"types": {"shape": "ListOfEndpointType"}}},
        "ListOfEndpointType": {"type": "list", "member": {"shape": "EndpointType"}},
        "ListOfPatchOperation": {"type": "list", "member": {"shape": "PatchOperation"}},
        "PatchOperation": {"type": "structure", "members": {
            "op": {"shape": "String"}, "path": {"shape": "String"}, "value": {"shape": "String"}}},
        "PutMethodRequest": {"type": "structure", "members": {
            "restApiId": {"shape": "String", "location": "uri", "locationName": "restapi_id"},
            "apiKeyRequired": {"shape": "Boolean"}, "authorizationType": {"shape": "String"}}},
        "CreateDeploymentRequest": {"type": "structure", "members": {"stageName": {"shape": "String"}}},
        "CreateAuthorizerRequest": {"type": "structure", "members": {
            "type": {"shape": "AuthorizerType"}, "authorizerUri": {"shape": "String"}}},
        "String": {"type": "string"}, "Boolean": {"type": "boolean"}, "AuthorizerType": {"type": "string"},
        "EndpointType": {"type": "string"}}}
    v2 = {"metadata": {"protocol": "rest-json", "apiVersion": "2018-11-29"}, "operations": {
        "CreateRoute": {"http": {"method": "POST"}, "input": {"shape": "CreateRouteRequest"}},
        "CreateApi": {"http": {"method": "POST"}, "input": {"shape": "CreateApiRequest"}},
        "CreateDeployment": {"http": {"method": "POST"}, "input": {"shape": "CreateDeploymentRequest"}},
        "CreateAuthorizer": {"http": {"method": "POST"}, "input": {"shape": "CreateAuthorizerRequest"}}}, "shapes": {
        "CreateRouteRequest": {"type": "structure", "members": {
            "ApiKeyRequired": {"shape": "__boolean", "locationName": "apiKeyRequired"}}},
        "CreateApiRequest": {"type": "structure", "members": {
            "DisableExecuteApiEndpoint": {"shape": "__string", "locationName": "disableExecuteApiEndpoint"}}},
        "CreateDeploymentRequest": {"type": "structure", "members": {
            "StageName": {"shape": "__string", "locationName": "stageName"}}},
        "CreateAuthorizerRequest": {"type": "structure", "members": {
            "AuthorizerType": {"shape": "AuthorizerType", "locationName": "authorizerType"},
            "AuthorizerUri": {"shape": "__string", "locationName": "authorizerUri"}}},
        "__string": {"type": "string"}, "__boolean": {"type": "boolean"}, "AuthorizerType": {"type": "string"}}}
    return {"apigateway": v1, "apigatewayv2": v2}


APIGATEWAY_ROWS = (
    {"model": "apigateway", "key": "apigateway:Request/ApiName", "operations": ["CreateRestApi", "UpdateRestApi"]},
    {"model": "apigateway", "key": "apigateway:Request/DisableExecuteApiEndpoint",
     "operations": ["CreateRestApi", "DeleteRestApi"]},
    {"model": "apigateway", "key": "apigateway:Request/EndpointType", "operations": ["CreateRestApi", "UpdateRestApi"]},
    {"model": "apigateway", "key": "apigateway:Request/PortalDisplayName", "operations": ["CreateRestApi"]},
    {"model": "apigateway", "key": "apigateway:Request/ApiKeyRequired", "operations": ["CreateMethod", "PutMethod"]},
    {"model": "apigateway", "key": "apigateway:Request/StageName", "operations": ["CreateDeployment"]},
    {"model": "apigateway", "key": "apigateway:Request/AuthorizerType", "operations": ["CreateAuthorizer"]},
    {"model": "apigateway", "key": "apigateway:Resource/ApiName", "operations": ["UpdateRestApi"]},
    {"model": "apigatewayv2", "key": "apigateway:Request/ApiKeyRequired", "operations": ["CreateRoute"]},
    {"model": "apigatewayv2", "key": "apigateway:Request/DisableExecuteApiEndpoint", "operations": ["CreateApi"]},
    {"model": "apigatewayv2", "key": "apigateway:Request/StageName", "operations": ["CreateDeployment"]},
    {"model": "apigatewayv2", "key": "apigateway:Request/AuthorizerType", "operations": ["CreateAuthorizer"]},
    {"model": "apigatewayv2", "key": "apigateway:Request/AuthorizerUri", "operations": ["CreateAuthorizer"]},
    {"model": "apigatewayv2", "key": "apigateway:Request/PortalDisplayName", "operations": []},
)


@pytest.fixture
def apigateway_tables(monkeypatch):
    import regen_request_condition_keys as r
    models = apigateway_models()
    monkeypatch.setattr(r, "available_rows", lambda namespace: APIGATEWAY_ROWS)
    monkeypatch.setattr(r, "named_namespaces", lambda: {"apigateway": ["apigateway", "apigatewayv2"]})
    monkeypatch.setattr(r, "_model", lambda data, client: models[client])
    monkeypatch.setattr(r, "authorized_as", lambda: {"apigateway": {"PutMethod": "apigateway:PUT",
                                                                     "CreateRoute": "apigateway:POST"}})
    monkeypatch.setattr(r, "authorized_by_method", lambda: {"apigateway": ["CreateApi", "CreateAuthorizer",
                                                                           "CreateDeployment", "CreateRestApi"]})
    r.available_keys.cache_clear()
    yield r
    r.available_keys.cache_clear()


def request_key_member(client: str, member: str, shape: str, *apis: str) -> dict:
    """A member of one client's request a key is read from, in the API `apis` names alone."""
    return {"clients": [client], "member": member, "shape": shape, "model": client, "apis": list(apis)}


def test_a_request_key_is_read_by_its_name_after_request_in_the_operations_its_row_names(apigateway_tables):
    found = apigateway_tables.available_keys(None, "apigateway")
    assert {key: read for key, read in found.items() if key[0] not in ("CreateRestApi", "UpdateRestApi")} == {
        ("CreateApi", "apigateway:Request/DisableExecuteApiEndpoint"): [
            request_key_member("apigatewayv2", "disableExecuteApiEndpoint", "__string")],
        # v1's request names it `type` and v2's `authorizerType`, so each is read in a request of its own API alone.
        ("CreateAuthorizer", "apigateway:Request/AuthorizerType"): [
            request_key_member("apigatewayv2", "authorizerType", "AuthorizerType", "rest-json/2018-11-29"),
            request_key_member("apigateway", "type", "AuthorizerType", "rest-json/2015-07-09")],
        # v1's request carries an authorizerUri, but v1's page names CreateAuthorizer for no AuthorizerUri.
        ("CreateAuthorizer", "apigateway:Request/AuthorizerUri"): [
            request_key_member("apigatewayv2", "authorizerUri", "__string", "rest-json/2018-11-29")],
        # Each client's request sends it as stageName, so either is read alike.
        ("CreateDeployment", "apigateway:Request/StageName"): [
            {"clients": ["apigateway", "apigatewayv2"], "member": "stageName", "shape": "String",
             "model": "apigateway", "apis": []}],
        # v2's member is read as its body carries it, under its locationName.
        ("CreateRoute", "apigateway:Request/ApiKeyRequired"): [
            request_key_member("apigatewayv2", "apiKeyRequired", "__boolean")],
        ("PutMethod", "apigateway:Request/ApiKeyRequired"): [
            request_key_member("apigateway", "apiKeyRequired", "Boolean")],
    }
    # Not read: CreateMethod is no operation; a Resource/ key is the stored resource's; a row naming no operation
    # names none to read it in.


def test_a_request_key_is_read_from_the_member_its_request_names_otherwise(apigateway_tables):
    found = apigateway_tables.available_keys(None, "apigateway")
    assert {key: read for (operation, key), read in found.items() if operation == "CreateRestApi"} == {
        "apigateway:Request/ApiName": [request_key_member("apigateway", "name", "String")],
        "apigateway:Request/DisableExecuteApiEndpoint": [
            request_key_member("apigateway", "disableExecuteApiEndpoint", "Boolean")],
        "apigateway:Request/EndpointType": [
            request_key_member("apigateway", "endpointConfiguration.types.*", "EndpointType")],
    }
    # Not read: no member of the request is known to hold a PortalDisplayName.


def test_an_update_of_patch_operations_gives_a_key_the_value_of_its_member_s_path(apigateway_tables):
    found = apigateway_tables.available_keys(None, "apigateway")
    assert {key: read for (operation, key), read in found.items() if operation == "UpdateRestApi"} == {
        "apigateway:Request/ApiName": [
            request_key_member("apigateway", "patchOperations[path=/name].value", "String")],
        # Its row names DeleteRestApi, which carries no value, for the update that does (`MEANT_OPERATIONS`).
        "apigateway:Request/DisableExecuteApiEndpoint": [
            request_key_member("apigateway", "patchOperations[path=/disableExecuteApiEndpoint].value", "Boolean")],
        # An operation names an entry of a list under the list's path.
        "apigateway:Request/EndpointType": [
            request_key_member("apigateway", "patchOperations[path=/endpointConfiguration/types/*].value",
                               "EndpointType")],
    }
    assert not any(operation == "DeleteRestApi" for operation, _ in found)


def test_an_operation_both_clients_have_reads_a_key_for_each_api_whose_page_and_request_give_it(apigateway_tables,
                                                                                                monkeypatch):
    rows = [*APIGATEWAY_ROWS, {"model": "apigateway", "key": "apigateway:Request/AuthorizerUri",
                               "operations": ["CreateAuthorizer"]}]
    monkeypatch.setattr(apigateway_tables, "available_rows", lambda namespace: rows)
    [read] = apigateway_tables.available_keys(None, "apigateway")[
        ("CreateAuthorizer", "apigateway:Request/AuthorizerUri")]
    # Both pages name it and both requests carry it alike: read in either, for no API in particular.
    assert read["clients"] == ["apigateway", "apigatewayv2"]
    assert read["apis"] == []


def test_a_member_of_one_api_is_not_read_where_another_api_s_request_reads_as_the_same(apigateway_tables,
                                                                                       monkeypatch):
    models = apigateway_models()
    models["apigateway"]["metadata"]["apiVersion"] = "2018-11-29"
    monkeypatch.setattr(apigateway_tables, "_model", lambda data, client: models[client])
    found = apigateway_tables.available_keys(None, "apigateway")
    # v1's request would read as v2's, whose authorizerType v1's does not carry.
    assert ("CreateAuthorizer", "apigateway:Request/AuthorizerType") not in found
    assert [read["apis"] for read in found[("CreateDeployment", "apigateway:Request/StageName")]] == [[]]


def test_a_request_key_s_entry_is_its_operation_s_where_the_reference_lists_it_on_what_authorizes_it(
        apigateway_tables):
    reference = {"Name": "apigateway", "Resources": [
        {"Name": "RestApis", "ConditionKeys": ["apigateway:Request/DisableExecuteApiEndpoint"]},
        {"Name": "Apis", "ConditionKeys": ["apigateway:Request/DisableExecuteApiEndpoint"]},
        {"Name": "Deployments", "ConditionKeys": ["apigateway:Request/StageName"]},
        {"Name": "Route", "ConditionKeys": ["apigateway:Request/ApiKeyRequired"]},
        {"Name": "Method", "ConditionKeys": []}],
        "Actions": [{"Name": "POST", "Resources": [{"Name": "RestApis"}, {"Name": "Apis"}, {"Name": "Deployments"},
                                                   {"Name": "Route"}]},
                    {"Name": "PUT", "Resources": [{"Name": "Method"}]}]}
    types = {"apigateway:request/disableexecuteapiendpoint": ["Bool"], "apigateway:request/stagename": ["String"],
             "apigateway:request/apikeyrequired": ["ArrayOfBool"]}
    assert apigateway_tables.available_entries("apigateway", reference, None, types) == {
        "apigateway:CreateDeployment": ["apigateway:Request/StageName"],
        "apigateway:CreateRestApi": ["apigateway:Request/DisableExecuteApiEndpoint"],
        "apigateway:CreateRoute": ["apigateway:Request/ApiKeyRequired"]}
    # PutMethod is a PUT, which acts on no type listing ApiKeyRequired; CreateApi's member is a string, where the
    # reference types the key as a boolean.


def test_the_vendored_table_reads_api_gateway_s_request_keys():
    document = json.loads(OUTPUT.read_text())
    assert document["members"]["apigateway:CreateRestApi"] == {
        "apigateway:Request/ApiName": ["name"],
        "apigateway:Request/DisableExecuteApiEndpoint": ["disableExecuteApiEndpoint"],
        "apigateway:Request/EndpointType": ["endpointConfiguration.types.*"],
        "apigateway:Request/SecurityPolicy": ["securityPolicy"]}
    assert document["members"]["apigateway:UpdateRestApi"] == {
        "apigateway:Request/ApiName": ["patchOperations[path=/name].value"],
        "apigateway:Request/DisableExecuteApiEndpoint": ["patchOperations[path=/disableExecuteApiEndpoint].value"],
        "apigateway:Request/EndpointType": ["patchOperations[path=/endpointConfiguration/types/*].value"],
        "apigateway:Request/SecurityPolicy": ["patchOperations[path=/securityPolicy].value"]}
    assert document["members"]["apigateway:CreateRoute"] == {
        "apigateway:Request/ApiKeyRequired": ["apiKeyRequired"],
        "apigateway:Request/RouteAuthorizationType": ["authorizationType"]}
    assert document["members"]["apigateway:CreateDeployment"] == {"apigateway:Request/StageName": ["stageName"]}
    assert document["memberTypes"]["apigateway:PutMethod"] == {"apiKeyRequired": "boolean",
                                                               "authorizationType": "string"}
    # v2's request alone carries an authorizerType, v1's alone names it type, and v2's page alone names AuthorizerUri
    # for CreateAuthorizer, so each is read in a request of its own API alone; CreateDeployment's stageName in either.
    assert document["memberApis"]["apigateway:CreateAuthorizer"] == {
        "authorizerType": ["rest-json/2018-11-29"], "authorizerUri": ["rest-json/2018-11-29"],
        "type": ["rest-json/2015-07-09"]}
    assert "apigateway:CreateDeployment" not in document["memberApis"]
    # "The DisableExecuteApiEndpoint condition key is always populated" on a create, and a route without an
    # authorization has the type NONE; an update leaving either out changes neither.
    defaults = {action: values for action, values in document["memberDefaults"].items()
                if action.startswith("apigateway:")}
    assert defaults == {
        "apigateway:CreateApi": {"apigateway:Request/DisableExecuteApiEndpoint": "false"},
        "apigateway:CreateRestApi": {"apigateway:Request/DisableExecuteApiEndpoint": "false"},
        "apigateway:CreateRoute": {"apigateway:Request/RouteAuthorizationType": "NONE"},
        "apigateway:PutMethod": {"apigateway:Request/RouteAuthorizationType": "NONE"}}


def test_a_request_key_table_s_namespace_is_its_keys_and_one_of_two_namespaces_is_refused(monkeypatch, tmp_path):
    import types

    import regen_request_condition_keys as r
    source = tmp_path / "keys.json"
    fetcher = types.SimpleNamespace(OUTPUT=source)
    monkeypatch.setattr(r, "AVAILABLE_KEY_FETCHERS", (fetcher,))
    r.available_sources.cache_clear()
    try:
        source.write_text(json.dumps({"keys": [{"key": "apigateway:Request/ApiName"},
                                               {"key": "apigateway:Resource/ApiName"}]}))
        assert r.available_sources() == {"apigateway": fetcher}
        r.available_sources.cache_clear()
        source.write_text(json.dumps({"keys": [{"key": "apigateway:Request/ApiName"},
                                               {"key": "lambda:Request/WebFunctionAuthType"}]}))
        with pytest.raises(ValueError, match="not of one namespace of its own"):
            r.available_sources()
    finally:
        r.available_sources.cache_clear()


@pytest.mark.parametrize("code, reason", [(503, "Service Unavailable"), (403, "Forbidden")])
def test_a_busy_or_refusing_service_reference_fails_the_verify_run_with_one_line_and_status_2(monkeypatch, capsys,
                                                                                              code, reason):
    asked: list[str] = []

    def busy(request, timeout):
        asked.append(request.full_url)
        raise urllib.error.HTTPError(request.full_url, code, reason, {}, None)

    monkeypatch.setattr(urllib.request, "urlopen", busy)
    monkeypatch.setattr(http_fetch.time, "sleep", lambda seconds: None)
    assert http_fetch.run_main(lambda: m.main(["--verify"])) == 2
    assert len(asked) == http_fetch.ATTEMPTS
    captured = capsys.readouterr()
    assert captured.err.count("\n") == 1 and f"HTTP {code} after 5 attempts; the check could not run" in captured.err
    assert "Traceback" not in captured.err and "matches" not in captured.out


def _saved_index_and_refusals(monkeypatch, index: list[dict], refused: set[str]) -> list[str]:
    """Answers the index with `index` and any namespace page in `refused` with a 403; returns the URLs asked."""
    asked: list[str] = []

    def urlopen(request, timeout):
        asked.append(request.full_url)
        if request.full_url == m.REFERENCE:
            return io.BytesIO(json.dumps(index).encode("utf-8"))
        namespace = request.full_url.rsplit("/", 2)[-2]
        if namespace in refused:
            raise urllib.error.HTTPError(request.full_url, 403, "Forbidden", {}, None)
        raise AssertionError(f"unexpected request {request.full_url}")

    monkeypatch.setattr(urllib.request, "urlopen", urlopen)
    monkeypatch.setattr(http_fetch.time, "sleep", lambda seconds: None)
    return asked


def test_a_served_namespace_the_index_does_not_list_is_skipped_and_an_unserved_one_is_still_read():
    served = {"codedeploy-commands", "codedeploy-commands-secure", "ec2"}
    listed = {"codedeploy", "codedeploy-commands-secure", "ec2"}
    assert m.unlisted_served(["codedeploy-commands", "codedeploy-commands-secure", "ec2", "unknown-service"],
                             listed, served) == ["codedeploy-commands"]


def test_the_skipped_namespace_is_named_in_one_line_and_its_page_is_not_asked_for(monkeypatch, capsys):
    asked = _saved_index_and_refusals(monkeypatch, [{"service": "codedeploy"}], refused={"codedeploy-commands"})
    monkeypatch.setattr(m, "served_namespaces", lambda: ("codedeploy", "codedeploy-commands"))
    assert m.skipped_namespaces(["codedeploy", "codedeploy-commands"], None) == {"codedeploy-commands"}
    assert asked == [m.REFERENCE]
    assert capsys.readouterr().out == ("skipped codedeploy-commands: AWS's Service Reference index does not list it, "
                                       "so there is no page to read\n")


def test_a_namespace_the_index_lists_that_refuses_fails_after_its_retries(monkeypatch):
    asked = _saved_index_and_refusals(monkeypatch, [{"service": "codedeploy"}], refused={"codedeploy"})
    monkeypatch.setattr(m, "served_namespaces", lambda: ("codedeploy",))
    assert m.skipped_namespaces(["codedeploy"], None) == set()
    with pytest.raises(http_fetch.FetchError, match="HTTP 403 after 5 attempts; the check could not run"):
        m._reference("codedeploy", None)
    assert asked.count(m.url("codedeploy")) == 5


def test_an_index_that_is_not_a_list_of_services_fails_the_check_rather_than_skipping_everything(monkeypatch):
    _saved_index_and_refusals(monkeypatch, [{"name": "codedeploy"}], refused=set())
    with pytest.raises(http_fetch.FetchError, match="its index is not a list of services"):
        m.service_reference_index(None)


def sends_model() -> dict:
    """A Query model of a send naming its sender, its recipients in a destination or in a list of them, and a raw
    message."""
    def structure(**members):
        return {"type": "structure", "members": {name: {"shape": shape} for name, shape in members.items()}}
    return {"metadata": {"protocol": "query", "apiVersion": "2010-12-01"},
            "operations": {"SendEmail": {"input": {"shape": "SendEmailRequest"}},
                           "SendBulk": {"input": {"shape": "SendBulkRequest"}},
                           "SendRaw": {"input": {"shape": "SendRawRequest"}}},
            "shapes": {"String": {"type": "string"}, "Blob": {"type": "blob"},
                       "Addresses": {"type": "list", "member": {"shape": "String"}},
                       "Destination": structure(ToAddresses="Addresses", CcAddresses="Addresses"),
                       "BulkDestination": structure(Destination="Destination"),
                       "BulkDestinations": {"type": "list", "member": {"shape": "BulkDestination"}},
                       "RawMessage": structure(Data="Blob"),
                       "SendEmailRequest": structure(Source="String", Destination="Destination"),
                       "SendBulkRequest": structure(Source="String", Destinations="BulkDestinations"),
                       "SendRawRequest": structure(Source="String", Destinations="Addresses",
                                                   RawMessage="RawMessage")}}


@pytest.mark.parametrize("path, carried", [
    ("Source", ("Source", "String")),
    ("Destination.ToAddresses", ("Destination.ToAddresses.member.*", "String")),
    ("Destinations.*.Destination.ToAddresses", ("Destinations.member.*.Destination.ToAddresses.member.*", "String")),
    ("RawMessage.Data", ("RawMessage.Data", "Blob")),
])
def test_a_flat_form_numbers_each_list_a_path_passes_through_or_ends_at(path, carried):
    import regen_request_condition_keys as r
    shape = {"Source": "SendEmailRequest", "Destination.ToAddresses": "SendEmailRequest",
             "Destinations.*.Destination.ToAddresses": "SendBulkRequest", "RawMessage.Data": "SendRawRequest"}[path]
    assert r.flat_carried(sends_model(), shape, path, "query") == carried


@pytest.mark.parametrize("shape, path", [
    ("SendBulkRequest", "Destinations.Destination.ToAddresses"),
    ("SendEmailRequest", "Source.*"),
    ("SendEmailRequest", "Destination.BccAddresses"),
])
def test_a_flat_path_stepping_otherwise_than_its_lists_is_refused(shape, path):
    import regen_request_condition_keys as r
    with pytest.raises(ValueError):
        r.flat_carried(sends_model(), shape, path, "query")


def sends_source(tmp_path, **raw) -> object:
    page = tmp_path / "sends.json"
    page.write_text(json.dumps({"keys": [
        {"key": "svc:FromAddress", "form": "addrSpec", "request": {
            "SendEmail": {"paths": ["Source"]}, "SendBulk": {"paths": ["Source"]},
            "SendRaw": {"paths": ["Source"], "headers": {"in": "RawMessage.Data", "names": ["From"],
                                                         "instances": "first"}, **raw}}},
        {"key": "svc:Recipients", "form": "addrSpec", "request": {
            "SendEmail": {"paths": ["Destination.ToAddresses", "Destination.CcAddresses"]},
            "SendBulk": {"paths": ["Destinations.*.Destination.ToAddresses"]},
            "SendRaw": {"paths": ["Destinations"]}}},
        {"key": "svc:FeedbackAddress", "form": "addrSpec", "request": {
            "SendRaw": {"headers": {"in": "RawMessage.Data", "names": ["Return-Path"], "instances": "first"}}}}]}))
    return page


def test_a_source_gives_a_value_several_members_header_lines_standing_in_and_a_form(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    monkeypatch.setitem(r.CONDITION_SOURCES, "svc", [{"model": "svc", "source": sends_source(tmp_path)}])
    service = r.vendored_service("svc")
    assert service["request"]["svc:Recipients"]["SendEmail"] == ("Destination.ToAddresses", "Destination.CcAddresses")
    assert service["request"]["svc:FeedbackAddress"] == {"SendRaw": ()}
    assert service["forms"] == {"svc:FromAddress": "addrSpec", "svc:Recipients": "addrSpec",
                                "svc:FeedbackAddress": "addrSpec"}
    assert service["headers"]["svc:FromAddress"] == {"SendRaw": {"in": "RawMessage.Data", "names": ["From"],
                                                                 "instances": "first"}}
    monkeypatch.setitem(r.SERVICES, "svc", service)
    actions = {f"svc:{operation}": ["svc:FeedbackAddress", "svc:FromAddress", "svc:Recipients"]
               for operation in ("SendEmail", "SendBulk", "SendRaw")}
    assert request_members("svc", sends_model(), actions, "svc") == {
        "svc:SendBulk": {"svc:FromAddress": ["Source"],
                         "svc:Recipients": ["Destinations.member.*.Destination.ToAddresses.member.*"]},
        "svc:SendEmail": {"svc:FromAddress": ["Source"],
                          "svc:Recipients": ["Destination.ToAddresses.member.*", "Destination.CcAddresses.member.*"]},
        "svc:SendRaw": {"svc:FromAddress": ["Source"], "svc:Recipients": ["Destinations.member.*"]},
    }
    monkeypatch.setattr(r, "_model", lambda data, client: sends_model())
    assert r.member_headers(actions, None) == {"svc:SendRaw": {
        "svc:FeedbackAddress": {"in": "RawMessage.Data", "names": ["Return-Path"], "instances": "first"},
        "svc:FromAddress": {"in": "RawMessage.Data", "names": ["From"], "instances": "first"}}}
    # An action not taking the key reads no header line for it.
    assert r.member_headers({"svc:SendRaw": ["svc:FromAddress"]}, None) == {"svc:SendRaw": {
        "svc:FromAddress": {"in": "RawMessage.Data", "names": ["From"], "instances": "first"}}}


def test_header_lines_in_a_member_holding_no_message_are_refused(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    page = sends_source(tmp_path, headers={"in": "Destinations", "names": ["From"], "instances": "first"})
    monkeypatch.setitem(r.CONDITION_SOURCES, "svc", [{"model": "svc", "source": page}])
    monkeypatch.setitem(r.SERVICES, "svc", r.vendored_service("svc"))
    monkeypatch.setattr(r, "_model", lambda data, client: sends_model())
    with pytest.raises(ValueError, match="holds none"):
        r.member_headers({"svc:SendRaw": ["svc:FromAddress"]}, None)


def test_an_action_read_in_two_protocols_reads_each_member_for_its_own_api_alone():
    import regen_request_condition_keys as r
    v1 = {"metadata": {"protocol": "query", "apiVersion": "2010-12-01"}}
    v2 = {"metadata": {"protocol": "rest-json", "apiVersion": "2019-09-27"}}
    protocols, read_apis, member_apis = {}, {}, {}
    r._read_in(protocols, read_apis, "svc:SendEmail", v1, ["Source", "Destination.ToAddresses.member.*"])
    r._read_in(protocols, read_apis, "svc:SendEmail", v2, ["TenantName"])
    r._read_in(protocols, read_apis, "svc:SendBulk", v1, ["Source"])
    members = {"svc:SendEmail": {"svc:FromAddress": ["Source"], "svc:Recipients": ["Destination.ToAddresses.member.*"],
                                 "svc:TenantName": ["TenantName"]},
               "svc:SendBulk": {"svc:FromAddress": ["Source"]}}
    r._apis_of_protocols(protocols, read_apis, members, member_apis, {})
    assert protocols == {"svc:SendEmail": "query", "svc:SendBulk": "query"}
    assert member_apis == {"svc:SendEmail": {"Source": ["query/2010-12-01"],
                                             "Destination.ToAddresses.member.*": ["query/2010-12-01"],
                                             "TenantName": ["rest-json/2019-09-27"]}}
    # A member of such an action read for no API is refused.
    members["svc:SendEmail"]["svc:Other"] = ["Other.*()"]
    with pytest.raises(ValueError, match="for no API"):
        r._apis_of_protocols(protocols, read_apis, members, {}, {})


def test_the_vendored_ses_sends_botocore_and_the_generated_table_agree():
    import regen_request_condition_keys as r
    from regen_partitions import resolve_botocore_data
    vendored = json.loads((r.REPO_ROOT / "tools/aws/sources/ses-sending-conditions.json").read_text())
    table = json.loads(OUTPUT.read_text())
    model = r._model(resolve_botocore_data(None)[0], "ses")
    for entry in vendored["keys"]:
        assert table["addressForms"][entry["key"]] == entry["form"]
        for operation, read in entry["request"].items():
            action = f"ses:{operation}"
            shape = model["operations"][operation]["input"]["shape"]
            spelled = [r.flat_carried(model, shape, path, "query")[0] for path in read.get("paths", [])]
            v1 = [path for path in table["members"][action].get(entry["key"], [])
                  if table["memberApis"].get(action, {}).get(path, ["query/2010-12-01"]) == ["query/2010-12-01"]]
            assert v1 == spelled
            if "headers" in read:
                assert table["memberHeaders"][action][entry["key"]] == read["headers"]
            else:
                # Any raw message the key is read from is another API's: v2's SendEmail reads its Content.Raw.Data.
                header = table["memberHeaders"].get(action, {}).get(entry["key"])
                assert header is None or table["memberApis"][action][header["in"]] != ["query/2010-12-01"]
    # v2's SendEmail is read for v2 alone, in its own body.
    assert table["memberApis"]["ses:SendEmail"]["TenantName"] == ["rest-json/2019-09-27"]


def test_the_vendored_ses_addresses_botocore_and_the_generated_table_agree():
    # Each key is read from the members the API reference gives, in the model of the client it is read on, for that
    # client's API alone.
    import regen_request_condition_keys as r
    from regen_partitions import resolve_botocore_data
    vendored = json.loads((r.REPO_ROOT / "tools/aws/sources/ses-address-condition-keys.json").read_text())
    table = json.loads(OUTPUT.read_text())
    data = resolve_botocore_data(None)[0]
    for entry in vendored["keys"]:
        model = r._model(data, entry["client"])
        metadata = model["metadata"]
        api = f"{metadata['protocol']}/{metadata['apiVersion']}"
        assert table["addressForms"][entry["key"]] == entry["form"]
        for operation, read in entry["request"].items():
            action = f"ses:{operation}"
            shape = model["operations"][operation]["input"]["shape"]
            spelled = [r.named_carried(model, shape, path)[0] for path in read["paths"]]
            own = [path for path in table["members"][action][entry["key"]]
                   if table["memberApis"].get(action, {}).get(path, [api]) == [api]]
            assert own == spelled
            if "headers" in read:
                # A raw message standing in for the members is read in the client's own request, for its API alone.
                header = table["memberHeaders"][action][entry["key"]]
                assert header == {**read["headers"], "in": r.named_carried(model, shape, read["headers"]["in"])[0]}
                assert table["memberApis"][action][header["in"]] == [api]
    assert table["members"]["ses:SendEmail"]["ses:Recipients"][-3:] == [
        "Destination.ToAddresses.*", "Destination.CcAddresses.*", "Destination.BccAddresses.*"]
    assert table["members"]["ses:SendBounce"] == {"ses:FromAddress": ["BounceSender"]}


UPLOAD_MODEL = {"operations": {"CreateMultipartUpload": {}, "UploadPart": {}, "CompleteMultipartUpload": {}},
                "shapes": {"NoSuchUpload": {"type": "structure", "members": {}, "exception": True},
                           "UploadId": {"type": "string"}}}
UPLOAD_KEYS = ("s3:x-amz-server-side-encryption", "s3:x-amz-server-side-encryption-aws-kms-key-id")
UPLOAD_MEMBERS = {"s3:CreateMultipartUpload": {key: ["^" + key[3:]] for key in UPLOAD_KEYS},
                  "s3:UploadPart": {"s3:x-amz-server-side-encryption-customer-algorithm": ["^x"]}}
UPLOAD_ACTIONS = {"s3:PutObject": list(UPLOAD_KEYS)}


@pytest.fixture
def upload_model(monkeypatch):
    monkeypatch.setattr(r, "_models", lambda data, namespace: {"s3": UPLOAD_MODEL})
    monkeypatch.setattr(r, "authorized_as", lambda: {"s3": {"UploadPart": "s3:PutObject",
                                                             "CompleteMultipartUpload": "s3:PutObject"}})


def test_a_measured_part_takes_the_keys_its_upload_s_creation_reads(upload_model):
    # A part sends no encryption header; AWS was measured reading the keys as its upload recorded them, and answering
    # a part naming an upload it does not hold NoSuchUpload before the policy. The completion's answer to an upload not
    # held was not measured, so it gives none.
    measured = {("s3", "UploadPart"): ("CreateMultipartUpload", UPLOAD_KEYS, "NoSuchUpload", "https://example/1"),
                ("s3", "CompleteMultipartUpload"): ("CreateMultipartUpload", UPLOAD_KEYS, None, "https://example/1")}
    assert r.upload_keys(UPLOAD_MEMBERS, UPLOAD_ACTIONS, None, measured) == {
        "s3:CompleteMultipartUpload": {"upload": "s3:CreateMultipartUpload", "action": "s3:PutObject",
                                       "keys": list(UPLOAD_KEYS)},
        "s3:UploadPart": {"upload": "s3:CreateMultipartUpload", "action": "s3:PutObject", "keys": list(UPLOAD_KEYS),
                          "notHeld": "NoSuchUpload"}}


@pytest.mark.parametrize("entry, refused", [
    (("CreateMultipartUpload", UPLOAD_KEYS, "NoSuchUpload", "measured, no link"), "no link to its evidence"),
    (("CreateUpload", UPLOAD_KEYS, "NoSuchUpload", "https://example/1"), "does not give both of"),
    (("CreateMultipartUpload", UPLOAD_KEYS, "UploadId", "https://example/1"), "an error botocore's s3 model"),
    (("CreateMultipartUpload", ("s3:x-amz-storage-class",), None, "https://example/1"), "does not give or the Service"),
    (("CreateMultipartUpload", ("s3:x-amz-server-side-encryption-customer-algorithm",), None, "https://example/1"),
     "does not give or the Service"),
])
def test_a_measured_upload_entry_the_sources_do_not_bear_out_is_refused(upload_model, entry, refused):
    with pytest.raises(ValueError, match=refused):
        r.upload_keys(UPLOAD_MEMBERS, UPLOAD_ACTIONS, None, {("s3", "UploadPart"): entry})


def test_a_measured_upload_key_the_operation_s_own_request_gives_is_left_to_the_table(upload_model):
    # Generated data wins: once a part's own request gives a key, the measurement of it is refused.
    members = {**UPLOAD_MEMBERS, "s3:UploadPart": {UPLOAD_KEYS[0]: ["^x-amz-server-side-encryption"]}}
    with pytest.raises(ValueError, match="which its own request gives: take it from the table"):
        r.upload_keys(members, UPLOAD_ACTIONS, None,
                      {("s3", "UploadPart"): ("CreateMultipartUpload", UPLOAD_KEYS, None, "https://example/1")})


def test_the_vendored_table_gives_a_part_and_a_completion_their_upload_s_encryption_and_a_part_copy_none():
    uploaded = json.loads(OUTPUT.read_text())["uploadKeys"]
    assert uploaded == {
        "s3:CompleteMultipartUpload": {"upload": "s3:CreateMultipartUpload", "action": "s3:PutObject",
                                       "keys": list(UPLOAD_KEYS)},
        "s3:UploadPart": {"upload": "s3:CreateMultipartUpload", "action": "s3:PutObject", "keys": list(UPLOAD_KEYS),
                          "notHeld": "NoSuchUpload"}}
    assert all("https://github.com/floci-io/floci/pull/7050" in evidence
               for _, _, _, evidence in r.MEASURED_UPLOAD_KEYS.values())


def test_the_table_check_refuses_upload_keys_its_creation_does_not_read_its_action_lacks_or_its_request_gives():
    document = json.loads(OUTPUT.read_text())
    refused = "uploadKeys is not the keys an operation takes from what its upload's creation reads"
    assert not [problem for problem in validate(document) if refused in problem]
    upload, action = "s3:CreateMultipartUpload", "s3:PutObject"
    for wrong in ({"upload": upload, "action": action, "keys": ["s3:x-amz-copy-source"]},
                  {"upload": upload, "action": action, "keys": ["s3:x-amz-server-side-encryption-customer-algorithm"]},
                  {"upload": upload, "action": action, "keys": []},
                  {"upload": upload, "action": "s3:GetObject", "keys": list(UPLOAD_KEYS)},
                  {"upload": upload, "keys": list(UPLOAD_KEYS)},
                  {"action": action, "keys": list(UPLOAD_KEYS)}):
        changed = json.loads(json.dumps(document))
        changed["uploadKeys"]["s3:UploadPart"] = wrong
        assert [problem for problem in validate(changed) if refused in problem], wrong


def test_a_source_is_the_resource_its_member_fills_or_gives_the_arn_of(monkeypatch, tmp_path):
    table = tmp_path / "iam-request-resources.json"
    arn = "arn:${Partition}:svc:${Region}:${Account}:"
    table.write_text(json.dumps({"arnFormats": {"svc": {
        "db": arn + "db:${DbInstanceName}", "snapshot": arn + "snapshot:${SnapshotName}",
        "auto-backup": arn + "auto-backup:${BackupId}"}}, "operations": {
        "svc:Restore": {"resources": [{"type": "snapshot", "fill": {"SnapshotName": "SnapshotIdentifier"},
                                       "apis": ["query/2014-10-31"]},
                                      {"types": ["db"], "arn": "SnapshotIdentifier", "apis": ["query/2014-10-31"]}]},
        "svc:RestoreToTime": {"resources": [{"type": "db", "fill": {"DbInstanceName": "SourceIdentifier"}},
                                            {"types": ["auto-backup", "db"], "arn": "BackupsArn"},
                                            {"type": "db", "fill": {}, "find": ["ResourceId"],
                                             "when": {"SourceIdentifier": [None]}, "apis": ["query/2014-10-31"]}]},
        "svc:Replicate": {"resources": [{"type": "db", "fill": {"DbInstanceName": "Identifier"}}]}}}))
    monkeypatch.setattr(r, "REQUEST_RESOURCES", table)

    def source(operation, *members, **unset):
        return {"operation": operation, "sentence": "Default: The same as source", "recorded": "Class", **unset,
                "from": [{"member": member, "by": "identifier", "thing": "source"} for member in members]}
    alone = {"operation": "Restore", "code": "size: source.size", "given": None, "recorded": "Size",
             "from": [{"member": "SnapshotIdentifier", "by": "identifier", "thing": "snapshot"}]}
    monkeypatch.setattr(r, "SERVICES", {"svc": {**r.NO_SERVICE, "sources": {"svc:Class": [
        source("Restore", "SnapshotIdentifier", unset="0"),
        source("RestoreToTime", "BackupsArn", "SourceIdentifier", "ResourceId", "TenantId"),
        source("Replicate", "SourceIdentifier")], "svc:Size": [alone]}}})
    actions = {action: ["svc:Class"] for action in ("svc:Restore", "svc:RestoreToTime", "svc:Replicate")}
    actions["svc:Restore"] = ["svc:Class", "svc:Size"]
    members = {action: {"svc:Class": ["Class"]} for action in actions}
    instance = {"type": "db", "fill": {"DbInstanceName": "SourceIdentifier"}}
    # Replicate's own resources fill nothing from SourceIdentifier, so it takes the type every resource of the
    # namespace filling one from it gives; a resource ID its service finds the resource by gives it as the action's
    # own resource finds it, and a member no resource names gives none. A member filling a resource's variable and
    # giving another's ARN gives both. A source standing in for no member gives a key the action carries no member of.
    snapshot = [{"type": "snapshot", "fill": {"SnapshotName": "SnapshotIdentifier"}},
                {"types": ["db"], "arn": "SnapshotIdentifier"}]
    assert r.source_members(actions, members) == {
        "svc:Replicate": {"svc:Class": {"member": "Class", "sources": [instance]}},
        "svc:Restore": {"svc:Class": {"member": "Class", "unset": "0", "sources": snapshot},
                        "svc:Size": {"member": "Size", "sources": snapshot}},
        "svc:RestoreToTime": {"svc:Class": {"member": "Class", "sources": [
            {"types": ["auto-backup", "db"], "arn": "BackupsArn"}, instance,
            {"type": "db", "fill": {}, "find": ["ResourceId"], "when": {"SourceIdentifier": [None]}}]}}}
    with pytest.raises(ValueError, match="the action takes no member of the key"):
        r.source_members({**actions, "svc:Restore": []}, members)
    with pytest.raises(ValueError, match="the action takes a member of the key"):
        r.source_members(actions, {**members, "svc:Restore": {"svc:Class": ["Class"], "svc:Size": ["Size"]}})


def test_a_restore_or_a_replica_takes_the_rds_keys_of_what_it_names():
    db = {"type": "db", "fill": {"DbInstanceName": "SourceDBInstanceIdentifier"}}
    snapshots = [{"type": "cluster-snapshot", "fill": {"ClusterSnapshotName": "DBClusterSnapshotIdentifier"}},
                 {"type": "snapshot", "fill": {"SnapshotName": "DBSnapshotIdentifier"}}]
    sources = json.loads(OUTPUT.read_text())["sourceMembers"]
    cluster = {"type": "cluster", "fill": {"DbClusterInstanceName": "SourceDBClusterIdentifier"}}
    # A source DB instance in another Region is named by its ARN, as the AWS CLI's examples show it.
    source_arn = {"types": ["db"], "arn": "SourceDBInstanceIdentifier"}
    assert sources["rds:CreateDBInstanceReadReplica"] == {
        "rds:DatabaseClass": {"member": "DBInstanceClass", "sources": [cluster, db, source_arn]},
        "rds:Piops": {"member": "Iops", "unset": "0", "sources": [cluster, db, source_arn]},
        "rds:StorageSize": {"member": "AllocatedStorage", "sources": [cluster, db, source_arn]}}
    # A cluster restore takes the storage of what it restores, its request carrying no member of it, from a DB cluster
    # snapshot named by its name or ARN or a DB snapshot named by its ARN.
    snapshot = [{"type": "cluster-snapshot", "fill": {"ClusterSnapshotName": "SnapshotIdentifier"}},
                {"types": ["snapshot"], "arn": "SnapshotIdentifier"}]
    assert sources["rds:RestoreDBClusterFromSnapshot"] == {
        "rds:DatabaseClass": {"member": "DBClusterInstanceClass", "sources": snapshot},
        "rds:Piops": {"member": "Iops", "unset": "0", "sources": snapshot},
        "rds:StorageSize": {"member": "AllocatedStorage", "sources": snapshot}}
    # RestoreDBClusterToPointInTime is authorized on neither member naming its source, a cluster found by its resource
    # ID where the request leaves its identifier out.
    in_time = [cluster, {"type": "cluster", "fill": {}, "find": ["SourceDbClusterResourceId"],
                         "when": {"SourceDBClusterIdentifier": [None]}}]
    assert sources["rds:RestoreDBClusterToPointInTime"] == {
        "rds:DatabaseClass": {"member": "DBClusterInstanceClass", "sources": in_time},
        "rds:Piops": {"member": "Iops", "unset": "0", "sources": in_time},
        "rds:StorageSize": {"member": "AllocatedStorage", "sources": in_time}}
    assert sources["rds:RestoreDBInstanceFromDBSnapshot"]["rds:Piops"] == {"member": "Iops", "unset": "0",
                                                                           "sources": snapshots}
    found = {"type": "db", "fill": {}, "find": ["SourceDbiResourceId"],
             "when": {"SourceDBInstanceIdentifier": [None]}}
    backups = {"types": ["auto-backup", "db", "db-capacity-reservation", "og", "pg", "subgrp"],
               "arn": "SourceDBInstanceAutomatedBackupsArn"}
    assert sources["rds:RestoreDBInstanceToPointInTime"]["rds:DatabaseClass"] == {
        "member": "DBInstanceClass", "sources": [backups, db, found]}


def test_a_resource_id_no_row_names_finds_the_type_of_the_identifier_beside_it():
    given = {"member": "SourceId", "by": "resource ID", "thing": "source DB cluster"}
    name = {"member": "SourceName", "by": "identifier", "thing": "source DB cluster"}
    cluster = {"type": "cluster", "fill": {"ClusterName": "SourceName"}}
    named = {"SourceName": cluster, "Other": {"type": "cluster", "fill": {"ClusterName": "Other"}}}.get
    assert r._found_beside(given, [name, given], named) == [
        {"type": "cluster", "fill": {}, "find": ["SourceId"], "when": {"SourceName": [None]}}]
    assert r._found_beside({**given, "by": "identifier"}, [name, given], named) == []
    assert r._found_beside(given, [{**name, "thing": "source DB instance"}, given], named) == []
    assert r._found_beside(given, [name, {**name, "member": "Other"}], named) == []
    assert r._found_beside(given, [{**name, "member": "Unread"}], named) == []
    beside = {"SourceName": {"type": "cluster", "fill": {"ClusterName": "SourceName", "Group": "GroupName"}}}.get
    assert r._found_beside(given, [name, given], beside) == []


@pytest.mark.parametrize("resource", [{}, {"type": "db"}, {"type": "db", "fill": {}},
                                      {"type": "db", "fill": {"DbInstanceName": 1}}, {"types": [], "arn": "Arn"},
                                      {"types": ["db"], "arn": "Arn", "fill": {"DbInstanceName": "Id"}},
                                      {"type": "db", "fill": {}, "find": []},
                                      {"type": "db", "fill": {}, "find": ["Id", "Other"]},
                                      {"type": "db", "fill": {"DbInstanceName": "Name"}, "find": ["Id"]},
                                      {"type": "db", "fill": {}, "find": ["Id"], "arn": "Arn"},
                                      {"type": "db", "fill": {}, "find": ["Id"], "when": ["Name"]}])
def test_a_source_naming_no_resource_the_way_the_generator_writes_one_fails_validation(resource):
    document = json.loads(OUTPUT.read_text())
    broken = {**document["sourceMembers"], "rds:CreateDBInstanceReadReplica": {
        "rds:DatabaseClass": {"member": "DBInstanceClass", "sources": [resource]}}}
    assert any(problem.startswith("sourceMembers is not")
               for problem in validate({**document, "sourceMembers": broken}))


def test_an_operation_authorized_as_another_action_is_read_from_its_vendored_members():
    source = {"operation": "CheckAuthorization", "action": "airflow:AccessAirflowResource",
              "parameters": ["ResourceType", "TeamNames"], "lists": ["TeamNames"]}
    model = r.parameter_model(source)
    assert list(model["operations"]) == ["AccessAirflowResource"]
    named = {key: r.named_member("airflow:AccessAirflowResource", key, {"source": model}, listed)
             for key, listed in (("airflow:ResourceType", False), ("airflow:TeamNames", True))}
    assert named == {"airflow:ResourceType": ("source", "ResourceType"), "airflow:TeamNames": ("source", "TeamNames")}


def test_the_airflow_access_check_reads_each_key_the_guide_gives_and_the_values_it_lists():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    source = json.loads(r.PARAMETER_SOURCES["airflow"]["source"].read_text(encoding="utf-8"))
    assert table["members"][source["action"]] == {
        entry["key"]: ["?" + entry["key"].split(":", 1)[1]] for entry in sorted(source["keys"], key=lambda e: e["key"])}
    assert {key: values for key, values in table["keyValues"].items() if key.startswith("airflow:")} == {
        entry["key"]: entry["values"] for entry in source["keys"] if "values" in entry}


def test_the_airflow_access_check_is_authorized_as_the_action_its_records_name():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    assert table["operationActions"] == {"airflow:CheckAuthorization": "airflow:AccessAirflowResource"}
    with pytest.raises(ValueError, match="takes no key"):
        r.operation_actions({"airflow:CreateEnvironment": ["aws:RequestTag/${TagKey}"]})


def test_values_of_a_key_no_action_takes_are_refused():
    with pytest.raises(ValueError, match="no action takes it"):
        r.key_values({"airflow:AccessAirflowResource": ["airflow:ResourceId"]}, r.REPO_ROOT)


def engine_model(documentation: str | None, operation: str = "CreateDBInstance") -> dict:
    member = {"shape": "String", **({"documentation": documentation} if documentation else {})}
    return {"operations": {operation: {"input": {"shape": "Request"}}},
            "shapes": {"Request": {"type": "structure", "members": {"Engine": member}}}}


def test_a_key_whose_row_names_a_request_member_has_the_values_every_model_lists_for_it():
    table = json.loads(r.OUTPUT.read_text(encoding="utf-8"))
    row = next(entry["row"] for grant in r.CONDITION_SOURCES["rds"]
               for entry in json.loads(grant["source"].read_text(encoding="utf-8"))["keys"]
               if entry["key"] == "rds:DatabaseEngine")
    named = r.REFERRED_VALUES_RE.search(row)
    assert named.groupdict() == {"member": "engine", "operation": "CreateDBInstance"}
    assert {"mysql", "aurora-postgresql", "docdb", "neptune"} <= set(table["keyValues"]["rds:DatabaseEngine"])

    listed = ("<p>The engine, <code>EngineVersion</code> aside.</p> <p>Valid Values:</p> <ul> <li> <p> "
              "<code>mysql</code> (for MySQL)</p> </li> <li> <p> <code>postgres</code> </p> </li> </ul>")
    models = {"rds": engine_model(listed), "docdb": engine_model("<p>Valid value: <code>docdb</code> </p>"),
              "other": engine_model(None, "CreateOther")}
    assert r.referred_values("rds:DatabaseEngine", named, models) == ["docdb", "mysql", "postgres"]
    with pytest.raises(ValueError, match="docdb lists no values of the engine of CreateDBInstance"):
        r.referred_values("rds:DatabaseEngine", named, {**models, "docdb": engine_model("<p>The engine.</p>")})
    with pytest.raises(ValueError, match="no model has CreateDBInstance"):
        r.referred_values("rds:DatabaseEngine", named, {"other": models["other"]})


def test_a_page_naming_the_header_giving_a_key_reads_the_member_botocore_sends_in_it(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    key = "s3express:x-amz-server-side-encryption-aws-kms-key-id"
    page = tmp_path / "keys.json"
    page.write_text(json.dumps({"keys": [
        {"key": key, "header": "x-amz-server-side-encryption-aws-kms-key-id", "operations": ["CreateSession"]}]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "s3express", [{"model": "s3", "source": page}])
    service = r.vendored_service("s3express")
    assert service["request"] == {key: {"CreateSession": "^x-amz-server-side-encryption-aws-kms-key-id"}}
    monkeypatch.setitem(r.SERVICES, "s3express", service)
    model = {"metadata": {"protocol": "rest-xml"}, "operations": {
        "CreateSession": {"input": {"shape": "CreateSessionRequest"}},
        "PutObject": {"input": {"shape": "CreateSessionRequest"}}}, "shapes": {
        "CreateSessionRequest": {"type": "structure", "members": {
            "Bucket": {"shape": "S", "location": "uri", "locationName": "Bucket"},
            "SSEKMSKeyId": {"shape": "S", "location": "header",
                            "locationName": "x-amz-server-side-encryption-aws-kms-key-id"}}},
        "S": {"type": "string"}}}
    actions = {"s3express:CreateSession": [key], "s3express:PutObject": [key]}

    # The member in that header, on the operation the page names alone.
    assert list(r._located("s3express", model, actions)) == [
        ("s3express:CreateSession", key, "^x-amz-server-side-encryption-aws-kms-key-id", "S",
         {"^x-amz-server-side-encryption-aws-kms-key-id": "SSEKMSKeyId"})]
    del model["shapes"]["CreateSessionRequest"]["members"]["SSEKMSKeyId"]
    with pytest.raises(ValueError, match="its request has no"):
        list(r._located("s3express", model, actions))


def test_the_vendored_table_reads_the_s3_express_keys_the_user_guide_gives():
    document = json.loads(OUTPUT.read_text())
    key = "s3express:x-amz-server-side-encryption-aws-kms-key-id"
    assert document["members"]["s3express:CreateSession"][key] == ["^x-amz-server-side-encryption-aws-kms-key-id"]
    assert document["arnKeyResources"]["s3express:CreateSession"][key] == {"namespace": "kms", "type": "key"}
    assert document["members"]["s3express:PutBucketInventoryConfiguration"] == {
        "s3express:InventoryAccessibleOptionalFields":
            document["members"]["s3:PutBucketInventoryConfiguration"]["s3:InventoryAccessibleOptionalFields"]}
    assert key not in document["members"].get("s3express:PutObject", {})


def named_members_model() -> dict:
    """A JSON service whose requests hold members of the same names at different depths."""
    def structure(**members: str) -> dict:
        return {"type": "structure", "members": {name: {"shape": shape} for name, shape in members.items()}}

    return {"metadata": {"protocol": "json"},
            "operations": {"Train": {"input": {"shape": "TrainIn"}}, "Host": {"input": {"shape": "HostIn"}},
                           "Stop": {"input": {"shape": "StopIn"}}, "Ping": {}},
            "shapes": {"S": {"type": "string"},
                       "TrainIn": structure(Cluster="Cluster", KmsKeyId="S", JobOutputConfig="Output"),
                       "Cluster": structure(InstanceType="S", Groups="Groups"),
                       "Groups": {"type": "list", "member": {"shape": "Group"}}, "Group": structure(InstanceType="S"),
                       "Output": structure(KmsKeyId="S"),
                       "HostIn": structure(Variants="Variants", KmsKeyId="S"),
                       "Variants": {"type": "list", "member": {"shape": "Variant"}},
                       "Variant": structure(ModelName="S", InstanceType="S"), "StopIn": structure(Name="S")}}


def test_a_key_given_by_its_members_names_is_read_wherever_a_request_holds_one(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    model_arn = "arn:${Partition}:svc:${Region}:${Account}:model/${ModelName}"
    page = tmp_path / "keys.json"
    page.write_text(json.dumps({"keys": [
        {"key": "svc:InstanceTypes", "anywhere": ["InstanceType"]},
        {"key": "svc:ModelArn", "anywhere": ["ModelName"], "type": "model", "arn": model_arn},
        {"key": "svc:OutputKey", "anywhere": ["*Output*.KmsKeyId"]},
        {"key": "svc:VolumeKey", "anywhere": ["VolumeKmsKeyId"], "paths": {"Host": ["KmsKeyId"]}}]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "svc", [{"model": "svc", "source": page}])
    service = r.vendored_service("svc")
    assert service["resources"] == {"svc:ModelArn": {"type": "model", "arn": model_arn}}
    monkeypatch.setitem(r.SERVICES, "svc", service)
    model = named_members_model()
    listed = sorted(service["request"])
    reference = {"Actions": [{"Name": name, "ActionConditionKeys": listed} for name in ("Host", "Ping", "Stop", "Train")]}

    # An action takes the keys its request has a member of, the reference's other actions none.
    actions = r.action_keys("svc", reference, {"svc": model})
    assert actions == {"svc:Host": ["svc:InstanceTypes", "svc:ModelArn", "svc:VolumeKey"],
                       "svc:Train": ["svc:InstanceTypes", "svc:OutputKey"]}
    # A member at the top level belongs to the key of the operation whose page says so, and to none where none does.
    members = request_members("svc", model, actions, "svc")
    assert members == {
        "svc:Host": {"svc:InstanceTypes": ["Variants.*.InstanceType"], "svc:ModelArn": ["Variants.*.ModelName"],
                     "svc:VolumeKey": ["KmsKeyId"]},
        "svc:Train": {"svc:InstanceTypes": ["Cluster.Groups.*.InstanceType", "Cluster.InstanceType"],
                      "svc:OutputKey": ["JobOutputConfig.KmsKeyId"]}}


def test_each_member_naming_a_resource_of_a_pages_type_gives_its_key_an_arn(monkeypatch, tmp_path):
    import regen_request_condition_keys as r
    template = "arn:${Partition}:svc:${Region}:${Account}:template/${TemplateId}"
    monkeypatch.setattr(r, "REQUEST_RESOURCES", arn_key_table(tmp_path, {
        "svc:UpdateService": {"resources": [SERVICE]}}))
    key = "svc:TemplateArns"
    members = {"svc:Host": {key: ["Shadow.*.Template", "Variants.*.Template"]}}

    def paged(resource):
        monkeypatch.setitem(r.SERVICES, "svc", {**r.NO_SERVICE, "resources": {key: resource},
                                                "request": {key: {None: r.Everywhere(("Template",), {})}}})

    paged({"type": "template", "arn": template})
    assert r.arn_key_resources(members, {key: ["ArrayOfARN"]}) == {"svc:Host": {key: {
        "type": "template", "each": ["Shadow.*.Template", "Variants.*.Template"]}}}
    # One the page gives another ARN than the table, or an ARN of two variables, is refused.
    paged({"type": "template", "arn": template.replace("template/", "templates/")})
    with pytest.raises(ValueError, match="which the request resources table gives as"):
        r.arn_key_resources(members, {key: ["ArrayOfARN"]})
    paged({"type": "service", "arn": SERVICE_ARN})
    with pytest.raises(ValueError, match="not that ARN of one variable"):
        r.arn_key_resources(members, {key: ["ArrayOfARN"]})


def test_the_vendored_table_reads_what_a_sagemaker_request_names_at_every_depth():
    document = json.loads(OUTPUT.read_text())
    members, resources = document["members"], document["arnKeyResources"]
    assert members["sagemaker:CreateTrainingJob"]["sagemaker:InstanceTypes"] == [
        "DebugRuleConfigurations.*.InstanceType", "ProfilerRuleConfigurations.*.InstanceType",
        "ResourceConfig.InstanceGroups.*.InstanceType", "ResourceConfig.InstancePreferences.*.InstanceType",
        "ResourceConfig.InstanceType"]
    assert members["sagemaker:CreateModel"]["sagemaker:NetworkIsolation"] == ["EnableNetworkIsolation"]
    for operation in ("CreateModel", "CreateTrainingJob"):
        assert members[f"sagemaker:{operation}"]["sagemaker:VpcSubnets"] == ["VpcConfig.Subnets.*"]
        assert members[f"sagemaker:{operation}"]["sagemaker:VpcSecurityGroupIds"] == ["VpcConfig.SecurityGroupIds.*"]
    # A volume's key, which three requests name at their top level, is not the output's.
    assert members["sagemaker:CreateEndpointConfig"]["sagemaker:VolumeKmsKeyArn"] == ["KmsKeyId"]
    assert members["sagemaker:CreateDomain"]["sagemaker:VolumeKmsKeyArn"] == ["HomeEfsFileSystemKmsKeyId", "KmsKeyId"]
    assert members["sagemaker:CreateTrainingJob"]["sagemaker:VolumeKmsKeyArn"] == ["ResourceConfig.VolumeKmsKeyId"]
    assert members["sagemaker:CreateTrainingJob"]["sagemaker:OutputKmsKeyArn"] == ["OutputDataConfig.KmsKeyId"]
    # Every model an endpoint configuration names is one of the key's, as is each key of KMS as KMS finds it.
    assert resources["sagemaker:CreateEndpointConfig"] == {
        "sagemaker:ModelArn": {"type": "model", "each": members["sagemaker:CreateEndpointConfig"]["sagemaker:ModelArn"]},
        "sagemaker:VolumeKmsKeyArn": {"namespace": "kms", "type": "key"}}
    assert "ShadowProductionVariants.*.ModelName" in resources["sagemaker:CreateEndpointConfig"][
        "sagemaker:ModelArn"]["each"]
    # An operation whose request has no member of a key's takes no key of it.
    assert "sagemaker:InstanceTypes" not in document["actions"].get("sagemaker:CreateModel", [])


def test_a_key_of_what_the_resources_a_request_names_are_configured_with_is_read_from_their_records(monkeypatch):
    key, named = "glue:SubnetIds", {"names": {"Make": "Connections.Names"}, "type": "connection",
                                    "member": "Network.SubnetId", "vpc": False}
    monkeypatch.setitem(r.SERVICES, "glue", {**r.NO_SERVICE, "models": {key: "glue"}, "namedRecords": {key: named}})
    model = {"metadata": {"protocol": "json"}, "operations": {"Make": {"input": {"shape": "In"}}},
             "shapes": {"In": {"type": "structure", "members": {"Connections": {"shape": "Named"}}},
                        "Named": {"type": "structure", "members": {"Names": {"shape": "Names"}}},
                        "Names": {"type": "list", "member": {"shape": "Name"}}, "Name": {"type": "string"}}}
    monkeypatch.setattr(r, "_model", lambda data, client: model)
    assert r.named_record_keys({"glue:Make": [key], "glue:Read": []}, None) == {"glue:Make": {key: {
        "names": "Connections.Names.*", "type": "connection", "member": "Network.SubnetId", "vpc": False}}}
    named["type"] = "network"
    with pytest.raises(ValueError, match="has no ARN format"):
        r.named_record_keys({"glue:Make": [key]}, None)
    named["names"] = {"Make": "Connections.Listed"}
    with pytest.raises(ValueError, match="no string and no list of strings"):
        r.named_record_keys({"glue:Make": [key]}, None)


def test_a_key_a_request_says_itself_is_read_from_the_record_only_where_a_request_names_one(monkeypatch):
    key, named = "organizations:PolicyType", {"names": {"Attach": "PolicyId"}, "type": "policy", "member": "Type",
                                              "vpc": False, "refused": True}
    monkeypatch.setitem(r.SERVICES, "organizations", {
        **r.NO_SERVICE, "models": {key: "organizations"}, "namedRecords": {key: named},
        "request": {key: {"Create": ("Type",)}}})
    model = {"metadata": {"protocol": "json"}, "operations": {"Attach": {"input": {"shape": "In"}}},
             "shapes": {"In": {"type": "structure", "members": {"PolicyId": {"shape": "Id"}}}, "Id": {"type": "string"}}}
    monkeypatch.setattr(r, "_model", lambda data, client: model)
    asked = {"organizations:Attach": [key], "organizations:Create": [key]}
    assert r.named_record_keys(asked, None) == {"organizations:Attach": {key: {
        "names": "PolicyId", "type": "policy", "member": "Type", "vpc": False, "refused": True}}}


def test_a_request_on_a_policy_of_an_organization_has_the_type_of_the_policy():
    document = json.loads(OUTPUT.read_text())
    key = "organizations:PolicyType"
    for operation, member in (("CreatePolicy", "Type"), ("ListPolicies", "Filter"), ("EnablePolicyType", "PolicyType")):
        assert document["members"][f"organizations:{operation}"] == {key: [member]}
        assert f"organizations:{operation}" not in document["namedRecordKeys"]
    for operation, names in (("AttachPolicy", "PolicyId"), ("DeletePolicy", "PolicyId"), ("TagResource", "ResourceId")):
        assert f"organizations:{operation}" not in document["members"]
        assert document["namedRecordKeys"][f"organizations:{operation}"] == {
            key: {"names": names, "type": "policy", "member": "Type", "vpc": False, "refused": True}}
        unread = {action: read for action, read in document["namedRecordKeys"].items()
                  if action != f"organizations:{operation}"}
        assert any("does not give organizations:PolicyType" in problem
                   for problem in r.validate({**document, "namedRecordKeys": unread}))
    refused = {**document["namedRecordKeys"], "organizations:AttachPolicy": {
        key: {**document["namedRecordKeys"]["organizations:AttachPolicy"][key], "refused": False}}}
    assert any("namedRecordKeys is not" in problem
               for problem in r.validate({**document, "namedRecordKeys": refused}))


def test_a_key_that_is_its_caller_is_read_from_the_record_only_where_a_request_may_name_one(monkeypatch):
    key, named = "redshift-data:owner", {"names": {"Run": "SessionId"}, "type": "session", "member": "OwnerUserId",
                                         "vpc": False, "refused": True}
    monkeypatch.setitem(r.SERVICES, "redshift-data", {
        **r.NO_SERVICE, "models": {key: "redshift-data"}, "namedRecords": {key: named},
        "callerUsers": {key: {"Run": None, "List": "RoleLevel"}}})
    model = {"metadata": {"protocol": "json"},
             "operations": {"Run": {"input": {"shape": "In"}}, "List": {"input": {"shape": "Listing"}}},
             "shapes": {"In": {"type": "structure", "members": {"SessionId": {"shape": "Id"}}}, "Id": {"type": "string"},
                        "Listing": {"type": "structure", "members": {"RoleLevel": {"shape": "Flag"}}},
                        "Flag": {"type": "boolean"}}}
    monkeypatch.setattr(r, "_model", lambda data, client: model)
    asked = {"redshift-data:Run": [key], "redshift-data:List": [key]}
    # A service that refuses a request naming none it has finds it by that name, so that its type needs no ARN format.
    assert r.named_record_keys(asked, None) == {"redshift-data:Run": {key: {
        "names": "SessionId", "type": "session", "member": "OwnerUserId", "vpc": False, "refused": True}}}
    assert r.caller_user_keys(asked, None) == {"redshift-data:Run": {key: {}},
                                               "redshift-data:List": {key: {"roleLevel": "RoleLevel"}}}
    model["shapes"]["Flag"]["type"] = "string"
    with pytest.raises(ValueError, match="which is no boolean in its JSON body"):
        r.caller_user_keys(asked, None)


def test_a_request_on_an_identity_store_a_user_or_a_group_has_its_region_and_issuers():
    document = json.loads(OUTPUT.read_text())
    named = document["namedRecordKeys"]
    region = {"identitystore:PrimaryRegion": {"names": "IdentityStoreId", "type": "Identitystore",
                                              "member": "PrimaryRegion", "vpc": False, "refused": True}}
    assert named["identitystore:CreateUser"] == named["identitystore:ListGroups"] == region
    for kind in ("User", "Group"):
        issuers = {f"identitystore:{kind}ExternalIdIssuers": {
            "names": f"{kind}Id", "type": kind, "member": "ExternalIds.Issuer", "vpc": False, "refused": True}}
        for verb in ("Delete", "Describe", "Update"):
            assert named[f"identitystore:{verb}{kind}"] == region | issuers
    assert not any("ReservedUserId" in key for keys in named.values() for key in keys)
    for action in ("identitystore:UpdateUser", "identitystore:CreateGroup"):
        unread = {other: read for other, read in named.items() if other != action}
        assert any("does not give the identitystore keys" in problem
                   for problem in r.validate({**document, "namedRecordKeys": unread}))


def test_a_request_on_a_statement_or_a_session_of_the_data_api_has_whose_it_is():
    document = json.loads(OUTPUT.read_text())
    statement, session = "redshift-data:statement-owner-iam-userid", "redshift-data:session-owner-iam-userid"
    assert {action: keys for action, keys in document["callerUserKeys"].items()
            if action.startswith("redshift-data:")} == {
        "redshift-data:BatchExecuteStatement": {session: {}}, "redshift-data:ExecuteStatement": {session: {}},
        "redshift-data:ListSessions": {session: {"roleLevel": "RoleLevel"}},
        "redshift-data:ListStatements": {statement: {"roleLevel": "RoleLevel"}}}
    for operation, key, name, kind in (("DescribeStatement", statement, "Id", "statement"),
                                       ("ExecuteStatement", session, "SessionId", "session")):
        assert document["namedRecordKeys"][f"redshift-data:{operation}"] == {
            key: {"names": name, "type": kind, "member": "OwnerUserId", "vpc": False, "refused": True}}
        unread = {action: read for action, read in document["namedRecordKeys"].items()
                  if action != f"redshift-data:{operation}"}
        assert any("does not give the redshift-data owner keys" in problem
                   for problem in r.validate({**document, "namedRecordKeys": unread}))
    owned = document["callerUserKeys"]
    assert any("does not give the redshift-data owner keys" in problem for problem in r.validate(
        {**document, "callerUserKeys": {**owned, "redshift-data:ListStatements": {statement: {}}}}))
    for wrong in ({"redshift-data:ListTables": {statement: {}}},
                  {"redshift-data:ListStatements": {statement: {"by": "Id"}}}):
        assert any("callerUserKeys is not" in problem
                   for problem in r.validate({**document, "callerUserKeys": {**owned, **wrong}}))


def test_a_request_within_a_connect_instance_has_the_instance_s_id_and_what_its_path_names():
    document = json.loads(OUTPUT.read_text())
    members = document["members"]
    assert members["connect:DescribeInstance"] == {"connect:InstanceId": ["/InstanceId"]}
    assert members["connect:UpdateInstanceAttribute"] == {
        "connect:AttributeType": ["/AttributeType"], "connect:InstanceId": ["/InstanceId"]}
    assert members["connect:AssociateInstanceStorageConfig"]["connect:StorageResourceType"] == ["ResourceType"]
    assert members["connect:DisassociateInstanceStorageConfig"]["connect:StorageResourceType"] == ["?resourceType"]
    assert document["addressForms"]["connect:InstanceId"] == "arnId"


def test_a_job_s_network_is_that_of_the_connections_its_request_names():
    document = json.loads(OUTPUT.read_text())
    keys = {"glue:SecurityGroupIds", "glue:SubnetIds", "glue:VpcIds"}
    for operation, names in (("CreateJob", "Connections.Connections.*"),
                             ("UpdateJob", "JobUpdate.Connections.Connections.*")):
        read = document["namedRecordKeys"][f"glue:{operation}"]
        assert set(document["actions"][f"glue:{operation}"]) == set(read) == keys
        assert {entry["names"] for entry in read.values()} == {names}
        assert [key for key, entry in read.items() if entry["vpc"]] == ["glue:VpcIds"]
        # No member of the request holds one.
        assert f"glue:{operation}" not in document["members"]
        unread = {**document["namedRecordKeys"], f"glue:{operation}": {}}
        assert any("do not give glue:VpcIds" in problem
                   for problem in r.validate({**document, "namedRecordKeys": unread}))
    assert any("namedRecordKeys is not" in problem for problem in r.validate(
        {**document, "namedRecordKeys": {"glue:DeleteJob": document["namedRecordKeys"]["glue:CreateJob"]}}))
    # A path that ends at the list names none of its elements.
    listed = {key: {**read, "names": "Connections.Connections"}
              for key, read in document["namedRecordKeys"]["glue:CreateJob"].items()}
    assert any("namedRecordKeys is not" in problem for problem in r.validate(
        {**document, "namedRecordKeys": {**document["namedRecordKeys"], "glue:CreateJob": listed}}))


def test_a_key_the_guide_gives_as_the_vpc_of_the_subnets_is_read_from_them_and_from_the_stored_function(monkeypatch):
    key = "lambda:VpcIds"
    vpc_of = {"subnets": "VpcConfig.SubnetIds", "absent": "VpcConfig", "stored": frozenset({"Update"})}
    monkeypatch.setitem(r.SERVICES, "lambda", {**r.NO_SERVICE, "models": {key: "lambda"}, "operations": {
        key: frozenset({"Create", "Update"})}, "vpcOf": {key: vpc_of}})
    lists = {"type": "list", "member": {"shape": "SubnetId"}}
    model = {"metadata": {"protocol": "rest-json"},
             "operations": {"Create": {"input": {"shape": "In"}}, "Update": {"input": {"shape": "In"}}},
             "shapes": {"In": {"type": "structure", "members": {"VpcConfig": {"shape": "Vpc"}}},
                        "Vpc": {"type": "structure", "members": {"SubnetIds": {"shape": "SubnetIdList"}}},
                        "SubnetIdList": lists, "SubnetId": {"type": "string"}}}
    monkeypatch.setattr(r, "_model", lambda data, client: model)
    actions = {"lambda:Create": [key], "lambda:Update": [key]}
    assert r.vpc_of_members(actions, None) == {
        "lambda:Create": {key: {"subnets": "VpcConfig.SubnetIds", "absent": "VpcConfig", "stored": False}},
        "lambda:Update": {key: {"subnets": "VpcConfig.SubnetIds", "absent": "VpcConfig", "stored": True}}}
    # The subnets must be a list of strings in botocore's model, else the run fails.
    lists["member"]["shape"] = "Number"
    model["shapes"]["Number"] = {"type": "integer"}
    with pytest.raises(ValueError, match="not a list of strings"):
        r.vpc_of_members(actions, None)
    lists["member"]["shape"] = "SubnetId"
    del model["shapes"]["In"]["members"]["VpcConfig"]
    with pytest.raises(ValueError, match="does not model|does not carry"):
        r.vpc_of_members(actions, None)


def test_the_vendored_table_gives_the_vpc_of_the_subnets_on_both_operations():
    document = json.loads(OUTPUT.read_text())
    assert document["actions"]["lambda:CreateFunction"].count("lambda:VpcIds") == 1
    assert document["actions"]["lambda:UpdateFunctionConfiguration"].count("lambda:VpcIds") == 1
    assert document["vpcOf"]["lambda:UpdateFunctionConfiguration"]["lambda:VpcIds"]["stored"] is True
    assert document["vpcOf"]["lambda:CreateFunction"]["lambda:VpcIds"]["stored"] is False
    assert "lambda:VpcIds" not in document["members"]["lambda:CreateFunction"]


def shard_model() -> dict:
    """A query request with a list of structures, one of values, and members a boolean key is given by together."""
    return {"metadata": {"protocol": "query"}, "operations": {"Create": {"input": {"shape": "Message"}}}, "shapes": {
        "Message": {"type": "structure", "members": {
            "Mode": {"shape": "String"}, "Shards": {"shape": "Shards"}, "Zones": {"shape": "Zones"}}},
        "Shards": {"type": "list", "member": {"shape": "Shard", "locationName": "Shard"}},
        "Shard": {"type": "structure", "members": {"Replicas": {"shape": "Integer"}}},
        "Zones": {"type": "list", "member": {"shape": "String", "locationName": "Zone"}},
        "String": {"type": "string"}, "Integer": {"type": "integer"}}}


@pytest.mark.parametrize("path, carried", [
    ("Shards.count()", ("Shards.Shard.count()", "Shards")), ("Zones.distinct()", ("Zones.Zone.distinct()", "Zones"))])
def test_a_list_may_be_counted_in_a_flat_form(path, carried):
    assert r.flat_carried(shard_model(), "Message", path, "query") == carried
    assert r._input_path(shard_model(), "Message", path) == path


def test_what_is_no_list_is_not_counted():
    with pytest.raises(ValueError, match="counts what is no list"):
        r.flat_carried(shard_model(), "Message", "Mode.count()", "query")


def test_a_place_of_a_list_is_read_from_a_json_body_alone():
    model = {"shapes": {"Start": {"members": {"tagList": {"shape": "Tags"}, "name": {"shape": "Tag"}}},
                        "Tags": {"type": "list", "member": {"shape": "Tag"}}, "Tag": {"type": "string"}}}
    assert r.carried_member(model, "Start", "tagList.at(0)", False) == ("tagList.at(0)", "Tag")
    assert r._input_path(model, "Start", "tagList.at(0)") == "tagList.at(0)"
    with pytest.raises(ValueError, match="no list of a JSON body"):
        r.carried_member(model, "Start", "tagList.at(0)", True)
    with pytest.raises(ValueError, match="no list of a JSON body"):
        r.carried_member(model, "Start", "name.at(0)", False)
    with pytest.raises(ValueError, match="steps into a member of the list tagList"):
        r.flat_carried(model, "Start", "tagList.at(0)", "query")


@pytest.mark.parametrize("path", ["Zones.count()", "Shards.distinct()"])
def test_a_list_is_counted_by_what_it_holds(path):
    with pytest.raises(ValueError, match="counts the "):
        r.flat_carried(shard_model(), "Message", path, "query")


CASES = [{"when": {"Mode": ["on"]}, "value": "true"}, {"when": {"Mode": [""], "Shards.count()": [">1"]}, "value": "true"}]


def test_the_cases_of_a_key_name_its_members_as_the_request_carries_them(monkeypatch):
    service = {**r.NO_SERVICE, "cases": {"svc:Several": {"Create": CASES}}}
    monkeypatch.setitem(r.SERVICES, "svc", service)
    members = {"svc:Create": {"svc:Several": ["Mode", "Shards.Shard.count()"], "svc:Mode": ["Mode"]},
               "svc:Modify": {"svc:Several": ["Mode"]}}
    inputs = {"svc:Create": {"Shards.Shard.count()": "Shards.count()"}}
    # A key, or an operation, that no page gives cases for has none.
    assert r.member_cases(members, inputs) == {"svc:Create": {"svc:Several": [
        CASES[0], {"when": {"Mode": [""], "Shards.Shard.count()": [">1"]}, "value": "true"}]}}


def test_a_case_of_a_member_its_key_is_not_read_from_is_refused(monkeypatch):
    monkeypatch.setitem(r.SERVICES, "svc", {**r.NO_SERVICE, "cases": {"svc:Several": {"Create": CASES}}})
    with pytest.raises(ValueError, match=r"gives svc:Several by Shards.count\(\) of svc:Create, which it is not read"):
        r.member_cases({"svc:Create": {"svc:Several": ["Mode"]}}, {})


def test_a_vendored_page_gives_each_operation_its_members_cases_and_default(monkeypatch, tmp_path):
    page = tmp_path / "keys.json"
    page.write_text(json.dumps({"keys": [
        {"key": "svc:Several", "request": {"Create": {"paths": ["Mode", "Shards.count()"], "cases": CASES},
                                           "Modify": {"paths": ["Mode"]}},
         "default": "false", "defaultOperations": ["Create"]},
        {"key": "svc:Several", "operationValues": {"Scale": "false"}}]}))
    monkeypatch.setitem(r.CONDITION_SOURCES, "svc", [{"model": "svc", "source": page}])
    service = r.vendored_service("svc")
    assert service["cases"] == {"svc:Several": {"Create": CASES}}
    assert service["defaults"]["svc:Several"] == {"value": "false", "always": [], "alwaysValue": None,
                                                  "operations": ["Create", "Modify"], "defaultOperations": ["Create"],
                                                  "unless": None}
    assert service["operationValues"] == {"svc:Several": {"Scale": "false"}}


def test_the_entries_of_a_flat_form_are_not_checked_one_by_one():
    members = {"svc:Create": {"svc:Replicas": ["Limits.Replicas", "Limits.Shards.*.Replicas"]}}
    types = {"svc:Replicas": ["Numeric"]}
    assert r.nested_entries(members, types, {"svc:Create": "rest-json"}) == {"svc:Create": ["Limits", "Limits.Shards.*"]}
    assert r.nested_entries(members, types, {"svc:Create": "query"}) == {}


def test_the_vendored_table_reads_each_elasticache_key_the_reference_defines_where_a_request_gives_it():
    document = json.loads(OUTPUT.read_text())
    members, defaults, cases = document["members"], document["memberDefaults"], document["memberCases"]
    create, modify = "elasticache:CreateReplicationGroup", "elasticache:ModifyReplicationGroup"
    read = {key for action, keys in members.items() if action.startswith("elasticache:") for key in keys}
    vendored = json.loads(r.fetch_elasticache_conditions.OUTPUT.read_text())
    assert read - {"aws:RequestTag/${TagKey}", "aws:TagKeys"} == {entry["key"] for entry in vendored["keys"]}
    assert members[create]["elasticache:NumNodeGroups"] == ["NodeGroupConfiguration.NodeGroupConfiguration.count()",
                                                            "NumNodeGroups"]
    assert document["inputMembers"][create]["NodeGroupConfiguration.NodeGroupConfiguration.count()"] \
        == "NodeGroupConfiguration.count()"
    assert defaults[create] == {
        "elasticache:AtRestEncryptionEnabled": "false", "elasticache:AuthTokenEnabled": "false",
        "elasticache:ClusterModeEnabled": "false", "elasticache:EngineType": "redis",
        "elasticache:MultiAZEnabled": "false", "elasticache:TransitEncryptionEnabled": "false"}
    # A change that says nothing of them leaves the group as it is, which no page gives the key as.
    assert defaults[modify] == {"elasticache:AuthTokenEnabled": "false"}
    assert cases["elasticache:CreateCacheCluster"]["elasticache:AuthTokenEnabled"] == [
        {"when": {"AuthToken": ["*"]}, "value": "true"}, {"when": {"AuthToken": [""]}, "value": "false"}]


@pytest.mark.parametrize("held", [
    [], [{"when": {}, "value": "true"}], [{"when": {"AuthToken": ["*"]}, "value": "on"}],
    [{"when": {"AuthToken": []}, "value": "true"}], [{"when": {"Token": ["*"]}, "value": "true"}],
    [{"when": {"AuthToken": ["*"]}}]])
def test_a_table_whose_cases_are_malformed_is_refused(held):
    document = json.loads(OUTPUT.read_text())
    document["memberCases"]["elasticache:CreateCacheCluster"]["elasticache:AuthTokenEnabled"] = held
    assert validate(document) == ["memberCases is not, for each boolean key it gives, cases of what members the key is "
                                  "read from hold, each with true or false"]


def test_a_table_giving_no_transit_encryption_by_its_mode_is_refused():
    document = json.loads(OUTPUT.read_text())
    del document["memberCases"]["elasticache:ModifyReplicationGroup"]["elasticache:TransitEncryptionEnabled"][0]
    assert validate(document) == ["elasticache:ModifyReplicationGroup does not give "
                                  "elasticache:TransitEncryptionEnabled as true for a TransitEncryptionMode of required"]
