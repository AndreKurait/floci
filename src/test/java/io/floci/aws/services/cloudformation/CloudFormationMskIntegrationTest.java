package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The MSK clusters, configuration, cluster policy and SCRAM secrets of a stack. */
@QuarkusTest
class CloudFormationMskIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-msk");

    @Test
    void aClusterItsConfigurationAndItsSecretsFollowTheTemplate() {
        Stack created = stack.create(template(stack.name(), "old", ""));
        String cluster = output(created, "Cluster");
        String configuration = output(created, "Configuration");
        assertEquals("1", output(created, "Revision"));
        assertEquals(cluster, output(created, "Secrets"));
        assertCluster(cluster, configuration, "old");
        assertConfiguration(configuration, "old", 1);
        assertEquals(Set.of(output(created, "One")), secrets(cluster));

        stack.update(template(stack.name(), "new", CfnStackWaits.failingResourceAfter("Associated")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertCluster(cluster, configuration, "old");
        assertConfiguration(configuration, "old", 1);
        assertEquals(Set.of(output(created, "One")), secrets(cluster));

        String version = clusterInfo(cluster).getString("clusterInfo.currentVersion");
        Stack updated = stack.update(template(stack.name(), "new", ""), "UPDATE_COMPLETE");
        assertEquals(cluster, output(updated, "Cluster"));
        assertEquals(configuration, output(updated, "Configuration"));
        assertEquals("2", output(updated, "Revision"));
        assertNotEquals(version, output(updated, "Version"));
        assertCluster(cluster, configuration, "new");
        assertConfiguration(configuration, "new", 2);
        assertEquals(Set.of(output(updated, "Two")), secrets(cluster));

        CfnStackWaits.deleteStack(stack.name());
        given().get("/v1/clusters/{arn}", cluster).then().statusCode(404);
        given().get("/v1/configurations/{arn}", configuration).then().statusCode(400);
    }

    @Test
    void theSecretsAClusterHadComeBackWhenTheStackRollsBack() {
        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        String base = stack.name() + "-base";
        Stack made = CfnStackWaits.createStack(stacks, base, MskScramStacks.clustersAndSecrets(base),
                "CREATE_COMPLETE");
        String first = output(made, "First");
        String second = output(made, "Second");
        String one = output(made, "One");
        String two = output(made, "Two");
        String kafka = EnforcementFixtures.auth("000000000000", "kafka");
        MskScramStacks.associate(kafka, first, one);
        MskScramStacks.associate(kafka, second, one);
        String fails = CfnStackWaits.failingResourceAfter("Associated");

        String undone = stack.name() + "-undone";
        CfnStackWaits.createStack(stacks, undone, MskScramStacks.association(fails, first, two), "ROLLBACK_COMPLETE");
        assertEquals(Set.of(one), secrets(first));
        CfnStackWaits.deleteStack(stacks, undone);
        String refused = stack.name() + "-refused";
        CfnStackWaits.createStack(stacks, refused, MskScramStacks.association("", first, two, two + "-missing"),
                "ROLLBACK_COMPLETE");
        assertEquals(Set.of(one), secrets(first));
        CfnStackWaits.deleteStack(stacks, refused);
        assertEquals(Set.of(one), secrets(first));

        stack.create(MskScramStacks.association("", first, two));
        assertEquals(Set.of(one, two), secrets(first));
        stack.update(MskScramStacks.association(fails, second, two), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Set.of(one, two), secrets(first));
        assertEquals(Set.of(one), secrets(second));

        CfnStackWaits.deleteStack(stacks, stack.name());
        assertEquals(Set.of(one), secrets(second));
        CfnStackWaits.deleteStack(stacks, base);
    }

    @Test
    void aServerlessClusterIsMadeAndATakenNameFailsTheStack() {
        String template = serverless(stack.name());
        String cluster = output(stack.create(template), "Cluster");
        JsonPath info = given().get("/api/v2/clusters/{arn}", cluster).then().statusCode(200).extract().jsonPath();
        assertEquals("SERVERLESS", info.getString("clusterInfo.clusterType"));
        assertEquals(List.of("subnet-aaa", "subnet-bbb"),
                info.getList("clusterInfo.serverless.vpcConfigs[0].subnetIds"));
        assertEquals(true, info.getBoolean("clusterInfo.serverless.clientAuthentication.sasl.iam.enabled"));
        assertEquals(Map.of("stage", "one"), StackTags.others(info.getMap("clusterInfo.tags")));

        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        CfnStackWaits.createStack(stacks, stack.name() + "-second", template, "ROLLBACK_COMPLETE");
        CfnStackWaits.deleteStack(stacks, stack.name() + "-second");
        given().get("/api/v2/clusters/{arn}", cluster).then().statusCode(200);
    }

    @Test
    void aClustersPolicyChangesInPlaceAndGoesWithTheResource() {
        String cluster = output(stack.create(serverless(stack.name())), "Cluster");
        CloudFormationClient stacks = stack.client(CloudFormationClient.builder());
        String name = stack.name() + "-policy";
        Stack created = CfnStackWaits.createStack(stacks, name, clusterPolicy(cluster, "one", ""), "CREATE_COMPLETE");
        assertEquals(cluster, output(created, "Policy"));
        assertEquals(policy(cluster).getString("currentVersion"), output(created, "Version"));
        assertEquals("one", statement(cluster));

        String fails = CfnStackWaits.failingResourceAfter("Policy");
        CfnStackWaits.updateStack(stacks, name, clusterPolicy(cluster, "two", fails), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("one", statement(cluster));
        Stack updated = CfnStackWaits.updateStack(stacks, name, clusterPolicy(cluster, "two", ""), "UPDATE_COMPLETE");
        assertEquals("two", statement(cluster));
        assertEquals(policy(cluster).getString("currentVersion"), output(updated, "Version"));

        String second = stack.name() + "-second";
        CfnStackWaits.createStack(stacks, second, clusterPolicy(cluster, "three", ""), "ROLLBACK_COMPLETE");
        CfnStackWaits.deleteStack(stacks, second);
        assertEquals("two", statement(cluster));

        CfnStackWaits.deleteStack(stacks, name);
        given().get("/v1/clusters/{arn}/policy", cluster).then().statusCode(404);
    }

    private static JsonPath policy(String cluster) {
        return given().get("/v1/clusters/{arn}/policy", cluster).then().statusCode(200).extract().jsonPath();
    }

    /** The Sid of the statement of the cluster's policy. */
    private static String statement(String cluster) {
        return JsonPath.from(policy(cluster).getString("policy")).getString("Statement[0].Sid");
    }

    private static String clusterPolicy(String cluster, String sid, String more) {
        return """
                {"Resources": {"Policy": {"Type": "AWS::MSK::ClusterPolicy", "Properties": {"ClusterArn": "%s",
                  "Policy": {"Version": "2012-10-17", "Statement": [{"Sid": "%s", "Effect": "Allow",
                    "Principal": {"AWS": "111122223333"}, "Action": "kafka:DescribeCluster", "Resource": "*"}]}}}%s},
                 "Outputs": {"Policy": {"Value": {"Ref": "Policy"}},
                   "Version": {"Value": {"Fn::GetAtt": ["Policy", "CurrentVersion"]}}}}"""
                .formatted(cluster, sid, more);
    }

    private static String serverless(String name) {
        return """
                {"Resources": {"Cluster": {"Type": "AWS::MSK::ServerlessCluster", "Properties": {
                  "ClusterName": "%s", "VpcConfigs": [{"SubnetIds": ["subnet-aaa", "subnet-bbb"]}],
                  "ClientAuthentication": {"Sasl": {"Iam": {"Enabled": true}}}, "Tags": {"stage": "one"}}}},
                 "Outputs": {"Cluster": {"Value": {"Fn::GetAtt": ["Cluster", "Arn"]}}}}""".formatted(name);
    }

    private static String template(String name, String stage, String more) {
        boolean old = "old".equals(stage);
        String secret = """
                {"Type": "AWS::SecretsManager::Secret", "Properties": {"Name": "AmazonMSK_%s-%s",
                  "KmsKeyId": {"Fn::GetAtt": ["Key", "Arn"]},
                  "SecretString": "{\\"username\\": \\"alice\\", \\"password\\": \\"%s\\"}"}}""";
        return """
                {"Resources": {
                  "Key": {"Type": "AWS::KMS::Key", "Properties": {}},
                  "One": %3$s,
                  "Two": %4$s,
                  "Configuration": {"Type": "AWS::MSK::Configuration", "Properties": {
                    "Name": "%1$s", "Description": "%2$s", "KafkaVersionsList": ["3.6.0"],
                    "ServerProperties": "# %2$s\\n"}},
                  "Cluster": {"Type": "AWS::MSK::Cluster", "Properties": {
                    "ClusterName": "%1$s", "KafkaVersion": "%5$s", "NumberOfBrokerNodes": %6$d,
                    "BrokerNodeGroupInfo": {"InstanceType": "%7$s", "ClientSubnets": ["subnet-aaa", "subnet-bbb"],
                      "StorageInfo": {"EBSStorageInfo": {"VolumeSize": %8$d}}},
                    %9$s
                    "Tags": {"Stage": "%2$s", "kept": "1"}}},
                  "Associated": {"Type": "AWS::MSK::BatchScramSecret", "Properties": {
                    "ClusterArn": {"Ref": "Cluster"}, "SecretArnList": [{"Ref": "%10$s"}]}}%11$s},
                 "Outputs": {
                  "Cluster": {"Value": {"Ref": "Cluster"}}, "Configuration": {"Value": {"Ref": "Configuration"}},
                  "Secrets": {"Value": {"Ref": "Associated"}}, "One": {"Value": {"Ref": "One"}},
                  "Two": {"Value": {"Ref": "Two"}},
                  "Version": {"Value": {"Fn::GetAtt": ["Cluster", "CurrentVersion"]}},
                  "Revision": {"Value": {"Fn::GetAtt": ["Configuration", "LatestRevision.Revision"]}}}}"""
                .formatted(name, stage, secret.formatted(name, "one", "first"), secret.formatted(name, "two", "second"),
                        old ? "3.6.0" : "3.7.x", old ? 2 : 4, instanceType(stage), old ? 10 : 20,
                        old ? authentication("true") : authentication("false") + """
                                "EnhancedMonitoring": "PER_BROKER", "ConfigurationInfo": {
                                  "Arn": {"Ref": "Configuration"},
                                  "Revision": {"Fn::GetAtt": ["Configuration", "LatestRevision.Revision"]}},""",
                        old ? "One" : "Two", more);
    }

    private static String authentication(String unauthenticated) {
        return """
                "ClientAuthentication": {"Sasl": {"Scram": {"Enabled": true}},
                  "Unauthenticated": {"Enabled": %s}},""".formatted(unauthenticated);
    }

    private static String instanceType(String stage) {
        return "old".equals(stage) ? "kafka.t3.small" : "kafka.m5.large";
    }

    private static JsonPath clusterInfo(String arn) {
        return given().get("/v1/clusters/{arn}", arn).then().statusCode(200).extract().jsonPath();
    }

    private static void assertCluster(String arn, String configuration, String stage) {
        boolean old = "old".equals(stage);
        JsonPath info = clusterInfo(arn).setRootPath("clusterInfo");
        assertEquals("ACTIVE", info.getString("state"));
        assertEquals(old ? 2 : 4, info.getInt("numberOfBrokerNodes"));
        assertEquals(instanceType(stage), info.getString("brokerNodeGroupInfo.instanceType"));
        assertEquals(List.of("subnet-aaa", "subnet-bbb"), info.getList("brokerNodeGroupInfo.clientSubnets"));
        assertEquals(old ? 10 : 20, info.getInt("brokerNodeGroupInfo.storageInfo.ebsStorageInfo.volumeSize"));
        assertEquals("TLS", info.getString("encryptionInfo.encryptionInTransit.clientBroker"));
        assertEquals(true, info.getBoolean("clientAuthentication.sasl.scram.enabled"));
        assertEquals(old, info.getBoolean("clientAuthentication.unauthenticated.enabled"));
        assertEquals(old ? "DEFAULT" : "PER_BROKER", info.getString("enhancedMonitoring"));
        assertEquals(old ? "3.6.0" : "3.7.x", info.getString("currentBrokerSoftwareInfo.kafkaVersion"));
        if (old) {
            assertNull(info.getString("currentBrokerSoftwareInfo.configurationArn"));
        } else {
            assertEquals(configuration, info.getString("currentBrokerSoftwareInfo.configurationArn"));
            assertEquals(2, info.getInt("currentBrokerSoftwareInfo.configurationRevision"));
        }
        assertEquals(Map.of("Stage", stage, "kept", "1"), StackTags.others(info.getMap("tags")));
        // A cluster that takes only SCRAM clients reports its brokers under their member.
        assertEquals(!old, given().get("/v1/clusters/{arn}/bootstrap-brokers", arn).then().statusCode(200)
                .extract().jsonPath().getMap("$").containsKey("bootstrapBrokerStringSaslScram"));
    }

    private static void assertConfiguration(String arn, String stage, int revision) {
        JsonPath configuration = given().get("/v1/configurations/{arn}", arn).then().statusCode(200)
                .extract().jsonPath();
        assertEquals(revision, configuration.getInt("latestRevision.revision"));
        assertEquals(stage, configuration.getString("latestRevision.description"));
        String properties = given().get("/v1/configurations/{arn}/revisions/{revision}", arn, revision)
                .then().statusCode(200).extract().jsonPath().getString("serverProperties");
        assertEquals("# " + stage + "\n",
                new String(Base64.getDecoder().decode(properties), StandardCharsets.UTF_8));
    }

    private static Set<String> secrets(String cluster) {
        return Set.copyOf(given().get("/v1/clusters/{arn}/scram-secrets", cluster).then().statusCode(200)
                .extract().jsonPath().getList("secretArnList", String.class));
    }
}
