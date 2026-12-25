package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.autoscaling.AutoScalingLaunchRequests.Template;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AutoScalingLaunchRequestsTest {

    private static final String POLICY = "MixedInstancesPolicy.LaunchTemplate.";

    @Test
    void anOverrideLaunchesFromItsOwnTemplateAndItsOwnType() {
        assertEquals(List.of(new Template("lt-1", null, "3", "t3.small"), new Template(null, "arm", null, "t4g.small"),
                        new Template("lt-1", null, "3", null)),
                AutoScalingLaunchRequests.of(request(
                        POLICY + "LaunchTemplateSpecification.LaunchTemplateId", "lt-1",
                        POLICY + "LaunchTemplateSpecification.Version", "3",
                        POLICY + "Overrides.member.1.InstanceType", "t3.small",
                        POLICY + "Overrides.member.2.InstanceType", "t4g.small",
                        POLICY + "Overrides.member.2.LaunchTemplateSpecification.LaunchTemplateName", "arm",
                        POLICY + "Overrides.member.3.InstanceRequirements.VCpuCount.Min", "2"), ""));
    }

    @Test
    void aRequestNamingNoTemplateLaunchesFromNone() {
        assertEquals(List.of(), AutoScalingLaunchRequests.of(request("LaunchConfigurationName", "web"), ""));
        assertEquals(List.of(), AutoScalingLaunchRequests.of(request(
                POLICY + "Overrides.member.1.InstanceType", "t3.small"), ""));
    }

    @Test
    void aGroupLaunchesInEachOfItsSubnetsOrElseItsZones() {
        List<Template> templates = List.of(new Template("lt-1", "", "2", "t3.small"));

        assertEquals(List.of(launch("SubnetId", "subnet-a"), launch("SubnetId", "subnet-b")),
                AutoScalingLaunchRequests.launches(templates, List.of("subnet-a", "subnet-b"), List.of("us-east-1a"),
                        Map.of()));
        assertEquals(List.of(launch("Placement.AvailabilityZone", "us-east-1a")),
                AutoScalingLaunchRequests.launches(templates, List.of(), List.of("us-east-1a"), Map.of()));
        assertEquals(List.of(launch()), AutoScalingLaunchRequests.launches(templates, List.of(), List.of(), Map.of()));
    }

    @Test
    void aGroupsLaunchHasTheTagsItGivesItsInstances() {
        Map<String, String> tags = AutoScalingLaunchRequests.propagated(Map.of("owner", "dev", "team", "blue"),
                Map.of("owner", true, "team", false));

        assertEquals(List.of(launch().adding(Map.of("TagSpecification.1.ResourceType", "instance",
                        "TagSpecification.1.Tag.1.Key", "owner", "TagSpecification.1.Tag.1.Value", "dev"))),
                AutoScalingLaunchRequests.launches(List.of(new Template("lt-1", null, "2", "t3.small")), List.of(),
                        List.of(), tags));
    }

    @Test
    void onlyANumberedVersionStaysWhatItIs() {
        assertFalse(new Template("lt-1", null, "2", null).isMoving());
        assertTrue(new Template("lt-1", null, "$Latest", null).isMoving());
        assertTrue(new Template("lt-1", null, "$Default", null).isMoving());
        assertTrue(new Template("lt-1", null, "", null).isMoving());
    }

    private static SentRequest launch(String... place) {
        MultivaluedMap<String, String> launch = request("MinCount", "1", "MaxCount", "1",
                "LaunchTemplate.LaunchTemplateId", "lt-1", "LaunchTemplate.Version", "2", "InstanceType", "t3.small");
        launch.putAll(request(place));
        return SentRequest.form(launch);
    }

    private static MultivaluedMap<String, String> request(String... parameters) {
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        for (int position = 0; position < parameters.length; position += 2) {
            request.putSingle(parameters[position], parameters[position + 1]);
        }
        return request;
    }
}
