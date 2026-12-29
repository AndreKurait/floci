package io.floci.aws.services.eks;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.KeyCaller;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.ClientException;
import software.amazon.awssdk.services.eks.model.EncryptionConfig;
import software.amazon.awssdk.services.eks.model.InvalidRequestException;
import software.amazon.awssdk.services.eks.model.ResourceNotFoundException;
import software.amazon.awssdk.services.eks.model.Update;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With IAM enforcement on, whoever gives a cluster a KMS key needs the permissions EKS documents for it. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class EksEncryptionKeyIamIntegrationTest {

    private static final List<String> KEY_ACTIONS = List.of("kms:DescribeKey", "kms:CreateGrant");

    @RegisterExtension
    final KeyCaller user = new KeyCaller("eks:*", "cloudformation:*", "iam:PassRole");

    private final String role = "arn:aws:iam::" + user.account() + ":role/eks-role";
    private EksClient root;
    private EksClient caller;
    private CloudFormationClient stacks;
    private AwsRequestSigner signer;
    private String name;

    @BeforeEach
    void setUp() {
        root = user.admin(EksClient.builder());
        caller = user.client(EksClient.builder());
        stacks = user.client(CloudFormationClient.builder());
        signer = AwsRequestSigner.signedAs(user.accessKeyId(), user.secretAccessKey(), "eks");
        name = uniqueName("keyed-");
    }

    @AfterEach
    void tearDown() {
        if (root.listClusters().clusters().contains(name)) {
            root.deleteCluster(request -> request.name(name));
        }
    }

    @Test
    void creatingAClusterWithAKeyNeedsTheKey() {
        // Catches: a key given to a cluster by a caller who may not use it, or that KMS does not have.
        String key = user.key();
        assertNeedsTheKey(key, () -> create(key));
        assertThrows(ResourceNotFoundException.class, () -> root.describeCluster(request -> request.name(name)));
        user.allow(statement("Allow", "kms:*", "*"));
        String missing = key.substring(0, key.lastIndexOf('/')) + "/00000000-0000-0000-0000-000000000000";
        assertRefused(missing, () -> create(missing));

        allowKey(key);
        create(key);
        assertEquals(key, keyOf(name));
    }

    @Test
    void associatingAKeyNeedsTheKeyAndAClusterKeepsTheOneItHas() {
        // Catches: a key associated by a caller who may not use it, and a cluster moved to another key.
        String key = user.key();
        root.createCluster(request -> request.name(name).roleArn(role));
        assertNeedsTheKey(key, () -> associate(key));
        assertFalse(root.describeCluster(request -> request.name(name)).cluster().hasEncryptionConfig());

        allowKey(key);
        Update update = associate(key);
        assertEquals("AssociateEncryptionConfig", update.typeAsString());
        assertEquals("EncryptionConfig=[{\"resources\":[\"secrets\"],\"provider\":{\"keyArn\":\"" + key + "\"}}]",
                update.params().getFirst().typeAsString() + "=" + update.params().getFirst().value());
        assertEquals(update, caller.describeUpdate(request -> request.name(name).updateId(update.id())).update());
        assertEquals(key, keyOf(name));
        assertThrows(InvalidRequestException.class, () -> associate(key));
    }

    @Test
    void aRequestSignedInItsQueryMayUseTheKeyItsSignerMayUse() throws Exception {
        // Catches: a signer the KMS check does not see, so that a caller who may use the key is refused.
        String key = user.key();
        String encryption = """
                "encryptionConfig":[{"resources":["secrets"],"provider":{"keyArn":"%s"}}]""".formatted(key);
        allowKey(key);
        root.createCluster(request -> request.name(name).roleArn(role));
        presigned("/clusters/" + name + "/encryption-config/associate", "{" + encryption + "}");
        assertEquals(key, keyOf(name));

        root.deleteCluster(request -> request.name(name));
        presigned("/clusters", "{\"name\":\"" + name + "\",\"roleArn\":\"" + role + "\"," + encryption + "}");
        assertEquals(key, keyOf(name));
    }

    @Test
    void aStacksClusterNeedsTheKeyFromWhoRunsTheStack() {
        // Catches: a stack that gives a cluster a key its caller may not use.
        String key = user.key();
        String template = "{\"Resources\": {\"Cluster\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {\"Name\":"
                + " \"" + name + "\", \"RoleArn\": \"" + role + "\", \"EncryptionConfig\": [{\"Provider\":"
                + " {\"KeyArn\": \"" + key + "\"}, \"Resources\": [\"secrets\"]}]}}}}";
        user.allow(statement("Allow", "kms:*", "*"), statement("Deny", "kms:CreateGrant", key));
        String refused = uniqueName("eks-key-");
        String created = uniqueName("eks-key-");
        try {
            CfnStackWaits.createStack(stacks, refused, template, "ROLLBACK_COMPLETE");
            assertFalse(root.listClusters().clusters().contains(name));
            allowKey(key);
            CfnStackWaits.createStack(stacks, created, template, "CREATE_COMPLETE");
            assertEquals(key, keyOf(name));
        } finally {
            CfnStackWaits.deleteStack(stacks, refused);
            CfnStackWaits.deleteStack(stacks, created);
        }
    }

    /** Each action denied refuses the key, and so does a grant for AWS services alone, which EKS does not ask with. */
    private void assertNeedsTheKey(String key, Runnable call) {
        for (String action : KEY_ACTIONS) {
            user.allow(statement("Allow", "kms:*", "*"), statement("Deny", action, key));
            assertRefused(key, call);
        }
        user.allow(statement("Allow", "kms:DescribeKey", key),
                "{\"Effect\": \"Allow\", \"Action\": \"kms:CreateGrant\","
                + " \"Resource\": \"" + key + "\", \"Condition\": {\"Bool\":"
                + " {\"kms:GrantIsForAWSResource\": \"true\"}}}");
        assertRefused(key, call);
    }

    private static void assertRefused(String key, Runnable call) {
        ClientException refused = assertThrows(ClientException.class, call::run);
        assertEquals(400, refused.statusCode());
        assertTrue(refused.awsErrorDetails().errorMessage().contains(key), refused.getMessage());
    }

    private void presigned(String path, String body) throws Exception {
        SignedRestRequests.sendPresigned(URI.create(RestAssured.baseURI + ":" + RestAssured.port), signer, "POST", path,
                body, "application/json").then().statusCode(200);
    }

    private void create(String key) {
        caller.createCluster(request -> request.name(name).roleArn(role).encryptionConfig(encryption(key)));
    }

    private Update associate(String key) {
        return caller.associateEncryptionConfig(request -> request.clusterName(name)
                .encryptionConfig(encryption(key))).update();
    }

    private static EncryptionConfig encryption(String key) {
        return EncryptionConfig.builder().resources("secrets").provider(provider -> provider.keyArn(key)).build();
    }

    private String keyOf(String cluster) {
        return root.describeCluster(request -> request.name(cluster)).cluster().encryptionConfig().getFirst()
                .provider().keyArn();
    }

    /** What EKS documents for the key {@code key}, and no more. */
    private void allowKey(String key) {
        user.allow(statement("Allow", KEY_ACTIONS.get(0), key), statement("Allow", KEY_ACTIONS.get(1), key));
    }
}
