package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.attribute;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.deniedPattern;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.queueArn;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.trust;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Who has to be allowed the customer managed key of a schedule, as the guide gives it: Scheduler describes the key and
 * generates a data key as the caller of CreateSchedule and UpdateSchedule, decrypts as the caller of GetSchedule, and
 * decrypts as the execution role for a delivery, each with the schedule's ARN as its encryption context
 * (https://docs.aws.amazon.com/scheduler/latest/UserGuide/encryption-rest.html).
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SchedulerKeyIamIntegrationTest extends SchedulerExecutionRoleTestSupport {

    private static final String SCHEDULES = statement("Allow", List.of("scheduler:*", "iam:PassRole"), "*");
    private static final String CONTEXT = "kms:EncryptionContext:aws:scheduler:schedule:arn";
    private static final String INPUT = "{\"secret\":\"payload\"}";

    @TestHTTPResource("/")
    URI baseUri;

    private KmsClient kms;
    private String key;
    private String role;

    @BeforeEach
    void createKeyAndRole() {
        kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1);
        key = createKey();
        role = SchedulerTestHarness.createRole(iam, cleanup, uniqueName("scheduler-key"), trust(SCHEDULER, null),
                SEND_MESSAGE);
    }

    @AfterEach
    void closeKms() {
        kms.close();
    }

    // Catches: a schedule that keeps its payload under a key its creator has no permission on.
    @Test
    void aScheduleUnderAKeyIsCreatedByACallerWhoMayDescribeItAndGenerateDataKeysWithIt() {
        String name = uniqueName("keyed");
        for (String caller : List.of(caller(SCHEDULES), caller(SCHEDULES, on(key, "kms:DescribeKey", Map.of())),
                caller(SCHEDULES, on(key, "kms:GenerateDataKey", Map.of())))) {
            refused(send("POST", caller, name, schedule(key, "rate(1 hour)")), key);
            assertEquals(404, stored(name).statusCode());
        }

        String creator = caller(SCHEDULES, on(key, "kms:DescribeKey", Map.of()),
                on(key, "kms:GenerateDataKey", Map.of()));
        send("POST", creator, name, schedule(key, "rate(1 hour)")).statusCode(200);
        assertEquals(key, stored(name).jsonPath().getString("KmsKeyArn"));

        refused(send("GET", creator, name, null), key);
        send("GET", caller(SCHEDULES, on(key, "kms:Decrypt", Map.of())), name, null).statusCode(200)
                .body("Target.Input", equalTo(INPUT)).body("KmsKeyArn", equalTo(key));
    }

    // Catches: a permission limited to one schedule's encryption context, or to Scheduler, that is not read as such.
    @Test
    void aPermissionOnTheKeyIsReadWithTheSchedulesArnAndTheService() {
        String group = uniqueName("team");
        given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "scheduler"))
                .contentType("application/json").body("{}").post("/schedule-groups/" + group).then().statusCode(200);
        cleanup.register(() -> given().port(baseUri.getPort()).header("Authorization", auth(ACCOUNT, "scheduler"))
                .delete("/schedule-groups/" + group));
        String name = uniqueName("keyed");
        String arn = "arn:aws:scheduler:" + REGION + ":" + ACCOUNT + ":schedule/" + group + "/" + name;
        Map<String, String> forIt = Map.of(CONTEXT, arn, "kms:ViaService", "scheduler." + REGION + ".amazonaws.com");
        String describe = on(key, "kms:DescribeKey", Map.of("kms:ViaService", forIt.get("kms:ViaService")));
        ObjectNode inGroup = schedule(key, "rate(1 hour)").put("GroupName", group);

        refused(send("POST", caller(SCHEDULES, describe, on(key, "kms:GenerateDataKey",
                Map.of(CONTEXT, arn.replace(group, "default")))), name, inGroup), key);
        String creator = caller(SCHEDULES, describe, on(key, "kms:GenerateDataKey", forIt),
                on(key, "kms:Decrypt", forIt));
        refused(send("POST", creator, name + "-other", inGroup), key);

        send("POST", creator, name, inGroup).statusCode(200).body("ScheduleArn", equalTo(arn));
        send("GET", creator, name + "?groupName=" + group, null).statusCode(200).body("KmsKeyArn", equalTo(key));
        send("DELETE", creator, name + "?groupName=" + group, null).statusCode(200);
    }

    // Catches: an update that moves a schedule under a key its caller has no permission on, or that keeps the one it
    // has without a check of whoever updates it.
    @Test
    void aRefusedUpdateLeavesTheScheduleAsItWas() {
        String name = uniqueName("keyed");
        String other = createKey();
        send("POST", ACCOUNT, name, schedule(key, "rate(1 hour)")).statusCode(200);
        JsonPath before = stored(name).jsonPath();
        String updater = caller(SCHEDULES, on(key, "kms:DescribeKey", Map.of()),
                on(key, "kms:GenerateDataKey", Map.of()));

        refused(send("PUT", updater, name, schedule(other, "rate(2 hours)")), other);
        refused(send("PUT", caller(SCHEDULES), name, schedule(key, "rate(2 hours)")), key);
        assertEquals(before.getMap(""), stored(name).jsonPath().getMap(""));

        send("PUT", updater, name, schedule(key, "rate(2 hours)")).statusCode(200);
        assertEquals("rate(2 hours)", stored(name).jsonPath().getString("ScheduleExpression"));

        // An update without a key takes the schedule's away, which is asked of nobody.
        send("PUT", caller(SCHEDULES), name, schedule(null, "rate(2 hours)")).statusCode(200);
        assertNull(stored(name).jsonPath().getString("KmsKeyArn"));
        send("GET", caller(SCHEDULES), name, null).statusCode(200).body("Target.Input", equalTo(INPUT));
    }

    // Catches: a permission read against the alias a schedule names, not against the key the alias stands for.
    @Test
    void aKeyNamedByItsAliasIsCheckedAsTheKeyItStandsFor() {
        String alias = "alias/" + uniqueName("schedules");
        kms.createAlias(request -> request.aliasName(alias).targetKeyId(key));
        String aliasArn = key.substring(0, key.lastIndexOf(":key/") + 1) + alias;
        String name = uniqueName("keyed");
        refused(send("POST", caller(SCHEDULES, on(aliasArn, "kms:*", Map.of())), name,
                schedule(aliasArn, "rate(1 hour)")), aliasArn);

        String creator = caller(SCHEDULES, on(key, "kms:DescribeKey", Map.of()),
                on(key, "kms:GenerateDataKey", Map.of()), on(key, "kms:Decrypt", Map.of()));
        send("POST", creator, name, schedule(aliasArn, "rate(1 hour)")).statusCode(200);
        send("GET", creator, name, null).statusCode(200).body("Target.Input", equalTo(INPUT))
                .body("KmsKeyArn", equalTo(aliasArn));
        refused(send("GET", caller(SCHEDULES, on(aliasArn, "kms:*", Map.of())), name, null), aliasArn);
    }

    @Test
    void aKeyThatDoesNotExistIsRefusedAsOneTheCallerMayNotUse() {
        String missing = key.substring(0, key.lastIndexOf('/') + 1) + "11111111-2222-3333-4444-555555555555";
        refused(send("POST", caller(SCHEDULES, on("*", "kms:*", Map.of())), uniqueName("keyed"),
                schedule(missing, "rate(1 hour)")), missing);
    }

    // Catches: a payload under a key delivered though the execution role may not decrypt it, or put into the
    // dead-letter queue in the clear then.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "none     | false",
            "another  | false",
            "matching | true",
            "any      | true"})
    void aDeliveryIsMadeOnceTheExecutionRoleMayDecrypt(String permission, boolean delivered) {
        String name = uniqueName("keyed");
        String arn = "arn:aws:scheduler:" + REGION + ":" + ACCOUNT + ":schedule/default/" + name;
        String target = uniqueName("target");
        String targetUrl = harness.createQueue(target);
        String deadLetters = uniqueName("dead-letters");
        String deadLetterUrl = harness.createQueue(deadLetters);
        String roleName = uniqueName("scheduler-key");
        String decrypt = switch (permission) {
            case "none" -> "";
            case "another" -> "," + on(key, "kms:Decrypt", Map.of(CONTEXT, arn + "-other"));
            case "matching" -> "," + on(key, "kms:Decrypt", Map.of(CONTEXT, arn));
            default -> "," + on(key, "kms:Decrypt", Map.of());
        };
        role = SchedulerTestHarness.createRole(iam, cleanup, roleName, trust(SCHEDULER, null), SEND_MESSAGE + decrypt);
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        ObjectNode request = schedule(key, SchedulerTestHarness.atExpression(fireAt));
        ((ObjectNode) request.get("Target")).put("Arn", queueArn(target))
                .putObject("DeadLetterConfig").put("Arn", queueArn(deadLetters));
        send("POST", ACCOUNT, name, request).statusCode(200);

        RequestScopes.callAs(ACCOUNT, REGION, () -> harness.dispatcherFor(name)).tick(fireAt.plusSeconds(5));

        List<Message> sent = sqsService.receiveMessage(targetUrl, 10, 30, 0, REGION);
        if (delivered) {
            assertEquals(List.of(INPUT), sent.stream().map(Message::getBody).toList());
            assertTrue(sqsService.receiveMessage(deadLetterUrl, 10, 30, 0, REGION).isEmpty());
            return;
        }
        assertTrue(sent.isEmpty());
        Message deadLetter = harness.deadLetter(deadLetterUrl);
        assertEquals("{}", deadLetter.getBody());
        assertEquals("AccessDeniedException", attribute(deadLetter, "ERROR_CODE"));
        assertThat(attribute(deadLetter, "ERROR_MESSAGE"), matchesPattern(deniedPattern(roleName, "kms:Decrypt", key)));
        assertEquals("true", attribute(deadLetter, "IS_PAYLOAD_TRUNCATED"));
        assertEquals("false", attribute(deadLetter, "CONTAINS_INVALID_PAYLOAD"));
    }

    private String createKey() {
        String arn = kms.createKey().keyMetadata().arn();
        // Closed by then: the client of the cleanup is the root's own.
        cleanup.register(() -> {
            try (KmsClient root = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1, baseUri)) {
                root.scheduleKeyDeletion(request -> request.keyId(arn).pendingWindowInDays(7));
            }
        });
        return arn;
    }

    /** The access key of a user who may do what the statements say. */
    private String caller(String... statements) {
        String user = uniqueName("scheduler-key");
        String accessKey = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "run",
                policyOf(String.join(",", statements)));
        return accessKey;
    }

    private static String on(String resource, String action, Map<String, String> equal) {
        ObjectNode statement = JsonNodeFactory.instance.objectNode().put("Effect", "Allow").put("Action", action)
                .put("Resource", resource);
        if (!equal.isEmpty()) {
            ObjectNode values = statement.putObject("Condition").putObject("StringEquals");
            equal.forEach(values::put);
        }
        return statement.toString();
    }

    private ObjectNode schedule(String keyArn, String expression) {
        ObjectNode request = JsonNodeFactory.instance.objectNode().put("ScheduleExpression", expression)
                .put("State", "ENABLED");
        request.putObject("FlexibleTimeWindow").put("Mode", "OFF");
        request.putObject("Target").put("Arn", queueArn("nowhere")).put("RoleArn", role).put("Input", INPUT);
        // The application's own dispatcher keeps ticking: nothing here is due before the test's own does it.
        request.put("StartDate", Instant.now().plus(1, ChronoUnit.HOURS).getEpochSecond());
        if (keyArn != null) {
            request.put("KmsKeyArn", keyArn);
        }
        return request;
    }

    private ValidatableResponse send(String method, String accessKey, String path, ObjectNode body) {
        if ("POST".equals(method) && !path.contains("?") && !body.has("GroupName")) {
            harness.trackSchedule(path);
        }
        return request(method, accessKey, path, body).then();
    }

    /** The schedule as the account's root reads it. */
    private Response stored(String name) {
        return request("GET", ACCOUNT, name, null);
    }

    private Response request(String method, String accessKey, String path, ObjectNode body) {
        return (body == null ? given() : given().body(body.toString())).port(baseUri.getPort())
                .header("Authorization", auth(accessKey, "scheduler")).contentType("application/json")
                .request(method, "/schedules/" + path);
    }

    private static void refused(ValidatableResponse answer, String keyArn) {
        answer.statusCode(400).body("Message", equalTo("Unable to access the KMS key " + keyArn + ". Check that the "
                + "key exists, and that the IAM principal you use to call EventBridge Scheduler has permission to "
                + "access the key, then try again."));
    }
}
