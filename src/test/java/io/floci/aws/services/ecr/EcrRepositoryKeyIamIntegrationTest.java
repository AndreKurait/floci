package io.floci.aws.services.ecr;

import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.EcrRegistryMocks;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.KeyCaller;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.EncryptionType;
import software.amazon.awssdk.services.ecr.model.KmsException;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.regex.Pattern;

import static io.floci.aws.testing.EnforcementFixtures.statement;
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

    private static final String VIA_ECR = "\"StringEquals\":{\"kms:ViaService\":\"ecr.us-east-1.amazonaws.com\"}";
    private static final String DESCRIBE = "kms:DescribeKey";
    private static final String GRANT = "kms:CreateGrant";
    private static final String RETIRE = "kms:RetireGrant";

    @RegisterExtension
    final KeyCaller user = new KeyCaller("ecr:*");

    @InjectMock
    EcrRegistryManager registry;

    private EcrClient ecr;
    private EcrClient caller;
    private KmsClient kms;
    private String key;

    @BeforeEach
    void open() {
        EcrRegistryMocks.namesRepositories(registry);
        ecr = user.admin(EcrClient.builder());
        caller = user.client(EcrClient.builder());
        kms = user.admin(KmsClient.builder());
        key = user.key();
    }

    // Catches: a repository created under a key by a caller who may not look at it or not grant it, and one deleted by
    // a caller who may not retire what ECR holds on it.
    @Test
    void aRepositoryUnderAKeyNeedsThePermissionsOnTheKey() {
        refused(DESCRIBE, key, () -> create("keyed", key));
        user.allow(on(GRANT, ""));
        refused(DESCRIBE, key, () -> create("keyed", key));
        user.allow(on(DESCRIBE, ""));
        refused(GRANT, key, () -> create("keyed", key));
        assertEquals(List.of(), ecr.describeRepositories().repositories());
        assertEquals(0, grants());

        user.allow(on(DESCRIBE, ""), on(GRANT, ""));
        assertEquals(key, create("keyed", key));
        assertEquals(2, grants());

        refused(RETIRE, key, () -> delete("keyed"));
        assertEquals(1, ecr.describeRepositories().repositories().size());
        assertEquals(2, grants());
        user.allow(on(RETIRE, ""));
        delete("keyed");
        assertEquals(List.of(), ecr.describeRepositories().repositories());
        assertEquals(0, grants());
    }

    // Catches: a repository on ECR's own key that asks its creator for a permission, or its deleter for none.
    @Test
    void theAwsManagedKeyNeedsAPermissionToDeleteTheRepositoryAlone() {
        String managed = create("managed", null);
        assertEquals(kms.describeKey(request -> request.keyId("alias/aws/ecr")).keyMetadata().arn(), managed);
        refused(RETIRE, managed, () -> delete("managed"));
        user.allow(statement("Allow", RETIRE, managed));
        delete("managed");

        user.allow();
        caller.createRepository(request -> request.repositoryName("plain"));
        delete("plain");
    }

    // Catches: a permission limited to ECR's requests, or to one repository, that isn't met by them or is met by
    // another's, and one limited by a key of the grant that no page gives the value of.
    @Test
    void aPermissionOnTheKeyIsReadWithTheServiceAndWhatTheGrantHolds() {
        String describe = on(DESCRIBE, VIA_ECR);
        String narrow = on(GRANT, VIA_ECR.replace("}", ",\"kms:GranteePrincipal\":\"ecr.us-east-1.amazonaws.com\","
                + "\"kms:EncryptionContext:aws:ecr:arn\":\"arn:aws:ecr:us-east-1:" + user.account()
                + ":repository/keyed\"}")
                + ",\"Bool\":{\"kms:GrantIsForAWSResource\":\"true\"},\"ForAllValues:StringEquals\":{"
                + "\"kms:GrantOperations\":[\"Decrypt\",\"GenerateDataKey\"]}");
        user.allow(describe, narrow);
        refused(GRANT, key, () -> create("other", key));
        assertEquals(key, create("keyed", key));
        try (KmsClient direct = user.client(KmsClient.builder())) {
            assertEquals("AccessDeniedException", assertThrows(
                    software.amazon.awssdk.services.kms.model.KmsException.class, () -> direct.describeKey(request ->
                            request.keyId(key))).awsErrorDetails().errorCode());
        }

        user.allow(on(RETIRE, VIA_ECR.replace("}", ",\"kms:GrantConstraintType\":\"EncryptionContextSubset\"}")));
        refused(RETIRE, key, () -> delete("keyed"));
        user.allow(on(RETIRE, VIA_ECR));
        delete("keyed");
        assertEquals(0, grants());
    }

    // Catches: a key policy that refuses what ECR asks to make the repository, passed over for a caller with every
    // permission.
    @Test
    void aKeyPolicyThatRefusesEcrsRequestsIsHeard() {
        user.allow(statement("Allow", "kms:*", "*"));
        denyInTheKeyPolicy(DESCRIBE);
        deniedByTheKey(DESCRIBE, () -> create("keyed", key));
        denyInTheKeyPolicy(GRANT);
        deniedByTheKey(GRANT, () -> create("keyed", key));
        // "The kms:RetireGrant permission is not effective in a key policy": the caller's own policies decide.
        denyInTheKeyPolicy(RETIRE);
        assertEquals(key, create("keyed", key));
        delete("keyed");
        assertEquals(0, grants());
    }

    private void refused(String action, String key, Executable call) {
        refusedFor(action, key, " because no identity-based policy allows the " + action + " action", call);
    }

    private void deniedByTheKey(String action, Executable call) {
        refusedFor(action, key, " with an explicit deny in a resource-based policy", call);
    }

    private void refusedFor(String action, String key, String reason, Executable call) {
        KmsException refused = assertThrows(KmsException.class, call);
        assertEquals(List.of("KmsException", 400, "AccessDeniedException"), List.of(refused.awsErrorDetails()
                .errorCode(), refused.statusCode(), refused.kmsError()));
        String message = refused.awsErrorDetails().errorMessage();
        assertTrue(Pattern.matches(Pattern.quote("The Amazon ECR action failed due to a KMS exception: User: "
                + user.userArn() + " is not authorized to perform: " + action + " on resource: " + key + reason
                + " (Service: AWSKMS; Status Code: 400; Error Code: AccessDeniedException; Request ID: ")
                + "[0-9a-f-]{36}; Proxy: null\\)", message), message);
    }

    private void denyInTheKeyPolicy(String action) {
        user.setKeyPolicy(key, """
                {"Effect":"Deny","Principal":{"AWS":"arn:aws:iam::%s:root"},"Action":"%s","Resource":"*",
                 "Condition":{%s}}""".formatted(user.account(), action, VIA_ECR));
    }

    private int grants() {
        return kms.listGrants(request -> request.keyId(key)).grants().size();
    }

    private String create(String name, String key) {
        return caller.createRepository(request -> request.repositoryName(name).encryptionConfiguration(encryption ->
                encryption.encryptionType(EncryptionType.KMS).kmsKey(key))).repository().encryptionConfiguration()
                .kmsKey();
    }

    private void delete(String name) {
        caller.deleteRepository(request -> request.repositoryName(name));
    }

    private String on(String action, String conditions) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + key + "\""
                + (conditions.isEmpty() ? "" : ",\"Condition\":{" + conditions + "}") + "}";
    }
}
