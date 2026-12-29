package io.floci.aws.services.lambdaweb;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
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
import java.util.Map;
import java.util.concurrent.ThreadLocalRandom;

import static io.floci.aws.services.lambdaweb.LambdaWebRevisionKeyFixture.lambdaDecrypts;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;
import static org.hamcrest.Matchers.nullValue;

/**
 * "To create a revision with a customer managed key, you need the following permissions on the AWS KMS key", and "The
 * AWS KMS key policy must also allow the Lambda service principal (lambda.amazonaws.com) to call kms:Decrypt"
 * (https://docs.aws.amazon.com/lambda/latest/dg/web-functions-encryption.html). With IAM enforcement on, a revision
 * neither the caller nor Lambda may use the key for is refused, and nothing of it is kept.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class LambdaWebRevisionKeyIamIntegrationTest {

    private static final String BASE = "/2025-03-07/web-functions";
    private static final List<String> NEEDED = List.of("kms:DescribeKey", "kms:GenerateDataKey", "kms:Decrypt");
    private static final String CONTEXT = "kms:EncryptionContext:aws:lambda:WebFunctionRevisionArn";

    /** The requests that create a revision. */
    enum Request {
        FUNCTION, REVISION
    }

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String account = Long.toString(ThreadLocalRandom.current().nextLong(790000000000L, 799999999999L));
    private final String user = uniqueName("web-");
    private final String bucket = uniqueName("web-key-code-");
    private final String standing = uniqueName("standing-");
    private final String next = uniqueName("next-");
    private String caller;
    private String role;

    @BeforeEach
    void open() {
        int port = RestAssured.port;
        LambdaWebRevisionKeyFixture.createCode(cleanup, port, account, bucket);
        role = EnforcementFixtures.createLambdaRole(cleanup, port, account);
        caller = EnforcementFixtures.createUser(cleanup, port, auth(account, "iam"), user).accessKeyId();
        for (String name : List.of(standing, next)) {
            cleanup.register(() -> given().port(port).header("Authorization", auth(account, "lambda"))
                    .delete(BASE + "/" + name));
        }
        createFunction(account, standing, null).statusCode(202);
    }

    // Catches: a permission of the guide's list that is not asked for, asked for with another service's or without the
    // revision's keys, or a refused request that leaves a function or a revision.
    @ParameterizedTest
    @EnumSource
    void aRevisionUnderAKeyNeedsThePermissionsTheGuideLists(Request request) {
        String key = LambdaWebRevisionKeyFixture.createKey(account, lambdaDecrypts("aws:SourceAccount", account));
        for (String missing : NEEDED) {
            allow(statement("Allow", NEEDED.stream().filter(action -> !action.equals(missing)).toList(), key));
            assertRefused(send(request, key), "user/" + user + " is not authorized to perform: " + missing
                    + " on resource: " + key);
        }
        String all = statement("Allow", NEEDED, key);
        allow(all, unless("kms:ViaService", "lambda.us-west-2.amazonaws.com"));
        assertRefused(send(request, key), "is not authorized to perform: " + NEEDED.getFirst());

        String describing = statement("Allow", NEEDED.getFirst(), key);
        allow(describing, onlyWith(NEEDED.subList(1, 3), revisionsOf("other")));
        assertRefused(send(request, key), "is not authorized to perform: " + NEEDED.get(1));

        allow(describing, onlyWith(NEEDED.subList(1, 3), revisionsOf(functionOf(request))),
                unless("kms:ViaService", "lambda.us-east-1.amazonaws.com"));
        assertCreated(request, key);
    }

    // Catches: a revision whose environments Lambda could not start, taken because its creator may use the key.
    @ParameterizedTest
    @EnumSource
    void theKeysPolicyHasToLetLambdaDecryptForTheRevision(Request request) {
        allow(statement("Allow", NEEDED, "*"));
        for (String key : List.of(LambdaWebRevisionKeyFixture.createKey(account),
                LambdaWebRevisionKeyFixture.createKey(account, lambdaDecrypts("aws:SourceArn", revisionsOf("other"))),
                LambdaWebRevisionKeyFixture.createKey(account, lambdaDecrypts("aws:SourceAccount", "111122223333")))) {
            assertRefused(send(request, key),
                    "lambda.amazonaws.com is not authorized to perform: kms:Decrypt on resource: " + key);
        }
        String revisions = revisionsOf(functionOf(request));
        assertCreated(request, LambdaWebRevisionKeyFixture.createKey(account,
                lambdaDecrypts("aws:SourceArn", revisions + "\",\"" + CONTEXT + "\":\"" + revisions)));
    }

    // Catches: a key that isn't there, is not enabled, is asymmetric or is another Region's taken for a revision, or
    // its state told to a caller who may not use it.
    @ParameterizedTest
    @EnumSource
    void aKeyThatCannotEncryptARevisionIsRefused(Request request) {
        String lambda = lambdaDecrypts("aws:SourceAccount", account);
        String disabled = LambdaWebRevisionKeyFixture.createKey(account, lambda);
        String pending = LambdaWebRevisionKeyFixture.createKey(account, lambda);
        String elsewhere;
        try (KmsClient west = LambdaWebRevisionKeyFixture.kms(account, Region.US_WEST_2)) {
            elsewhere = west.createKey().keyMetadata().arn();
        }
        String missing = disabled.substring(0, disabled.lastIndexOf('/') + 1) + "00000000-0000-0000-0000-000000000000";
        try (KmsClient kms = LambdaWebRevisionKeyFixture.kms(account, Region.US_EAST_1)) {
            kms.disableKey(disable -> disable.keyId(disabled));
            kms.scheduleKeyDeletion(schedule -> schedule.keyId(pending).pendingWindowInDays(7));
            String asymmetric = kms.createKey(create -> create.keyUsage(KeyUsageType.ENCRYPT_DECRYPT)
                    .keySpec(KeySpec.RSA_2048)).keyMetadata().arn();
            allow(statement("Allow", "kms:*", "*"));
            for (String key : List.of(disabled, pending, missing, asymmetric, elsewhere)) {
                send(request, key).statusCode(400).header("X-Amzn-Errortype", "ValidationException");
            }
            assertNothingKept();
            allow();
            assertRefused(send(request, disabled), "is not authorized to perform: " + NEEDED.getFirst());

            kms.enableKey(enable -> enable.keyId(disabled));
        }
        allow(statement("Allow", NEEDED, disabled));
        assertCreated(request, disabled);
    }

    // Catches: a permission on a key asked for where the request names none.
    @Test
    void aRevisionWithoutAKeyNeedsNoPermissionOnOne() {
        allow();
        createFunction(caller, next, null).statusCode(202);
        createRevision(caller, null).statusCode(202);
    }

    // Catches: a revision's variables given to a caller who may not decrypt them, a read refused as a whole for that,
    // or kms:Decrypt asked for where the revision has no key.
    @Test
    void theVariablesOfARevisionAreForThoseWhoMayDecryptWithItsKey() {
        String key = LambdaWebRevisionKeyFixture.createKey(account, lambdaDecrypts("aws:SourceAccount", account));
        String keyed = createWithVariables(key);
        allow();
        assertVariables(keyed, null);
        read(keyed).body("kmsKeyArn", equalTo(key)).body("serviceConfig.executionRoleArn", equalTo(role));
        allow(onlyWith(List.of("kms:Decrypt"), revisionsOf("other")));
        assertVariables(keyed, null);
        allow(statement("Allow", "kms:Decrypt", key), unless("kms:ViaService", "lambda.us-west-2.amazonaws.com"));
        assertVariables(keyed, null);
        allow(onlyWith(List.of("kms:Decrypt"), revisionsOf(standing)),
                unless("kms:ViaService", "lambda.us-east-1.amazonaws.com"));
        assertVariables(keyed, "dev");

        allow();
        assertVariables(createWithVariables(null), "dev");
    }

    private String createWithVariables(String key) {
        return given().header("Authorization", auth(account, "lambda")).contentType("application/json")
                .body(revision(key).replace("\"serviceConfig\": {",
                        "\"serviceConfig\": {\"environmentVariables\": {\"STAGE\": \"dev\"}, "))
                .post(BASE + "/" + standing + "/revisions").then().statusCode(202)
                .body("serviceConfig.environmentVariables.STAGE", equalTo("dev")).extract().path("revisionId");
    }

    private void assertVariables(String revision, String stage) {
        read(revision).body("serviceConfig.environmentVariables", stage == null ? nullValue()
                : equalTo(Map.of("STAGE", stage)));
    }

    private ValidatableResponse read(String revision) {
        return given().header("Authorization", auth(caller, "lambda"))
                .get(BASE + "/" + standing + "/revisions/" + revision).then().statusCode(200);
    }

    private void assertRefused(ValidatableResponse response, String reason) {
        response.statusCode(403).header("X-Amzn-Errortype", "AccessDeniedException")
                .body("Message", containsString(reason));
        assertNothingKept();
    }

    private void assertNothingKept() {
        given().header("Authorization", auth(account, "lambda")).get(BASE + "/" + next).then().statusCode(404);
        given().header("Authorization", auth(account, "lambda")).contentType("application/json").body("{}")
                .post(BASE + "/" + standing + "/list-revisions").then().statusCode(200).body("revisions", hasSize(1));
    }

    private void assertCreated(Request request, String key) {
        // CreateWebFunction answers a summary of the revision, without its key.
        String revision = send(request, key).statusCode(202).extract()
                .path(request == Request.FUNCTION ? "revision.revisionId" : "revisionId");
        given().header("Authorization", auth(account, "lambda"))
                .get(BASE + "/" + functionOf(request) + "/revisions/" + revision).then().statusCode(200)
                .body("kmsKeyArn", equalTo(key));
    }

    private ValidatableResponse send(Request request, String key) {
        return request == Request.FUNCTION ? createFunction(caller, next, key) : createRevision(caller, key);
    }

    private String functionOf(Request request) {
        return request == Request.FUNCTION ? next : standing;
    }

    private String revisionsOf(String function) {
        return "arn:aws:lambda:us-east-1:" + account + ":web-function/" + function + "/revision/*";
    }

    private ValidatableResponse createFunction(String accessKeyId, String name, String key) {
        return given().header("Authorization", auth(accessKeyId, "lambda")).contentType("application/json").body("""
                {"functionName": "%s", "revisionConfig": %s, "endpointConfig": {"endpointName": "live",
                 "endpointType": "HomeRegion", "authType": "ApplicationManaged"}}""".formatted(name, revision(key)))
                .put(BASE).then();
    }

    private ValidatableResponse createRevision(String accessKeyId, String key) {
        return given().header("Authorization", auth(accessKeyId, "lambda")).contentType("application/json")
                .body(revision(key)).post(BASE + "/" + standing + "/revisions").then();
    }

    private String revision(String key) {
        return """
                {"buildConfig": {"codeConfig": {"s3Object": {"bucket": "%s", "key": "%s"}},
                                 "runtimeConfig": {"runtime": "nodejs24.x"}},
                 "serviceConfig": {"executionRoleArn": "%s"}%s}""".formatted(bucket, LambdaWebRevisionKeyFixture.CODE,
                role, key == null ? "" : ", \"kmsKeyArn\": \"" + key + "\"");
    }

    private static String unless(String conditionKey, String value) {
        return """
                {"Effect":"Deny","Action":"kms:*","Resource":"*","Condition":{"StringNotEquals":{"%s":"%s"}}}"""
                .formatted(conditionKey, value);
    }

    /** Allows {@code actions} for a request whose encryption context holds a revision ARN like {@code revisions}. */
    private static String onlyWith(List<String> actions, String revisions) {
        String allowed = statement("Allow", actions, "*");
        return allowed.substring(0, allowed.lastIndexOf('}')) + """
                ,"Condition":{"StringLike":{"%s":"%s"}}}""".formatted(CONTEXT, revisions);
    }

    /** Gives the calling user Lambda's own permissions and {@code statements}, replacing what it had. */
    private void allow(String... statements) {
        String own = statement("Allow", List.of("lambda:*", "iam:PassRole"), "*");
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(account, "iam"), user, "web",
                policyOf(statements.length == 0 ? own : own + "," + String.join(",", statements)));
    }
}
