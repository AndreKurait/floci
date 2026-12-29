package io.floci.aws.services.ec2;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamDocuments;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Ec2Exception;
import software.amazon.awssdk.services.ec2.model.ResourceType;
import software.amazon.awssdk.services.ec2.model.Tag;
import software.amazon.awssdk.services.ec2.model.VpcEndpointType;
import software.amazon.awssdk.services.iam.IamClient;

import java.net.URI;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Amazon OpenSearch Service's service-linked role policy lets the service delete and modify only the
 * VPC endpoints it manages: AmazonOpenSearchServiceRolePolicy grants {@code ec2:DeleteVpcEndpoints}
 * and {@code ec2:ModifyVpcEndpoint} on {@code vpc-endpoint/*} with
 * {@code StringEquals aws:ResourceTag/OpenSearchManaged = "true"}. Each endpoint is checked with its
 * own stored tags, so the grant reaches a tagged endpoint and no other.
 *
 * <p>The principal holds a customer-managed copy of the current AWS managed policy document under
 * signed IAM enforcement. Service-linked policies cannot be manually attached to a regular user.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2VpcEndpointResourceTagIamIntegrationTest {

    private static final String ADMIN = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""";
    private static final String SLR_POLICY =
            "arn:aws:iam::aws:policy/aws-service-role/AmazonOpenSearchServiceRolePolicy";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI endpoint;

    @Test
    void theServiceLinkedRoleDeletesOnlyTheEndpointsTaggedOpenSearchManaged() throws Exception {
        Ec2Client admin = client(SignedIamUsers.createUser(endpoint, "vpce-admin-", "admin", ADMIN));
        Ec2Client service = servicePolicyClient();
        String vpc = admin.createVpc(request -> request.cidrBlock("10.57.0.0/16")).vpc().vpcId();
        cleanup.register(() -> admin.deleteVpc(request -> request.vpcId(vpc)));

        String managed = gatewayEndpoint(admin, vpc, Map.of("OpenSearchManaged", "true"));
        String untagged = gatewayEndpoint(admin, vpc, Map.of());
        String otherValue = gatewayEndpoint(admin, vpc, Map.of("OpenSearchManaged", "false"));

        denied(() -> service.deleteVpcEndpoints(request -> request.vpcEndpointIds(untagged)));
        denied(() -> service.deleteVpcEndpoints(request -> request.vpcEndpointIds(otherValue)));
        // One endpoint the grant does not reach refuses the whole batch.
        denied(() -> service.deleteVpcEndpoints(request -> request.vpcEndpointIds(managed, untagged)));
        assertTrue(exists(admin, managed) && exists(admin, untagged) && exists(admin, otherValue));

        service.deleteVpcEndpoints(request -> request.vpcEndpointIds(managed));
        assertTrue(!exists(admin, managed), "the tagged endpoint was deleted");
        assertTrue(exists(admin, untagged) && exists(admin, otherValue));
    }

    @Test
    void theSameTagScopesModifyVpcEndpoint() throws Exception {
        Ec2Client admin = client(SignedIamUsers.createUser(endpoint, "vpce-admin-", "admin", ADMIN));
        Ec2Client service = servicePolicyClient();
        String vpc = admin.createVpc(request -> request.cidrBlock("10.58.0.0/16")).vpc().vpcId();
        cleanup.register(() -> admin.deleteVpc(request -> request.vpcId(vpc)));
        String managed = gatewayEndpoint(admin, vpc, Map.of("OpenSearchManaged", "true"));
        String untagged = gatewayEndpoint(admin, vpc, Map.of());

        service.modifyVpcEndpoint(request -> request.vpcEndpointId(managed).resetPolicy(true));
        denied(() -> service.modifyVpcEndpoint(request -> request.vpcEndpointId(untagged).resetPolicy(true)));
    }

    @Test
    void instanceConnectUsesTheEc2InstancesStoredTags() throws Exception {
        RestAssuredJsonUtils.configureAwsContentTypes();
        Ec2Client admin = client(SignedIamUsers.createUser(endpoint, "connect-admin-", "admin", ADMIN));
        String instance = admin.runInstances(request -> request.imageId("ami-0abcdef1234567890")
                .instanceType("t3.micro").minCount(1).maxCount(1)
                .tagSpecifications(spec -> spec.resourceType(ResourceType.INSTANCE)
                        .tags(tag -> tag.key("Team").value("operations"))))
                .instances().getFirst().instanceId();
        cleanup.register(() -> admin.terminateInstances(request -> request.instanceIds(instance)));
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Action":"ec2-instance-connect:SendSerialConsoleSSHPublicKey",
                 "Resource":"arn:aws:ec2:us-east-1:000000000000:instance/*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/Team":"operations"}}}]}
                """;
        try (SignedIamUsers.User caller = SignedIamUsers.createUser(endpoint, "connect-tags-", "tags", policy)) {
            sendSerialKey(caller, instance, 400, "SerialConsoleSessionUnsupportedException");
            admin.deleteTags(request -> request.resources(instance).tags(tag -> tag.key("Team")));
            sendSerialKey(caller, instance, 400, "AccessDeniedException");
            admin.createTags(request -> request.resources(instance).tags(tag -> tag.key("Team").value("other")));
            sendSerialKey(caller, instance, 400, "AccessDeniedException");
            admin.createTags(request -> request.resources(instance).tags(tag -> tag.key("Team").value("operations")));
            sendSerialKey(caller, instance, 400, "SerialConsoleSessionUnsupportedException");
        }
    }

    private void sendSerialKey(SignedIamUsers.User caller, String instance, int status, String code) {
        String body = """
                {"InstanceId":"%s","SerialPort":0,
                 "SSHPublicKey":"ssh-ed25519 AAAAC3NzaC1lZDI1NTE5AAAAIOMqqnkVzrm0SdG6UOoqKLsabgH5C9okWi0dh2l9GKJl user@host"}
                """.formatted(instance);
        given().filter(caller.signer("ec2-instance-connect"))
                .header("X-Amz-Target", "AWSEC2InstanceConnectService.SendSerialConsoleSSHPublicKey")
                .contentType("application/x-amz-json-1.1").body(body).post(endpoint)
                .then().statusCode(status).body("__type", equalTo(code));
    }

    private Ec2Client servicePolicyClient() throws Exception {
        try (IamClient iam = iamClient()) {
            String version = iam.getPolicy(request -> request.policyArn(SLR_POLICY)).policy().defaultVersionId();
            String document = IamDocuments.decoded(iam.getPolicyVersion(
                    request -> request.policyArn(SLR_POLICY).versionId(version)).policyVersion().document());
            SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "vpce-policy-");
            Ec2Client client = client(user);
            String policy = iam.createPolicy(request -> request.policyName("vpce-policy-" + UUID.randomUUID())
                    .policyDocument(document)).policy().arn();
            cleanup.register(() -> {
                try (IamClient cleanupIam = iamClient()) {
                    cleanupIam.deletePolicy(request -> request.policyArn(policy));
                }
            });
            iam.attachUserPolicy(request -> request.userName(user.name()).policyArn(policy));
            cleanup.register(() -> {
                try (IamClient cleanupIam = iamClient()) {
                    cleanupIam.detachUserPolicy(request -> request.userName(user.name()).policyArn(policy));
                }
            });
            return client;
        }
    }

    private IamClient iamClient() {
        return AwsTestClients.create(IamClient.builder(), "test", Region.US_EAST_1, endpoint);
    }

    private Ec2Client client(SignedIamUsers.User user) {
        // Registered first, so it runs after everything this user's client made is cleaned up.
        cleanup.register(() -> {
            try {
                user.close();
            } catch (Exception error) {
                throw new IllegalStateException("Cannot retire the owned IAM test user", error);
            }
        });
        Ec2Client client = Ec2Client.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .httpClientBuilder(UrlConnectionHttpClient.builder())
                .credentialsProvider(StaticCredentialsProvider.create(
                        AwsBasicCredentials.create(user.accessKeyId(), user.secretAccessKey()))).build();
        cleanup.register(client::close);
        return client;
    }

    private String gatewayEndpoint(Ec2Client admin, String vpc, Map<String, String> tags) {
        String id = admin.createVpcEndpoint(request -> {
            request.vpcId(vpc).serviceName("com.amazonaws.us-east-1.s3").vpcEndpointType(VpcEndpointType.GATEWAY);
            if (!tags.isEmpty()) {
                request.tagSpecifications(spec -> spec.resourceType(ResourceType.VPC_ENDPOINT)
                        .tags(tags.entrySet().stream()
                                .map(tag -> Tag.builder()
                                        .key(tag.getKey()).value(tag.getValue()).build())
                                .toList()));
            }
        }).vpcEndpoint().vpcEndpointId();
        cleanup.register(() -> {
            if (exists(admin, id)) {
                admin.deleteVpcEndpoints(request -> request.vpcEndpointIds(id));
            }
        });
        return id;
    }

    private static boolean exists(Ec2Client admin, String endpointId) {
        return admin.describeVpcEndpoints(request -> request.filters(filter -> filter.name("vpc-endpoint-id")
                        .values(endpointId))).vpcEndpoints().stream()
                .anyMatch(found -> endpointId.equals(found.vpcEndpointId())
                        && !"deleted".equalsIgnoreCase(found.stateAsString()));
    }

    private void denied(Runnable action) {
        assertEquals(403, assertThrows(Ec2Exception.class, action::run).statusCode());
    }
}
