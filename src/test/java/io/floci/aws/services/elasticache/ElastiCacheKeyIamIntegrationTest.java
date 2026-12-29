package io.floci.aws.services.elasticache;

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
import static org.hamcrest.Matchers.equalTo;

/**
 * AWS's create handlers of ElastiCache's caches and backups all need kms:CreateGrant and kms:DescribeKey, and the user
 * guide (https://docs.aws.amazon.com/AmazonElastiCache/latest/dg/at-rest-encryption.html) says a cache and a backup
 * each take a grant and that a kms:ViaService condition has to name both elasticache and dax. With IAM enforcement on,
 * whoever has one encrypted with a customer managed key needs them. Each request names a subnet group, a user group or
 * a source that is not there, so one let through is answered for that and starts no container.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ElastiCacheKeyIamIntegrationTest {

    private static final String GRANT = "kms:CreateGrant";
    private static final String DESCRIBE = "kms:DescribeKey";
    private static final String BOTH = """
            ["elasticache.us-east-1.amazonaws.com", "dax.us-east-1.amazonaws.com"]""";

    /** The requests that take a key, with what each says is missing once the key may be used. */
    enum Request {
        CREATE_REPLICATION_GROUP("CreateReplicationGroup", "ReplicationGroup", """
                "ReplicationGroupId": "%1$s", "ReplicationGroupDescription": "a group",
                "CacheNodeType": "cache.t3.micro", "AtRestEncryptionEnabled": "true",
                "CacheSubnetGroupName": "%1$s\"""", "CacheSubnetGroupNotFoundFault"),
        CREATE_SERVERLESS_CACHE("CreateServerlessCache", "ServerlessCache", """
                "ServerlessCacheName": "%1$s", "Engine": "valkey", "UserGroupId": "%1$s\"""", "UserGroupNotFound"),
        CREATE_SNAPSHOT("CreateSnapshot", "Snapshot", """
                "SnapshotName": "%1$s", "ReplicationGroupId": "%1$s\"""", "ReplicationGroupNotFoundFault"),
        CREATE_SERVERLESS_CACHE_SNAPSHOT("CreateServerlessCacheSnapshot", null, """
                "ServerlessCacheSnapshotName": "%1$s", "ServerlessCacheName": "%1$s\"""",
                "ServerlessCacheNotFoundFault");

        private final String action;
        private final String type;
        private final String members;
        private final String missing;

        Request(String action, String type, String members, String missing) {
            this.action = action;
            this.type = type;
            this.members = members;
            this.missing = missing;
        }
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(760000000000L, 769999999999L));
    private final String user = uniqueName("caches");
    private final String name = uniqueName("keyed");
    private String caller;
    private String key;

    @BeforeEach
    void open() {
        caller = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(account, "iam"), user).accessKeyId();
        key = key(Region.US_EAST_1);
    }

    // Catches: a cache or a backup encrypted for a caller who may not use the key, or a condition on the service the
    // key is used through met by one of the two names alone.
    @ParameterizedTest
    @EnumSource
    void whatIsEncryptedWithAKeyNeedsWhatAwsHandlersNeedOnIt(Request request) {
        allow(statement("Allow", List.of("kms:Encrypt", "kms:Decrypt", "kms:GenerateDataKey", DESCRIBE), key));
        assertRefused(request, GRANT);
        allow(statement("Allow", GRANT, key));
        assertRefused(request, DESCRIBE);
        for (String one : List.of("elasticache", "dax")) {
            allow(statement("Allow", DESCRIBE, key),
                    onlyWith(GRANT, "kms:ViaService", "\"" + one + ".us-east-1.amazonaws.com\""));
            assertRefused(request, GRANT);
        }
        allow(statement("Allow", DESCRIBE, key), onlyWith(GRANT, "kms:GrantIsForAWSResource", "\"false\""));
        assertRefused(request, GRANT);

        allow(onlyWith(DESCRIBE, "kms:ViaService", BOTH), onlyWith(GRANT, "kms:ViaService", BOTH));
        assertPastTheKey(request, key);
        allow(statement("Allow", DESCRIBE, key), onlyWith(GRANT, "kms:GrantIsForAWSResource", "\"true\""));
        assertPastTheKey(request, key);
    }

    // Catches: a condition on what no page says of the grant taken as met.
    @Test
    void aConditionOnWhatNoPageSaysOfTheGrantRefuses() {
        allow(statement("Allow", DESCRIBE, key), onlyWith(GRANT, "kms:GranteePrincipal", "\"*\""));
        assertRefused(Request.CREATE_SERVERLESS_CACHE, GRANT);
        allow(statement("Allow", DESCRIBE, key), onlyWith(GRANT, "kms:GrantOperations", "\"*\""));
        assertRefused(Request.CREATE_SERVERLESS_CACHE, GRANT);
    }

    // Catches: a cache or a backup under a key that isn't there, is one of another Region, is asymmetric or is
    // disabled, for a caller allowed everything.
    @ParameterizedTest
    @EnumSource
    void aKeyThatCannotEncryptIsRefused(Request request) {
        allow(statement("Allow", "kms:*", "*"));
        String asymmetric;
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1)) {
            asymmetric = kms.createKey(create -> create.keySpec(KeySpec.RSA_2048)
                    .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
            kms.disableKey(disable -> disable.keyId(key));
        }
        for (String unusable : List.of("alias/none", key(Region.US_WEST_2), asymmetric, key)) {
            send(request, unusable).statusCode(400)
                    .body("ErrorResponse.Error.Code", equalTo("InvalidParameterValue"))
                    .body("ErrorResponse.Error.Message", equalTo("KMS key does not exist with key id: " + unusable));
        }
    }

    // Catches: the permissions asked for where the request names no key.
    @ParameterizedTest
    @EnumSource
    void noKeyNeedsNoPermission(Request request) {
        allow();
        assertPastTheKey(request, null);
    }

    // Catches: a stack that has a cache or a backup encrypted with a key its caller may not use.
    @ParameterizedTest
    @EnumSource(mode = EnumSource.Mode.EXCLUDE, names = "CREATE_SERVERLESS_CACHE_SNAPSHOT")
    void aStackNeedsThemOfItsCaller(Request request) {
        allow(statement("Allow", DESCRIBE, key));
        assertThat(reasonOfAStack(request), containsString(refusal(GRANT)));
        allow(statement("Allow", List.of(GRANT, DESCRIBE), key));
        assertThat(reasonOfAStack(request), containsString(name + " not found"));
    }

    private String reasonOfAStack(Request request) {
        String stacks = auth(account, "cloudformation");
        String template = "{\"Resources\": {\"Cache\": {\"Type\": \"AWS::ElastiCache::" + request.type
                + "\", \"Properties\": {" + request.members.formatted(name) + ", \"KmsKeyId\": \"" + key + "\"}}}}";
        EnforcementFixtures.query(RestAssured.port, auth(caller, "cloudformation"), "CreateStack",
                "StackName", name, "TemplateBody", template).statusCode(200);
        assertThat(CfnStackWaits.awaitTerminal(name, stacks).status(), equalTo("ROLLBACK_COMPLETE"));
        String reason = CfnStackWaits.failedResourceReason(name, stacks);
        EnforcementFixtures.query(RestAssured.port, stacks, "DeleteStack", "StackName", name).statusCode(200);
        CfnStackWaits.awaitStackDeleted(name, stacks);
        return reason;
    }

    private void assertRefused(Request request, String action) {
        send(request, key).statusCode(403).body("ErrorResponse.Error.Code", equalTo("AccessDenied"))
                .body("ErrorResponse.Error.Message", containsString(refusal(action)));
    }

    private void assertPastTheKey(Request request, String named) {
        send(request, named).body("ErrorResponse.Error.Code", equalTo(request.missing));
    }

    private String refusal(String action) {
        return "user/" + user + " is not authorized to perform: " + action + " on resource: " + key;
    }

    private ValidatableResponse send(Request request, String named) {
        RequestSpecification sent = given().header("Authorization", auth(caller, "elasticache"))
                .contentType("application/x-www-form-urlencoded").formParam("Action", request.action);
        for (String member : request.members.formatted(name).split(",\\s*")) {
            String[] sides = member.replace("\"", "").split(": ");
            sent.formParam(sides[0], sides[1]);
        }
        if (named != null) {
            sent.formParam("KmsKeyId", named);
        }
        return sent.post("/").then();
    }

    private String key(Region region) {
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, region)) {
            return kms.createKey().keyMetadata().arn();
        }
    }

    private static String onlyWith(String action, String conditionKey, String values) {
        return """
                {"Effect":"Allow","Action":"%s","Resource":"*","Condition":{"ForAnyValue:StringLike":{"%s":%s}}}"""
                .formatted(action, conditionKey, values);
    }

    /** Gives the calling user ElastiCache's and CloudFormation's permissions and {@code statements} alone. */
    private void allow(String... statements) {
        String own = statement("Allow", List.of("elasticache:*", "cloudformation:*"), "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "only",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }
}
