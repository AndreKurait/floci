package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Messages as AWS's emulator evaluation suite records them of CloudFormation
 * (github.com/aws/aws-emulator-evaluation-suite, CC0-1.0).
 */
class CloudFormationRequestShapesTest {

    private static final String ENUM = "Member must satisfy enum value set: ";
    private static final String PATTERN = "Member must satisfy regular expression pattern: ";

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "CreateStack | OnFailure=delete | 'delete' at 'onFailure' | " + ENUM + "[ROLLBACK, DELETE, DO_NOTHING]",
            "CreateStack | TimeoutInMinutes=-5 | '-5' at 'timeoutInMinutes' | "
                    + "Member must have value greater than or equal to 1",
            "CreateStack | StackPolicyURL= | '' at 'stackPolicyURL' | "
                    + "Member must have length greater than or equal to 1",
            "CreateStack | ClientRequestToken=-token | '-token' at 'clientRequestToken' | "
                    + PATTERN + "[a-zA-Z0-9][-a-zA-Z0-9]*",
            "CreateChangeSet | ChangeSetName=change&OnStackFailure=ABANDON | 'ABANDON' at 'onStackFailure' | "
                    + ENUM + "[ROLLBACK, DELETE, DO_NOTHING]",
            "DeleteStack | DeletionMode=standard | 'standard' at 'deletionMode' | "
                    + ENUM + "[FORCE_DELETE_STACK, STANDARD]",
            "GetTemplate | TemplateStage=processed | 'processed' at 'templateStage' | "
                    + ENUM + "[Processed, Original]",
            "CreateStackSet | StackSetName=set&PermissionModel=ORG_MANAGED | 'ORG_MANAGED' at 'permissionModel' | "
                    + ENUM + "[SELF_MANAGED, SERVICE_MANAGED]",
            "UpdateStackSet | StackSetName=set&ExecutionRoleName=stack exec role | "
                    + "'stack exec role' at 'executionRoleName' | \"" + PATTERN
                    + "([\\w+=,.@-]+)|(\\u002F[\\w+=,.@-]+)"
                    + "|((?:\\u002F)?[\\u0021-\\u007F]+\\u002F[\\w+=,.@-]+)\"",
            "UpdateStackSet | StackSetName=set&CallAs=ACCOUNT | 'ACCOUNT' at 'callAs' | "
                    + ENUM + "[SELF, DELEGATED_ADMIN]",
            "ListStackSets | MaxResults=101 | '101' at 'maxResults' | Member must have value less than or equal to 100",
            "ListStacks | NextToken= | '' at 'nextToken' | Member must have length greater than or equal to 1",
            "DescribeStackResources | StackName=4c3d1f00-c3d1 | '4c3d1f00-c3d1' at 'stackName' | \""
                    + PATTERN + "[a-zA-Z][-a-zA-Z0-9]*|arn:[-a-zA-Z0-9:/._+]*\"",
            "DescribeStackInstance | StackSetName=set&StackInstanceRegion=us-east-1&StackInstanceAccount=12345678901a"
                    + " | '12345678901a' at 'stackInstanceAccount' | " + PATTERN + "^[0-9]{12}$",
            "DescribeStackResource | StackName=stack | null at 'logicalResourceId' | Member must not be null",
            "CreateStackInstances | StackSetName=set&Accounts.member.1=222222222222&Accounts.member.2="
                    + "&Regions.member.1=us-east-1 | '[222222222222, ]' at 'accounts' | "
                    + "Member must satisfy constraint: [" + PATTERN + "^[0-9]{12}$]",
            "ListStacks | StackStatusFilter.member.1=CREATE_COMPLETE&StackStatusFilter.member.2=ACTIVE | "
                    + "'[CREATE_COMPLETE, ACTIVE]' at 'stackStatusFilter' | Member must satisfy constraint: [" + ENUM
                    + "[REVIEW_IN_PROGRESS, CREATE_FAILED, UPDATE_ROLLBACK_FAILED, UPDATE_ROLLBACK_IN_PROGRESS, "
                    + "CREATE_IN_PROGRESS, IMPORT_ROLLBACK_IN_PROGRESS, UPDATE_ROLLBACK_COMPLETE_CLEANUP_IN_PROGRESS, "
                    + "ROLLBACK_IN_PROGRESS, IMPORT_IN_PROGRESS, DELETE_COMPLETE, UPDATE_COMPLETE, "
                    + "UPDATE_IN_PROGRESS, DELETE_FAILED, IMPORT_COMPLETE, UPDATE_FAILED, DELETE_IN_PROGRESS, "
                    + "ROLLBACK_COMPLETE, ROLLBACK_FAILED, IMPORT_ROLLBACK_COMPLETE, "
                    + "UPDATE_COMPLETE_CLEANUP_IN_PROGRESS, CREATE_COMPLETE, IMPORT_ROLLBACK_FAILED, "
                    + "UPDATE_ROLLBACK_COMPLETE]]"})
    void aRequestThatBreaksAConstraintIsRefused(String operation, String members, String value, String constraint) {
        AwsException refused = assertThrows(AwsException.class,
                () -> CloudFormationRequestShapes.check(operation, request(operation, members)));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals("1 validation error detected: Value " + value + " failed to satisfy constraint: " + constraint,
                refused.getMessage());
    }

    @Test
    void aTemplateIsNoLongerThanTheLimit() {
        String longest = "x".repeat(51200);
        assertDoesNotThrow(() -> CloudFormationRequestShapes.check("ValidateTemplate",
                request("ValidateTemplate", "TemplateBody=" + longest)));

        assertDoesNotThrow(() -> CloudFormationRequestShapes.check("GetTemplateSummary",
                request("GetTemplateSummary", "TemplateBody=" + longest + "x")));
        assertEquals("1 validation error detected: Value '" + longest + "x' at 'templateBody' failed to satisfy "
                        + "constraint: Member must have length less than or equal to 51200",
                assertThrows(AwsException.class, () -> CloudFormationRequestShapes.check("ValidateTemplate",
                        request("ValidateTemplate", "TemplateBody=" + longest + "x"))).getMessage());
    }

    /** The service refuses a stack's own in other words: "Tags must have length less than or equal to 50". */
    @Test
    void tooManyTagsAreLeftToTheServiceForAStackAlone() {
        String tags = IntStream.rangeClosed(1, 51)
                .mapToObj(i -> "Tags.member." + i + ".Key=k" + i + "&Tags.member." + i + ".Value=v")
                .collect(Collectors.joining("&"));
        assertDoesNotThrow(() -> CloudFormationRequestShapes.check("CreateStack", request("CreateStack", tags)));

        String refusal = assertThrows(AwsException.class, () -> CloudFormationRequestShapes.check("CreateStackSet",
                request("CreateStackSet", "StackSetName=set&" + tags))).getMessage();
        assertTrue(refusal.endsWith("at 'tags' failed to satisfy constraint: "
                + "Member must have length less than or equal to 50"), refusal);
    }

    /** What the API model refuses and CloudFormation takes, or answers by what it finds. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "DescribeStacks | StackName=4c3d1f00-c3d1",
            "CreateStackSet | StackSetName=set&ExecutionRoleName=/path/role",
            "ListTypes | Filters.TypeNamePrefix=AWS::S3::",
            "DescribeStackResources | PhysicalResourceId=table"})
    void aRequestThatCloudFormationTakesIsTaken(String operation, String members) {
        assertDoesNotThrow(() -> CloudFormationRequestShapes.check(operation, request(operation, members)));
        assertDoesNotThrow(() -> CloudFormationRequestShapes.check("DescribeStackEvents",
                request("DescribeStackEvents", "StackName=stack&NextToken=" + "t".repeat(1025))));
    }

    private static MultivaluedMap<String, String> request(String operation, String members) {
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>(Stream.of(members.split("&"))
                .map(member -> member.split("=", 2))
                .collect(Collectors.toMap(member -> member[0], member -> member[1])));
        if (!"DescribeStackResources".equals(operation)) {
            request.putIfAbsent("StackName", List.of("stack"));
        }
        return request;
    }
}
