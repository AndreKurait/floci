"""Tests for fetch_ssm_agent_heartbeat.py, on a file in the layout of the SSM Agent's client."""
import pytest

import fetch_ssm_agent_heartbeat as f

SOURCE = """package ssm

type UpdateInstanceInformationInput struct {
	AgentName *string

	// IPAddress is a sensitive parameter and its value will be
	// replaced with "sensitive" in string returned by UpdateInstanceInformationInput's
	// String and GoString methods.
	IPAddress *string

	// InstanceId is a required field
	InstanceId *string

	noSmithyDocumentSerde
}

type UpdateInstanceInformationOutput struct {
	// Token is a required field
	Token *string
}
"""


def test_copies_the_service_the_operation_and_the_required_members_of_its_request():
    built = f.build(lambda url: SOURCE)
    assert (built["service"], built["operation"], built["required"]) == (
        "ssm", "UpdateInstanceInformation", ["InstanceId"])


@pytest.mark.parametrize("source", ["", SOURCE.replace("package ssm\n", ""),
                                    SOURCE.replace("InstanceId is a required field", "InstanceId")])
def test_a_source_whose_layout_changed_is_refused(source):
    with pytest.raises(ValueError, match="its layout changed"):
        f.build(lambda url: source)


def test_a_changed_request_is_stale_and_a_changed_date_is_not():
    vendored = f.build(lambda url: SOURCE)
    vendored["_source"]["retrieved"] = "2000-01-01"
    assert not f.stale(vendored, SOURCE)
    assert f.stale(vendored, SOURCE.replace("InstanceId", "NodeId"))
