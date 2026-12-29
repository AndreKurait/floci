package io.floci.aws.services.kms;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.ForwardedEncryptionContexts;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.GrantOperation;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Grants on a key, constrained to an encryption context, for a secret whose request gives the context in a member this
 * test invents: Secrets Manager has none, and the setting names it.
 */
@QuarkusTest
@TestProfile(KmsForwardedEncryptionContextIntegrationTest.Profile.class)
class KmsForwardedEncryptionContextIntegrationTest {

    private static final Map<String, String> CONTEXT = Map.of("workload", "search-1");
    private static final Map<String, String> OTHER = Map.of("workload", "search-2");

    public static class Profile extends IamEnforcedServiceSettingsProfile {
        @Override
        public Map<String, String> getConfigOverrides() {
            Map<String, String> overrides = new HashMap<>(super.getConfigOverrides());
            overrides.put("floci.services.kms.forwarded-encryption-contexts",
                    "secretsmanager:CreateSecret=inventedSettings.workloadContext,"
                            + "secretsmanager:PutSecretValue=inventedSettings.workloadContext");
            return overrides;
        }
    }

    @Inject
    ForwardedEncryptionContexts contexts;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = account("79");
    private EnforcementFixtures.UserCredentials caller;
    private KmsClient kms;
    private String key;
    private String userArn;

    @BeforeEach
    void open() {
        kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
        key = kms.createKey().keyMetadata().arn();
        String user = uniqueName("context-");
        caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user);
        userArn = "arn:aws:iam::" + account + ":user/" + user;
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "secrets",
                policyOf(statement("Allow", "secretsmanager:*", "*")));
    }

    @AfterEach
    void close() {
        kms.close();
    }

    // Catches: a grant for the context the request gives that does not allow it, or one that allows it for another key,
    // operation or context.
    @Test
    void onlyAGrantForTheRequestsContextAllowsIt() {
        refused("CreateSecret", secret(CONTEXT));
        grant(kms.createKey().keyMetadata().arn(), CONTEXT, GrantOperation.GENERATE_DATA_KEY, GrantOperation.DECRYPT);
        grant(key, OTHER, GrantOperation.GENERATE_DATA_KEY, GrantOperation.DECRYPT);
        grant(key, CONTEXT, GrantOperation.ENCRYPT);
        refused("CreateSecret", secret(CONTEXT));

        grant(key, CONTEXT, GrantOperation.GENERATE_DATA_KEY, GrantOperation.DECRYPT);
        refused("CreateSecret", secret(Map.of()));
        refused("CreateSecret", secret(Map.of("workload", "search-3")));
        String arn = send("CreateSecret", secret(CONTEXT)).statusCode(200).extract().path("ARN");
        send("GetSecretValue", Map.of("SecretId", arn)).statusCode(200);
    }

    // Catches: a secret read without the context it was encrypted with, or one that needs no grant.
    @Test
    void theContextGoesWithLaterRequestsForTheSecret() {
        String creates = grant(key, CONTEXT, GrantOperation.GENERATE_DATA_KEY, GrantOperation.DECRYPT);
        String arn = send("CreateSecret", secret(CONTEXT)).statusCode(200).extract().path("ARN");
        kms.revokeGrant(request -> request.keyId(key).grantId(creates));
        grant(key, OTHER, GrantOperation.DECRYPT);
        refused("GetSecretValue", Map.of("SecretId", arn));

        grant(key, CONTEXT, GrantOperation.DECRYPT);
        send("GetSecretValue", Map.of("SecretId", arn)).statusCode(200);
    }

    // Catches: a caller who meets a grant for another secret by naming that secret in a context of his own.
    @Test
    void aRequestCannotReplaceAPairTheServiceSends() {
        String another = "arn:aws:secretsmanager:us-east-1:" + account + ":secret:another-AbCdEf";
        grant(key, Map.of("SecretARN", another), GrantOperation.GENERATE_DATA_KEY, GrantOperation.DECRYPT);
        for (String spelling : new String[] {"SecretARN", "secretarn", "SECRETARN"}) {
            refused("CreateSecret", secret(Map.of(spelling, another)));
        }
        grant(key, Map.of("secretarn", another), GrantOperation.GENERATE_DATA_KEY, GrantOperation.DECRYPT);
        refused("CreateSecret", secret(Map.of("secretarn", another)));
    }

    // Catches: a request that the key check allows and that then fails, as this one does for a token already used, but
    // leaves its context to the secret all the same.
    @Test
    void aFailedRequestLeavesTheSecretsContextAsItWas() {
        kms.createGrant(request -> request.keyId(key).granteePrincipal(userArn)
                .operations(GrantOperation.GENERATE_DATA_KEY, GrantOperation.DECRYPT));
        for (Map<String, String> context : List.of(CONTEXT, Map.<String, String>of())) {
            Map<String, Object> created = secret(context);
            String arn = send("CreateSecret", created).statusCode(200).extract().path("ARN");
            Optional<Map<String, String>> before = contexts.keptFor(arn);
            assertEquals(context, before.orElse(Map.of()));

            Map<String, Object> put = new HashMap<>(Map.of("SecretId", arn, "SecretString", "another",
                    "ClientRequestToken", created.get("ClientRequestToken"),
                    "inventedSettings", Map.of("workloadContext", OTHER)));
            send("PutSecretValue", put).statusCode(400).body("__type", containsString("ResourceExists"));
            assertEquals(before, contexts.keptFor(arn));

            put.put("ClientRequestToken", UUID.randomUUID().toString());
            send("PutSecretValue", put).statusCode(200);
            assertEquals(Optional.of(OTHER), contexts.keptFor(arn));
        }
    }

    // Catches: a deleted secret whose context a later one of its name would have.
    @Test
    void deletingTheSecretEndsItsContext() {
        grant(key, CONTEXT, GrantOperation.GENERATE_DATA_KEY, GrantOperation.DECRYPT);
        String arn = send("CreateSecret", secret(CONTEXT)).statusCode(200).extract().path("ARN");
        assertEquals(Optional.of(CONTEXT), contexts.keptFor(arn));
        send("DeleteSecret", Map.of("SecretId", arn, "ForceDeleteWithoutRecovery", true)).statusCode(200);
        assertEquals(Optional.empty(), contexts.keptFor(arn));
    }

    private static String account(String prefix) {
        return prefix + ThreadLocalRandom.current().nextLong(1000000000L, 9999999999L);
    }

    private String grant(String key, Map<String, String> context, GrantOperation... operations) {
        return kms.createGrant(request -> request.keyId(key).granteePrincipal(userArn).operations(operations)
                .constraints(constraints -> constraints.encryptionContextSubset(context))).grantId();
    }

    private Map<String, Object> secret(Map<String, String> context) {
        return Map.of("Name", uniqueName("context-"), "SecretString", "value", "KmsKeyId", key,
                "ClientRequestToken", UUID.randomUUID().toString(),
                "inventedSettings", Map.of("workloadContext", context));
    }

    private void refused(String operation, Map<String, Object> body) {
        send(operation, body).statusCode(400).body("__type", containsString("AccessDenied"));
    }

    private ValidatableResponse send(String operation, Map<String, ?> body) {
        return given().header("Authorization", auth(caller.accessKeyId(), "secretsmanager"))
                .header("X-Amz-Target", "secretsmanager." + operation).contentType("application/x-amz-json-1.1")
                .body(JacksonConfig.jsonMapper().writeValueAsString(body)).post("/").then();
    }
}
