package io.floci.aws.services.msk;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.empty;
import static org.hamcrest.Matchers.equalTo;

/**
 * AWS's create handler of AWS::MSK::Cluster needs kms:CreateGrant and kms:DescribeKey, and AmazonMSKFullAccess
 * (https://docs.aws.amazon.com/aws-managed-policy/latest/reference/AmazonMSKFullAccess.html) allows both. With IAM
 * enforcement on, whoever has a cluster encrypted with a customer managed key needs them, by either version of the API
 * or by a stack, and a request refused for them makes no cluster.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class MskClusterKeyIamIntegrationTest {

    private static final String GRANT = "kms:CreateGrant";
    private static final String DESCRIBE = "kms:DescribeKey";

    /** The two requests that make a cluster with brokers. */
    enum Request {
        V1("/v1/clusters", "{\"clusterName\": \"%s\", %s}"),
        V2("/api/v2/clusters", "{\"clusterName\": \"%s\", \"provisioned\": {%s}}");

        private final String path;
        private final String body;

        Request(String path, String body) {
            this.path = path;
            this.body = body;
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(750000000000L, 759999999999L));
    private final String user = uniqueName("streams-");
    private final String cluster = uniqueName("keyed-");
    private String caller;
    private String key;

    @BeforeEach
    void open() {
        caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user).accessKeyId();
        cleanup.register(() -> clusters().extract().<List<String>>path("clusterInfoList.clusterArn")
                .forEach(arn -> kafka(account).delete("/v1/clusters/{arn}", arn)));
        key = key(Region.US_EAST_1);
    }

    // Catches: a cluster encrypted for a caller who may not use the key, or a grant asked for that is through another
    // service or not for an AWS resource.
    @ParameterizedTest
    @EnumSource
    void aClusterUnderAKeyNeedsWhatAwsHandlersNeedOnIt(Request request) {
        allow(statement("Allow", List.of("kms:Encrypt", "kms:Decrypt", "kms:GenerateDataKey", DESCRIBE), key));
        assertRefused(request, GRANT);
        allow(statement("Allow", GRANT, key));
        assertRefused(request, DESCRIBE);
        allow(statement("Allow", DESCRIBE, key), onlyWith(GRANT, "kms:ViaService", "kafka.us-west-2.amazonaws.com"));
        assertRefused(request, GRANT);
        allow(statement("Allow", DESCRIBE, key), onlyWith(GRANT, "kms:GrantIsForAWSResource", "false"));
        assertRefused(request, GRANT);

        allow(onlyWith(DESCRIBE, "kms:ViaService", "kafka.us-east-1.amazonaws.com"),
                onlyWith(GRANT, "kms:GrantIsForAWSResource", "true"));
        send(request, key).statusCode(200);
        assertEncryptedWith(key);
    }

    // Catches: a condition on what no page says of the grant taken as met.
    @Test
    void aConditionOnWhatNoPageSaysOfTheGrantRefuses() {
        allow(statement("Allow", DESCRIBE, key), onlyWith(GRANT, "kms:GranteePrincipal", "*"));
        assertRefused(Request.V1, GRANT);
        allow(statement("Allow", DESCRIBE, key), onlyWith(GRANT, "kms:GrantOperations", "*"));
        assertRefused(Request.V1, GRANT);
    }

    // Catches: a cluster under a key that isn't there, is one of another Region, is asymmetric or is disabled, for a
    // caller allowed everything.
    @ParameterizedTest
    @EnumSource
    void aKeyThatCannotEncryptAClusterIsRefused(Request request) {
        allow(statement("Allow", "kms:*", "*"));
        String asymmetric;
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1)) {
            asymmetric = kms.createKey(create -> create.keySpec(KeySpec.RSA_2048)
                    .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
            kms.disableKey(disable -> disable.keyId(key));
        }
        for (String unusable : List.of("alias/none", key(Region.US_WEST_2), asymmetric, key)) {
            send(request, unusable).statusCode(400).header("X-Amzn-Errortype", equalTo("BadRequestException"))
                    .body("invalidParameter", equalTo("encryptionInfo.encryptionAtRest.dataVolumeKMSKeyId"));
            assertNoCluster();
        }
    }

    // Catches: the permissions asked for where nothing is encrypted with a customer managed key.
    @Test
    void aClusterUnderTheKeyOfMskItselfNeedsNoPermission() {
        allow();
        send(Request.V1, "alias/aws/kafka").statusCode(200);
        assertEncryptedWith("alias/aws/kafka");
        String unnamed = uniqueName("unnamed-");
        String arn = kafka(caller).body(Request.V2.body.formatted(unnamed, "\"numberOfBrokerNodes\": 1"))
                .post(Request.V2.path).then().statusCode(200).extract().path("clusterArn");
        kafka(account).delete("/v1/clusters/{arn}", arn).then().statusCode(200);
    }

    // Catches: a stack that has a cluster encrypted with a key its caller may not use, or the permissions asked for
    // again by an update that leaves the key.
    @Test
    void aStacksClusterNeedsThemOfTheStacksCaller() {
        String stacks = auth(account, "cloudformation");
        cleanup.register(() -> stack(account, "DeleteStack", null));
        allow(statement("Allow", DESCRIBE, key));
        stack(caller, "CreateStack", "DEFAULT");
        assertThat(CfnStackWaits.awaitTerminal(cluster, stacks).status(), equalTo("ROLLBACK_COMPLETE"));
        assertThat(CfnStackWaits.failedResourceReason(cluster, stacks), containsString(refusal(GRANT)));
        assertNoCluster();
        stack(account, "DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(cluster, stacks);

        allow(statement("Allow", List.of(GRANT, DESCRIBE), key));
        stack(caller, "CreateStack", "DEFAULT");
        assertThat(CfnStackWaits.awaitTerminal(cluster, stacks).status(), equalTo("CREATE_COMPLETE"));
        assertEncryptedWith(key);

        allow();
        stack(caller, "UpdateStack", "PER_BROKER");
        assertThat(CfnStackWaits.awaitTerminal(cluster, stacks).status(), equalTo("UPDATE_COMPLETE"));
        stack(account, "DeleteStack", null);
        CfnStackWaits.awaitStackDeleted(cluster, stacks);
    }

    private void assertRefused(Request request, String action) {
        send(request, key).statusCode(403).header("X-Amzn-Errortype", equalTo("AccessDeniedException"))
                .body("message", containsString(refusal(action)));
        assertNoCluster();
    }

    private String refusal(String action) {
        return "user/" + user + " is not authorized to perform: " + action + " on resource: " + key;
    }

    private void assertNoCluster() {
        clusters().body("clusterInfoList", empty());
    }

    private void assertEncryptedWith(String named) {
        clusters().body("clusterInfoList.encryptionInfo.encryptionAtRest.dataVolumeKMSKeyId",
                equalTo(List.of(named)));
    }

    private ValidatableResponse clusters() {
        return kafka(account).get("/v1/clusters").then().statusCode(200);
    }

    private ValidatableResponse send(Request request, String named) {
        return kafka(caller).body(request.body.formatted(cluster, """
                "numberOfBrokerNodes": 1, "encryptionInfo": {"encryptionAtRest": {"dataVolumeKMSKeyId": "%s"}}"""
                .formatted(named))).post(request.path).then();
    }

    private static RequestSpecification kafka(String accessKeyId) {
        return given().header("Authorization", auth(accessKeyId, "kafka")).contentType("application/json");
    }

    private void stack(String accessKeyId, String action, String monitoring) {
        RequestSpecification request = given().header("Authorization", auth(accessKeyId, "cloudformation"))
                .contentType("application/x-www-form-urlencoded").formParam("Action", action)
                .formParam("StackName", cluster);
        if (monitoring != null) {
            request.formParam("TemplateBody", """
                    {"Resources": {"Streams": {"Type": "AWS::MSK::Cluster", "Properties": {"ClusterName": "%s",
                        "KafkaVersion": "3.6.0", "NumberOfBrokerNodes": 2, "EnhancedMonitoring": "%s",
                        "BrokerNodeGroupInfo": {"ClientSubnets": ["subnet-one", "subnet-two"],
                            "InstanceType": "kafka.m5.large"},
                        "EncryptionInfo": {"EncryptionAtRest": {"DataVolumeKMSKeyId": "%s"}}}}}}"""
                    .formatted(cluster, monitoring, key));
        }
        request.post("/").then().statusCode(200);
    }

    private String key(Region region) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, region)) {
            return kms.createKey().keyMetadata().arn();
        }
    }

    private static String onlyWith(String action, String conditionKey, String value) {
        return """
                {"Effect":"Allow","Action":"%s","Resource":"*","Condition":{"ForAnyValue:StringLike":{"%s":"%s"}}}"""
                .formatted(action, conditionKey, value);
    }

    /** Gives the calling user MSK's and CloudFormation's permissions and {@code statements} alone. */
    private void allow(String... statements) {
        String own = statement("Allow", List.of("kafka:*", "cloudformation:*"), "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "only",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }
}
