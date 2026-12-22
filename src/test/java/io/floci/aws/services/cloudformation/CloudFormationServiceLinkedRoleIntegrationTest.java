package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.IamException;
import software.amazon.awssdk.services.iam.model.NoSuchEntityException;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.iam.model.UnmodifiableEntityException;

import java.time.Duration;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code AWS::IAM::ServiceLinkedRole}: the stack makes the role {@code CreateServiceLinkedRole} makes for the
 * principal, with its name, its path and the managed policy IAM starts it with; {@code Description} updates in place
 * and a rolled-back update restores it; a changed {@code CustomSuffix} makes another role and removes the displaced
 * one; a role of the same name already in the account is refused; and the stack's delete removes the role.
 */
@QuarkusTest
class CloudFormationServiceLinkedRoleIntegrationTest {

    private static final String ACCOUNT = "000000000761";
    private static final String OPEN_SEARCH = "opensearchservice.amazonaws.com";
    private static final String OPEN_SEARCH_ROLE = "AWSServiceRoleForAmazonOpenSearchService";

    private static String template(String serviceName, String suffix, String description, boolean failing) {
        StringBuilder properties = new StringBuilder("\"AWSServiceName\": \"" + serviceName + "\"");
        if (suffix != null) {
            properties.append(", \"CustomSuffix\": \"").append(suffix).append('"');
        }
        if (description != null) {
            properties.append(", \"Description\": \"").append(description).append('"');
        }
        // A role under the reserved path is refused, which fails the update after the linked role is changed.
        String failure = failing ? """
                ,
                  "Reserved": {"Type": "AWS::IAM::Role", "Properties": {"Path": "/aws-service-role/x.example/",
                    "AssumeRolePolicyDocument": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                      "Action": "sts:AssumeRole", "Principal": {"Service": "ec2.amazonaws.com"}}]}}}""" : "";
        return """
                {"Resources": {
                  "Linked": {"Type": "AWS::IAM::ServiceLinkedRole", "Properties": {%s}}%s},
                 "Outputs": {
                  "LinkedRef": {"Value": {"Ref": "Linked"}},
                  "LinkedName": {"Value": {"Fn::GetAtt": ["Linked", "RoleName"]}}}}
                """.formatted(properties, failure);
    }

    private static String output(Stack stack, String key) {
        return stack.outputs().stream().filter(output -> key.equals(output.outputKey())).map(Output::outputValue)
                .findFirst().orElseThrow();
    }

    private static List<String> attachedPolicies(IamClient iam, String roleName) {
        return iam.listAttachedRolePolicies(request -> request.roleName(roleName)).attachedPolicies().stream()
                .map(policy -> policy.policyName()).toList();
    }

    @Test
    void theStackMakesTheRoleTheActionMakesAndDeletesIt() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String stack = "slr-opensearch";
            Stack created = CfnStackWaits.createStack(cfn, stack,
                    template(OPEN_SEARCH, null, "Linked role", false), "CREATE_COMPLETE");
            assertEquals(OPEN_SEARCH_ROLE, output(created, "LinkedRef"));
            assertEquals(OPEN_SEARCH_ROLE, output(created, "LinkedName"));
            Role role = iam.getRole(request -> request.roleName(OPEN_SEARCH_ROLE)).role();
            assertEquals("/aws-service-role/" + OPEN_SEARCH + "/", role.path());
            assertEquals("Linked role", role.description());
            assertEquals(List.of("AmazonOpenSearchServiceRolePolicy"), attachedPolicies(iam, OPEN_SEARCH_ROLE));

