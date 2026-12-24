package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudwatchlogs.CloudWatchLogsClient;
import software.amazon.awssdk.services.cloudwatchlogs.model.CloudWatchLogsException;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.Map;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Who may give a log anomaly detector its KMS key, and what the key's policy has to allow CloudWatch Logs. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationLogsAnomalyDetectorIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String CREATE = "logs:CreateLogAnomalyDetector";
    private static final String[] KEY = {"kms:Encrypt", "kms:Decrypt", "kms:GenerateDataKey", "kms:DescribeKey"};

    private CloudWatchLogsClient logs;
    private KmsClient kms;

    @BeforeEach
    void clients() {
        logs = AwsTestClients.create(CloudWatchLogsClient.builder(), account, Region.US_EAST_1);
        kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
        logs.createLogGroup(request -> request.logGroupName("one"));
        logs.createLogGroup(request -> request.logGroupName("two"));
    }

    @Test
    void aStacksDetectorNeedsItsKeyForTheCallerAndForCloudWatchLogs() {
        String key = kms.createKey(request -> request.policy(keyPolicy(""))).keyMetadata().arn();
        String template = detector("one", key);
        assertCreateRefused(caller(STACKS_ONLY, allow(KEY)), template, CREATE, logGroup("one"));
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow(CREATE)), template, KEY[0], key);
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow(CREATE), allow(KEY[0], KEY[1], KEY[2])), template, KEY[3], key);
        deleteStack(root);
        Map<String, String> creates = caller(STACKS_ONLY, allow(CREATE), allow(KEY));
        assertCreateRefused(creates, template, KEY[0], key);
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("logs.amazonaws.com"));
        deleteStack(root);

        kms.putKeyPolicy(request -> request.keyId(key).policy(keyPolicy(forCloudWatchLogs("anomaly-detector:*"))));
        deploy("CreateStack", creates, template, "CREATE_COMPLETE");
        assertEquals(key, logs.listLogAnomalyDetectors(request -> { }).anomalyDetectors().getFirst().kmsKeyId());

        String moved = detector("two", key);
        deploy("UpdateStack", caller(STACKS_ONLY, allow("logs:UpdateLogAnomalyDetector")), moved,
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(CREATE));
        deploy("UpdateStack", caller(STACKS_ONLY, allow("logs:UpdateLogAnomalyDetector", CREATE)), moved,
                "UPDATE_COMPLETE");
        deleteStack(caller(STACKS_ONLY, allow("logs:DeleteLogAnomalyDetector")));
    }

    @Test
    void theApiAsksForTheSame() {
        String key = kms.createKey(request -> request.policy(keyPolicy(forCloudWatchLogs("log-group:*"))))
                .keyMetadata().arn();
        assertRefused(KEY[0], () -> create(caller(allow(CREATE)), key));
        CloudWatchLogsException service = assertRefused(KEY[0], () -> create(caller(allow(CREATE), allow(KEY)), key));
        assertThat(service.getMessage(), containsString("logs.amazonaws.com"));
        kms.putKeyPolicy(request -> request.keyId(key).policy(keyPolicy(forCloudWatchLogs("anomaly-detector:*"))));
        assertRefused("logs:TagResource", () -> create(caller(allow(CREATE), allow(KEY)), key, "stage", "prod"));
        String arn = create(root, key, "stage", "prod");

        String notInProduction = "{\"Effect\":\"Deny\",\"Action\":\"logs:*\",\"Resource\":\"*\",\"Condition\":"
                + "{\"StringEquals\":{\"aws:ResourceTag/stage\":\"prod\"}}}";
        try (CloudWatchLogsClient limited = logs(caller(allow("logs:*"), notInProduction))) {
            assertRefused("logs:DeleteLogAnomalyDetector", () -> limited.deleteLogAnomalyDetector(request ->
                    request.anomalyDetectorArn(arn)));
            assertRefused("logs:UntagResource", () -> limited.untagResource(request -> request.resourceArn(arn)
                    .tagKeys("stage")));
        }
        logs.untagResource(request -> request.resourceArn(arn).tagKeys("stage"));
        try (CloudWatchLogsClient limited = logs(caller(allow("logs:*"), notInProduction))) {
            limited.deleteLogAnomalyDetector(request -> request.anomalyDetectorArn(arn));
        }
    }

    @Test
    void aListIsCheckedOnEveryDetector() {
        String detectors = "arn:aws:logs:us-east-1:" + account + ":anomaly-detector:*";
        String lists = "\"Action\":[\"logs:ListLogAnomalyDetectors\",\"logs:ListAnomalies\"],\"Resource\":\""
                + detectors + "\"}";
        try (CloudWatchLogsClient denied = logs(caller(allow("logs:*"), "{\"Effect\":\"Deny\"," + lists))) {
            assertRefused("logs:ListLogAnomalyDetectors", () -> denied.listLogAnomalyDetectors(request -> { }));
            assertRefused("logs:ListLogAnomalyDetectors", () -> denied.listLogAnomalyDetectors(request ->
                    request.filterLogGroupArn(logGroup("one"))));
            assertRefused("logs:ListAnomalies", () -> denied.listAnomalies(request -> { }));
        }
        try (CloudWatchLogsClient allowed = logs(caller("{\"Effect\":\"Allow\"," + lists))) {
            allowed.listLogAnomalyDetectors(request -> request.filterLogGroupArn(logGroup("one")));
            allowed.listAnomalies(request -> { });
        }
    }

    private String create(Map<String, String> caller, String key, String... tag) {
        try (CloudWatchLogsClient client = logs(caller)) {
            return client.createLogAnomalyDetector(request -> request.logGroupArnList(logGroup("one")).kmsKeyId(key)
                    .tags(tag.length == 0 ? null : Map.of(tag[0], tag[1]))).anomalyDetectorArn();
        }
    }

    private static CloudWatchLogsException assertRefused(String action, Runnable call) {
        CloudWatchLogsException refused = assertThrows(CloudWatchLogsException.class, call::run);
        assertEquals("AccessDeniedException", refused.awsErrorDetails().errorCode());
        assertThat(refused.getMessage(), containsString("is not authorized to perform: " + action));
        return refused;
    }

    private static CloudWatchLogsClient logs(Map<String, String> caller) {
        String signed = caller.get("Authorization");
        String key = signed.substring(signed.indexOf("Credential=") + "Credential=".length(), signed.indexOf('/'));
        return AwsTestClients.create(CloudWatchLogsClient.builder(), key, Region.US_EAST_1);
    }

    private String logGroup(String name) {
        return "arn:aws:logs:us-east-1:" + account + ":log-group:" + name;
    }

    private String detector(String group, String key) {
        return resource("AWS::Logs::LogAnomalyDetector",
                "\"LogGroupArnList\": [\"" + logGroup(group) + "\"], \"KmsKeyId\": \"" + key + "\"");
    }

    private String keyPolicy(String more) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::"
                + account + ":root\"},\"Action\":\"kms:*\",\"Resource\":\"*\"}" + more + "]}";
    }

    /** The statements the guide gives the key of an anomaly detector. */
    private String forCloudWatchLogs(String resource) {
        String arn = "arn:aws:logs:us-east-1:" + account + ":" + resource;
        String allow = ",{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"logs.us-east-1.amazonaws.com\"},"
                + "\"Resource\":\"*\",\"Action\":";
        String source = "\"Condition\":{\"StringEquals\":{\"aws:SourceAccount\":\"" + account + "\"}";
        return allow + "[\"kms:Encrypt\",\"kms:Decrypt\",\"kms:GenerateDataKey*\"]," + source
                + ",\"StringLike\":{\"kms:EncryptionContext:aws:logs:arn\":\"" + arn
                + "\"},\"ArnLike\":{\"aws:SourceArn\":\"" + arn + "\"}}}"
                + allow + "\"kms:DescribeKey\"," + source + "}}";
    }
}
