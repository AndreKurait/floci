package io.floci.aws.services.iot;

import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsService;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Under IAM enforcement each action of a topic rule calls its service as the role it names, which has to trust AWS IoT
 * for the rule and to be allowed the request the action sends. An action that is refused fails, so the rule's error
 * action, whose role is another, receives it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IotTopicRuleRoleIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String MESSAGE = "{\"id\":\"one\"}";
    private static final String OWN = REGION + ":" + ACCOUNT + ":";

    /**
     * An action, its parameters beside the role, what the role needs and on what, and what its service answers a role
     * that may: nothing where the test makes the target, else that there is none.
     */
    enum Action {
        REPUBLISH("republish", "'topic':'%s'", "iot:Publish", "arn:aws:iot:" + OWN + "topic/%s", ""),
        SQS("sqs", "'queueUrl':'http://localhost:4566/000000000000/%s'", "sqs:SendMessage", "arn:aws:sqs:" + OWN + "%s",
                ""),
        SNS("sns", "'targetArn':'arn:aws:sns:us-east-1:000000000000:%s'", "sns:Publish", "arn:aws:sns:" + OWN + "%s",
                ""),
        S3("s3", "'bucketName':'%s','key':'reading'", "s3:PutObject", "arn:aws:s3:::%s/reading", ""),
        KINESIS("kinesis", "'streamName':'%s'", "kinesis:PutRecord", "arn:aws:kinesis:" + OWN + "stream/%s", ""),
        LOGS("cloudwatchLogs", "'logGroupName':'%s'", "logs:*", "arn:aws:logs:" + OWN + "log-group:%s:log-stream:*",
                ""),
        DYNAMODB("dynamoDBv2", "'putItem':{'tableName':'%s'}", "dynamodb:PutItem",
                "arn:aws:dynamodb:" + OWN + "table/%s", "not found"),
        FIREHOSE("firehose", "'deliveryStreamName':'%s'", "firehose:PutRecord",
                "arn:aws:firehose:" + OWN + "deliverystream/%s", "not found"),
        FIREHOSE_BATCH("firehose", "'deliveryStreamName':'%s','batchMode':true", "firehose:PutRecordBatch",
                "arn:aws:firehose:" + OWN + "deliverystream/%s", "not found");

        private final String type;
        private final String parameters;
        private final String permission;
        private final String resource;
        private final String answer;

        Action(String type, String parameters, String permission, String resource, String answer) {
            this.type = type;
            this.parameters = parameters.replace('\'', '"');
            this.permission = permission;
            this.resource = resource;
            this.answer = answer;
        }
    }

    @Inject
    IotService iot;

    @Inject
    IotPublishEventRecorder published;

    @Inject
    IamService iam;

    @Inject
    SqsService sqs;

    @Inject
    SnsService sns;

    @Inject
    S3Service s3;

    @Inject
    KmsService kms;

    @Inject
    KinesisService kinesis;

    @Inject
    CloudWatchLogsService logs;

    @Inject
    ObjectMapper mapper;

    private final String target = "iot-role-" + System.nanoTime();
    private final String rule = target.replace('-', '_');
    private final String errorRole = target + "-errors";
    private final String topic = "devices/" + target;
    private final String errorTopic = "errors/" + target;

    @BeforeEach
    void setUp() {
        sqs.createQueue(target, Map.of(), REGION);
        sns.createTopic(target, null, null, REGION);
        s3.createBucket(target, REGION);
        kinesis.createStream(target, 1, REGION);
        logs.createLogGroup(target, null, null, REGION);
        createRole(target, rule);
        createRole(errorRole, rule);
        allow(errorRole, "iot:Publish", "arn:aws:iot:" + OWN + "topic/" + errorTopic);
    }

    @AfterEach
    void cleanUp() {
        iot.deleteTopicRule(rule, REGION);
        sqs.deleteQueue("http://localhost:4566/000000000000/" + target, REGION);
        sns.deleteTopic("arn:aws:sns:" + OWN + target, REGION);
        s3.listObjects(target, "", null, 10).forEach(object -> s3.deleteObject(target, object.getKey()));
        s3.deleteBucket(target);
        kinesis.deleteStream(target, REGION);
        logs.deleteLogGroup(target, REGION);
        for (String role : List.of(target, errorRole)) {
            iam.deleteRolePolicy(role, "Calls");
            iam.deleteRole(role);
        }
    }

    @ParameterizedTest
    @EnumSource(Action.class)
    void anActionIsMadeOnlyByARoleAllowedTheRequestItSends(Action action) {
        createRule(action.type, action.parameters.formatted(target) + "," + namedRole());
        allow(target, action.permission, action.resource.formatted("another"));

        // Batch mode sends one record per element of an array.
        String message = action == Action.FIREHOSE_BATCH ? "[{\"id\":\"one\"}]" : MESSAGE;
        assertTrue(failureOf(message).contains("is not authorized to perform: "), action.name());

        allow(target, action.permission, action.resource.formatted(target));
        String failure = failureOf(message);

        assertTrue(action.answer.isEmpty() ? failure.isEmpty() : failure.contains(action.answer), failure);
    }

    @Test
    void aRoleThatTrustsAwsIotForAnotherRuleMakesNoCall() {
        createRule("sns", "\"targetArn\":\"arn:aws:sns:" + OWN + target + "\"," + namedRole());
        iam.updateAssumeRolePolicy(target, trust("another_rule"));
        allow(target, "sns:Publish", "*");

        assertTrue(failureOf(MESSAGE).contains("does not trust iot.amazonaws.com"));
    }

    @Test
    void anActionThatNamesNoRoleIsRefused() {
        createRule("s3", "\"bucketName\":\"" + target + "\",\"key\":\"reading\"");

        assertTrue(failureOf(MESSAGE).contains("is not a valid ARN"));
        assertEquals(0, s3.listObjects(target, "", null, 10).size());
    }

    /** S3 asks AWS KMS for the bucket's key as who writes the object, which is the action's role. */
    @Test
    void anObjectIsWrittenToABucketWithAKeyOnlyByARoleThatMayUseTheKey() {
        s3.putBucketEncryption(target, """
                <ServerSideEncryptionConfiguration><Rule><ApplyServerSideEncryptionByDefault>
                <SSEAlgorithm>aws:kms</SSEAlgorithm><KMSMasterKeyID>%s</KMSMasterKeyID>
                </ApplyServerSideEncryptionByDefault></Rule></ServerSideEncryptionConfiguration>"""
                .formatted(kms.createKey(target, REGION).getArn()));
        createRule("s3", "\"bucketName\":\"" + target + "\",\"key\":\"reading\"," + namedRole());
        allow(target, "s3:PutObject", "*");

        String failure = failureOf(MESSAGE);
        assertTrue(failure.contains(target) && failure.contains("kms:GenerateDataKey"), failure);

        allow(target, "*", "*");
        assertEquals("", failureOf(MESSAGE));
        assertEquals(1, s3.listObjects(target, "", null, 10).size());
    }

    @Test
    void aFunctionIsNotInvokedUnlessItsPolicyLetsAwsIot() {
        createRule("lambda", "\"functionArn\":\"arn:aws:lambda:" + OWN + "function:" + target + "\"");

        assertTrue(failureOf(MESSAGE).contains("does not let AWS IoT invoke it"));
    }

    private String namedRole() {
        return "\"roleArn\":\"arn:aws:iam::" + ACCOUNT + ":role/" + target + "\"";
    }

    /** A rule on {@link #topic} with one action, and an error action republishing to {@link #errorTopic}. */
    private void createRule(String type, String parameters) {
        iot.createTopicRule(rule, mapper.readTree("""
                {"sql":"SELECT * FROM '%s'","actions":[{"%s":{%s}}],
                "errorAction":{"republish":{"topic":"%s","roleArn":"arn:aws:iam::%s:role/%s"}}}"""
                .formatted(topic, type, parameters, errorTopic, ACCOUNT, errorRole)), REGION);
    }

    /** Publishes {@code message} to the rule's topic: the error its action failed with, or "" when it was made. */
    private String failureOf(String message) {
        published.clear();
        iot.publish(topic, message.getBytes(StandardCharsets.UTF_8), false, 0, REGION, null);
        return published.recentEvents().stream().filter(event -> errorTopic.equals(event.topic())).findFirst()
                .map(event -> mapper.readTree(event.payload()).at("/failures/0/errorMessage").asString()).orElse("");
    }

    private void createRole(String name, String trustedRule) {
        iam.createRole(name, "/", trust(trustedRule), null, 0, null);
        allow(name, "iot:Publish", "arn:aws:iot:" + OWN + "topic/none");
    }

    /** The trust policy the AWS IoT Core developer guide gives a rule's role. */
    private static String trust(String trustedRule) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"iot.amazonaws.com"},
                "Action":"sts:AssumeRole","Condition":{"StringEquals":{"aws:SourceAccount":"%s"},
                "ArnLike":{"aws:SourceArn":"arn:aws:iot:%srule/%s"}}}]}""".formatted(ACCOUNT, OWN, trustedRule);
    }

    private void allow(String name, String action, String resource) {
        iam.putRolePolicy(name, "Calls", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"%s","Resource":"%s"}]}"""
                .formatted(action, resource));
    }
}
