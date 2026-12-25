package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.ValidationFinding;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The checks CloudFormation makes before provisioning, as measured on AWS: an activity's name of 81 characters is an
 * issue, named as DescribeEvents names it, one of 80 is not; a name given as a parameter is checked, one another
 * resource gives is not, nor a resource whose condition is false, nor a name the service alone refuses.
 */
class CfnEarlyValidationTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final CfnEarlyValidation.TakenNames NONE_TAKEN = (logicalId, type, definition) -> Optional.empty();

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

        List<ValidationFinding> findings = CfnEarlyValidation.findings(resources, Map.of("No", false),
                Map.of("N", "c".repeat(82)), NONE_TAKEN, () -> Instant.EPOCH);
        assertEquals(List.of("Long PROPERTY_VALIDATION #/Name: expected maxLength: 80, actual: 81"
                                + " /Resources/Long/Properties/Name",
                        "ByParameter PROPERTY_VALIDATION #/Name: expected maxLength: 80, actual: 82"
                                + " /Resources/ByParameter/Properties/Name"),
                findings.stream().map(CfnEarlyValidationTest::text).toList());
        assertEquals(List.of(), CfnEarlyValidation.findings(MAPPER.readTree("{}"), Map.of(), Map.of(), NONE_TAKEN,
                () -> Instant.EPOCH));
        assertEquals("Validation failed with 2 error(s). Call DescribeEvents to retrieve the full list of issues with"
                + " resource and property details, resolve each error, then retry the operation.",
                CfnEarlyValidation.failedReason(2));
    }

    @Test
    void aTakenNameIsAFindingOfEachResourceWhoseConditionHolds() throws Exception {
        JsonNode resources = MAPPER.readTree("""
                {"One": {"Type": "AWS::S3::Bucket"}, "Two": {"Type": "AWS::S3::Bucket"},
                 "Free": {"Type": "AWS::S3::Bucket"}, "Off": {"Type": "AWS::S3::Bucket", "Condition": "No"}}
                """);

        List<ValidationFinding> findings = CfnEarlyValidation.findings(resources, Map.of("No", false), Map.of(),
                (logicalId, type, definition) -> "Free".equals(logicalId) ? Optional.empty()
                        : Optional.of("taken-" + logicalId), () -> Instant.EPOCH);

        assertEquals(List.of("One NAME_CONFLICT_VALIDATION Resource of type 'AWS::S3::Bucket' with identifier"
                        + " 'taken-One' already exists. /Resources/One",
                "Two NAME_CONFLICT_VALIDATION Resource of type 'AWS::S3::Bucket' with identifier 'taken-Two'"
                        + " already exists. /Resources/Two"),
                findings.stream().map(CfnEarlyValidationTest::text).toList());
    }

    @Test
    void aChangeSetNamesTheValidationsThatFailed() {
        ValidationFinding name = finding(CfnEarlyValidation.NAME_CONFLICT_VALIDATION);
        ValidationFinding property = finding(CfnEarlyValidation.PROPERTY_VALIDATION);

        assertEquals("The following hook(s)/validation failed: [AWS::EarlyValidation::ResourceExistenceCheck]. To"
                + " troubleshoot Early Validation errors, use the DescribeEvents API for detailed failure information.",
                CfnEarlyValidation.changeSetReason(List.of(name)));
        assertEquals("Validation failed with 2 error(s). The following validation(s) failed:"
                + " [AWS::EarlyValidation::ResourceExistenceCheck]. Call DescribeEvents for details.",
                CfnEarlyValidation.changeSetReason(List.of(name, name)));
        assertEquals("Validation failed with 2 error(s). The following validation(s) failed:"
                + " [AWS::EarlyValidation::PropertyValidation, AWS::EarlyValidation::ResourceExistenceCheck]. Call"
                + " DescribeEvents for details.", CfnEarlyValidation.changeSetReason(List.of(name, property)));
    }

    private static ValidationFinding finding(String validation) {
        return ValidationFinding.of(Instant.EPOCH, "One", "AWS::S3::Bucket", validation, "reason", "");
    }

    private static String text(ValidationFinding finding) {
        return String.join(" ", finding.logicalResourceId(), finding.validationName(), finding.reason(),
                finding.path());
    }
}