            CfnStackWaits.deleteStack(cfn, stack);
            assertThrows(NoSuchEntityException.class, () -> iam.getRole(request -> request.roleName(OPEN_SEARCH_ROLE)));
        }
    }

    @Test
    void aDescriptionChangeKeepsTheRoleAndARolledBackUpdateRestoresIt() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String stack = "slr-description";
            try {
                CfnStackWaits.createStack(cfn, stack, template(OPEN_SEARCH, null, "first", false), "CREATE_COMPLETE");
                String created = iam.getRole(request -> request.roleName(OPEN_SEARCH_ROLE)).role().roleId();

                Stack updated = CfnStackWaits.updateStack(cfn, stack,
                        template(OPEN_SEARCH, null, "second", false), "UPDATE_COMPLETE");
                assertEquals(OPEN_SEARCH_ROLE, output(updated, "LinkedRef"));
                Role kept = iam.getRole(request -> request.roleName(OPEN_SEARCH_ROLE)).role();
                assertEquals(created, kept.roleId(), "a description change keeps the role");
                assertEquals("second", kept.description());

                CfnStackWaits.updateStack(cfn, stack, template(OPEN_SEARCH, null, "third", true),
                        "UPDATE_ROLLBACK_COMPLETE");
                assertEquals("second", iam.getRole(request -> request.roleName(OPEN_SEARCH_ROLE)).role().description(),
                        "a rolled-back update restores the description");
                assertEquals(created, iam.getRole(request -> request.roleName(OPEN_SEARCH_ROLE)).role().roleId());
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void aChangedCustomSuffixMakesAnotherRoleAndRemovesTheDisplacedOne() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            String stack = "slr-suffix";
            String principal = "autoscaling.amazonaws.com";
            try {
                Stack first = CfnStackWaits.createStack(cfn, stack,
                        template(principal, "one", null, false), "CREATE_COMPLETE");
                assertEquals("AWSServiceRoleForAutoScaling_one", output(first, "LinkedRef"));
                assertEquals(List.of("AutoScalingServiceRolePolicy"),
                        attachedPolicies(iam, "AWSServiceRoleForAutoScaling_one"));

                Stack second = CfnStackWaits.updateStack(cfn, stack,
                        template(principal, "two", null, false), "UPDATE_COMPLETE");
                assertEquals("AWSServiceRoleForAutoScaling_two", output(second, "LinkedRef"));
                assertNotEquals("AWSServiceRoleForAutoScaling_one", output(second, "LinkedRef"));
                assertEquals("/aws-service-role/" + principal + "/",
                        iam.getRole(request -> request.roleName("AWSServiceRoleForAutoScaling_two")).role().path());
                CfnStackWaits.awaitState(Duration.ofSeconds(10),
                        () -> roleExists(iam, "AWSServiceRoleForAutoScaling_one"), exists -> !exists,
                        exists -> "the displaced role was not removed");
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
            assertTrue(!roleExists(iam, "AWSServiceRoleForAutoScaling_two"), "the stack's delete removes the role");
        }
    }

    @Test
    void aRoleAlreadyInTheAccountIsNotAdopted() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT + "1", Region.US_EAST_1);
             IamClient iam = AwsTestClients.create(IamClient.builder(), ACCOUNT + "1", Region.US_EAST_1)) {
            iam.createServiceLinkedRole(request -> request.awsServiceName(OPEN_SEARCH));
            String stack = "slr-existing";
            try {
                CfnStackWaits.createStack(cfn, stack, template(OPEN_SEARCH, null, null, false), "ROLLBACK_COMPLETE");
                assertTrue(roleExists(iam, OPEN_SEARCH_ROLE), "the role the stack did not make stays");
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
                iam.deleteServiceLinkedRole(request -> request.roleName(OPEN_SEARCH_ROLE));
            }
        }
    }

    @Test
    void aTemplateWithoutAnAwsServiceNameIsRefused() {
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT + "2", Region.US_EAST_1)) {
            String stack = "slr-nameless";
            try {
                CfnStackWaits.createStack(cfn, stack,
                        "{\"Resources\": {\"Linked\": {\"Type\": \"AWS::IAM::ServiceLinkedRole\","
                                + " \"Properties\": {\"Description\": \"no principal\"}}}}",
                        "ROLLBACK_COMPLETE");
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    @Test
    void theRoleAStackMadeIsProtectedAndOnlyDeleteServiceLinkedRoleRemovesIt() {
        String account = ACCOUNT + "3";
        String protectedMessage = "Cannot perform the operation on the protected role '" + OPEN_SEARCH_ROLE
                + "' - this role is only modifiable by AWS";
        String trust = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), account, Region.US_EAST_1);
             IamClient iam = AwsTestClients.create(IamClient.builder(), account, Region.US_EAST_1)) {
            String stack = "slr-protected";
            CfnStackWaits.createStack(cfn, stack, template(OPEN_SEARCH, null, null, false), "CREATE_COMPLETE");
            try {
                IamException create = assertThrows(IamException.class, () -> iam.createRole(request -> request
                        .roleName(OPEN_SEARCH_ROLE).assumeRolePolicyDocument(trust)));
                assertEquals("InvalidInput", create.awsErrorDetails().errorCode());
                assertEquals("Role name prefix AWSServiceRoleFor can only be used for AWS Service Linked Roles",
                        create.awsErrorDetails().errorMessage());

                UnmodifiableEntityException put = assertThrows(UnmodifiableEntityException.class,
                        () -> iam.putRolePolicy(request -> request.roleName(OPEN_SEARCH_ROLE).policyName("inline")
                                .policyDocument("{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                                        + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}")));
                assertEquals(protectedMessage, put.awsErrorDetails().errorMessage());

                UnmodifiableEntityException attach = assertThrows(UnmodifiableEntityException.class,
                        () -> iam.attachRolePolicy(request -> request.roleName(OPEN_SEARCH_ROLE)
                                .policyArn("arn:aws:iam::aws:policy/ReadOnlyAccess")));
                assertEquals(protectedMessage, attach.awsErrorDetails().errorMessage());

                UnmodifiableEntityException assume = assertThrows(UnmodifiableEntityException.class,
                        () -> iam.updateAssumeRolePolicy(request -> request.roleName(OPEN_SEARCH_ROLE)
                                .policyDocument(trust)));
                assertEquals(protectedMessage, assume.awsErrorDetails().errorMessage());

                UnmodifiableEntityException delete = assertThrows(UnmodifiableEntityException.class,
                        () -> iam.deleteRole(request -> request.roleName(OPEN_SEARCH_ROLE)));
                assertEquals(protectedMessage, delete.awsErrorDetails().errorMessage());

                assertTrue(roleExists(iam, OPEN_SEARCH_ROLE), "no refused call touched the role");
                assertEquals(List.of("AmazonOpenSearchServiceRolePolicy"), attachedPolicies(iam, OPEN_SEARCH_ROLE));
                assertEquals(List.of(), iam.listRolePolicies(request -> request.roleName(OPEN_SEARCH_ROLE))
                        .policyNames());

                iam.deleteServiceLinkedRole(request -> request.roleName(OPEN_SEARCH_ROLE));
                assertTrue(!roleExists(iam, OPEN_SEARCH_ROLE), "DeleteServiceLinkedRole removes the role");
            } finally {
                CfnStackWaits.deleteStack(cfn, stack);
            }
        }
    }

    private static boolean roleExists(IamClient iam, String roleName) {
        try {
            iam.getRole(request -> request.roleName(roleName));
            return true;
        } catch (IamException e) {
            if (e instanceof NoSuchEntityException) {
                return false;
            }
            throw e;
        }
    }
}
