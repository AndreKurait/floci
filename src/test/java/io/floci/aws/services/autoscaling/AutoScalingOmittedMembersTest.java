package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.IamConditionContextResolver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** What the condition keys of an Auto Scaling group's requests hold, a launch template's version left out included. */
class AutoScalingOmittedMembersTest {

    private static final String VERSION_SPECIFIED = "autoscaling:LaunchTemplateVersionSpecified";
    private static final String MIXED = "MixedInstancesPolicy.LaunchTemplate.";

    /** "only if a launch template and the version number of the launch template are specified" */
    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "none", textBlock = """
            3        | true
            $Latest  | false
            $Default | false
            none     | false
            ' '      | false
            """)
    void aGroupsLaunchTemplateHasItsVersionSpecifiedByANumberAlone(String version, String specified) {
        for (String member : List.of("LaunchTemplate.", MIXED + "LaunchTemplateSpecification.")) {
            for (String template : List.of("LaunchTemplateId", "LaunchTemplateName")) {
                Map<String, String> request = new HashMap<>(Map.of(member + template, "a-template"));
                if (version != null) {
                    request.put(member + "Version", version);
                }
                for (String operation : List.of("CreateAutoScalingGroup", "UpdateAutoScalingGroup")) {
                    assertEquals(List.of(specified), keys(operation, request).get(VERSION_SPECIFIED),
                            operation + request);
                }
            }
        }
    }

    /** An override that names a template of its own launches its instance type from it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "none", textBlock = """
            7        | 2       | true
            7        | $Latest | false
            7        | none    | false
            none     | 2       | false
            $Default | 2       | false
            """)
    void everyTemplateOfAMixedInstancesPolicyNeedsANumber(String first, String second, String specified) {
        Map<String, String> request = new HashMap<>(Map.of(
                MIXED + "LaunchTemplateSpecification.LaunchTemplateId", "lt-1",
                MIXED + "LaunchTemplateSpecification.Version", "1",
                MIXED + "Overrides.member.1.InstanceType", "m5.large",
                MIXED + "Overrides.member.2.InstanceType", "c5.large",
                MIXED + "Overrides.member.2.LaunchTemplateSpecification.LaunchTemplateId", "lt-2",
                MIXED + "Overrides.member.3.LaunchTemplateSpecification.LaunchTemplateName", "third"));
        if (first != null) {
            request.put(MIXED + "Overrides.member.2.LaunchTemplateSpecification.Version", first);
        }
        if (second != null) {
            request.put(MIXED + "Overrides.member.3.LaunchTemplateSpecification.Version", second);
        }

        Map<String, List<String>> keys = keys("CreateAutoScalingGroup", request);

        assertEquals(List.of(specified), keys.get(VERSION_SPECIFIED));
        assertEquals(List.of("m5.large", "c5.large"), keys.get("autoscaling:InstanceTypes"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"CreateAutoScalingGroup", "UpdateAutoScalingGroup"})
    void aRequestThatNamesNoLaunchTemplateHasNoVersionToSpecify(String operation) {
        assertNull(keys(operation, Map.of("LaunchConfigurationName", "configuration")).get(VERSION_SPECIFIED));
    }

    @Test
    void theReservationsAndTheCapacityTypesAreThoseTheRequestLists() {
        String target = "CapacityReservationSpecification.CapacityReservationTarget.";
        String segments = "MixedInstancesPolicy.InstancesDistribution.DistributionSegments.member.";
        Map<String, List<String>> keys = keys("UpdateAutoScalingGroup", Map.of(
                target + "CapacityReservationIds.member.1", "cr-1", target + "CapacityReservationIds.member.2", "cr-2",
                target + "CapacityReservationResourceGroupArns.member.1", "a-group",
                segments + "1.TargetCapacityTypes.member.1", "on-demand",
                segments + "2.TargetCapacityTypes.member.1", "spot"));

        assertEquals(List.of("cr-1", "cr-2"), keys.get("autoscaling:CapacityReservationIds"));
        assertEquals(List.of("a-group"), keys.get("autoscaling:CapacityReservationResourceGroupArns"));
        assertEquals(List.of("on-demand", "spot"), keys.get("autoscaling:TargetCapacityTypes"));
        assertEquals(List.of("spot"), keys("StartInstanceRefresh", Map.of(
                "DesiredConfiguration." + segments + "1.TargetCapacityTypes.member.1", "spot"))
                .get("autoscaling:TargetCapacityTypes"));
        assertEquals(List.of("ec2.amazonaws.com"), keys("CreateAutoScalingGroup", Map.of("Operator.Principal",
                "ec2.amazonaws.com")).get("autoscaling:OperatorPrincipal"));
    }

    @Test
    void aDeleteThatDoesNotSayItIsForcedIsNone() {
        assertEquals(List.of("false"), keys("DeleteAutoScalingGroup", Map.of()).get("autoscaling:ForceDelete"));
        assertEquals(List.of("true"), keys("DeleteAutoScalingGroup", Map.of("ForceDelete", "true"))
                .get("autoscaling:ForceDelete"));
    }

    private static Map<String, List<String>> keys(String operation, Map<String, String> parameters) {
        Map<String, String> form = new HashMap<>(parameters);
        form.put("Action", operation);
        return IamConditionContextResolver.requestConditionsOfForm("autoscaling:" + operation, form,
                new AutoScalingOmittedMembers());
    }
}
