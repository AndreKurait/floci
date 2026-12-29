package io.floci.aws.services.eks;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.eks.EksClient;
import software.amazon.awssdk.services.eks.model.ClientException;
import software.amazon.awssdk.services.eks.model.EncryptionConfig;
import software.amazon.awssdk.services.eks.model.InvalidRequestException;
import software.amazon.awssdk.services.eks.model.ResourceNotFoundException;
import software.amazon.awssdk.services.eks.model.Update;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** With IAM enforcement on, whoever gives a cluster a KMS key needs the permissions EKS documents for it. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class EksEncryptionKeyIamIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/eks-role";
    private static final List<String> KEY_ACTIONS = List.of("kms:DescribeKey", "kms:CreateGrant");
    private static final String OWN = statement("Allow", "eks:*", "*") + ","
            + statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", "iam:PassRole", "*");

    @Inject
    KmsService kms;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private EksClient root;
    private EksClient caller;
    private CloudFormationClient stacks;
    private AwsRequestSigner signer;
    private String user;
    private String name;

    @BeforeEach
    void setUp() {
        root = AwsTestClients.create(EksClient.builder(), ACCOUNT, Region.US_EAST_1);
        user = uniqueName("eks-");
        name = uniqueName("keyed-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(EksClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        signer = AwsRequestSigner.signedAs(credentials.accessKeyId(), credentials.secretAccessKey(), "eks");
        stacks = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    @AfterEach
    void tearDown() {
        if (root.listClusters().clusters().contains(name)) {
            root.deleteCluster(request -> request.name(name));
        }
        root.close();
        caller.close();
        stacks.close();
    }

    @Test
    void creatingAClusterWithAKeyNeedsTheKey() {
        // Catches: a key given to a cluster by a caller who may not use it, or that KMS does not have.
        String key = key();
        assertNeedsTheKey(key, () -> create(key));
        assertThrows(ResourceNotFoundException.class, () -> root.describeCluster(request -> request.name(name)));
        allow(statement("Allow", "kms:*", "*"));
        String missing = key.substring(0, key.lastIndexOf('/')) + "/00000000-0000-0000-0000-000000000000";
        assertRefused(missing, () -> create(missing));

        allowKey(key);
        create(key);
        assertEquals(key, keyOf(name));
    }

    @Test
    void associatingAKeyNeedsTheKeyAndAClusterKeepsTheOneItHas() {
        // Catches: a key associated by a caller who may not use it, and a cluster moved to another key.
        String key = key();
        root.createCluster(request -> request.name(name).roleArn(ROLE));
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
        String key = key();
        String encryption = """
                "encryptionConfig":[{"resources":["secrets"],"provider":{"keyArn":"%s"}}]""".formatted(key);
        allowKey(key);
        root.createCluster(request -> request.name(name).roleArn(ROLE));
        presigned("/clusters/" + name + "/encryption-config/associate", "{" + encryption + "}");
        assertEquals(key, keyOf(name));

        root.deleteCluster(request -> request.name(name));
        presigned("/clusters", "{\"name\":\"" + name + "\",\"roleArn\":\"" + ROLE + "\"," + encryption + "}");
        assertEquals(key, keyOf(name));
    }

    @Test
    void aStacksClusterNeedsTheKeyFromWhoRunsTheStack() {
        // Catches: a stack that gives a cluster a key its caller may not use.
        String key = key();
        String template = "{\"Resources\": {\"Cluster\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {\"Name\":"
                + " \"" + name + "\", \"RoleArn\": \"" + ROLE + "\", \"EncryptionConfig\": [{\"Provider\":"
                + " {\"KeyArn\": \"" + key + "\"}, \"Resources\": [\"secrets\"]}]}}}}";
        allow(statement("Allow", "kms:*", "*"), statement("Deny", "kms:CreateGrant", key));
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
            allow(statement("Allow", "kms:*", "*"), statement("Deny", action, key));
            assertRefused(key, call);
        }
        allow(statement("Allow", "kms:DescribeKey", key), "{\"Effect\": \"Allow\", \"Action\": \"kms:CreateGrant\","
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
        caller.createCluster(request -> request.name(name).roleArn(ROLE).encryptionConfig(encryption(key)));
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
        allow(statement("Allow", KEY_ACTIONS.get(0), key), statement("Allow", KEY_ACTIONS.get(1), key));
    }

    private void allow(String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "eks",
                policyOf(OWN + "," + String.join(",", statements)));
    }

    /** A customer managed key of the account, whose default policy leaves who may use it to IAM policies. */
    private String key() {
        return RequestScopes.callAs(ACCOUNT, REGION, () -> kms.createKey("eks", REGION).getArn());
    }
}
