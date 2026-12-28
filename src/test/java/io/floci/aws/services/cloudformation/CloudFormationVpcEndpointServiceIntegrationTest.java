package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Output;
import software.amazon.awssdk.services.cloudformation.model.Parameter;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.AllowedPrincipal;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.PermissionType;
import software.amazon.awssdk.services.ec2.model.ServiceConfiguration;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.ssm.SsmClient;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@code AWS::EC2::VPCEndpointService} and {@code AWS::EC2::VPCEndpointServicePermissions}: created,
 * updated in place and deleted with their stack, with the documented {@code Ref} and
 * {@code Fn::GetAtt} values.
 */
@QuarkusTest
class CloudFormationVpcEndpointServiceIntegrationTest {

    private static final String ACCOUNT = "000000000421";

    @Test
    void endpointServiceAndItsPermissionsFollowTheirStack() {
        String stack = "vpce-svc-" + UUID.randomUUID().toString().substring(0, 8);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            cfn.createStack(r -> r.stackName(stack).templateBody(template(stack)).parameters(
                    parameter("Acceptance", "true"), parameter("Principal", "arn:aws:iam::111122223333:root"),
                    parameter("Marker", "initial")));
            String serviceId = null;
            try {
                Map<String, String> outputs = outputs(CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE"));
                serviceId = outputs.get("ServiceRef");
                assertTrue(serviceId.matches("vpce-svc-[0-9a-f]{17}"), serviceId);
                assertEquals(serviceId, outputs.get("ServiceId"));
                assertEquals(serviceId, outputs.get("PermissionsRef"));
                assertEquals("pendingVerification", outputs.get("DnsState"));
                assertEquals("TXT", outputs.get("DnsType"));
                assertTrue(outputs.get("DnsValue").startsWith("vpce:"));
                assertTrue(outputs.get("DnsName").startsWith("_"));

                ServiceConfiguration service = describe(ec2, serviceId);
                assertTrue(service.acceptanceRequired());
                assertEquals(List.of(outputs.get("NlbArn")), service.networkLoadBalancerArns());
                assertEquals("svc.example.com", service.privateDnsName());
                assertMarker("initial", service);
                assertEquals(List.of("arn:aws:iam::111122223333:root"), principals(ec2, serviceId));

                cfn.updateStack(r -> r.stackName(stack).templateBody(template(stack)).parameters(
                        parameter("Acceptance", "false"), parameter("Principal", "*"), parameter("Marker", "updated")));
                Map<String, String> updated = outputs(CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_COMPLETE"));
                assertEquals(serviceId, updated.get("ServiceRef"));
                ServiceConfiguration changed = describe(ec2, serviceId);
                assertEquals(false, changed.acceptanceRequired());
                assertMarker("updated", changed);
                assertEquals(List.of("*"), principals(ec2, serviceId));
            } finally {
                cfn.deleteStack(r -> r.stackName(stack));
                cfn.waiter().waitUntilStackDeleteComplete(r -> r.stackName(stack));
            }
            String deletedId = serviceId;
            Ec2Exception gone = assertThrows(Ec2Exception.class,
                    () -> ec2.describeVpcEndpointServiceConfigurations(r -> r.serviceIds(deletedId)));
            assertEquals("InvalidVpcEndpointServiceId.NotFound", gone.awsErrorDetails().errorCode());
            assertEquals(List.of(), ec2.describeTags(r -> r.filters(
                    filter -> filter.name("resource-id").values(deletedId))).tags());
        }
    }

    @Test
    void thePayerResponsibilityIsAppliedByAnUpdateAndStaysWhenTheStackDropsIt() {
        String stack = "vpce-payer-" + UUID.randomUUID().toString().substring(0, 8);
        String principal = "arn:aws:iam::111122223333:root";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            cfn.createStack(r -> r.stackName(stack).templateBody(template(stack)).parameters(
                    parameter("Acceptance", "true"), parameter("Principal", principal), parameter("Marker", "one")));
            try {
                String serviceId = outputs(CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE")).get("ServiceRef");
                assertNull(describe(ec2, serviceId).payerResponsibilityAsString());

                ObjectNode withPayer = payerTemplate(stack, "ServiceOwner");
                cfn.updateStack(r -> r.stackName(stack).templateBody(withPayer.toString()).parameters(
                        parameter("Acceptance", "true"), parameter("Principal", principal), parameter("Marker", "two")));
                CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_COMPLETE");
                assertEquals("ServiceOwner", describe(ec2, serviceId).payerResponsibilityAsString());

                ObjectNode withoutPayer = payerTemplate(stack, null);
                cfn.updateStack(r -> r.stackName(stack).templateBody(withoutPayer.toString()).parameters(
                        parameter("Acceptance", "true"), parameter("Principal", principal),
                        parameter("Marker", "three")));
                CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_COMPLETE");
                assertEquals("ServiceOwner", describe(ec2, serviceId).payerResponsibilityAsString());
            } finally {
                cfn.deleteStack(r -> r.stackName(stack));
                cfn.waiter().waitUntilStackDeleteComplete(r -> r.stackName(stack));
            }
        }
    }

    @Test
    void aServiceCreatedWithAPayerResponsibilityReportsIt() {
        String stack = "vpce-payer-new-" + UUID.randomUUID().toString().substring(0, 8);
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            cfn.createStack(r -> r.stackName(stack).templateBody(payerTemplate(stack, "ServiceOwner").toString())
                    .parameters(parameter("Acceptance", "true"),
                            parameter("Principal", "arn:aws:iam::111122223333:root"), parameter("Marker", "one")));
            try {
                String serviceId = outputs(CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE")).get("ServiceRef");
                assertEquals("ServiceOwner", describe(ec2, serviceId).payerResponsibilityAsString());
            } finally {
                cfn.deleteStack(r -> r.stackName(stack));
                cfn.waiter().waitUntilStackDeleteComplete(r -> r.stackName(stack));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFailedUpdateRestoresServicePropertiesAndTheWholePermissionSet(boolean initiallyHasDns) {
        String stack = "vpce-undo-" + UUID.randomUUID().toString().substring(0, 8);
        String blocker = "/" + stack + "/existing";
        String principal = "arn:aws:iam::111122223333:root";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1);
             SsmClient ssm = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            ssm.putParameter(request -> request.name(blocker).type("String").value("outside-stack"));
            try {
                cfn.createStack(request -> request.stackName(stack)
                        .templateBody(replayTemplate(stack, initiallyHasDns).toString()).parameters(
                                parameter("Acceptance", "true"), parameter("Principal", principal),
                                parameter("Marker", "initial")));
                String serviceId = outputs(CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE")).get("ServiceRef");
                ServiceConfiguration before = describe(ec2, serviceId);
                ObjectNode attempted = replayTemplate(stack, !initiallyHasDns);
                ObjectNode fail = ((ObjectNode) attempted.path("Resources")).putObject("FailAfterPermissions");
                fail.put("Type", "AWS::SSM::Parameter").put("DependsOn", "Permissions");
                fail.putObject("Properties").put("Name", blocker).put("Type", "String").put("Value", "collision");

                cfn.updateStack(request -> request.stackName(stack).templateBody(attempted.toString())
                        .disableValidation(true).parameters(parameter("Acceptance", "false"),
                                parameter("Principal", "*"), parameter("Marker", "changed")));
                Map<String, String> restoredOutputs = outputs(
                        CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_ROLLBACK_COMPLETE"));

                assertEquals(serviceId, restoredOutputs.get("ServiceRef"));
                assertEquals(serviceId, restoredOutputs.get("PermissionsRef"));
                ServiceConfiguration restored = describe(ec2, serviceId);
                assertEquals(true, restored.acceptanceRequired());
                assertEquals(before.networkLoadBalancerArns(), restored.networkLoadBalancerArns());
                assertEquals(initiallyHasDns ? "svc.example.com" : null, restored.privateDnsName());
                assertMarker("initial", restored);
                assertEquals(List.of(principal), principals(ec2, serviceId));
                assertEquals("outside-stack", ssm.getParameter(request -> request.name(blocker)).parameter().value());
            } finally {
                try {
                    cfn.deleteStack(request -> request.stackName(stack));
                    cfn.waiter().waitUntilStackDeleteComplete(request -> request.stackName(stack));
                } finally {
                    ssm.deleteParameter(request -> request.name(blocker));
                }
            }
        }
    }

    @Test
    void transitGatewayAttachmentPrincipalsFollowTheStackAsTheirOwnKind() {
        String stack = "vpce-tgw-" + UUID.randomUUID().toString().substring(0, 8);
        String connecting = "arn:aws:iam::111122223333:root";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            cfn.createStack(r -> r.stackName(stack).templateBody(attachmentTemplate(stack,
                    "arn:aws:iam::444455556666:root", "arn:aws:iam::555566667777:root").toString()).parameters(
                    parameter("Acceptance", "true"), parameter("Principal", connecting), parameter("Marker", "one")));
            try {
                String serviceId = outputs(CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE")).get("ServiceRef");
                assertEquals(List.of(connecting), principals(ec2, serviceId, PermissionType.VPC_ENDPOINT));
                assertEquals(List.of("arn:aws:iam::444455556666:root", "arn:aws:iam::555566667777:root"),
                        principals(ec2, serviceId, PermissionType.TRANSIT_GATEWAY_ATTACHMENT));

                cfn.updateStack(r -> r.stackName(stack).templateBody(attachmentTemplate(stack,
                        "arn:aws:iam::555566667777:root").toString()).parameters(
                        parameter("Acceptance", "true"), parameter("Principal", connecting),
                        parameter("Marker", "two")));
                CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_COMPLETE");
                assertEquals(List.of(connecting), principals(ec2, serviceId, PermissionType.VPC_ENDPOINT));
                assertEquals(List.of("arn:aws:iam::555566667777:root"),
                        principals(ec2, serviceId, PermissionType.TRANSIT_GATEWAY_ATTACHMENT));

                cfn.updateStack(r -> r.stackName(stack).templateBody(attachmentTemplate(stack).toString()).parameters(
                        parameter("Acceptance", "true"), parameter("Principal", connecting),
                        parameter("Marker", "three")));
                CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_COMPLETE");
                assertEquals(List.of(connecting), principals(ec2, serviceId, PermissionType.VPC_ENDPOINT));
                assertTrue(principals(ec2, serviceId, PermissionType.TRANSIT_GATEWAY_ATTACHMENT).isEmpty());
            } finally {
                cfn.deleteStack(r -> r.stackName(stack));
                cfn.waiter().waitUntilStackDeleteComplete(r -> r.stackName(stack));
            }
        }
    }

    @Test
    void aPrincipalOneListRefusesLeavesTheGrantsOfBothKindsAsTheyWere() {
        String stack = "vpce-refused-" + UUID.randomUUID().toString().substring(0, 8);
        String other = stack + "-other";
        String connecting = "arn:aws:iam::111122223333:root";
        String attaching = "arn:aws:iam::444455556666:root";
        String pathed = "arn:aws:iam::555566667777:role/app/web";
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            cfn.createStack(r -> r.stackName(stack).templateBody(attachmentTemplate(stack, attaching).toString())
                    .parameters(parameter("Acceptance", "true"), parameter("Principal", connecting),
                            parameter("Marker", "one")));
            try {
                String serviceId = outputs(CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE")).get("ServiceRef");

                cfn.updateStack(r -> r.stackName(stack).templateBody(attachmentTemplate(stack, pathed).toString())
                        .parameters(parameter("Acceptance", "true"), parameter("Principal", "*"),
                                parameter("Marker", "two")));
                CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_ROLLBACK_COMPLETE");
                assertEquals(List.of(connecting), principals(ec2, serviceId, PermissionType.VPC_ENDPOINT));
                assertEquals(List.of(attaching), principals(ec2, serviceId, PermissionType.TRANSIT_GATEWAY_ATTACHMENT));

                ObjectNode permissions = JacksonConfig.jsonMapper().createObjectNode();
                ObjectNode properties = permissions.putObject("Resources").putObject("Permissions")
                        .put("Type", "AWS::EC2::VPCEndpointServicePermissions").putObject("Properties");
                properties.put("ServiceId", serviceId).putArray("AllowedPrincipals").add("*");
                properties.putArray("TransitGatewayAttachmentAllowedPrincipals").add(pathed);
                try {
                    cfn.createStack(r -> r.stackName(other).templateBody(permissions.toString()));
                    CfnStackWaits.awaitStatus(cfn, other, "ROLLBACK_COMPLETE");
                } finally {
                    cfn.deleteStack(r -> r.stackName(other));
                    cfn.waiter().waitUntilStackDeleteComplete(r -> r.stackName(other));
                }
                assertEquals(List.of(connecting), principals(ec2, serviceId, PermissionType.VPC_ENDPOINT));
                assertEquals(List.of(attaching), principals(ec2, serviceId, PermissionType.TRANSIT_GATEWAY_ATTACHMENT));
            } finally {
                cfn.deleteStack(r -> r.stackName(stack));
                cfn.waiter().waitUntilStackDeleteComplete(r -> r.stackName(stack));
            }
        }
    }

    /** Those that another service gets are the resource's. The first service has its own until the update is done. */
    @Test
    void permissionsThatMoveToAnotherServiceAreBackAfterAFailedUpdate() {
        String stack = "vpce-moved-" + UUID.randomUUID().toString().substring(0, 8);
        String principal = "arn:aws:iam::111122223333:root";
        List<Parameter> parameters = List.of(parameter("Acceptance", "true"), parameter("Principal", principal),
                parameter("Marker", "one"));
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            cfn.createStack(r -> r.stackName(stack).templateBody(movedTemplate(stack, "Service").toString())
                    .parameters(parameters));
            try {
                Map<String, String> outputs = outputs(CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE"));
                String first = outputs.get("ServiceRef");
                String second = outputs.get("OtherRef");

                cfn.updateStack(r -> r.stackName(stack)
                        .templateBody(failing(movedTemplate(stack, "Other"), "Permissions")).parameters(parameters));
                assertEquals(first, outputs(CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_ROLLBACK_COMPLETE"))
                        .get("PermissionsRef"));
                assertEquals(List.of(principal), principals(ec2, first));
                assertEquals(List.of(), principals(ec2, second));

                cfn.updateStack(r -> r.stackName(stack).templateBody(movedTemplate(stack, "Other").toString())
                        .parameters(parameters));
                assertEquals(second, outputs(CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_COMPLETE"))
                        .get("PermissionsRef"));
                assertEquals(List.of(), principals(ec2, first));
                assertEquals(List.of(principal), principals(ec2, second));
            } finally {
                cfn.deleteStack(r -> r.stackName(stack));
                cfn.waiter().waitUntilStackDeleteComplete(r -> r.stackName(stack));
            }
        }
    }

    /**
     * AWS makes a replacement before it deletes what it replaces, and a create refuses what exists: permissions of a
     * service that others of the stack have are not taken in the same update, whether these move or go.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void permissionsOfAServiceThatOthersOfTheStackHaveAreRefused(boolean swaps) {
        String stack = "vpce-taken-" + UUID.randomUUID().toString().substring(0, 8);
        String one = "arn:aws:iam::111122223333:root";
        String two = "arn:aws:iam::444455556666:root";
        List<Parameter> parameters = List.of(parameter("Acceptance", "true"), parameter("Principal", one),
                parameter("Marker", "one"));
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            ObjectNode before = swaps ? twoPermissions(stack, "Service", "Other", two)
                    : movedTemplate(stack, "Service");
            cfn.createStack(r -> r.stackName(stack).templateBody(before.toString()).parameters(parameters));
            try {
                Stack created = CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE");
                String first = outputs(created).get("ServiceRef");
                String second = outputs(created).get("OtherRef");
                List<String> ofTheSecond = swaps ? List.of(two) : List.of();

                ObjectNode taking = twoPermissions(stack, "Other", "Service", two);
                if (!swaps) {
                    withoutPermissions(taking);
                }
                cfn.updateStack(r -> r.stackName(stack).templateBody(taking.toString()).parameters(parameters));
                CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_ROLLBACK_COMPLETE");
                List<String> refused = cfn.describeStackEvents(r -> r.stackName(stack)).stackEvents().stream()
                        .map(StackEvent::resourceStatusReason)
                        .filter(reason -> reason != null && reason.contains("already exists")).toList();
                assertFalse(refused.isEmpty());
                assertTrue(refused.stream().allMatch(reason -> Set.of(first, second).stream()
                        .anyMatch(id -> reason.equals(id + " already exists in stack " + created.stackId()))),
                        refused.toString());
                assertEquals(List.of(one), principals(ec2, first));
                assertEquals(ofTheSecond, principals(ec2, second));

                ObjectNode none = movedTemplate(stack, "Service");
                withoutPermissions(none);
                cfn.updateStack(r -> r.stackName(stack).templateBody(none.toString()).parameters(parameters));
                CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_COMPLETE");
                assertEquals(List.of(), principals(ec2, first));
                assertEquals(List.of(), principals(ec2, second));
                cfn.updateStack(r -> r.stackName(stack).templateBody(taking.toString()).parameters(parameters));
                CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_COMPLETE");
                assertEquals(List.of(two), principals(ec2, first));
                assertEquals(swaps ? List.of(one) : List.of(), principals(ec2, second));
            } finally {
                cfn.deleteStack(r -> r.stackName(stack));
                cfn.waiter().waitUntilStackDeleteComplete(r -> r.stackName(stack));
            }
        }
    }

    /** The service comes from a secret that has changed, so the stack does not see that the permissions move. */
    @Test
    void permissionsTakenThroughASecretAreThoseOfTheOthersAfterTheRollback() {
        String stack = "vpce-secret-" + UUID.randomUUID().toString().substring(0, 8);
        String one = "arn:aws:iam::111122223333:root";
        String two = "arn:aws:iam::444455556666:root";
        List<Parameter> parameters = List.of(parameter("Acceptance", "true"), parameter("Principal", one),
                parameter("Marker", "one"));
        try (CloudFormationClient cfn = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1);
             SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT,
                     Region.US_EAST_1);
             Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1)) {
            ObjectNode template = twoPermissions(stack, "Service", "Other", two);
            cfn.createStack(r -> r.stackName(stack).templateBody(template.toString()).parameters(parameters));
            try {
                Map<String, String> outputs = outputs(CfnStackWaits.awaitStatus(cfn, stack, "CREATE_COMPLETE"));
                String first = outputs.get("ServiceRef");
                String second = outputs.get("OtherRef");
                secrets.createSecret(r -> r.name(stack).secretString(first));
                ((ObjectNode) template.path("Resources").path("Permissions").path("Properties"))
                        .put("ServiceId", "{{resolve:secretsmanager:" + stack + "}}");
                cfn.updateStack(r -> r.stackName(stack).templateBody(template.toString()).parameters(parameters));
                CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_COMPLETE");
                secrets.putSecretValue(r -> r.secretId(stack).secretString(second));

                cfn.updateStack(r -> r.stackName(stack).templateBody(failing(template, "Permissions", "Twin"))
                        .parameters(parameters));
                CfnStackWaits.awaitStatus(cfn, stack, "UPDATE_ROLLBACK_COMPLETE");

                assertTrue(cfn.describeStackEvents(r -> r.stackName(stack)).stackEvents().stream()
                        .anyMatch(event -> "Permissions".equals(event.logicalResourceId())
                                && second.equals(event.physicalResourceId())), "the permissions did not move");
                assertEquals(List.of(one), principals(ec2, first));
                assertEquals(List.of(two), principals(ec2, second));
            } finally {
                cfn.deleteStack(r -> r.stackName(stack));
                cfn.waiter().waitUntilStackDeleteComplete(r -> r.stackName(stack));
            }
        }
    }

    private static void withoutPermissions(ObjectNode template) {
        ((ObjectNode) template.path("Resources")).remove("Permissions");
        ((ObjectNode) template.path("Outputs")).remove("PermissionsRef");
    }

    /** The template with permissions of both services: the second ones allow {@code principal}. */
    private static ObjectNode twoPermissions(String name, String service, String twinService, String principal) {
        ObjectNode root = movedTemplate(name, service);
        ObjectNode twin = ((ObjectNode) root.path("Resources")).putObject("Twin")
                .put("Type", "AWS::EC2::VPCEndpointServicePermissions").putObject("Properties");
        twin.putObject("ServiceId").put("Ref", twinService);
        twin.putArray("AllowedPrincipals").add(principal);
        return root;
    }

    /** {@code template} with a resource that cannot be made once those of {@code after} are done. */
    private static String failing(ObjectNode template, String... after) {
        ObjectNode failing = template.deepCopy();
        ObjectNode later = ((ObjectNode) failing.path("Resources")).putObject("Later")
                .put("Type", "AWS::EC2::Instance");
        List.of(after).forEach(later.putArray("DependsOn")::add);
        later.putObject("Properties").putObject("LaunchTemplate")
                .put("LaunchTemplateId", "lt-0123456789abcdef0").put("Version", "1");
        return failing.toString();
    }

    /** The template with a second service, and the permissions of the one that {@code service} names. */
    private static ObjectNode movedTemplate(String name, String service) {
        ObjectNode root = (ObjectNode) JacksonConfig.jsonMapper().readTree(template(name));
        ObjectNode resources = (ObjectNode) root.path("Resources");
        resources.putObject("Other").put("Type", "AWS::EC2::VPCEndpointService").putObject("Properties")
                .putArray("NetworkLoadBalancerArns").addObject().put("Ref", "Nlb");
        ((ObjectNode) resources.path("Permissions").path("Properties")).putObject("ServiceId").put("Ref", service);
        ((ObjectNode) root.path("Outputs")).putObject("OtherRef").putObject("Value").put("Ref", "Other");
        return root;
    }

    private static ObjectNode attachmentTemplate(String name, String... attachmentPrincipals) {
        ObjectNode root = (ObjectNode) JacksonConfig.jsonMapper().readTree(template(name));
        if (attachmentPrincipals.length > 0) {
            ArrayNode principals = ((ObjectNode) root.path("Resources").path("Permissions").path("Properties"))
                    .putArray("TransitGatewayAttachmentAllowedPrincipals");
            for (String principal : attachmentPrincipals) {
                principals.add(principal);
            }
        }
        return root;
    }

    private static List<String> principals(Ec2Client ec2, String serviceId, PermissionType type) {
        return ec2.describeVpcEndpointServicePermissions(r -> r.serviceId(serviceId)).allowedPrincipals()
                .stream().filter(principal -> principal.permissionType() == type)
                .map(AllowedPrincipal::principal).sorted().toList();
    }

    private static ObjectNode payerTemplate(String name, String payerResponsibility) {
        ObjectNode root = (ObjectNode) JacksonConfig.jsonMapper().readTree(template(name));
        if (payerResponsibility != null) {
            ((ObjectNode) root.path("Resources").path("Service").path("Properties"))
                    .put("PayerResponsibility", payerResponsibility);
        }
        return root;
    }

    private static ObjectNode replayTemplate(String name, boolean privateDns) {
        ObjectNode root = (ObjectNode) JacksonConfig.jsonMapper().readTree(template(name));
        if (!privateDns) {
            ((ObjectNode) root.path("Resources").path("Service").path("Properties")).remove("PrivateDnsName");
            ObjectNode output = (ObjectNode) root.path("Outputs");
            for (String key : List.of("DnsState", "DnsType", "DnsValue", "DnsName")) {
                output.remove(key);
            }
        }
        return root;
    }

    private static void assertMarker(String value, ServiceConfiguration service) {
        assertEquals(List.of(value), service.tags().stream().filter(tag -> !tag.key().startsWith("aws:"))
                .map(tag -> tag.value()).toList());
    }

    private static ServiceConfiguration describe(Ec2Client ec2, String serviceId) {
        return ec2.describeVpcEndpointServiceConfigurations(r -> r.serviceIds(serviceId))
                .serviceConfigurations().getFirst();
    }

    private static List<String> principals(Ec2Client ec2, String serviceId) {
        return ec2.describeVpcEndpointServicePermissions(r -> r.serviceId(serviceId)).allowedPrincipals()
                .stream().map(AllowedPrincipal::principal).toList();
    }

    private static Map<String, String> outputs(Stack stack) {
        return stack.outputs().stream().collect(Collectors.toMap(Output::outputKey, Output::outputValue));
    }

    private static Parameter parameter(String key, String value) {
        return Parameter.builder().parameterKey(key).parameterValue(value).build();
    }

    private static String template(String name) {
        return """
            {
              "Parameters": {
                "Acceptance": {"Type": "String"},
                "Principal": {"Type": "String"},
                "Marker": {"Type": "String"}
              },
              "Resources": {
                "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.91.0.0/16"}},
                "SubnetA": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                            "CidrBlock": "10.91.1.0/24", "AvailabilityZone": "us-east-1a"}},
                "SubnetB": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                            "CidrBlock": "10.91.2.0/24", "AvailabilityZone": "us-east-1b"}},
                "Nlb": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer", "Properties": {
                  "Name": "%s", "Type": "network", "Scheme": "internal",
                  "Subnets": [{"Ref": "SubnetA"}, {"Ref": "SubnetB"}]}},
                "Service": {"Type": "AWS::EC2::VPCEndpointService", "Properties": {
                  "NetworkLoadBalancerArns": [{"Ref": "Nlb"}],
                  "AcceptanceRequired": {"Ref": "Acceptance"},
                  "PrivateDnsName": "svc.example.com",
                  "Tags": [{"Key": "marker", "Value": {"Ref": "Marker"}}]}},
                "Permissions": {"Type": "AWS::EC2::VPCEndpointServicePermissions", "Properties": {
                  "ServiceId": {"Ref": "Service"},
                  "AllowedPrincipals": [{"Ref": "Principal"}]}}
              },
              "Outputs": {
                "NlbArn": {"Value": {"Ref": "Nlb"}},
                "ServiceRef": {"Value": {"Ref": "Service"}},
                "ServiceId": {"Value": {"Fn::GetAtt": ["Service", "ServiceId"]}},
                "PermissionsRef": {"Value": {"Ref": "Permissions"}},
                "DnsState": {"Value": {"Fn::GetAtt": ["Service", "PrivateDnsNameConfiguration.State"]}},
                "DnsType": {"Value": {"Fn::GetAtt": ["Service", "PrivateDnsNameConfiguration.Type"]}},
                "DnsValue": {"Value": {"Fn::GetAtt": ["Service", "PrivateDnsNameConfiguration.Value"]}},
                "DnsName": {"Value": {"Fn::GetAtt": ["Service", "PrivateDnsNameConfiguration.Name"]}}
              }
            }
            """.formatted(name);
    }
}
