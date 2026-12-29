package io.floci.aws.services.codeartifact;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.codeartifact.CodeartifactClient;
import software.amazon.awssdk.services.codeartifact.model.CodeartifactException;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KmsException;

import java.net.URI;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A domain under a customer managed key is created by who may look at the key and grant it: CodeArtifact does both as
 * its caller.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CodeArtifactDomainKeyIamIntegrationTest {

    private static final Region REGION = Region.US_EAST_1;
    private static final String CODEARTIFACT = statement("Allow", "codeartifact:*", "*");
    private static final String VIA_CODEARTIFACT =
            "\"StringEquals\":{\"kms:ViaService\":\"codeartifact.us-east-1.amazonaws.com\"}";
    private static final String DESCRIBE = "kms:DescribeKey";
    private static final String GRANT = "kms:CreateGrant";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI baseUri;

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(770000000000L, 779999999999L));
    private CodeartifactClient codeArtifact;
    private KmsClient kms;
    private String key;

    @BeforeEach
    void open() {
        codeArtifact = AwsTestClients.create(CodeartifactClient.builder(), account, REGION);
        kms = AwsTestClients.create(KmsClient.builder(), account, REGION);
        key = kms.createKey().keyMetadata().arn();
    }

    @AfterEach
    void close() {
        codeArtifact.close();
        kms.close();
    }

    // Catches: a domain created under a key by a caller who may not look at it, or not grant it.
    @Test
    void aDomainUnderAKeyNeedsBothPermissionsOnTheKey() {
        User creator = user(CODEARTIFACT);
        refusedByKms(creator, "keyed", " because no identity-based policy allows the kms:DescribeKey action");
        allow(creator, CODEARTIFACT, on(GRANT, ""));
        refusedByKms(creator, "keyed", " because no identity-based policy allows the kms:DescribeKey action");
        allow(creator, CODEARTIFACT, on(DESCRIBE, ""));
        refusedTheGrant(creator, "keyed");
        assertEquals(List.of(), codeArtifact.listDomains(request -> { }).domains());
        assertEquals(0, grants());

        allow(creator, CODEARTIFACT, on(DESCRIBE, ""), on(GRANT, ""));
        assertEquals(key, create(creator, "keyed", key));
        assertEquals(1, grants());

        // The AWS managed key of CodeArtifact needs no permission of the caller.
        allow(creator, CODEARTIFACT);
        create(creator, "unkeyed", null);
        // Nor does CodeArtifact need one to retire its own grant.
        try (CodeartifactClient caller = client(creator)) {
            caller.deleteDomain(request -> request.domain("keyed"));
        }
        assertEquals(0, grants());
    }

    // Catches: a permission limited to CodeArtifact's request, or to one domain, that isn't met by it or is met by
    // another.
    @Test
    void aPermissionOnTheKeyIsReadWithTheServiceAndWhatTheGrantHolds() {
        String describe = on(DESCRIBE, VIA_CODEARTIFACT);
        User creator = user(CODEARTIFACT, describe, on(GRANT, VIA_CODEARTIFACT
                + ",\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"},\"ForAllValues:StringEquals\":{"
                + "\"kms:GrantOperations\":[\"Decrypt\",\"Encrypt\"]}"));
        refusedTheGrant(creator, "keyed");

        String narrow = on(GRANT, VIA_CODEARTIFACT.replace("}", ",\"kms:GranteePrincipal\":"
                + "\"codeartifact.us-east-1.amazonaws.com\",\"kms:EncryptionContext:aws:codeartifact:domain\":"
                + "\"arn:aws:codeartifact:us-east-1:" + account + ":domain/keyed\"}")
                + ",\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"},\"ForAllValues:StringEquals\":{"
                + "\"kms:GrantOperations\":[\"Decrypt\",\"Encrypt\",\"GenerateDataKey\",\"ReEncryptTo\","
                + "\"RetireGrant\"]}");
        allow(creator, CODEARTIFACT, describe, narrow);
        refusedTheGrant(creator, "other");
        assertEquals(key, create(creator, "keyed", key));

        try (KmsClient direct = AwsTestClients.create(KmsClient.builder(), creator.accessKey(), REGION)) {
            assertEquals("AccessDeniedException", assertThrows(KmsException.class, () -> direct.createGrant(request ->
                    request.keyId(key).granteePrincipal("codeartifact.us-east-1.amazonaws.com")
                            .operationsWithStrings("Decrypt"))).awsErrorDetails().errorCode());
        }
        assertEquals(1, grants());
    }

    // Catches: a key policy that refuses what CodeArtifact asks, passed over for a caller with every permission.
    @Test
    void aKeyPolicyThatRefusesCodeArtifactsRequestsIsHeard() {
        User creator = user(CODEARTIFACT, statement("Allow", "kms:*", "*"));
        denyInTheKeyPolicy(DESCRIBE);
        refusedByKms(creator, "keyed", " with an explicit deny in a resource-based policy");
        denyInTheKeyPolicy(GRANT);
        refusedTheGrant(creator, "keyed");
        denyInTheKeyPolicy("kms:Encrypt");
        assertEquals(key, create(creator, "keyed", key));
    }

    private void refusedByKms(User user, String domain, String reason) {
        CodeartifactException refused = assertThrows(CodeartifactException.class, () -> create(user, domain, key));
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        String message = refused.awsErrorDetails().errorMessage();
        assertTrue(Pattern.matches(Pattern.quote("User: " + user.arn() + " is not authorized to perform: " + DESCRIBE
                + " on resource: " + key + reason) + " \\(Service: AWSKMS; Status Code: 400; Error Code: "
                + "AccessDeniedException; Request ID: [0-9a-f-]{36}; Proxy: null\\)", message), message);
    }

    private void refusedTheGrant(User user, String domain) {
        CodeartifactException refused = assertThrows(CodeartifactException.class, () -> create(user, domain, key));
        assertEquals(List.of("ValidationException", "KMS key does not have permission to create a grant."),
                List.of(refused.awsErrorDetails().errorCode(), refused.awsErrorDetails().errorMessage()));
    }

    private void denyInTheKeyPolicy(String action) {
        String root = "{\"AWS\":\"arn:aws:iam::" + account + ":root\"}";
        kms.putKeyPolicy(request -> request.keyId(key).policyName("default").policy(policyOf(
                "{\"Effect\":\"Allow\",\"Principal\":" + root + ",\"Action\":\"kms:*\",\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Principal\":" + root + ",\"Action\":\"" + action
                        + "\",\"Resource\":\"*\",\"Condition\":{" + VIA_CODEARTIFACT + "}}")));
    }

    private int grants() {
        return kms.listGrants(request -> request.keyId(key)).grants().size();
    }

    private static String create(User user, String domain, String key) {
        try (CodeartifactClient caller = client(user)) {
            return caller.createDomain(request -> request.domain(domain).encryptionKey(key)).domain().encryptionKey();
        }
    }

    private static CodeartifactClient client(User user) {
        return AwsTestClients.create(CodeartifactClient.builder(), user.accessKey(), REGION);
    }

    private User user(String... statements) {
        String name = uniqueName("domain-key");
        String accessKey = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(account, "iam"), name)
                .accessKeyId();
        User user = new User(name, accessKey, "arn:aws:iam::" + account + ":user/" + name);
        allow(user, statements);
        return user;
    }

    private void allow(User user, String... statements) {
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(account, "iam"), user.name(), "run",
                policyOf(String.join(",", statements)));
    }

    private String on(String action, String conditions) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + key + "\""
                + (conditions.isEmpty() ? "" : ",\"Condition\":{" + conditions + "}") + "}";
    }

    private record User(String name, String accessKey, String arn) {
    }
}
