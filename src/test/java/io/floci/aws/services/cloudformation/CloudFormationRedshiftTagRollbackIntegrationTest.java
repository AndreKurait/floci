package io.floci.aws.services.cloudformation;

import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.container.RedshiftContainerHandle;
import io.floci.aws.services.redshift.container.RedshiftContainerManager;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshift.proxy.RedshiftProxyManager;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.StubbedMocks;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.CfnRequests.cfn;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * A stack cannot put every property of a Redshift cluster or a Redshift Serverless workgroup back, but it can the tags.
 * So a failed update that changed nothing else of them, such as one of the tags of the stack, rolls back.
 */
@QuarkusTest
class CloudFormationRedshiftTagRollbackIntegrationTest {

    private static final String REGION = "us-east-1";

    @InjectMock
    RedshiftContainerManager containers;
    @InjectMock
    RedshiftProxyManager proxies;
    @InjectMock
    RedshiftServerlessRuntime runtime;

    @Inject
    RedshiftService redshift;
    @Inject
    RedshiftServerlessService serverless;

    private final String name = "tags-" + UUID.randomUUID().toString().substring(0, 8);

    @BeforeEach
    void noContainers() {
        containers = StubbedMocks.install(RedshiftContainerManager.class, mock -> when(mock.start(anyString(),
                anyString(), anyString(), anyString(), any(), any())).thenAnswer(call ->
                new RedshiftContainerHandle("container", call.getArgument(1), "localhost", 5432)));
        runtime = StubbedMocks.install(RedshiftServerlessRuntime.class, mock -> when(mock.start(anyString(),
                anyString(), anyString(), anyString(), anyString(), anyString(), any(Endpoint.class), anyBoolean(),
                any(), any())).thenReturn(new RedshiftServerlessRuntime.Backend("127.0.0.1", 55432)));
    }

    @Test
    void aFailedUpdateOfTheTagsAloneRollsBack() {
        String later = CfnStackWaits.failingResourceAfter("Workgroup");
        try {
            deploy("CreateStack", "blue", template("one", 1, ""), "CREATE_COMPLETE");
            List<Map<String, String>> made = tags();
            assertEquals(List.of("one blue", "one blue"), made.stream()
                    .map(tags -> tags.get("Stage") + " " + tags.get("Team")).toList());

            deploy("UpdateStack", "blue", template("two", 1, later), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(made, tags());

            deploy("UpdateStack", "red", template("one", 1, later), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(made, tags());

            deploy("UpdateStack", "red", template("one", 1, ""), "UPDATE_COMPLETE");
            assertNotEquals(made, tags());

            deploy("UpdateStack", "red", template("two", 7, later), "UPDATE_ROLLBACK_FAILED");
            cfn("DescribeStackEvents", name).when().post("/").then().statusCode(200)
                    .body(containsString("Rollback is not implemented for AWS::Redshift::Cluster"));
        } finally {
            CfnStackWaits.deleteStack(name);
        }
    }

    private void deploy(String action, String team, String template, String expectedStatus) {
        cfn(action, name).formParam("TemplateBody", template).formParam("Tags.member.1.Key", "Team")
                .formParam("Tags.member.1.Value", team).when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(name, expectedStatus);
    }

    private List<Map<String, String>> tags() {
        return List.of(redshift.storedTags("arn:aws:redshift:" + REGION + ":000000000000:cluster:" + name),
                Map.copyOf(serverless.getWorkgroup(name, REGION).getTags()));
    }

    private String template(String stage, int retention, String later) {
        return """
                {"Resources": {
                  "Cluster": {"Type": "AWS::Redshift::Cluster", "Properties": {"ClusterIdentifier": "%1$s",
                    "NodeType": "ra3.large", "ClusterType": "single-node", "DBName": "dev", "MasterUsername": "admin",
                    "MasterUserPassword": "Original123", "AutomatedSnapshotRetentionPeriod": %3$d,
                    "Tags": [{"Key": "Stage", "Value": "%2$s"}]}},
                  "Namespace": {"Type": "AWS::RedshiftServerless::Namespace", "Properties": {"NamespaceName": "%1$s",
                    "AdminUsername": "admin", "AdminUserPassword": "Original123"}},
                  "Workgroup": {"Type": "AWS::RedshiftServerless::Workgroup", "DependsOn": "Cluster", "Properties": {
                    "WorkgroupName": "%1$s", "NamespaceName": {"Ref": "Namespace"},
                    "Tags": [{"Key": "Stage", "Value": "%2$s"}]}}%4$s}}
                """.formatted(name, stage, retention, later);
    }
}
