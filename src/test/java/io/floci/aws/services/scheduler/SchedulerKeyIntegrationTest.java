package io.floci.aws.services.scheduler;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.kms.KmsClient;
import software.amazon.awssdk.services.kms.model.KeySpec;
import software.amazon.awssdk.services.kms.model.KeyUsageType;

import java.time.Instant;
import java.time.temporal.ChronoUnit;

import static io.floci.aws.services.scheduler.SchedulerTestHarness.REGION;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.ROLE_ARN;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.attribute;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.queueArn;
import static io.floci.aws.services.scheduler.SchedulerTestHarness.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.startsWith;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The customer managed key of a schedule has to be one AWS KMS encrypts with, whoever asks, IAM enforcement or not. */
@QuarkusTest
class SchedulerKeyIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String INPUT = "{\"secret\":\"payload\"}";

    @Inject
    ScheduleInvoker scheduleInvoker;

    @Inject
    SchedulerService schedulerService;

    @Inject
    SqsService sqsService;

    @Inject
    EmulatorConfig config;

    private SchedulerTestHarness harness;
    private KmsClient kms;

    @BeforeEach
    void open() {
        harness = new SchedulerTestHarness(schedulerService, scheduleInvoker, sqsService, config);
        kms = AwsTestClients.create(KmsClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        harness.cleanUp();
        kms.close();
    }

    // Catches: a schedule stored under a key that could encrypt nothing.
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "disabled       | The KMS key %s that you provided is disabled.",
            "RSA            | The KMS key %s you provided is an asymmetric key. EventBridge Scheduler requires "
                    + "symmetric keys to encrypt and decrypt your data at rest.",
            "HMAC           | The KMS key %s you provided is an asymmetric key. EventBridge Scheduler requires "
                    + "symmetric keys to encrypt and decrypt your data at rest.",
            "deleted        | Unable to access the KMS key %s. Check that the key exists, and that the IAM principal "
                    + "you use to call EventBridge Scheduler has permission to access the key, then try again.",
            "missing        | Unable to access the KMS key %s. Check that the key exists, and that the IAM principal "
                    + "you use to call EventBridge Scheduler has permission to access the key, then try again.",
            "another Region | Unable to access the KMS key %s. Check that the key exists, and that the IAM principal "
                    + "you use to call EventBridge Scheduler has permission to access the key, then try again."})
    void aKeyThatEncryptsNothingIsRefused(String kind, String message) {
        String name = uniqueName("keyed");
        String usable = kms.createKey().keyMetadata().arn();
        String key = switch (kind) {
            case "RSA" -> kms.createKey(request -> request.keySpec(KeySpec.RSA_2048)
                    .keyUsage(KeyUsageType.ENCRYPT_DECRYPT)).keyMetadata().arn();
            case "HMAC" -> kms.createKey(request -> request.keySpec(KeySpec.HMAC_256)
                    .keyUsage(KeyUsageType.GENERATE_VERIFY_MAC)).keyMetadata().arn();
            case "missing" -> usable.substring(0, usable.lastIndexOf('/') + 1)
                    + "11111111-2222-3333-4444-555555555555";
            case "another Region" -> keyOf(Region.EU_WEST_1);
            default -> kms.createKey().keyMetadata().arn();
        };
        if ("disabled".equals(kind)) {
            kms.disableKey(request -> request.keyId(key));
        } else if ("deleted".equals(kind)) {
            kms.scheduleKeyDeletion(request -> request.keyId(key).pendingWindowInDays(7));
        }

        put("POST", name, key, "rate(1 hour)", null).statusCode(400)
                .header("x-amzn-ErrorType", startsWith("ValidationException:"))
                .body("Message", equalTo(message.formatted(key)));
        get(name).statusCode(404);

        put("POST", name, usable, "rate(1 hour)", null).statusCode(200);
        put("PUT", name, key, "rate(2 hours)", null).statusCode(400).body("Message", equalTo(message.formatted(key)));
        get(name).statusCode(200).body("KmsKeyArn", equalTo(usable)).body("ScheduleExpression", equalTo("rate(1 hour)"));
    }

    // Catches: a payload read or delivered though the key that has to decrypt it is disabled.
    @Test
    void aScheduleWhoseKeyIsDisabledIsNeitherReadNorDelivered() {
        String key = kms.createKey().keyMetadata().arn();
        String target = uniqueName("target");
        String targetUrl = harness.createQueue(target);
        String deadLetters = uniqueName("dead-letters");
        String deadLetterUrl = harness.createQueue(deadLetters);
        String name = uniqueName("keyed");
        Instant fireAt = Instant.now().plus(1, ChronoUnit.DAYS).truncatedTo(ChronoUnit.SECONDS);
        String targetMembers = "\"Arn\":\"" + queueArn(target) + "\",\"DeadLetterConfig\":{\"Arn\":\""
                + queueArn(deadLetters) + "\"}";
        put("POST", name, key, SchedulerTestHarness.atExpression(fireAt), targetMembers).statusCode(200);
        get(name).statusCode(200).body("Target.Input", equalTo(INPUT));

        kms.disableKey(request -> request.keyId(key));
        get(name).statusCode(400).body("Message",
                equalTo("The KMS key " + key + " that you provided is disabled."));
        harness.dispatcherFor(name).tick(fireAt.plusSeconds(5));

        assertTrue(sqsService.receiveMessage(targetUrl, 10, 30, 0, REGION).isEmpty());
        Message deadLetter = harness.deadLetter(deadLetterUrl);
        assertEquals("{}", deadLetter.getBody());
        assertEquals("DisabledException", attribute(deadLetter, "ERROR_CODE"));
        assertEquals("true", attribute(deadLetter, "IS_PAYLOAD_TRUNCATED"));

        kms.enableKey(request -> request.keyId(key));
        get(name).statusCode(200).body("Target.Input", equalTo(INPUT));
    }

    private static String keyOf(Region region) {
        try (KmsClient there = AwsTestClients.create(KmsClient.builder(), ACCOUNT, region)) {
            return there.createKey().keyMetadata().arn();
        }
    }

    private ValidatableResponse put(String method, String name, String key, String expression, String target) {
        harness.trackSchedule(name);
        String members = target == null ? "\"Arn\":\"" + queueArn("nowhere") + "\"" : target;
        return given().contentType("application/json").body("""
                {"ScheduleExpression": "%s", "FlexibleTimeWindow": {"Mode": "OFF"}, "KmsKeyArn": "%s",
                 "StartDate": %d, "Target": {%s, "RoleArn": "%s", "Input": "%s"}}
                """.formatted(expression, key, Instant.now().plus(1, ChronoUnit.HOURS).getEpochSecond(), members,
                        ROLE_ARN, INPUT.replace("\"", "\\\"")))
                .request(method, "/schedules/" + name).then();
    }

    private static ValidatableResponse get(String name) {
        return given().get("/schedules/" + name).then();
    }
}
