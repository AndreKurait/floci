package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The checks CloudFormation makes before provisioning, as measured on AWS: an activity's name of 81 characters is an
 * issue, named as DescribeEvents names it, one of 80 is not; a name given as a parameter is checked, one another
 * resource gives is not, nor a resource whose condition is false, nor a name the service alone refuses.
 */
class CfnEarlyValidationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void anActivityNamePastEightyCharactersIsAnIssue() throws Exception {
        String longName = "a".repeat(81);
        JsonNode resources = MAPPER.readTree("""
                {"Long": {"Type": "AWS::StepFunctions::Activity", "Properties": {"Name": "%s"}},
                 "Fits": {"Type": "AWS::StepFunctions::Activity", "Properties": {"Name": "%s"}},
                 "Spaced": {"Type": "AWS::StepFunctions::Activity", "Properties": {"Name": "bad name"}},
                 "ByParameter": {"Type": "AWS::StepFunctions::Activity", "Properties": {"Name": {"Ref": "N"}}},
                 "ByAttribute": {"Type": "AWS::StepFunctions::Activity",
                                 "Properties": {"Name": {"Fn::GetAtt": ["Other", "Name"]}}},
                 "Off": {"Type": "AWS::StepFunctions::Activity", "Condition": "No", "Properties": {"Name": "%s"}},
                 "Queue": {"Type": "AWS::SQS::Queue", "Properties": {"QueueName": "%s"}}}
                """.formatted(longName, "b".repeat(80), longName, longName));

        assertEquals(List.of("#/Name: expected maxLength: 80, actual: 81",
                        "#/Name: expected maxLength: 80, actual: 82"),
                CfnEarlyValidation.issues(resources, Map.of("No", false), Map.of("N", "c".repeat(82))));
        assertEquals(List.of(), CfnEarlyValidation.issues(MAPPER.readTree("{}"), Map.of(), Map.of()));
        assertEquals("Validation failed with 2 error(s). Call DescribeEvents to retrieve the full list of issues with"
                + " resource and property details, resolve each error, then retry the operation.",
                CfnEarlyValidation.failedReason(2));
    }
}
