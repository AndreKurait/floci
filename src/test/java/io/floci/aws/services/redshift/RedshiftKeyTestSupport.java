package io.floci.aws.services.redshift;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.Cluster;
import software.amazon.awssdk.services.redshift.model.Integration;
import software.amazon.awssdk.services.redshiftserverless.RedshiftServerlessClient;
import software.amazon.awssdk.services.redshiftserverless.model.Namespace;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

/** The requests that give something of Amazon Redshift or Redshift Serverless an AWS KMS key, and what each made. */
abstract class RedshiftKeyTestSupport {

    static final List<String> OF_A_CLUSTER = List.of("kms:GenerateDataKey", "kms:CreateGrant", "kms:DescribeKey",
            "kms:Encrypt", "kms:Decrypt");
    static final List<String> OF_AN_INTEGRATION = List.of("kms:CreateGrant", "kms:DescribeKey");

    enum Request {
        CREATE_CLUSTER, RESTORE_CLUSTER, MODIFY_CLUSTER, CREATE_INTEGRATION, CREATE_NAMESPACE, UPDATE_NAMESPACE;

        List<String> needed() {
            return this == CREATE_INTEGRATION ? OF_AN_INTEGRATION : OF_A_CLUSTER;
        }

        String denied() {
            return switch (this) {
                case CREATE_CLUSTER, RESTORE_CLUSTER, CREATE_INTEGRATION -> "DependentServiceAccessDenied";
                case MODIFY_CLUSTER -> "UnauthorizedOperation";
                case CREATE_NAMESPACE, UPDATE_NAMESPACE -> "AccessDeniedException";
            };
        }

        String unusable() {
            return this == CREATE_NAMESPACE || this == UPDATE_NAMESPACE ? "ValidationException"
                    : "InvalidParameterValue";
        }
    }

    /** Who sends a request: the account's root or a user of it. */
    record Sender(RedshiftClient redshift, RedshiftServerlessClient serverless) implements AutoCloseable {
        @Override
        public void close() {
            redshift.close();
            serverless.close();
        }
    }

    @InjectMock
    RedshiftContainerManager containers;

    @InjectMock
    RedshiftProxyManager proxies;

    @Inject
    S3Service s3;

    final String account = Long.toString(ThreadLocalRandom.current().nextLong(780000000000L, 789999999999L));
    final String name = uniqueName("keyed");
    Sender root;

    @BeforeEach
    void clustersRunNowhere() {
        containers = StubbedMocks.install(RedshiftContainerManager.class, mock -> {
            when(mock.start(anyString(), anyString(), anyString(), anyString(), any(), any()))
                    .thenReturn(new RedshiftContainerHandle("mock", "warehouse", "localhost", 5432));
            doAnswer(call -> Files.writeString(call.getArgument(3, Path.class), "SELECT 1;")).when(mock)
                    .takeSnapshot(anyString(), anyString(), anyString(), any(Path.class));
        });
        root = sender(account, "test");
    }

    @AfterEach
    void deleteWhatWasMade() {
        root.redshift().describeIntegrations(all -> { }).integrations().forEach(made ->
                root.redshift().deleteIntegration(delete -> delete.integrationArn(made.integrationArn())));
        root.redshift().describeClusters().clusters().forEach(made -> root.redshift().deleteCluster(delete ->
                delete.clusterIdentifier(made.clusterIdentifier()).skipFinalClusterSnapshot(true)));
        root.serverless().listNamespaces(all -> { }).namespaces().forEach(made ->
                root.serverless().deleteNamespace(delete -> delete.namespaceName(made.namespaceName())));
        root.close();
    }

    static Sender sender(String accessKeyId, String secretAccessKey) {
        return new Sender(
                AwsTestClients.create(RedshiftClient.builder(), accessKeyId, secretAccessKey, Region.US_EAST_1),
                AwsTestClients.create(RedshiftServerlessClient.builder(), accessKeyId, secretAccessKey,
                        Region.US_EAST_1));
    }

