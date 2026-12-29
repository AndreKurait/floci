package io.floci.aws.services.secretsmanager;

import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.ServiceInvokedFunctions;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.mockito.Mockito;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.APIErrorType;
import software.amazon.awssdk.services.secretsmanager.model.BatchGetSecretValueResponse;
import software.amazon.awssdk.services.secretsmanager.model.SecretValueEntry;

import java.net.URI;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;

/**
 * A policy is decided on what Secrets Manager holds of the secret a request names: the function that rotates it
 * ({@code secretsmanager:resource/AllowRotationLambdaArn}), the type of a managed external secret
 * ({@code secretsmanager:resource/Type}) and the primary Region of a replicated one
 * ({@code secretsmanager:SecretPrimaryRegion}). A secret holding none of it has no such key.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SecretsManagerStoredKeysIamIntegrationTest {

    private static final String FUNCTION = "arn:aws:lambda:us-east-1:000000000000:function:rotates";
    private static final String TYPE = "SalesforceClientSecret";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @InjectMock
    LambdaService lambda;

    @BeforeEach
    void letTheFunctionsRotate() {
        Mockito.when(lambda.getFunctionByArn(anyString())).thenReturn(new LambdaFunction());
        Mockito.when(lambda.policyStatements(any(), any(), any()))
                .thenReturn(ServiceInvokedFunctions.statements("secretsmanager.amazonaws.com"));
        InvokeResult succeeded = new InvokeResult();
        succeeded.setStatusCode(200);
        Mockito.when(lambda.invoke(any(), any(), any(), any())).thenReturn(succeeded);
    }

    /** The statement AWS SAM's {@code AWSSecretsManagerRotationPolicy} gives the role of a rotation function. */
    @Test
    void aRotationFunctionsRoleReachesTheSecretsItRotatesAlone() throws Exception {
        String own = secret(null);
        String others = secret(null);
        String unrotated = secret(null);
        rotate(own, FUNCTION);
        rotate(others, FUNCTION + "-other");
        String batch = "{\"Effect\":\"Allow\",\"Action\":\"secretsmanager:BatchGetSecretValue\",\"Resource\":\"*\"}";
        String sam = """
                {"Effect":"Allow","Action":["secretsmanager:DescribeSecret","secretsmanager:GetSecretValue",
                 "secretsmanager:PutSecretValue","secretsmanager:UpdateSecretVersionStage"],
                 "Resource":"arn:aws:secretsmanager:us-east-1:000000000000:secret:*",
                 "Condition":{"StringEquals":{"secretsmanager:resource/AllowRotationLambdaArn":"%s"}}}"""
                .formatted(FUNCTION);

        asUser(Region.US_EAST_1, List.of(sam, batch), user -> {
            assertEquals(FUNCTION, user.describeSecret(r -> r.secretId(own)).rotationLambdaARN());
            assertEquals("value", user.getSecretValue(r -> r.secretId(name(own))).secretString());
            user.putSecretValue(r -> r.secretId(own).secretString("next").versionStages("AWSPENDING"));
            for (String refused : List.of(others, unrotated)) {
                assertDenied(() -> user.describeSecret(r -> r.secretId(refused)));
                assertDenied(() -> user.getSecretValue(r -> r.secretId(name(refused))));
                assertDenied(() -> user.putSecretValue(r -> r.secretId(refused).secretString("next")));
            }
            BatchGetSecretValueResponse read = user.batchGetSecretValue(r -> r.secretIdList(own, others, unrotated));
            assertEquals(List.of(own), read.secretValues().stream().map(SecretValueEntry::arn).toList());
            assertEquals(Set.of(others, unrotated),
                    read.errors().stream().map(APIErrorType::secretId).collect(Collectors.toSet()));
        });
    }

    @Test
    void aSecretIsCheckedOnTheTypeItHasNotTheOneAskedFor() throws Exception {
        String external = secret(TYPE);
        String plain = secret(null);

        asUser(Region.US_EAST_1, List.of(all("Allow"), on("Deny", "secretsmanager:resource/Type", TYPE)), user -> {
            assertDenied(() -> user.getSecretValue(r -> r.secretId(external)));
            assertDenied(() -> user.updateSecret(r -> r.secretId(external).type("Other")));
            assertEquals("value", user.getSecretValue(r -> r.secretId(plain)).secretString());
            user.updateSecret(r -> r.secretId(plain).type(TYPE));
            assertDenied(() -> user.deleteSecret(r -> r.secretId(plain)));
        });
    }

    @Test
    void aReplicatedSecretIsCheckedOnTheRegionOfItsPrimary() throws Exception {
        String single = secret(null);
        String replicated = secret(null);
        admin(client -> client.replicateSecretToRegions(r -> r.secretId(replicated)
                .addReplicaRegions(region -> region.region("eu-west-1"))));
        List<String> elsewhere = List.of(all("Allow"),
                on("Deny", "secretsmanager:SecretPrimaryRegion", "us-east-1"));

        asUser(Region.US_EAST_1, elsewhere, user -> {
            assertDenied(() -> user.getSecretValue(r -> r.secretId(replicated)));
            assertEquals("value", user.getSecretValue(r -> r.secretId(single)).secretString());
        });
        asUser(Region.EU_WEST_1, elsewhere, user ->
                assertDenied(() -> user.getSecretValue(r -> r.secretId(name(replicated)))));
        asUser(Region.EU_WEST_1, List.of(on("Allow", "secretsmanager:SecretPrimaryRegion", "us-east-1")), user ->
                assertEquals("value", user.getSecretValue(r -> r.secretId(name(replicated))).secretString()));
    }

    private static void assertDenied(Executable call) {
        assertAwsError("AccessDeniedException", 400, call);
    }

    private static String all(String effect) {
        return "{\"Effect\":\"" + effect + "\",\"Action\":\"secretsmanager:*\",\"Resource\":\"*\"}";
    }

    private static String on(String effect, String key, String value) {
        return all(effect).replaceFirst("}$", ",\"Condition\":{\"StringEquals\":{\"" + key + "\":\"" + value + "\"}}}");
    }

    private void rotate(String secret, String function) {
        admin(client -> client.rotateSecret(r -> r.secretId(secret).rotationLambdaARN(function)
                .rotateImmediately(false).rotationRules(rules -> rules.automaticallyAfterDays(7L))));
    }

    /** A secret holding "value", of a managed external secret's {@code type}, or of none for null. */
    private String secret(String type) {
        String[] arn = new String[1];
        admin(client -> arn[0] = client.createSecret(r -> r.name("stored-keys-" + UUID.randomUUID()).type(type)
                .secretString("value")).arn());
        cleanup.register(() -> admin(client -> client.deleteSecret(r -> r.secretId(arn[0])
                .forceDeleteWithoutRecovery(true))));
        return arn[0];
    }

    private static String name(String arn) {
        return arn.substring(arn.indexOf(":secret:") + ":secret:".length(), arn.lastIndexOf('-'));
    }

    private void admin(Consumer<SecretsManagerClient> body) {
        try (SecretsManagerClient admin = AwsTestClients.create(SecretsManagerClient.builder(), "test",
                Region.US_EAST_1, endpoint)) {
            body.accept(admin);
        }
    }

    private void asUser(Region region, List<String> statements, Consumer<SecretsManagerClient> body)
            throws Exception {
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "stored-keys-", "p", policy);
                SecretsManagerClient client = AwsTestClients.create(SecretsManagerClient.builder(),
                        user.accessKeyId(), user.secretAccessKey(), region, endpoint)) {
            body.accept(client);
        }
    }
}
