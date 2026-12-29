package io.floci.aws.services.dms;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.DmsTestCertificate;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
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
 * The DMS user guide (https://docs.aws.amazon.com/dms/latest/userguide/CHAP_Security.html#CHAP_Security.EncryptionKey)
 * allows whoever uses DMS with a custom KMS key kms:DescribeKey, kms:CreateGrant, kms:Encrypt and kms:ReEncrypt* on it.
 * With IAM enforcement on, whoever gives DMS a customer managed key needs them, by a request or by a stack, and one
 * refused for them makes and changes nothing.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class DmsKeyIamIntegrationTest {

    private static final List<String> NEEDED = List.of("kms:DescribeKey", "kms:CreateGrant", "kms:Encrypt",
            "kms:ReEncryptFrom", "kms:ReEncryptTo");

    private static final String TABLES = """
            {"rules": [{"rule-type": "selection", "rule-id": "1", "rule-name": "1", "rule-action": "include",
              "object-locator": {"schema-name": "app", "table-name": "orders"}}]}""";
    private static final String MAPPINGS = TABLES.replace("\n", "").replace("\"", "\\\"");

    /** The requests that make something with a key, where each holds it and how what it made is listed. */
    enum Request {
        ENDPOINT("CreateEndpoint", "DescribeEndpoints", "Endpoints", """
                {"EndpointIdentifier": "%s", "EndpointType": "source", "EngineName": "mysql", "KmsKeyId": "%s"}"""),
        MONGO_ENDPOINT("CreateEndpoint", "DescribeEndpoints", "Endpoints", """
                {"EndpointIdentifier": "%s", "EndpointType": "source", "EngineName": "mongodb",
                 "MongoDbSettings": {"KmsKeyId": "%s"}}"""),
        INSTANCE("CreateReplicationInstance", "DescribeReplicationInstances", "ReplicationInstances", """
                {"ReplicationInstanceIdentifier": "%s", "ReplicationInstanceClass": "dms.t3.micro",
                 "KmsKeyId": "%s"}"""),
        CERTIFICATE("ImportCertificate", "DescribeCertificates", "Certificates", """
                {"CertificateIdentifier": "%s", "KmsKeyId": "%s", "CertificatePem": "@PEM@"}""");

        private final String action;
        private final String listing;
        private final String listed;
        private final String body;

        Request(String action, String listing, String listed, String body) {
            this.action = action;
            this.listing = listing;
            this.listed = listed;
            this.body = body.replace("@PEM@", DmsTestCertificate.PEM_JSON);
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(770000000000L, 779999999999L));
    private final String user = uniqueName("migrates");
    private final String name = uniqueName("keyed");
    private String caller;
    private String key;

    @BeforeEach
    void open() {
        RestAssuredJsonUtils.configureAwsContentTypes();
        caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user).accessKeyId();
        key = key(Region.US_EAST_1);
    }

    // Catches: something encrypted for a caller who may not use the key, or one of the permissions not asked for.
    @ParameterizedTest
    @EnumSource
    void whatIsEncryptedWithAKeyNeedsWhatTheGuideAllowsItsUser(Request request) {
        for (String missing : NEEDED) {
            allow(statement("Allow", NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key));
            assertRefused(send(caller, request.action, request.body.formatted(name, key)), missing);
            assertNone(request);
        }
        allow(onlyWith("kms:ViaService", "dms.us-west-2.amazonaws.com"));
        assertRefused(send(caller, request.action, request.body.formatted(name, key)), NEEDED.getFirst());
        assertNone(request);

        allow(onlyWith("kms:ViaService", "dms.us-east-1.amazonaws.com"));
        send(caller, request.action, request.body.formatted(name, key)).statusCode(200);
    }

    // Catches: a key that isn't there, is one of another Region, is asymmetric or is disabled taken for a caller
    // allowed everything.
    @ParameterizedTest
    @EnumSource
    void aKeyDmsCannotUseIsRefused(Request request) {
        allow(statement("Allow", "kms:*", "*"));
        String asymmetric;
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1)) {
            asymmetric = kms.createKey(create -> create.keySpec(KeySpec.RSA_2048)
                    .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
            kms.disableKey(disable -> disable.keyId(key));
        }
        for (String unusable : List.of("alias/none", key(Region.US_WEST_2), asymmetric, key)) {
            send(caller, request.action, request.body.formatted(name, unusable)).statusCode(400)
                    .body("__type", equalTo("KMSKeyNotAccessibleFault"));
            assertNone(request);
        }
    }

    // Catches: the permissions asked for where nothing is encrypted with a customer managed key.
    @ParameterizedTest
    @EnumSource
    void theKeyOfDmsItselfNeedsNoPermission(Request request) {
        allow();
        send(caller, request.action, request.body.formatted(name, "alias/aws/dms")).statusCode(200);
    }

    // Catches: a change that gives an endpoint or a serverless replication a key its caller may not use.
    @Test
    void aChangeThatNamesAKeyNeedsThem() {
        String endpoint = send(account, "CreateEndpoint", """
                {"EndpointIdentifier": "%s", "EndpointType": "source", "EngineName": "docdb"}""".formatted(name))
                .statusCode(200).extract().path("Endpoint.EndpointArn");
        String target = send(account, "CreateEndpoint", """
                {"EndpointIdentifier": "%s-target", "EndpointType": "target", "EngineName": "mysql"}""".formatted(name))
                .statusCode(200).extract().path("Endpoint.EndpointArn");
        String create = """
                {"ReplicationConfigIdentifier": "%s", "SourceEndpointArn": "%s", "TargetEndpointArn": "%s",
                 "ReplicationType": "full-load", "TableMappings": "%s",
                 "ComputeConfig": {"MaxCapacityUnits": 2%s}}""";
        String underTheKey = ", \"KmsKeyId\": \"" + key + "\"";
        allow();
        assertRefused(send(caller, "CreateReplicationConfig",
                create.formatted(name, endpoint, target, MAPPINGS, underTheKey)), NEEDED.getFirst());
        String config = send(caller, "CreateReplicationConfig", create.formatted(name, endpoint, target, MAPPINGS, ""))
                .statusCode(200).extract().path("ReplicationConfig.ReplicationConfigArn");
        String changedConfig = """
                {"ReplicationConfigArn": "%s", "ComputeConfig": {"MaxCapacityUnits": 4%s}}""".formatted(config,
                underTheKey);
        String changedEndpoint = """
                {"EndpointArn": "%s", "DocDbSettings": {"DatabaseName": "app", "KmsKeyId": "%s"}}""".formatted(endpoint,
                key);

        assertRefused(send(caller, "ModifyReplicationConfig", changedConfig), NEEDED.getFirst());
        assertRefused(send(caller, "ModifyEndpoint", changedEndpoint), NEEDED.getFirst());
        send(account, "DescribeReplicationConfigs", "{}").body("ReplicationConfigs.ComputeConfig.MaxCapacityUnits",
                equalTo(List.of(2)));

        allow(statement("Allow", NEEDED, key));
        send(caller, "ModifyReplicationConfig", changedConfig).statusCode(200)
                .body("ReplicationConfig.ComputeConfig.KmsKeyId", equalTo(key));
        send(caller, "ModifyEndpoint", changedEndpoint).statusCode(200)
                .body("Endpoint.DocDbSettings.KmsKeyId", equalTo(key));
    }

    // Catches: a stack that gives DMS a key its caller may not use, at the create or by an update in place, or the
    // permissions asked for again by an update that leaves the key.
    @Test
    void aStackNeedsThemOfItsCaller() {
        String stacks = auth(account, "cloudformation");
        allow(statement("Allow", NEEDED.subList(1, NEEDED.size()), key));
        stack("CreateStack", 2, key);
        assertThat(CfnStackWaits.awaitTerminal(name, stacks).status(), equalTo("ROLLBACK_COMPLETE"));
        assertThat(CfnStackWaits.failedResourceReason(name, stacks), containsString(refusal(NEEDED.getFirst(), key)));
        assertNone(Request.ENDPOINT);
        deleteStack(stacks);

        allow(statement("Allow", NEEDED, key));
        stack("CreateStack", 2, key);
        assertThat(CfnStackWaits.awaitTerminal(name, stacks).status(), equalTo("CREATE_COMPLETE"));

        allow();
        stack("UpdateStack", 4, key);
        assertThat(CfnStackWaits.awaitTerminal(name, stacks).status(), equalTo("UPDATE_COMPLETE"));
        String other = key(Region.US_EAST_1);
        stack("UpdateStack", 8, other);
        assertThat(CfnStackWaits.awaitTerminal(name, stacks).status(), equalTo("UPDATE_ROLLBACK_COMPLETE"));
        assertThat(CfnStackWaits.failedResourceReason(name, stacks), containsString(refusal(NEEDED.getFirst(), other)));
        send(account, "DescribeReplicationConfigs", "{}")
                .body("ReplicationConfigs.ComputeConfig.MaxCapacityUnits", equalTo(List.of(4)))
                .body("ReplicationConfigs.ComputeConfig.KmsKeyId", equalTo(List.of(key)));
        deleteStack(stacks);
    }

    /** Sends a stack of an endpoint under the caller's first key and a serverless replication under {@code named}. */
    private void stack(String action, int units, String named) {
        EnforcementFixtures.query(RestAssured.port, auth(caller, "cloudformation"), action, "StackName", name,
                "TemplateBody", """
                {"Resources": {
                  "Source": {"Type": "AWS::DMS::Endpoint", "Properties": {"EndpointType": "source",
                    "EngineName": "mysql", "DatabaseName": "app%2$d", "KmsKeyId": "%1$s"}},
                  "Target": {"Type": "AWS::DMS::Endpoint", "Properties": {"EndpointType": "target",
                    "EngineName": "mysql"}},
                  "Config": {"Type": "AWS::DMS::ReplicationConfig", "Properties": {
                    "ReplicationConfigIdentifier": "%3$s", "ReplicationType": "full-load",
                    "SourceEndpointArn": {"Ref": "Source"}, "TargetEndpointArn": {"Ref": "Target"},
                    "ComputeConfig": {"MaxCapacityUnits": %2$d, "KmsKeyId": "%4$s"},
                    "TableMappings": %5$s}}}}""".formatted(key, units, name, named, TABLES)).statusCode(200);
    }

    private void deleteStack(String stacks) {
        EnforcementFixtures.query(RestAssured.port, stacks, "DeleteStack", "StackName", name).statusCode(200);
        CfnStackWaits.awaitStackDeleted(name, stacks);
    }

    private void assertRefused(ValidatableResponse response, String action) {
        response.statusCode(400).body("__type", equalTo("KMSKeyNotAccessibleFault"))
                .body("message", containsString(refusal(action, key)));
    }

    private String refusal(String action, String named) {
        return "user/" + user + " is not authorized to perform: " + action + " on resource: " + named;
    }

    private void assertNone(Request request) {
        send(account, request.listing, "{}").statusCode(200).body(request.listed, empty());
    }

    private static ValidatableResponse send(String accessKeyId, String action, String body) {
        return given().header("Authorization", auth(accessKeyId, "dms"))
                .header("X-Amz-Target", "AmazonDMSv20160101." + action).contentType("application/x-amz-json-1.1")
                .body(body).post("/").then();
    }

    private String key(Region region) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, region)) {
            return kms.createKey().keyMetadata().arn();
        }
    }

    private static String onlyWith(String conditionKey, String value) {
        return """
                {"Effect":"Allow","Action":"kms:*","Resource":"*","Condition":{"StringEquals":{"%s":"%s"}}}"""
                .formatted(conditionKey, value);
    }

    /** Gives the calling user the permissions of DMS, its networks and CloudFormation and {@code statements} alone. */
    private void allow(String... statements) {
        String own = statement("Allow", List.of("dms:*", "ec2:*", "cloudformation:*"), "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "only",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }
}