    /** Makes what {@code request} changes, reads or joins, all without a key of its own. */
    void prepare(Request request) {
        switch (request) {
            case RESTORE_CLUSTER -> {
                createCluster(root, name + "-source", null);
                root.redshift().createClusterSnapshot(create -> create.snapshotIdentifier(name)
                        .clusterIdentifier(name + "-source"));
            }
            case MODIFY_CLUSTER -> createCluster(root, name, null);
            case CREATE_INTEGRATION -> prepareIntegration();
            case UPDATE_NAMESPACE -> root.serverless().createNamespace(create -> create.namespaceName(name));
            case CREATE_CLUSTER, CREATE_NAMESPACE -> { }
        }
    }

    /** Makes the bucket and the namespace an integration joins, and answers the namespace's ARN. */
    String prepareIntegration() {
        RequestScopes.runAs(account, Region.US_EAST_1.id(), () -> s3.createBucket(name, Region.US_EAST_1.id()));
        return root.serverless().createNamespace(create -> create.namespaceName(name)).namespace().namespaceArn();
    }

    void send(Request request, Sender sender, String key) {
        switch (request) {
            case CREATE_CLUSTER -> createCluster(sender, name, key);
            case RESTORE_CLUSTER -> sender.redshift().restoreFromClusterSnapshot(restore -> restore
                    .clusterIdentifier(name).snapshotIdentifier(name).kmsKeyId(key));
            case MODIFY_CLUSTER -> sender.redshift().modifyCluster(modify -> modify.clusterIdentifier(name)
                    .encrypted(true).kmsKeyId(key));
            case CREATE_INTEGRATION -> sender.redshift().createIntegration(create -> create.integrationName(name)
                    .sourceArn("arn:aws:s3:::" + name).targetArn(namespace().namespaceArn()).kmsKeyId(key));
            case CREATE_NAMESPACE -> sender.serverless().createNamespace(create -> create.namespaceName(name)
                    .kmsKeyId(key));
            case UPDATE_NAMESPACE -> sender.serverless().updateNamespace(update -> update.namespaceName(name)
                    .kmsKeyId(key));
        }
    }

    private static void createCluster(Sender sender, String identifier, String key) {
        sender.redshift().createCluster(create -> create.clusterIdentifier(identifier).nodeType("ra3.large")
                .clusterType("single-node").masterUsername("admin").masterUserPassword("Original123").kmsKeyId(key));
    }

    AwsServiceException refusal(Request request, Sender sender, String key) {
        return assertThrows(AwsServiceException.class, () -> send(request, sender, key), request + " with " + key);
    }

    static void assertRefusal(String code, String message, AwsServiceException refusal) {
        assertEquals(List.of(code, message),
                List.of(refusal.awsErrorDetails().errorCode(), refusal.awsErrorDetails().errorMessage()));
    }

    /** The key of what {@code request} makes or changes: null where that is not there or was given none. */
    String keyOf(Request request) {
        return switch (request) {
            case CREATE_CLUSTER, RESTORE_CLUSTER, MODIFY_CLUSTER -> root.redshift().describeClusters().clusters()
                    .stream().filter(cluster -> name.equals(cluster.clusterIdentifier())).findFirst()
                    .map(Cluster::kmsKeyId).orElse(null);
            case CREATE_INTEGRATION -> root.redshift().describeIntegrations(all -> { }).integrations().stream()
                    .findFirst().map(Integration::kmsKeyId).orElse(null);
            case CREATE_NAMESPACE, UPDATE_NAMESPACE -> {
                Namespace made = namespace();
                yield made == null || "AWS_OWNED_KMS_KEY".equals(made.kmsKeyId()) ? null : made.kmsKeyId();
            }
        };
    }

    Namespace namespace() {
        return root.serverless().listNamespaces(all -> { }).namespaces().stream()
                .filter(made -> name.equals(made.namespaceName())).findFirst().orElse(null);
    }

    String key(Region region) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, region)) {
            return kms.createKey().keyMetadata().arn();
        }
    }

    String asymmetricKey() {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1)) {
            return kms.createKey(create -> create.keySpec(KeySpec.RSA_2048).keyUsage(KeyUsageType.ENCRYPT_DECRYPT))
                    .keyMetadata().arn();
        }
    }

    String disabledKey() {
        String key = key(Region.US_EAST_1);
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1)) {
            kms.disableKey(disable -> disable.keyId(key));
        }
        return key;
    }
}
