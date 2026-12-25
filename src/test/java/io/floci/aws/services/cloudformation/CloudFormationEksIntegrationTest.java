package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import io.restassured.path.xml.XmlPath;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import static io.floci.aws.services.cloudformation.CfnStackTestSupport.createUpdateChangeSet;
import static io.floci.aws.services.cloudformation.CfnStackTestSupport.executeAndAwaitUpdate;
import static io.floci.aws.services.cloudformation.CfnStackTestSupport.physicalId;
import static io.floci.aws.services.cloudformation.CfnStackTestSupport.subjectStack;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * End-to-end check that CloudFormation provisions EKS resources for real (into EksService) rather
 * than stubbing them. EKS runs in mock mode under test (floci.services.eks.mock=true), so no k3s
 * container starts — the test stays Docker-free.
 */
@QuarkusTest
class CloudFormationEksIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/cloudformation/aws4_request";

    @Test
    void createStackProvisionsEksClusterAndNodegroup() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String clusterName = "cfn-eks-" + suffix;
        String nodegroupName = "ng-" + suffix;
        String stackName = "cfn-eks-stack-" + suffix;

        String template = """
                {
                  "Resources": {
                    "Cluster": {
                      "Type": "AWS::EKS::Cluster",
                      "Properties": {
                        "Name": "%s",
                        "Version": "1.29",
                        "RoleArn": "arn:aws:iam::000000000000:role/eks-cluster-role"
                      }
                    },
                    "Nodes": {
                      "Type": "AWS::EKS::Nodegroup",
                      "Properties": {
                        "ClusterName": {"Ref": "Cluster"},
                        "NodegroupName": "%s",
                        "NodeRole": "arn:aws:iam::000000000000:role/eks-node-role",
                        "Subnets": ["subnet-aaaa1111", "subnet-bbbb2222"]
                      }
                    }
                  },
                  "Outputs": {
                    "ClusterRef": {"Value": {"Ref": "Cluster"}},
                    "ClusterArn": {"Value": {"Fn::GetAtt": ["Cluster", "Arn"]}}
                  }
                }
                """.formatted(clusterName, nodegroupName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", template)
        .when()
            .post("/")
        .then()
            .statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE");
        given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stackName)
        .when()
            .post("/")
        .then()
            .statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"))
            .body(containsString(clusterName))
            // Fn::GetAtt Cluster.Arn resolves to a real EKS arn, not the literal "Cluster.Arn".
            .body(containsString("arn:aws:eks:"));

        // The cluster really exists in EKS (provisioned, not stubbed).
        given()
        .when()
            .get("/clusters/" + clusterName)
        .then()
            .statusCode(200)
            .body(containsString(clusterName));

        // The nodegroup was created under it (ClusterName resolved from Ref(Cluster)).
        given()
        .when()
            .get("/clusters/" + clusterName + "/node-groups/" + nodegroupName)
        .then()
            .statusCode(200)
            .body(containsString(nodegroupName));
    }

    @Test
    void anUnnamedClusterIsUpdatedInPlaceAndReplacedOnlyWhenItsRoleChanges() {
        String stack = "cfn-eks-upd-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, cluster("role-a", "one"), "CREATE_COMPLETE");
            String first = physicalId(client, stack, "Subject");
            int count = given().get("/clusters").jsonPath().getList("clusters").size();

            createUpdateChangeSet(client, stack, "tags", cluster("role-a", "two"));
            executeAndAwaitUpdate(client, stack, "tags");
            assertEquals(first, physicalId(client, stack, "Subject"));
            assertEquals(count, given().get("/clusters").jsonPath().getList("clusters").size());
            assertEquals("two", given().get("/clusters/" + first).jsonPath().getString("cluster.tags.team"));

            createUpdateChangeSet(client, stack, "role", cluster("role-b", "two"));
            executeAndAwaitUpdate(client, stack, "role");
            assertNotEquals(first, physicalId(client, stack, "Subject"));
            given().get("/clusters/" + first).then().statusCode(404);
            assertEquals(count, given().get("/clusters").jsonPath().getList("clusters").size());
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    @Test
    void anUnnamedNodegroupKeepsItsArnAndReconcilesStackTagsWhenOnlyTagsChange() {
        String stack = "cfn-eksng-upd-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, nodegroup("one", "{\"Key\": \"old\", \"Value\": \"x\"}"),
                    "CREATE_COMPLETE");
            String base = "/clusters/" + physicalId(client, stack, "Cluster") + "/node-groups";
            List<String> names = given().get(base).jsonPath().getList("nodegroups");
            assertEquals(1, names.size());
            String arn = given().get(base + "/" + names.getFirst()).jsonPath().getString("nodegroup.nodegroupArn");
            given().urlEncodingEnabled(false).contentType("application/json").body(Map.of("tags", Map.of("ext", "1")))
                    .post("/tags/" + URLEncoder.encode(arn, StandardCharsets.UTF_8)).then().statusCode(200);

            createUpdateChangeSet(client, stack, "tags", nodegroup("two", ""));
            executeAndAwaitUpdate(client, stack, "tags");

            assertEquals(names, given().get(base).jsonPath().getList("nodegroups"));
            JsonPath after = given().get(base + "/" + names.getFirst()).jsonPath();
            assertEquals(arn, after.getString("nodegroup.nodegroupArn"));
            assertEquals("two", after.getString("nodegroup.tags.team"));
            assertEquals("1", after.getString("nodegroup.tags.ext"));
            assertNull(after.getString("nodegroup.tags.old"));
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    @Test
    void aNodegroupAndItsAutoScalingGroupFollowTheTemplateInPlaceAndAStackRollback() {
        // Catches: settings that never reach the nodegroup, an update that replaces it for them or leaves its Auto
        // Scaling group's sizes behind, and a rollback that keeps the new ones.
        String stack = "cfn-eksng-set-" + Long.toString(System.nanoTime(), 36);
        String original = "\"ScalingConfig\": {\"MinSize\": 1, \"DesiredSize\": 2, \"MaxSize\": 3},"
                + " \"Labels\": {\"Team\": \"a\"}, \"UpdateConfig\": {\"MaxUnavailable\": 1}";
        String changed = "\"ScalingConfig\": {\"MinSize\": 2, \"DesiredSize\": 4, \"MaxSize\": 6},"
                + " \"Labels\": {\"Team\": \"b\"}, \"UpdateConfig\": {\"MaxUnavailablePercentage\": 50},"
                + " \"Taints\": [{\"Key\": \"dedicated\", \"Value\": \"gpu\", \"Effect\": \"NO_SCHEDULE\"}]";
        String refused = "\"ScalingConfig\": {\"MinSize\": 5, \"DesiredSize\": 4, \"MaxSize\": 6}";
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, settingsStack("t3.large", original, false), "CREATE_COMPLETE");
            String[] names = physicalId(client, stack, "Subject").split("/");
            String path = "/clusters/" + names[0] + "/node-groups/" + names[1];
            JsonPath created = given().get(path).jsonPath();
            assertEquals(List.of("m5.large"), created.getList("nodegroup.instanceTypes"));
            assertEquals("SPOT", created.getString("nodegroup.capacityType"));
            assertSettings(created, List.of(1, 2, 3), "a", "1");

            CfnStackWaits.updateStack(client, stack, settingsStack("t3.xlarge", changed, true),
                    "UPDATE_ROLLBACK_COMPLETE");
            JsonPath restored = given().get(path).jsonPath();
            assertSettings(restored, List.of(1, 2, 3), "a", "1");
            assertEquals(Map.of("maxUnavailable", 1), restored.getMap("nodegroup.updateConfig"));
            assertNull(restored.get("nodegroup.taints"));

            CfnStackWaits.updateStack(client, stack, settingsStack("t3.2xlarge", changed, false), "UPDATE_COMPLETE");
            JsonPath updated = given().get(path).jsonPath();
            assertEquals(created.getString("nodegroup.nodegroupArn"), updated.getString("nodegroup.nodegroupArn"));
            assertSettings(updated, List.of(2, 4, 6), "b", updated.getString("nodegroup.launchTemplate.version"));
            assertNotEquals("1", updated.getString("nodegroup.launchTemplate.version"));
            assertEquals(Map.of("maxUnavailablePercentage", 50), updated.getMap("nodegroup.updateConfig"));
            assertEquals(List.of(Map.of("key", "dedicated", "value", "gpu", "effect", "NO_SCHEDULE")),
                    updated.getList("nodegroup.taints"));

            CfnStackWaits.updateStack(client, stack, settingsStack("t3.2xlarge", refused, false),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertSettings(given().get(path).jsonPath(), List.of(2, 4, 6), "b",
                    updated.getString("nodegroup.launchTemplate.version"));

            // The nodegroup's own properties say the same; only the launch template's latest version moved.
            CfnStackWaits.updateStack(client, stack, settingsStack("t3.large", changed, false), "UPDATE_COMPLETE");
            assertNotEquals(updated.getString("nodegroup.launchTemplate.version"),
                    given().get(path).jsonPath().getString("nodegroup.launchTemplate.version"));

            // As a client's, each update is recorded: two of each stack update that got to the nodegroup, of which
            // one was rolled back, and one of the last.
            String base = "/clusters/" + names[0] + "/updates";
            List<String> ids = given().queryParam("nodegroupName", names[1]).get(base).jsonPath().getList("updateIds");
            assertEquals(List.of("ConfigUpdate", "VersionUpdate", "ConfigUpdate", "VersionUpdate", "VersionUpdate"),
                    ids.stream().map(id -> given().queryParam("nodegroupName", names[1]).get(base + "/" + id)
                            .jsonPath().getString("update.type")).toList());
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    @Test
    void aClusterAndItsNodegroupGoToTheNextVersionWithTheStackAndTheClusterStaysThereAfterARollback() {
        // Catches: a version that never reaches the cluster, a nodegroup updated before its cluster, and a stack
        // rollback that reports the cluster on a version EKS leaves behind.
        String stack = "cfn-eks-ver-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, versionStack("1.31", "", false), "CREATE_COMPLETE");
            String[] names = physicalId(client, stack, "Subject").split("/");
            CfnStackWaits.updateStack(client, stack, versionStack("1.32", "", false), "UPDATE_COMPLETE");
            assertVersions(names, "1.32", "1.32");

            CfnStackWaits.updateStack(client, stack, versionStack("1.33", "", true), "UPDATE_ROLLBACK_COMPLETE");
            assertVersions(names, "1.33", "1.32");
            CfnStackWaits.updateStack(client, stack, versionStack("1.33", "", false), "UPDATE_COMPLETE");
            assertVersions(names, "1.33", "1.33");

            // The nodegroup is on 1.33 when the cluster goes back, which only Force passes over.
            CfnStackWaits.updateStack(client, stack, versionStack("1.32", "", false), "UPDATE_ROLLBACK_COMPLETE");
            assertVersions(names, "1.33", "1.33");
            CfnStackWaits.updateStack(client, stack, versionStack("1.32", ", \"Force\": true, \"RollbackConfig\":"
                    + " {\"TimeoutMinutes\": 120}", false), "UPDATE_COMPLETE");
            assertVersions(names, "1.32", "1.32");

            String base = "/clusters/" + names[0] + "/updates";
            List<String> ids = given().get(base).jsonPath().getList("updateIds");
            assertEquals(List.of("VersionUpdate", "VersionUpdate", "VersionRollback"), ids.stream()
                    .map(id -> given().get(base + "/" + id).jsonPath().getString("update.type")).toList());
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    private static void assertVersions(String[] names, String cluster, String nodegroup) {
        String base = "/clusters/" + names[0];
        assertEquals(cluster, given().get(base).jsonPath().getString("cluster.version"));
        assertEquals(nodegroup, given().get(base + "/node-groups/" + names[1]).jsonPath()
                .getString("nodegroup.version"));
    }

    private static String versionStack(String version, String clusterSettings, boolean fails) {
        String cluster = "\"Cluster\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {\"RoleArn\":"
                + " \"arn:aws:iam::000000000000:role/eks-cluster-role\", \"Version\": \"" + version + "\""
                + clusterSettings + "}}";
        String template = subjectStack(cluster, "", "AWS::EKS::Nodegroup", "\"ClusterName\": {\"Ref\": \"Cluster\"},"
                + " \"NodeRole\": \"arn:aws:iam::000000000000:role/eks-node-role\", \"Subnets\": [\"subnet-aaaa1111\"],"
                + " \"Version\": \"" + version + "\", \"ForceUpdateEnabled\": true");
        return fails ? template.substring(0, template.length() - 2)
                + CfnStackWaits.failingResourceAfter("Subject") + "}}" : template;
    }

    /** The nodegroup's sizes, with those of its Auto Scaling group, its label and its launch template version. */
    private static void assertSettings(JsonPath nodegroup, List<Integer> sizes, String team, String templateVersion) {
        assertEquals(sizes, List.of(nodegroup.getInt("nodegroup.scalingConfig.minSize"),
                nodegroup.getInt("nodegroup.scalingConfig.desiredSize"),
                nodegroup.getInt("nodegroup.scalingConfig.maxSize")));
        String[] name = {"AutoScalingGroupNames.member.1",
                nodegroup.getString("nodegroup.resources.autoScalingGroups[0].name")};
        XmlPath group = QueryRequests.request("000000000000", "us-east-1", "autoscaling", "DescribeAutoScalingGroups",
                name).post("/").then().statusCode(200).extract().xmlPath();
        String member = "DescribeAutoScalingGroupsResponse.DescribeAutoScalingGroupsResult.AutoScalingGroups.member.";
        assertEquals(sizes, List.of(group.getInt(member + "MinSize"), group.getInt(member + "DesiredCapacity"),
                group.getInt(member + "MaxSize")));
        assertEquals(Map.of("Team", team), nodegroup.getMap("nodegroup.labels"));
        assertEquals(templateVersion, nodegroup.getString("nodegroup.launchTemplate.version"));
    }

    /** A nodegroup with a launch template, followed at its latest version, and {@code settings}. */
    private static String settingsStack(String launchTemplateType, String settings, boolean fails) {
        String others = "\"Cluster\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {\"RoleArn\":"
                + " \"arn:aws:iam::000000000000:role/eks-cluster-role\"}}, \"Template\": {\"Type\":"
                + " \"AWS::EC2::LaunchTemplate\", \"Properties\": {\"LaunchTemplateData\": {\"InstanceType\": \""
                + launchTemplateType + "\"}}}";
        String template = subjectStack(others, "", "AWS::EKS::Nodegroup", "\"ClusterName\": {\"Ref\": \"Cluster\"},"
                + " \"NodeRole\": \"arn:aws:iam::000000000000:role/eks-node-role\", \"Subnets\": [\"subnet-aaaa1111\"],"
                + " \"InstanceTypes\": [\"m5.large\"], \"CapacityType\": \"SPOT\", \"LaunchTemplate\": {\"Id\":"
                + " {\"Ref\": \"Template\"}, \"Version\": {\"Fn::GetAtt\": [\"Template\", \"LatestVersionNumber\"]}},"
                + " " + settings);
        return fails ? template.substring(0, template.length() - 2)
                + CfnStackWaits.failingResourceAfter("Subject") + "}}" : template;
    }

    @Test
    void aDroppedTagIsGoneFromTheOriginalNodegroupAfterAReplacementRolledBack() {
        String stack = "cfn-eksng-rb-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, rollbackStack("a", "env", "dev", false), "CREATE_COMPLETE");
            String base = "/clusters/" + physicalId(client, stack, "Cluster") + "/node-groups";
            List<String> names = given().get(base).jsonPath().getList("nodegroups");

            CfnStackWaits.updateStack(client, stack, rollbackStack("b", "team", "a", true),
                    "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(names, given().get(base).jsonPath().getList("nodegroups"));

            CfnStackWaits.updateStack(client, stack, rollbackStack("a", null, null, false), "UPDATE_COMPLETE");
            assertEquals(names, given().get(base).jsonPath().getList("nodegroups"));
            assertNull(given().get(base + "/" + names.getFirst()).jsonPath().getString("nodegroup.tags.env"));
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    private static String rollbackStack(String roleSuffix, String tagKey, String tagValue, boolean laterFails) {
        String tags = tagKey == null ? "" : ", \"Tags\": [{\"Key\": \"" + tagKey
                + "\", \"Value\": \"" + tagValue + "\"}]";
        String cluster = "\"Cluster\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {\"RoleArn\":"
                + " \"arn:aws:iam::000000000000:role/eks-cluster-role\"" + tags + "}}";
        String template = subjectStack(cluster, "", "AWS::EKS::Nodegroup", "\"ClusterName\": {\"Ref\": \"Cluster\"},"
                + " \"NodeRole\": \"arn:aws:iam::000000000000:role/eks-node-role-" + roleSuffix + "\","
                + " \"Subnets\": [\"subnet-aaaa1111\"]" + tags);
        return laterFails
                ? template.substring(0, template.length() - 2) + CfnStackWaits.failingResourceAfter("Subject") + "}}"
                : template;
    }

    private static String nodegroup(String team, String extraTag) {
        String cluster = "\"Cluster\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {\"RoleArn\":"
                + " \"arn:aws:iam::000000000000:role/eks-cluster-role\"}}";
        return subjectStack(cluster, "", "AWS::EKS::Nodegroup", "\"ClusterName\": {\"Ref\": \"Cluster\"},"
                + " \"NodeRole\": \"arn:aws:iam::000000000000:role/eks-node-role\","
                + " \"Subnets\": [\"subnet-aaaa1111\"], \"Tags\": [{\"Key\": \"team\", \"Value\": \""
                + team + "\"}" + (extraTag.isEmpty() ? "" : ", " + extraTag) + "]");
    }

    @Test
    void aClusterIsCreatedWithItsEncryptionAndNetworkSettings() {
        String stack = "cfn-eks-set-" + Long.toString(System.nanoTime(), 36);
        String key = "arn:aws:kms:us-east-1:000000000000:key/11111111-2222-3333-4444-555555555555";
        String listed = "\"EncryptionConfig\": [{\"Provider\": {\"KeyArn\": \"" + key
                + "\"}, \"Resources\": [\"secrets\"]}], " + NETWORK;
        String bare = "\"EncryptionConfig\": [{\"Provider\": {\"KeyArn\": \"" + key + "\"}}]";
        String template = "{\"Resources\": {"
                + "\"Subject\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {" + ROLE + listed + "}},"
                + "\"Bare\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {" + ROLE + bare + "}}}}";
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, template, "CREATE_COMPLETE");
            JsonPath cluster = given().get("/clusters/" + physicalId(client, stack, "Subject")).jsonPath();
            assertEquals(key, cluster.getString("cluster.encryptionConfig[0].provider.keyArn"));
            assertEquals(List.of("secrets"), cluster.getList("cluster.encryptionConfig[0].resources"));
            assertEquals("172.20.0.0/16", cluster.getString("cluster.kubernetesNetworkConfig.serviceIpv4Cidr"));
            assertEquals(List.of("secrets"), given().get("/clusters/" + physicalId(client, stack, "Bare"))
                    .jsonPath().getList("cluster.encryptionConfig[0].resources"));
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    @Test
    void aBlankEncryptionConfigFailsTheClusterInsteadOfCreatingItUnencrypted() {
        for (String blank : List.of("\"EncryptionConfig\": \"\"",
                "\"Logging\": {\"ClusterLogging\": {\"EnabledTypes\": [{}]}}",
                "\"Logging\": {\"ClusterLogging\": {\"EnabledTypes\": [{\"Type\": \"\"}]}}")) {
            String stack = "cfn-eks-blank-" + Long.toString(System.nanoTime(), 36);
            try (CloudFormationClient client = AwsTestClients.create(
                    CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
                CfnStackWaits.createStack(client, stack, subjectStack("", "", "AWS::EKS::Cluster",
                        ROLE + blank), "ROLLBACK_COMPLETE");
            } finally {
                CfnStackWaits.deleteStack(stack);
            }
        }
    }

    @Test
    void aClusterIsCreatedWithAutoModeAndAnUpdateDroppingItTurnsItOffInPlace() {
        String stack = "cfn-eks-auto-" + Long.toString(System.nanoTime(), 36);
        String autoMode = "\"ComputeConfig\": {\"Enabled\": true, \"NodePools\": [\"general-purpose\", \"system\"],"
                + " \"NodeRoleArn\": \"arn:aws:iam::000000000000:role/eks-auto-node\"},"
                + " \"StorageConfig\": {\"BlockStorage\": {\"Enabled\": true}},"
                + " \"KubernetesNetworkConfig\": {\"ElasticLoadBalancing\": {\"Enabled\": true}}";
        // The Gateway API settings, which Floci doesn't model, don't fail the conversion.
        String gatewayApi = "\"KubernetesNetworkConfig\": {\"ElasticLoadBalancing\": {\"Enabled\": false,"
                + " \"GatewayApi\": {\"Crds\": {\"Managed\": true}}}}";
        String gateway = "\"Gateway\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {" + ROLE + gatewayApi + "}}";
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, "{\"Resources\": {"
                    + "\"Subject\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {" + ROLE + autoMode + "}},"
                    + gateway + "}}", "CREATE_COMPLETE");
            String subject = physicalId(client, stack, "Subject");
            JsonPath cluster = given().get("/clusters/" + subject).jsonPath();
            assertEquals(true, cluster.getBoolean("cluster.computeConfig.enabled"));
            assertEquals(List.of("general-purpose", "system"), cluster.getList("cluster.computeConfig.nodePools"));
            assertEquals("arn:aws:iam::000000000000:role/eks-auto-node",
                    cluster.getString("cluster.computeConfig.nodeRoleArn"));
            assertEquals(true, cluster.getBoolean("cluster.storageConfig.blockStorage.enabled"));
            assertEquals(true, cluster.getBoolean("cluster.kubernetesNetworkConfig.elasticLoadBalancing.enabled"));
            assertEquals(false, given().get("/clusters/" + physicalId(client, stack, "Gateway")).jsonPath()
                    .getBoolean("cluster.kubernetesNetworkConfig.elasticLoadBalancing.enabled"));

            CfnStackWaits.updateStack(client, stack, "{\"Resources\": {"
                    + "\"Subject\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {"
                    + ROLE.substring(0, ROLE.length() - 2) + "}}," + gateway + "}}", "UPDATE_COMPLETE");

            assertEquals(subject, physicalId(client, stack, "Subject"));
            JsonPath updated = given().get("/clusters/" + subject).jsonPath();
            assertEquals(false, updated.getBoolean("cluster.computeConfig.enabled"));
            assertEquals(false, updated.getBoolean("cluster.storageConfig.blockStorage.enabled"));
            assertEquals(false, updated.getBoolean("cluster.kubernetesNetworkConfig.elasticLoadBalancing.enabled"));
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    @Test
    void changingTheServiceCidrReplacesTheClusterWithTheNewOne() {
        String stack = "cfn-eks-cidr-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, subjectStack("", "", "AWS::EKS::Cluster", ROLE + NETWORK),
                    "CREATE_COMPLETE");
            String first = physicalId(client, stack, "Subject");
            createUpdateChangeSet(client, stack, "cidr", subjectStack("", "", "AWS::EKS::Cluster",
                    ROLE + NETWORK.replace("172.20.0.0/16", "192.168.128.0/20")));
            executeAndAwaitUpdate(client, stack, "cidr");
            String second = physicalId(client, stack, "Subject");
            assertNotEquals(first, second);
            assertEquals("192.168.128.0/20", given().get("/clusters/" + second).jsonPath()
                    .getString("cluster.kubernetesNetworkConfig.serviceIpv4Cidr"));
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    @Test
    void aClusterHonoursItsVpcLoggingAndAccessSettings() {
        String stack = "cfn-eks-cfg-" + Long.toString(System.nanoTime(), 36);
        String template = "{\"Resources\": {"
                + "\"Vpc\": {\"Type\": \"AWS::EC2::VPC\", \"Properties\": {\"CidrBlock\": \"10.7.0.0/16\"}},"
                + subnet("SubA", "10.7.1.0/24", "us-east-1a") + subnet("SubB", "10.7.2.0/24", "us-east-1b")
                + "\"Subject\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {" + ROLE
                + vpcConfig("{\"Ref\": \"SubA\"}, {\"Ref\": \"SubB\"}") + ", " + SETTINGS + "}}}}";
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, template, "CREATE_COMPLETE");
            JsonPath cluster = given().get("/clusters/" + physicalId(client, stack, "Subject")).jsonPath();
            assertEquals(false, cluster.getBoolean("cluster.resourcesVpcConfig.endpointPublicAccess"));
            assertEquals(true, cluster.getBoolean("cluster.resourcesVpcConfig.endpointPrivateAccess"));
            assertEquals(Stream.of(physicalId(client, stack, "SubA"), physicalId(client, stack, "SubB")).sorted().toList(),
                    cluster.getList("cluster.resourcesVpcConfig.subnetIds").stream().sorted().toList());
            assertEquals(List.of("api", "audit"), cluster.getList(
                    "cluster.logging.clusterLogging.find { it.enabled == true }.types").stream().sorted().toList());
            assertEquals("API", cluster.getString("cluster.accessConfig.authenticationMode"));
            assertEquals("STANDARD", cluster.getString("cluster.upgradePolicy.supportType"));
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    @Test
    void aClustersConfigIsRestoredWhenAnUpdateRollsBackAndChangedInPlaceWhenItSucceeds() {
        String stack = "cfn-eks-cfgupd-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, configStack(false, false), "CREATE_COMPLETE");
            String id = physicalId(client, stack, "Subject");

            CfnStackWaits.updateStack(client, stack, configStack(true, true), "UPDATE_ROLLBACK_COMPLETE");
            JsonPath cluster = given().get("/clusters/" + physicalId(client, stack, "Subject")).jsonPath();
            assertEquals(true, cluster.getBoolean("cluster.resourcesVpcConfig.endpointPublicAccess"));
            assertEquals("API_AND_CONFIG_MAP", cluster.getString("cluster.accessConfig.authenticationMode"));
            assertEquals(List.of(), cluster.getList("cluster.logging.clusterLogging.findAll { it.enabled == true }"));
            assertEquals("EXTENDED", cluster.getString("cluster.upgradePolicy.supportType"));

            CfnStackWaits.updateStack(client, stack, configStack(true, false), "UPDATE_COMPLETE");
            assertEquals(id, physicalId(client, stack, "Subject"));
            cluster = given().get("/clusters/" + id).jsonPath();
            assertEquals(false, cluster.getBoolean("cluster.resourcesVpcConfig.endpointPublicAccess"));
            assertEquals(true, cluster.getBoolean("cluster.resourcesVpcConfig.endpointPrivateAccess"));
            assertEquals(List.of("api"),
                    cluster.getList("cluster.logging.clusterLogging.find { it.enabled == true }.types"));
            assertEquals("API", cluster.getString("cluster.accessConfig.authenticationMode"));
            assertEquals("STANDARD", cluster.getString("cluster.upgradePolicy.supportType"));
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    @Test
    void aClustersDeletionProtectionFollowsTheTemplateAndAStackRollback() {
        // Catches: a template's DeletionProtection that never reaches the cluster, so a delete is not refused.
        String stack = "cfn-eks-prot-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, protectedStack("true", false), "CREATE_COMPLETE");
            String cluster = "/clusters/" + physicalId(client, stack, "Subject");
            given().delete(cluster).then().statusCode(400).body(containsString("DeletionProtection"));

            CfnStackWaits.updateStack(client, stack, protectedStack("false", true), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(true, given().get(cluster).jsonPath().getBoolean("cluster.deletionProtection"));

            CfnStackWaits.updateStack(client, stack, protectedStack("false", false), "UPDATE_COMPLETE");
            assertEquals(false, given().get(cluster).jsonPath().getBoolean("cluster.deletionProtection"));
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    @Test
    void aClustersZonalShiftHybridNodeNetworksAndTierFollowTheTemplateAndAStackRollback() {
        // Catches: settings a template declares that DescribeCluster does not return after the create, the update
        // or its rollback.
        String stack = "cfn-eks-hyb-" + Long.toString(System.nanoTime(), 36);
        String mode = "\"AccessConfig\": {\"AuthenticationMode\": \"API\"}, ";
        String first = mode + "\"ZonalShiftConfig\": {\"Enabled\": true}, \"ControlPlaneScalingConfig\": "
                + "{\"Tier\": \"tier-xl\"}, \"RemoteNetworkConfig\": {\"RemoteNodeNetworks\": [{\"Cidrs\": "
                + "[\"10.8.0.0/16\"]}], \"RemotePodNetworks\": [{\"Cidrs\": [\"10.9.0.0/16\"]}]}";
        String second = mode + "\"ZonalShiftConfig\": {\"Enabled\": false}, "
                + "\"ControlPlaneScalingConfig\": {\"Tier\": \"standard\"}";
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, clusterStack(first, false), "CREATE_COMPLETE");
            String cluster = "/clusters/" + physicalId(client, stack, "Subject");
            Map<String, Object> networks = Map.of(
                    "remoteNodeNetworks", List.of(Map.of("cidrs", List.of("10.8.0.0/16"))),
                    "remotePodNetworks", List.of(Map.of("cidrs", List.of("10.9.0.0/16"))));
            assertHybrid(given().get(cluster).jsonPath(), true, networks, "tier-xl");

            CfnStackWaits.updateStack(client, stack, clusterStack(second, true), "UPDATE_ROLLBACK_COMPLETE");
            assertHybrid(given().get(cluster).jsonPath(), true, networks, "tier-xl");

            CfnStackWaits.updateStack(client, stack, clusterStack(second, false), "UPDATE_COMPLETE");
            assertHybrid(given().get(cluster).jsonPath(), false, null, "standard");
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    @Test
    void aClustersControlPlaneSettingsFollowTheTemplateAndAStackRollback() {
        // Catches: settings a template declares that DescribeCluster does not return after the create, the update
        // or its rollback, and a move back to the standard tier that is refused with the defaults beside it.
        String stack = "cfn-eks-kube-" + Long.toString(System.nanoTime(), 36);
        String first = "\"ControlPlaneScalingConfig\": {\"Tier\": \"tier-xl\"}, "
                + "\"KubeApiServerConfig\": {\"EventTtl\": \"10m\", \"ServiceNodePortRange\": "
                + "{\"MinPort\": 20000, \"MaxPort\": 21000}}, " + controllerManager("10s", 10000);
        String second = "\"ControlPlaneScalingConfig\": {\"Tier\": \"standard\"}, \"KubeSchedulerConfig\": "
                + "{\"NodeResourcesFit\": {\"ScoringStrategy\": {\"Type\": \"MostAllocated\"}}}, "
                + controllerManager("15s", 12500);
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, clusterStack(first, false), "CREATE_COMPLETE");
            String cluster = "/clusters/" + physicalId(client, stack, "Subject");
            assertComponents(given().get(cluster).jsonPath(), "tier-xl", "LeastAllocated", "10s", 10000);

            CfnStackWaits.updateStack(client, stack, clusterStack(second, true), "UPDATE_ROLLBACK_COMPLETE");
            assertComponents(given().get(cluster).jsonPath(), "tier-xl", "LeastAllocated", "10s", 10000);

            CfnStackWaits.updateStack(client, stack, clusterStack(second, false), "UPDATE_COMPLETE");
            assertComponents(given().get(cluster).jsonPath(), "standard", "MostAllocated", "15s", 12500);
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    private static String controllerManager(String syncPeriod, int threshold) {
        return "\"KubeControllerManagerConfig\": {\"HorizontalPodAutoscalerControllerConfig\": "
                + "{\"HorizontalPodAutoscalerSyncPeriod\": \"" + syncPeriod + "\"}, "
                + "\"PodGcControllerConfig\": {\"TerminatedPodGcThreshold\": " + threshold + "}}";
    }

    /** The API server's settings are those of the first template throughout, as the second one drops them. */
    private static void assertComponents(JsonPath cluster, String tier, String strategy, String syncPeriod,
                                         int threshold) {
        assertEquals(tier, cluster.getString("cluster.controlPlaneScalingConfig.tier"));
        assertEquals(Map.of("eventTtl", "10m", "serviceNodePortRange", Map.of("minPort", 20000, "maxPort", 21000)),
                cluster.get("cluster.kubeApiServerConfig"));
        assertEquals(Map.of("nodeResourcesFit", Map.of("scoringStrategy", Map.of("type", strategy))),
                cluster.get("cluster.kubeSchedulerConfig"));
        assertEquals(Map.of("horizontalPodAutoscalerControllerConfig",
                        Map.of("horizontalPodAutoscalerSyncPeriod", syncPeriod),
                        "podGcControllerConfig", Map.of("terminatedPodGcThreshold", threshold)),
                cluster.get("cluster.kubeControllerManagerConfig"));
    }

    private static void assertHybrid(JsonPath cluster, boolean zonalShift, Map<String, Object> networks, String tier) {
        assertEquals(zonalShift, cluster.getBoolean("cluster.zonalShiftConfig.enabled"));
        assertEquals(networks, cluster.get("cluster.remoteNetworkConfig"));
        assertEquals(tier, cluster.getString("cluster.controlPlaneScalingConfig.tier"));
    }

    private static String protectedStack(String protection, boolean fails) {
        return clusterStack("\"DeletionProtection\": " + protection, fails);
    }

    @Test
    void aRollbackOfTurningAutoModeOnTakesTheNodeRolesNewAccessEntryAndLeavesOneItHadBefore() {
        String suffix = Long.toString(System.nanoTime(), 36);
        String stack = "cfn-eks-node-" + suffix;
        String role = "eks-auto-" + suffix;
        String mode = "\"AccessConfig\": {\"AuthenticationMode\": \"API\"}";
        String autoMode = mode + ", \"ComputeConfig\": {\"Enabled\": true, \"NodePools\": [\"system\"],"
                + " \"NodeRoleArn\": \"arn:aws:iam::000000000000:role/" + role + "\"},"
                + " \"StorageConfig\": {\"BlockStorage\": {\"Enabled\": true}},"
                + " \"KubernetesNetworkConfig\": {\"ElasticLoadBalancing\": {\"Enabled\": true}}";
        iam("CreateRole", role, "AssumeRolePolicyDocument", "{\"Version\": \"2012-10-17\", \"Statement\": [{"
                + "\"Effect\": \"Allow\", \"Principal\": {\"Service\": \"ec2.amazonaws.com\"},"
                + " \"Action\": \"sts:AssumeRole\"}]}");
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            String nodeRole = "arn:aws:iam::000000000000:role/" + role;
            CfnStackWaits.createStack(client, stack, clusterStack(mode, false), "CREATE_COMPLETE");
            String cluster = "/clusters/" + physicalId(client, stack, "Subject");
            assertEquals(false, accessEntries(cluster).contains(nodeRole));

            CfnStackWaits.updateStack(client, stack, clusterStack(autoMode, true), "UPDATE_ROLLBACK_COMPLETE");
            assertNotEquals(true, given().get(cluster).jsonPath().get("cluster.computeConfig.enabled"));
            assertEquals(false, accessEntries(cluster).contains(nodeRole));

            given().contentType("application/json").body(Map.of("principalArn", nodeRole, "type", "EC2"))
                    .post(cluster + "/access-entries").then().statusCode(200);
            CfnStackWaits.updateStack(client, stack, clusterStack(autoMode, true), "UPDATE_ROLLBACK_COMPLETE");
            assertEquals(true, accessEntries(cluster).contains(nodeRole));
            given().delete(cluster + "/access-entries/" + nodeRole).then().statusCode(200);

            CfnStackWaits.updateStack(client, stack, clusterStack(autoMode, false), "UPDATE_COMPLETE");
            assertEquals(true, accessEntries(cluster).contains(nodeRole));
        } finally {
            CfnStackWaits.deleteStack(stack);
            iam("DeleteRole", role);
        }
    }

    private static List<String> accessEntries(String cluster) {
        return given().get(cluster + "/access-entries").then().statusCode(200).extract().jsonPath()
                .getList("accessEntries");
    }

    private static void iam(String action, String role, String... params) {
        String[] all = Stream.concat(Stream.of("RoleName", role), Stream.of(params)).toArray(String[]::new);
        QueryRequests.request("000000000000", "us-east-1", "iam", action, all).post("/").then().statusCode(200);
    }

    /** A cluster with {@code settings}, and a resource after it that fails when {@code fails}. */
    private static String clusterStack(String settings, boolean fails) {
        String template = subjectStack("", "", "AWS::EKS::Cluster", ROLE + settings);
        return fails ? template.substring(0, template.length() - 2)
                + CfnStackWaits.failingResourceAfter("Subject") + "}}" : template;
    }

    @Test
    void aSubnetOrSecurityGroupChangeIsAppliedInPlaceARefusedOneRollsBackAndAReorderingIsNoChange() {
        String stack = "cfn-eks-net-" + Long.toString(System.nanoTime(), 36);
        // {subnets, security groups, status, subnets change, security groups change}: a replaced subnet and a
        // dropped list are applied, a single subnet is refused and rolls back, an order is not a change
        Object[][] steps = {{"SubA, SubC", "Sg", "UPDATE_COMPLETE", true, false},
                {"SubC", "Sg", "UPDATE_ROLLBACK_COMPLETE", false, false},
                {"SubA, SubC", "", "UPDATE_COMPLETE", false, true}, {"SubC, SubA", "", "UPDATE_COMPLETE", false, false}};
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(client, stack, netStack("SubA, SubB", "Sg"), "CREATE_COMPLETE");
            String id = physicalId(client, stack, "Subject");
            JsonPath before = given().get("/clusters/" + id).jsonPath();
            for (Object[] step : steps) {
                CfnStackWaits.updateStack(client, stack, netStack((String) step[0], (String) step[1]), (String) step[2]);
                assertEquals(id, physicalId(client, stack, "Subject"));
                if ("UPDATE_ROLLBACK_COMPLETE".equals(step[2])) {
                    assertTrue(client.describeStackEvents(r -> r.stackName(stack)).stackEvents().stream()
                            .anyMatch(e -> "Subject".equals(e.logicalResourceId())
                                    && "UPDATE_FAILED".equals(e.resourceStatusAsString())
                                    && String.valueOf(e.resourceStatusReason()).contains("at least 2 subnets")),
                            "the rollback is the single-subnet refusal");
                }
                JsonPath after = given().get("/clusters/" + id).jsonPath();
                String[] lists = {"subnetIds", "securityGroupIds"};
                for (int i = 0; i < lists.length; i++) {
                    List<String> was = before.getList("cluster.resourcesVpcConfig." + lists[i]);
                    List<String> now = after.getList("cluster.resourcesVpcConfig." + lists[i]);
                    assertEquals(step[3 + i], !was.stream().sorted().toList().equals(now.stream().sorted().toList()),
                            step[0] + " / " + step[1] + " " + lists[i]);
                }
                before = after;
            }
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    @Test
    void aClusterTakesTheSecurityGroupThatReplacesItsOwn() {
        // Catches: a cluster left on the ID of a security group the same update replaced and deleted.
        String stack = "cfn-eks-newsg-" + Long.toString(System.nanoTime(), 36);
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            String template = netStack("SubA, SubB", "Sg");
            CfnStackWaits.createStack(client, stack, template, "CREATE_COMPLETE");
            String id = physicalId(client, stack, "Subject");
            String group = physicalId(client, stack, "Sg");
            CfnStackWaits.updateStack(client, stack, template.replace("\"GroupDescription\": \"eks\"",
                    "\"GroupDescription\": \"eks nodes\""), "UPDATE_COMPLETE");
            assertNotEquals(group, physicalId(client, stack, "Sg"));
            assertEquals(id, physicalId(client, stack, "Subject"));
            assertEquals(List.of(physicalId(client, stack, "Sg")),
                    given().get("/clusters/" + id).jsonPath().getList("cluster.resourcesVpcConfig.securityGroupIds"));
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    private static String netStack(String subnets, String groups) {
        Function<String, String> refs = names -> names.isEmpty() ? "" : "{\"Ref\": \""
                + names.replace(", ", "\"}, {\"Ref\": \"") + "\"}";
        return "{\"Resources\": {\"Vpc\": {\"Type\": \"AWS::EC2::VPC\", \"Properties\": {\"CidrBlock\": \"10.7.0.0/16\"}},"
                + "\"Sg\": {\"Type\": \"AWS::EC2::SecurityGroup\", \"Properties\": {\"GroupDescription\": \"eks\","
                + " \"VpcId\": {\"Ref\": \"Vpc\"}}}," + subnet("SubA", "10.7.1.0/24", "us-east-1a")
                + subnet("SubB", "10.7.2.0/24", "us-east-1b") + subnet("SubC", "10.7.3.0/24", "us-east-1c")
                + "\"Subject\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {" + ROLE
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [" + refs.apply(subnets) + "]"
                + (groups.isEmpty() ? "" : ", \"SecurityGroupIds\": [" + refs.apply(groups) + "]") + "}}}}}";
    }

    @Test
    void aClusterNamingAMissingSubnetFailsTheStack() {
        String stack = "cfn-eks-nosub-" + Long.toString(System.nanoTime(), 36);
        String template = "{\"Resources\": {\"Subject\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {"
                + ROLE + vpcConfig("\"subnet-0000000000000000f\"") + "}}}}";
        try (CloudFormationClient client = AwsTestClients.create(
                CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            client.createStack(request -> request.stackName(stack).templateBody(template));
            String status = CfnStackWaits.awaitTerminal(stack).status();
            assertTrue(List.of("CREATE_FAILED", "ROLLBACK_COMPLETE").contains(status), status);
        } finally {
            CfnStackWaits.deleteStack(stack);
        }
    }

    private static final String ROLE = "\"RoleArn\": \"arn:aws:iam::000000000000:role/eks-set\", ";
    private static final String NETWORK = "\"KubernetesNetworkConfig\": {\"IpFamily\": \"ipv4\","
            + " \"ServiceIpv4Cidr\": \"172.20.0.0/16\"}";

    private static final String SETTINGS = "\"Logging\": {\"ClusterLogging\": {\"EnabledTypes\": ["
            + "{\"Type\": \"api\"}, {\"Type\": \"audit\"}]}}, \"AccessConfig\": {\"AuthenticationMode\": \"API\"},"
            + " \"UpgradePolicy\": {\"SupportType\": \"STANDARD\"}";

    private static String subnet(String id, String cidr, String zone) {
        return "\"" + id + "\": {\"Type\": \"AWS::EC2::Subnet\", \"Properties\": {\"VpcId\": {\"Ref\": \"Vpc\"},"
                + " \"CidrBlock\": \"" + cidr + "\", \"AvailabilityZone\": \"" + zone + "\"}},";
    }

    private static String vpcConfig(String subnetIds) {
        return "\"ResourcesVpcConfig\": {\"SubnetIds\": [" + subnetIds + "], \"EndpointPublicAccess\": false,"
                + " \"EndpointPrivateAccess\": true}";
    }

    /** The cluster of the config test: its original settings, or the updated ones; a failing resource follows it when asked. */
    private static String configStack(boolean updated, boolean fails) {
        String settings = updated
                ? "\"EndpointPublicAccess\": false, \"EndpointPrivateAccess\": true}, \"Logging\": {\"ClusterLogging\": "
                        + "{\"EnabledTypes\": [{\"Type\": \"api\"}]}}, \"AccessConfig\": {\"AuthenticationMode\": \"API\"},"
                        + " \"UpgradePolicy\": {\"SupportType\": \"STANDARD\"}"
                : "\"EndpointPublicAccess\": true}, \"AccessConfig\": {\"AuthenticationMode\": \"API_AND_CONFIG_MAP\"}";
        return "{\"Resources\": {"
                + "\"Vpc\": {\"Type\": \"AWS::EC2::VPC\", \"Properties\": {\"CidrBlock\": \"10.7.0.0/16\"}},"
                + subnet("SubA", "10.7.1.0/24", "us-east-1a") + subnet("SubB", "10.7.2.0/24", "us-east-1b")
                + "\"Subject\": {\"Type\": \"AWS::EKS::Cluster\", \"Properties\": {" + ROLE
                + "\"ResourcesVpcConfig\": {\"SubnetIds\": [{\"Ref\": \"SubA\"}, {\"Ref\": \"SubB\"}], " + settings
                + "}}" + (fails ? CfnStackWaits.failingResourceAfter("Subject") : "") + "}}";
    }

    private static String cluster(String role, String team) {
        return subjectStack("", "", "AWS::EKS::Cluster", "\"RoleArn\": \"arn:aws:iam::000000000000:role/" + role
                + "\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"" + team + "\"}]");
    }
}
