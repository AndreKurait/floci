package io.floci.aws.services.cloudformation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import static io.floci.aws.services.cloudformation.StackSetRequests.ACCOUNT;
import static io.floci.aws.services.cloudformation.StackSetRequests.ADMINISTRATOR;
import static io.floci.aws.services.cloudformation.StackSetRequests.REGION;
import static io.floci.aws.services.cloudformation.StackSetRequests.SET;
import static io.floci.aws.services.cloudformation.StackSetRequests.TEMPLATE;
import static io.floci.aws.services.cloudformation.StackSetRequests.instances;
import static io.floci.aws.services.cloudformation.StackSetRequests.params;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * The codes and texts that refuse a stack set request, as AWS's public evaluation suite records them, and for
 * accounts of a service-managed stack set as callers of AWS quote it.
 */
class StackSetRefusalTest {

    private static final String VALIDATION = "ValidationError";
    private static final String ONE_ERROR = "1 validation error detected: Value '";

    private final StackSetRequests requests = new StackSetRequests();

    @BeforeEach
    void createStackSet() {
        requests.answer("CreateStackSet", params("TemplateBody", TEMPLATE));
    }

    @Test
    void whatAStackSetDoesNotHave() {
        requests.assertRefused("DescribeStackInstance",
                params("StackInstanceAccount", ACCOUNT, "StackInstanceRegion", REGION),
                "StackInstanceNotFoundException", "StackInstance not found");
        requests.assertRefused("DescribeStackSetOperation", params("OperationId", "none"),
                "OperationNotFoundException", "Operation not found");
        requests.assertRefused("ListStackSetAutoDeploymentTargets", params(), VALIDATION,
                "Auto-deployment targets are only available for service-managed stack sets");
        requests.assertRefused("ListStackSetAutoDeploymentTargets", params("StackSetName", "none"),
                "StackSetNotFoundException", "StackSet none not found");
    }

    @Test
    void theDeletionOfAStackSetWithInstances() {
        requests.answer("CreateStackInstances", instances());

        requests.assertRefused("DeleteStackSet", params(), "StackSetNotEmptyException", "StackSet is not empty");
    }

    @Test
    void anOperationBesideOneThatRuns() {
        requests.answer("CreateStackInstances", instances());
        String arn = "arn:aws:cloudformation:" + REGION + ":" + ADMINISTRATOR + ":stackset/"
                + requests.service.describeStackSet(SET).getStackSetId();
        when(requests.stacks.deleteStack(anyString(), anyString(), anyString(), anyBoolean())).thenAnswer(call -> {
            requests.assertRefused("UpdateStackSet", params("Description", "meanwhile"),
                    "OperationInProgressException", "Another Operation on StackSet " + arn + " is in progress: slow");
            return CompletableFuture.completedFuture(null);
        });

        requests.answer("DeleteStackInstances", instances("RetainStacks", "false", "OperationId", "slow"));

        assertEquals("SUCCEEDED", requests.service.describeStackSetOperation(SET, "slow").getStatus());
    }

    @Test
    void targetsOfTheOtherPermissionModel() {
        for (String action : List.of("CreateStackInstances", "UpdateStackSet", "DeleteStackInstances")) {
            requests.assertRefused(action, instances("RetainStacks", "false",
                    "DeploymentTargets.OrganizationalUnitIds.member.1", "ou-abcd-12345678"), VALIDATION,
                    "Cannot specify both Accounts and DeploymentTargets");
            requests.assertRefused(action, params("Regions.member.1", REGION, "RetainStacks", "false",
                    "DeploymentTargets.OrganizationalUnitIds.member.1", "ou-abcd-12345678"), VALIDATION,
                    "StackSets with SELF_MANAGED permission model can only have accounts as target");
        }
        requests.service.describeStackSet(SET).setPermissionModel("SERVICE_MANAGED");
        requests.assertRefused("CreateStackInstances", instances(), VALIDATION,
                "StackSets with SERVICE_MANAGED permission model can only have OrganizationalUnit as target");
    }

    @ParameterizedTest
    @CsvSource({"under_score", "9lives"})
    void aNameOfOtherCharacters(String name) {
        requests.assertRefused("CreateStackSet", params("StackSetName", name, "TemplateBody", TEMPLATE), VALIDATION,
                ONE_ERROR + name + "' at 'stackSetName' failed to satisfy constraint: Member must satisfy regular "
                        + "expression pattern: [a-zA-Z][-a-zA-Z0-9]*");
    }

    @Test
    void aNameTooLongOrNone() {
        String name = "n".repeat(129);
        requests.assertRefused("CreateStackSet", params("StackSetName", name, "TemplateBody", TEMPLATE), VALIDATION,
                ONE_ERROR + name + "' at 'stackSetName' failed to satisfy constraint: Member must have length less "
                        + "than or equal to 128");
        requests.assertRefused("CreateStackSet", params("StackSetName", null, "TemplateBody", TEMPLATE), VALIDATION,
                "1 validation error detected: Value null at 'stackSetName' failed to satisfy constraint: Member must "
                        + "not be null");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "MaxConcurrentPercentage|150|maxConcurrentPercentage|have value less than or equal to 100",
            "MaxConcurrentPercentage|0|maxConcurrentPercentage|have value greater than or equal to 1",
            "MaxConcurrentCount|0|maxConcurrentCount|have value greater than or equal to 1",
            "FailureTolerancePercentage|101|failureTolerancePercentage|have value less than or equal to 100",
            "FailureToleranceCount|-1|failureToleranceCount|have value greater than or equal to 0",
            "RegionConcurrencyType|SERIAL|regionConcurrencyType|satisfy enum value set: [SEQUENTIAL, PARALLEL]",
            "ConcurrencyMode|LENIENT|concurrencyMode|satisfy enum value set: [STRICT_FAILURE_TOLERANCE, "
                    + "SOFT_FAILURE_TOLERANCE]"})
    void aPreferenceOutsideTheApi(String member, String value, String path, String constraint) {
        requests.assertRefused("CreateStackInstances", instances("OperationPreferences." + member, value), VALIDATION,
                ONE_ERROR + value + "' at 'operationPreferences." + path + "' failed to satisfy constraint: Member "
                        + "must " + constraint);
    }
}
