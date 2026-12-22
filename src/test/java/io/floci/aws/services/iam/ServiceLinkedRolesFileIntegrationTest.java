package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.IamException;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.iam.model.Role;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A service-linked role row an operator's file adds ({@code FLOCI_SERVICES_IAM_SERVICE_LINKED_ROLES_FILE}) names the
 * role {@code CreateServiceLinkedRole} makes for its principal, and with it the role an
 * {@code AWS::IAM::ServiceLinkedRole} stack makes, with the path and policies the row gives; a suffix is refused as the
 * row says; and a principal the built-in table covers keeps its row.
 */
@QuarkusTest
@TestProfile(ServiceLinkedRolesFileProfile.class)
class ServiceLinkedRolesFileIntegrationTest {

    private static final String ROLE = "AWSServiceRoleForExampleInternalService";

    @Test
    void theRowNamesTheRoleTheActionMakes() {
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), "000000000762", Region.US_EAST_1)) {
            Role role = iam.createServiceLinkedRole(request -> request.awsServiceName("example.internal")).role();
            assertEquals(ROLE, role.roleName());
            assertEquals("/aws-service-role/example.internal/", role.path());
            assertEquals(List.of("AmazonSESServiceRolePolicy"),
                    iam.listAttachedRolePolicies(request -> request.roleName(ROLE)).attachedPolicies().stream()
                            .map(policy -> policy.policyName()).toList());
            IamException suffixed = assertThrows(IamException.class, () -> iam.createServiceLinkedRole(request ->
                    request.awsServiceName("example.internal").customSuffix("two")));
            assertEquals("Custom suffix is not allowed for example.internal", suffixed.awsErrorDetails().errorMessage());
            iam.deleteServiceLinkedRole(request -> request.roleName(ROLE));
        }
    }

    @Test
    void aStackMakesTheRoleTheRowNames() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), "000000000763",
                Region.US_EAST_1);
             IamClient iam = AwsTestClients.create(IamClient.builder(), "000000000763", Region.US_EAST_1)) {
            String stack = "slr-operator-row";
            try {
                Stack created = CfnStackWaits.createStack(cfn, stack, """
                        {"Resources": {"Linked": {"Type": "AWS::IAM::ServiceLinkedRole",
                          "Properties": {"AWSServiceName": "example.internal"}}},
                         "Outputs": {"Name": {"Value": {"Ref": "Linked"}}}}
                        """, "CREATE_COMPLETE");
                assertEquals(ROLE, created.outputs().getFirst().outputValue());
                Role role = iam.getRole(request -> request.roleName(ROLE)).role();
                assertEquals("/aws-service-role/example.internal/", role.path());
                assertEquals(List.of("AmazonSESServiceRolePolicy"),
                        iam.listAttachedRolePolicies(request -> request.roleName(ROLE)).attachedPolicies().stream()
                                .map(policy -> policy.policyName()).toList());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            assertThrows(NoSuchEntityException.class, () -> iam.getRole(request -> request.roleName(ROLE)));
        }
    }

    @Test
    void aBuiltInPrincipalKeepsItsRow() {
        try (IamClient iam = AwsTestClients.create(IamClient.builder(), "000000000764", Region.US_EAST_1)) {
            Role role = iam.createServiceLinkedRole(request -> request.awsServiceName("opensearchservice.amazonaws.com"))
                    .role();
            assertEquals("AWSServiceRoleForAmazonOpenSearchService", role.roleName());
            iam.deleteServiceLinkedRole(request -> request.roleName(role.roleName()));
        }
    }
}
