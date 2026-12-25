package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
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
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.ReplicationStatusType;
import software.amazon.awssdk.services.secretsmanager.model.ResourceNotFoundException;
import software.amazon.awssdk.services.secretsmanager.model.StatusType;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.floci.aws.testing.RoleSecretFixture.ACCOUNT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** With IAM enforcement on, a stack replicates a secret only under a key whoever runs it may use. */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationSecretReplicaIamIntegrationTest {

    private static final String REPLICA_REGION = "us-west-2";
    private static final String STACKS = statement("Allow", "cloudformation:*", "*") + ","
            + statement("Allow", "secretsmanager:*", "*");
    private static final String KEYS = statement("Allow", "kms:*", "*");

    @Inject
    KmsService kms;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = uniqueName("secret-replica-");
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private SecretsManagerClient replicas;
    private String user;

    @BeforeEach
    void setUp() {
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        replicas = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT, Region.of(REPLICA_REGION));
        user = uniqueName("cfn-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
    }

    @AfterEach
    void tearDown() {
        CfnStackWaits.deleteStack(root, name);
        root.close();
        caller.close();
        replicas.close();
    }

    @Test
    void aReplicaNeedsItsKeyOfWhoeverRunsTheStack() {
        String first = key("first");
        String second = key("second");

        for (String action : List.of("kms:GenerateDataKey", "kms:Encrypt")) {
            allow(STACKS + "," + KEYS + "," + statement("Deny", action, first));
            caller.createStack(request -> request.stackName(name).templateBody(template(first)));
            CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
            assertEquals(StatusType.FAILED, status().status());
            assertThrows(ResourceNotFoundException.class, this::replicaKey);
            CfnStackWaits.deleteStack(root, name);
        }

        allow(STACKS + "," + KEYS + "," + statement("Deny", "kms:Encrypt", second));
        caller.createStack(request -> request.stackName(name).templateBody(template(first)));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
        assertEquals(StatusType.IN_SYNC, status().status());
        assertEquals(first, replicaKey());

        caller.updateStack(request -> request.stackName(name).templateBody(template(second)));
        CfnStackWaits.awaitStatus(root, name, "UPDATE_COMPLETE");
        assertEquals(first, replicaKey());
    }

    /** The permission to copy a secret, and a condition on where to, hold for the Regions a stack copies one to. */
    @Test
    void aSecretIsCopiedOnlyToTheRegionsItsCallerMayCopyItTo() {
        String replicate = "secretsmanager:ReplicateSecretToRegions";
        for (String denied : List.of(statement("Deny", replicate, "*"), """
                {"Effect": "Deny", "Action": "%s", "Resource": "*", "Condition": {
                  "ForAnyValue:StringEquals": {"secretsmanager:AddReplicaRegions": "%s"}}}"""
                .formatted(replicate, REPLICA_REGION), """
                {"Effect": "Deny", "Action": "secretsmanager:CreateSecret", "Resource": "*", "Condition": {
                  "ForAnyValue:StringEquals": {"secretsmanager:AddReplicaRegions": "%s"}}}"""
                .formatted(REPLICA_REGION))) {
            allow(STACKS + "," + KEYS + "," + denied);
            caller.createStack(request -> request.stackName(name).templateBody(template()));
            CfnStackWaits.awaitStatus(root, name, "ROLLBACK_COMPLETE");
            CfnStackWaits.deleteStack(root, name);
        }
        allow(STACKS + "," + KEYS + "," + """
                {"Effect": "Deny", "Action": "secretsmanager:*", "Resource": "*", "Condition": {
                  "ForAnyValue:StringEquals": {"secretsmanager:AddReplicaRegions": "eu-west-1"}}}""");
        caller.createStack(request -> request.stackName(name).templateBody(template()));
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
        assertEquals(StatusType.IN_SYNC, status().status());
    }

    private String key(String description) {
        return RequestScopes.callAs(ACCOUNT, REPLICA_REGION,
                () -> kms.createKey(description, REPLICA_REGION).getArn());
    }

    private void allow(String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "stacks",
                policyOf(statements));
    }

    private ReplicationStatusType status() {
        try (SecretsManagerClient primary = AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            return primary.describeSecret(request -> request.secretId(name)).replicationStatus().getFirst();
        }
    }

    private String replicaKey() {
        return replicas.describeSecret(request -> request.secretId(name)).kmsKeyId();
    }

    private String template() {
        return """
                {"Resources": {"Secret": {"Type": "AWS::SecretsManager::Secret", "Properties": {"Name": "%s",
                 "SecretString": "value", "ReplicaRegions": [{"Region": "%s"}]}}}}
                """.formatted(name, REPLICA_REGION);
    }

    private String template(String key) {
        return """
                {"Resources": {"Secret": {"Type": "AWS::SecretsManager::Secret", "Properties": {"Name": "%s",
                 "SecretString": "value", "ReplicaRegions": [{"Region": "%s", "KmsKeyId": "%s"}]}}}}
                """.formatted(name, REPLICA_REGION, key);
    }
}
