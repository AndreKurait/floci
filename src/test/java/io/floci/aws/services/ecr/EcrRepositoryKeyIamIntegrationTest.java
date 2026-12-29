package io.floci.aws.services.ecr;

import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EcrRegistryMocks;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.EncryptionType;
import software.amazon.awssdk.services.ecr.model.KmsException;
import software.amazon.awssdk.services.kms.KmsClient;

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
 * A repository under an AWS KMS key is created by who may look at the key and grant it, and deleted by who may retire
 * the grants: ECR does each as its caller.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EcrRepositoryKeyIamIntegrationTest {

    private static final Region REGION = Region.US_EAST_1;
    private static final String ECR = statement("Allow", "ecr:*", "*");
    private static final String VIA_ECR = "\"StringEquals\":{\"kms:ViaService\":\"ecr.us-east-1.amazonaws.com\"}";
    private static final String DESCRIBE = "kms:DescribeKey";
    private static final String GRANT = "kms:CreateGrant";
    private static final String RETIRE = "kms:RetireGrant";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @InjectMock
    EcrRegistryManager registry;

    @TestHTTPResource("/")
    URI baseUri;

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(770000000000L, 779999999999L));
    private EcrClient ecr;
    private KmsClient kms;
    private String key;

    @BeforeEach
    void open() {
        EcrRegistryMocks.namesRepositories(registry);
        ecr = AwsTestClients.create(EcrClient.builder(), account, REGION);
        kms = AwsTestClients.create(KmsClient.builder(), account, REGION);
        key = kms.createKey().keyMetadata().arn();
    }

    @AfterEach
    void close() {
        ecr.close();
        kms.close();
    }

    // Catches: a repository created under a key by a caller who may not look at it or not grant it, and one deleted by
    // a caller who may not retire what ECR holds on it.
    @Test
    void aRepositoryUnderAKeyNeedsThePermissionsOnTheKey() {
        User user = user(ECR);
        refused(user, DESCRIBE, key, () -> create(user, "keyed", key));
        allow(user, ECR, on(GRANT, ""));
        refused(user, DESCRIBE, key, () -> create(user, "keyed", key));
        allow(user, ECR, on(DESCRIBE, ""));
        refused(user, GRANT, key, () -> create(user, "keyed", key));
        assertEquals(List.of(), ecr.describeRepositories().repositories());
        assertEquals(0, grants());

        allow(user, ECR, on(DESCRIBE, ""), on(GRANT, ""));
        assertEquals(key, create(user, "keyed", key));
        assertEquals(2, grants());

        refused(user, RETIRE, key, () -> delete(user, "keyed"));
        assertEquals(1, ecr.describeRepositories().repositories().size());
        assertEquals(2, grants());
        allow(user, ECR, on(RETIRE, ""));
        delete(user, "keyed");
        assertEquals(List.of(), ecr.describeRepositories().repositories());
        assertEquals(0, grants());
    }

    // Catches: a repository on ECR's own key that asks its creator for a permission, or its deleter for none.
    @Test
    void theAwsManagedKeyNeedsAPermissionToDeleteTheRepositoryAlone() {
        User user = user(ECR);
        String managed = create(user, "managed", null);
        assertEquals(kms.describeKey(request -> request.keyId("alias/aws/ecr")).keyMetadata().arn(), managed);
        refused(user, RETIRE, managed, () -> delete(user, "managed"));
        allow(user, ECR, statement("Allow", RETIRE, managed));
        delete(user, "managed");

        allow(user, ECR);
        try (EcrClient caller = client(user)) {
            caller.createRepository(request -> request.repositoryName("plain"));
        }
        delete(user, "plain");
    }

    // Catches: a permission limited to ECR's requests, or to one repository, that isn't met by them or is met by
    // another's, and one limited by a key of the grant that no page gives the value of.
    @Test
    void aPermissionOnTheKeyIsReadWithTheServiceAndWhatTheGrantHolds() {
        String describe = on(DESCRIBE, VIA_ECR);
        String narrow = on(GRANT, VIA_ECR.replace("}", ",\"kms:GranteePrincipal\":\"ecr.us-east-1.amazonaws.com\","
                + "\"kms:EncryptionContext:aws:ecr:arn\":\"arn:aws:ecr:us-east-1:" + account + ":repository/keyed\"}")
                + ",\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"},\"ForAllValues:StringEquals\":{"
                + "\"kms:GrantOperations\":[\"Decrypt\",\"GenerateDataKey\"]}");
        User user = user(ECR, describe, narrow);
        refused(user, GRANT, key, () -> create(user, "other", key));
        assertEquals(key, create(user, "keyed", key));
        try (KmsClient direct = AwsTestClients.create(KmsClient.builder(), user.accessKey(), REGION)) {
            assertEquals("AccessDeniedException", assertThrows(
                    software.amazon.awssdk.services.kms.model.KmsException.class, () -> direct.describeKey(request ->
                            request.keyId(key))).awsErrorDetails().errorCode());
        }

        allow(user, ECR, on(RETIRE, VIA_ECR.replace("}", ",\"kms:GrantConstraintType\":\"EncryptionContextSubset\"}")));
        refused(user, RETIRE, key, () -> delete(user, "keyed"));
        allow(user, ECR, on(RETIRE, VIA_ECR));
        delete(user, "keyed");
        assertEquals(0, grants());
    }

    // Catches: a key policy that refuses what ECR asks to make the repository, passed over for a caller with every
    // permission.
    @Test
    void aKeyPolicyThatRefusesEcrsRequestsIsHeard() {
        User user = user(ECR, statement("Allow", "kms:*", "*"));
        denyInTheKeyPolicy(DESCRIBE);
        deniedByTheKey(user, DESCRIBE, () -> create(user, "keyed", key));
        denyInTheKeyPolicy(GRANT);
        deniedByTheKey(user, GRANT, () -> create(user, "keyed", key));
        // "The kms:RetireGrant permission is not effective in a key policy": the caller's own policies decide.
        denyInTheKeyPolicy(RETIRE);
        assertEquals(key, create(user, "keyed", key));
        delete(user, "keyed");
        assertEquals(0, grants());
    }

    private void refused(User user, String action, String key, Executable call) {
        refusedFor(user, action, key, " because no identity-based policy allows the " + action + " action", call);
    }

    private void deniedByTheKey(User user, String action, Executable call) {
        refusedFor(user, action, key, " with an explicit deny in a resource-based policy", call);
    }

    private static void refusedFor(User user, String action, String key, String reason, Executable call) {
        KmsException refused = assertThrows(KmsException.class, call);
        assertEquals(List.of("KmsException", 400, "AccessDeniedException"), List.of(refused.awsErrorDetails()
                .errorCode(), refused.statusCode(), refused.kmsError()));
        String message = refused.awsErrorDetails().errorMessage();
        assertTrue(Pattern.matches(Pattern.quote("The Amazon ECR action failed due to a KMS exception: User: "
                + user.arn() + " is not authorized to perform: " + action + " on resource: " + key + reason
                + " (Service: AWSKMS; Status Code: 400; Error Code: AccessDeniedException; Request ID: ")
                + "[0-9a-f-]{36}; Proxy: null\\)", message), message);
    }

    private void denyInTheKeyPolicy(String action) {
        String root = "{\"AWS\":\"arn:aws:iam::" + account + ":root\"}";
        kms.putKeyPolicy(request -> request.keyId(key).policyName("default").policy(policyOf(
                "{\"Effect\":\"Allow\",\"Principal\":" + root + ",\"Action\":\"kms:*\",\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Principal\":" + root + ",\"Action\":\"" + action
                        + "\",\"Resource\":\"*\",\"Condition\":{" + VIA_ECR + "}}")));
    }

    private int grants() {
        return kms.listGrants(request -> request.keyId(key)).grants().size();
    }

    private static String create(User user, String name, String key) {
        try (EcrClient caller = client(user)) {
            return caller.createRepository(request -> request.repositoryName(name).encryptionConfiguration(encryption ->
                    encryption.encryptionType(EncryptionType.KMS).kmsKey(key))).repository().encryptionConfiguration()
                    .kmsKey();
        }
    }

    private static void delete(User user, String name) {
        try (EcrClient caller = client(user)) {
            caller.deleteRepository(request -> request.repositoryName(name));
        }
    }

    private static EcrClient client(User user) {
        return AwsTestClients.create(EcrClient.builder(), user.accessKey(), REGION);
    }

    private User user(String... statements) {
        String name = uniqueName("repository-key");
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
