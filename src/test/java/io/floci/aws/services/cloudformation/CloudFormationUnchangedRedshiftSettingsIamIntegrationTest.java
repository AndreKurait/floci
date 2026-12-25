package io.floci.aws.services.cloudformation;

import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.redshift.RedshiftClient;
import software.amazon.awssdk.services.redshift.model.Cluster;
import software.amazon.awssdk.services.redshiftserverless.RedshiftServerlessClient;
import software.amazon.awssdk.services.redshiftserverless.model.LogExport;
import software.amazon.awssdk.services.s3.S3Client;

import java.util.List;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/** As {@link CloudFormationUnchangedSettingsIamIntegrationTest}, for Redshift. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationUnchangedRedshiftSettingsIamIntegrationTest extends CloudFormationEnforcementFixture {

    @InjectMock
    RedshiftContainerManager containers;
    @InjectMock
    RedshiftProxyManager proxies;

    @BeforeEach
    void aRuntime() {
        containers = StubbedMocks.install(RedshiftContainerManager.class, mock -> when(mock.start(anyString(),
                anyString(), anyString(), anyString(), any(), any())).thenAnswer(call ->
                new RedshiftContainerHandle("container", call.getArgument(1), "localhost", 5432)));
    }

    @Test
    void aClusterKeepsWhatAnUpdateLeaves() {
        String name = "wh-" + suffix;
        String role = "arn:aws:iam::" + account + ":role/";
        String template = resource("AWS::Redshift::Cluster", """
                "ClusterIdentifier":"%s","NodeType":"ra3.large","DBName":"dev","MasterUsername":"admin",
                "MasterUserPassword":"Original123","AutomatedSnapshotRetentionPeriod":7,"PubliclyAccessible":false,
                "IamRoles":["%sgiven"],"LoggingProperties":{"BucketName":"%s"},
                "DestinationRegion":"us-west-2","SnapshotCopyRetentionPeriod":9,
                "Tags":[{"Key":"team","Value":"red"},{"Key":"stage","Value":"one"}]"""
                .formatted(name, role, logBucket("one")));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        RedshiftClient redshift = AwsTestClients.create(RedshiftClient.builder(), account, Region.US_EAST_1, baseUri);
        redshift.modifyCluster(request -> request.clusterIdentifier(name).automatedSnapshotRetentionPeriod(3)
                .publiclyAccessible(true));
        redshift.modifyClusterIamRoles(request -> request.clusterIdentifier(name).removeIamRoles(role + "given"));
        redshift.disableLogging(request -> request.clusterIdentifier(name));
        redshift.disableSnapshotCopy(request -> request.clusterIdentifier(name));
        Supplier<List<Object>> settings = () -> {
            Cluster cluster = redshift.describeClusters(request -> request.clusterIdentifier(name)).clusters()
                    .getFirst();
            return List.of(cluster.automatedSnapshotRetentionPeriod(), cluster.publiclyAccessible(),
                    cluster.iamRoles().size(), cluster.clusterSnapshotCopyStatus() == null,
                    redshift.describeLoggingStatus(request -> request.clusterIdentifier(name)).loggingEnabled());
        };
        assertEquals(List.of(3, true, 0, true, false), settings.get());

        String retagged = template.replace("\"one\"", "\"two\"");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("redshift:CreateTags", "iam:PassRole")), retagged,
                "UPDATE_COMPLETE");
        assertEquals(List.of(3, true, 0, true, false), settings.get());

        String logged = retagged.replace("logs-one-" + suffix, logBucket("two"));
        deploy("UpdateStack", caller(STACKS_ONLY, allow("redshift:EnableLogging", "iam:PassRole")), logged,
                "UPDATE_COMPLETE");
        assertEquals(List.of(3, true, 0, true, true), settings.get());

        deploy("UpdateStack", caller(STACKS_ONLY, allow("redshift:ModifyCluster", "iam:PassRole")),
                logged.replace("\"AutomatedSnapshotRetentionPeriod\":7", "\"AutomatedSnapshotRetentionPeriod\":5"),
                "UPDATE_COMPLETE");
        assertEquals(List.of(5, false, 0, true, true), settings.get());
        redshift.close();
    }

    /** A bucket that takes the audit logs of Redshift. */
    private String logBucket(String name) {
        String bucket = "logs-" + name + "-" + suffix;
        S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), account, Region.US_EAST_1,
                baseUri);
        s3.createBucket(request -> request.bucket(bucket));
        s3.putBucketPolicy(request -> request.bucket(bucket).policy("{\"Version\":\"2012-10-17\",\"Statement\":[{"
                + "\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"redshift.amazonaws.com\"},\"Action\":\"s3:*\","
                + "\"Resource\":[\"arn:aws:s3:::" + bucket + "\",\"arn:aws:s3:::" + bucket + "/*\"]}]}"));
        s3.close();
        return bucket;
    }

    @Test
    void aNamespaceKeepsWhatAnUpdateLeaves() {
        String name = "ns-" + suffix;
        String template = resource("AWS::RedshiftServerless::Namespace", """
                "NamespaceName":"%s","AdminUsername":"admin","AdminUserPassword":"Original123",
                "LogExports":["userlog"],"SnapshotCopyConfigurations":[{"DestinationRegion":"us-west-2"}],
                "Tags":[{"Key":"stage","Value":"one"}]""".formatted(name));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        RedshiftServerlessClient serverless = AwsTestClients.create(RedshiftServerlessClient.builder(), account,
                Region.US_EAST_1, baseUri);
        serverless.updateNamespace(request -> request.namespaceName(name).logExports(LogExport.CONNECTIONLOG));
        String copy = serverless.listSnapshotCopyConfigurations(request -> request.namespaceName(name))
                .snapshotCopyConfigurations().getFirst().snapshotCopyConfigurationId();
        serverless.deleteSnapshotCopyConfiguration(request -> request.snapshotCopyConfigurationId(copy));
        Supplier<List<Object>> settings = () -> List.of(
                serverless.getNamespace(request -> request.namespaceName(name)).namespace().logExports(),
                serverless.listSnapshotCopyConfigurations(request -> request.namespaceName(name))
                        .snapshotCopyConfigurations().size());

        deploy("UpdateStack", caller(STACKS_ONLY, allow("redshift-serverless:TagResource")),
                template.replace("\"one\"", "\"two\""), "UPDATE_COMPLETE");

        assertEquals(List.of(List.of(LogExport.CONNECTIONLOG), 0), settings.get());
        serverless.close();
    }
}
