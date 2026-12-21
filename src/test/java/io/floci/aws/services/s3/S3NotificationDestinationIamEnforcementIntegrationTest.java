package io.floci.aws.services.s3;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.sns.SnsService;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.services.sqs.model.Message;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.contains;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class S3NotificationDestinationIamEnforcementIntegrationTest {

    private static final String REGION = "us-east-1";
    private static final String BUCKET_ACCOUNT = "000000000000";
    private static final String OTHER_ACCOUNT = "000000000002";
    private static final String QUEUE_REFUSED =
            "Permissions on the destination queue do not allow S3 to publish notifications from this bucket";
    private static final String TOPIC_REFUSED =
            "Permissions on the destination topic do not allow S3 to publish notifications from this bucket";

    @Inject SqsService sqsService;
    @InjectSpy SnsService snsService;
    @Inject ObjectMapper objectMapper;

    @TestHTTPResource("/")
    URI endpoint;

    private String bucket;

    @BeforeEach
    void createBucket() {
        bucket = "notification-enforced-" + UUID.randomUUID().toString().substring(0, 8);
        given().header("Authorization", authorization(BUCKET_ACCOUNT, "s3"))
                .when().put("/" + bucket).then().statusCode(200);
    }

    @AfterEach
    void removeBucket() {
        given().header("Authorization", authorization(BUCKET_ACCOUNT, "s3"))
                .when().delete("/" + bucket).then().statusCode(204);
    }

    @Test
    void crossAccountQueueIsValidatedWithoutReceivingTestMessage() throws Exception {
        String otherQueueName = "notification-other-" + UUID.randomUUID().toString().substring(0, 8);
        String ownQueueName = "notification-own-" + UUID.randomUUID().toString().substring(0, 8);
        String otherQueueUrl = createQueue(OTHER_ACCOUNT, otherQueueName);
        String ownQueueUrl = createQueue(BUCKET_ACCOUNT, ownQueueName);
        String otherQueueArn = queueArn(OTHER_ACCOUNT, otherQueueName);
        String ownQueueArn = queueArn(BUCKET_ACCOUNT, ownQueueName);
        try {
            putNotification(otherQueueArn).statusCode(400)
                    .body("Error.Code", equalTo("InvalidArgument"))
                    .body("Error.Message", equalTo("Unable to validate the following destination configurations"))
                    .body("Error.ArgumentName1", equalTo(otherQueueArn))
                    .body("Error.ArgumentValue1", equalTo(
                            "Permissions on the destination queue do not allow S3 to publish notifications from this bucket"));
            allowQueue(OTHER_ACCOUNT, otherQueueUrl, otherQueueArn);
            allowQueue(BUCKET_ACCOUNT, ownQueueUrl, ownQueueArn);
            putNotification(otherQueueArn).statusCode(200);
            assertTrue(sqsService.receiveMessage(otherQueueUrl, 1, 0, 0, REGION).isEmpty());
            getNotification().body(containsString(otherQueueArn));

            String missingQueueArn = queueArn(OTHER_ACCOUNT, "notification-missing-" + UUID.randomUUID());
            putNotification(missingQueueArn).statusCode(400)
                    .body(containsString("The destination queue does not exist"));
            getNotification().body(containsString(otherQueueArn))
                    .body(not(containsString(missingQueueArn)));
            assertTrue(sqsService.receiveMessage(otherQueueUrl, 1, 0, 0, REGION).isEmpty());

            putNotification(ownQueueArn).statusCode(200);
            List<Message> ownMessages = sqsService.receiveMessage(ownQueueUrl, 1, 0, 0, REGION);
            assertFalse(ownMessages.isEmpty());
            JsonNode testEvent = objectMapper.readTree(ownMessages.getFirst().getBody());
            assertEquals("s3:TestEvent", testEvent.path("Event").asString());
            assertFalse(testEvent.has("Records"));
            assertTrue(sqsService.receiveMessage(otherQueueUrl, 1, 0, 0, REGION).isEmpty());
        } finally {
            deleteQueue(BUCKET_ACCOUNT, ownQueueUrl);
            deleteQueue(OTHER_ACCOUNT, otherQueueUrl);
        }
    }

    @Test
    void crossAccountTopicIsValidatedWithoutPublishingTestMessage() {
        String otherTopicName = "notification-other-" + UUID.randomUUID().toString().substring(0, 8);
        String ownTopicName = "notification-own-" + UUID.randomUUID().toString().substring(0, 8);
        String otherTopicArn = createTopic(OTHER_ACCOUNT, otherTopicName);
        String ownTopicArn = createTopic(BUCKET_ACCOUNT, ownTopicName);
        try {
            assertTrue(snsService.topicExists(otherTopicArn, REGION));
            allowTopic(OTHER_ACCOUNT, otherTopicArn);
            allowTopic(BUCKET_ACCOUNT, ownTopicArn);
            putTopicNotification(otherTopicArn).statusCode(200);
            verify(snsService, never()).publish(eq(otherTopicArn), isNull(), anyString(),
                    eq("Amazon S3 Notification"), eq(REGION));
            getNotification().body(containsString(otherTopicArn));

            String missingTopicArn = topicArn(OTHER_ACCOUNT, "notification-missing-" + UUID.randomUUID());
            // AWS reports a topic that does not exist with the same text as one that refuses S3.
            putTopicNotification(missingTopicArn).statusCode(400)
                    .body(containsString(TOPIC_REFUSED));
            getNotification().body(containsString(otherTopicArn))
                    .body(not(containsString(missingTopicArn)));

            putTopicNotification(ownTopicArn).statusCode(200);
            verify(snsService).publish(eq(ownTopicArn), isNull(), anyString(),
                    eq("Amazon S3 Notification"), eq(REGION));
        } finally {
            deleteTopic(BUCKET_ACCOUNT, ownTopicArn);
            deleteTopic(OTHER_ACCOUNT, otherTopicArn);
        }
    }

    // As measured on AWS: a queue and a topic for the same event type overlap, granted or not, and the overlap is
    // reported before any destination is checked; nothing is stored and no test event is sent. For distinct event
    // types the same two destinations are accepted.
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void destinationsSharingAnEventTypeOverlap(boolean granted) {
        String queueName = "overlap-" + UUID.randomUUID().toString().substring(0, 8);
        String queueUrl = createQueue(BUCKET_ACCOUNT, queueName);
        String queueArn = queueArn(BUCKET_ACCOUNT, queueName);
        String topicArn = createTopic(BUCKET_ACCOUNT, "overlap-" + UUID.randomUUID().toString().substring(0, 8));
        try {
            if (granted) {
                grantS3ToQueue(BUCKET_ACCOUNT, queueUrl, queueArn);
                grantS3ToTopic(BUCKET_ACCOUNT, topicArn);
            }
            putNotificationXml(queueAndTopic(queueArn, "s3:ObjectCreated:*", topicArn, "s3:ObjectCreated:*"), false)
                    .statusCode(400)
                    .body(containsString("<Code>InvalidArgument</Code>"))
                    .body(containsString("<Message>Configurations overlap. Configurations on the same bucket cannot "
                            + "share a common event type.</Message>"))
                    .body(not(containsString("ArgumentName")));
            getNotification().body(not(containsString(queueArn))).body(not(containsString(topicArn)));
            assertTrue(sqsService.receiveMessage(queueUrl, 1, 0, 0, REGION).isEmpty());

            String distinct = queueAndTopic(queueArn, "s3:ObjectCreated:*", topicArn, "s3:ObjectRemoved:*");
            if (granted) {
                putNotificationXml(distinct, false).statusCode(200);
                getNotification().body(containsString(queueArn)).body(containsString(topicArn));
            } else {
                putNotificationXml(distinct, false).statusCode(400)
                        .body(containsString("Unable to validate the following destination configurations"));
            }
        } finally {
            deleteQueue(BUCKET_ACCOUNT, queueUrl);
            deleteTopic(BUCKET_ACCOUNT, topicArn);
        }
    }

    private static String queueAndTopic(String queueArn, String queueEvent, String topicArn, String topicEvent) {
        return "<NotificationConfiguration>"
                + "<QueueConfiguration><Queue>" + queueArn + "</Queue><Event>" + queueEvent + "</Event>"
                + "</QueueConfiguration>"
                + "<TopicConfiguration><Topic>" + topicArn + "</Topic><Event>" + topicEvent + "</Event>"
                + "</TopicConfiguration></NotificationConfiguration>";
    }

    // As measured on AWS: a destination S3 cannot deliver to fails the whole
    // PutBucketNotificationConfiguration with InvalidArgument, one ArgumentNameN/ArgumentValueN pair per failing
    // destination, and the previous configuration stays; SkipDestinationValidation stores it unchecked.
    @ParameterizedTest
    @ValueSource(strings = {"none", "principal", "sourceArn", "sourceAccount", "deny", "allow"})
    void configurationIsRejectedUnlessEveryDestinationGrantsS3(String policyCase) {
        String queueName = "validated-" + UUID.randomUUID().toString().substring(0, 8);
        String topicName = "validated-" + UUID.randomUUID().toString().substring(0, 8);
        String queueUrl = createQueue(BUCKET_ACCOUNT, queueName);
        String queueArn = queueArn(BUCKET_ACCOUNT, queueName);
        String topicArn = createTopic(BUCKET_ACCOUNT, topicName);
        String grantedQueueName = "granted-" + UUID.randomUUID().toString().substring(0, 8);
        String grantedQueueUrl = createQueue(BUCKET_ACCOUNT, grantedQueueName);
        String grantedQueueArn = queueArn(BUCKET_ACCOUNT, grantedQueueName);
        try {
            grantS3ToQueue(BUCKET_ACCOUNT, grantedQueueUrl, grantedQueueArn);
            putNotification(grantedQueueArn).statusCode(200);
            if (!"none".equals(policyCase)) {
                setQueuePolicy(BUCKET_ACCOUNT, queueUrl, casePolicy(policyCase, "sqs:SendMessage", queueArn));
                setTopicPolicy(BUCKET_ACCOUNT, topicArn, casePolicy(policyCase, "sns:Publish", topicArn));
            }
            String xml = "<NotificationConfiguration>"
                    + "<QueueConfiguration><Queue>" + grantedQueueArn + "</Queue><Event>s3:ObjectRemoved:*</Event>"
                    + "</QueueConfiguration>"
                    + "<QueueConfiguration><Queue>" + queueArn + "</Queue><Event>s3:ObjectCreated:Put</Event>"
                    + "</QueueConfiguration>"
                    + "<TopicConfiguration><Topic>" + topicArn + "</Topic><Event>s3:ObjectCreated:Copy</Event>"
                    + "</TopicConfiguration></NotificationConfiguration>";

            if ("allow".equals(policyCase)) {
                putNotificationXml(xml, false).statusCode(200);
                getNotification().body(containsString(queueArn)).body(containsString(topicArn));
                return;
            }
            putNotificationXml(xml, false).statusCode(400)
                    .body(containsString("<Code>InvalidArgument</Code>"))
                    .body(containsString("<Message>Unable to validate the following destination configurations</Message>"))
                    .body(containsString("<ArgumentName1>" + queueArn + "</ArgumentName1>"))
                    .body(containsString("<ArgumentValue1>" + QUEUE_REFUSED + "</ArgumentValue1>"))
                    .body(containsString("<ArgumentName2>" + topicArn + "</ArgumentName2>"))
                    .body(containsString("<ArgumentValue2>" + TOPIC_REFUSED + "</ArgumentValue2>"))
                    .body(not(containsString(grantedQueueArn + "</ArgumentName")));
            getNotification().body(containsString(grantedQueueArn))
                    .body(not(containsString(queueArn))).body(not(containsString(topicArn)));
            assertTrue(sqsService.receiveMessage(queueUrl, 1, 0, 0, REGION).isEmpty(),
                    "a rejected configuration sends its ungranted queue no test event");

            putNotificationXml(xml, true).statusCode(200);
            getNotification().body(containsString(queueArn)).body(containsString(topicArn));
        } finally {
            deleteQueue(BUCKET_ACCOUNT, queueUrl);
            deleteQueue(BUCKET_ACCOUNT, grantedQueueUrl);
            deleteTopic(BUCKET_ACCOUNT, topicArn);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "principal", "sourceArn", "sourceAccount", "deny", "allow", "revoked"})
    void objectNotificationsRequireTheTopicsServiceGrant(String policyCase) throws Exception {
        try (SnsClient sns = AwsTestClients.create(SnsClient.builder(), OTHER_ACCOUNT, Region.of(REGION), endpoint);
             SqsClient sqs = AwsTestClients.create(SqsClient.builder(), OTHER_ACCOUNT, Region.of(REGION), endpoint);
             S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), BUCKET_ACCOUNT,
                     Region.of(REGION), endpoint)) {
            String topic = sns.createTopic(request -> request.name("notification-" + UUID.randomUUID())).topicArn();
            String queue = null;
            try {
                queue = sqs.createQueue(request -> request.queueName("notification-" + UUID.randomUUID())).queueUrl();
                String queueUrl = queue;
                String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                        .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
                sqs.setQueueAttributes(request -> request.queueUrl(queueUrl).attributes(Map.of(QueueAttributeName.POLICY,
                        """
                        {"Statement":[{"Effect":"Allow","Principal":{"Service":"sns.amazonaws.com"},
                        "Action":"sqs:SendMessage","Resource":"%s",
                        "Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}}]}
                        """.formatted(queueArn, topic))));
                sns.subscribe(request -> request.topicArn(topic).protocol("sqs").endpoint(queueArn));
                // Stored without destination validation, so the delivery-time check is the one exercised.
                putTopicNotification(topic, true).statusCode(200);
                if (!"missing".equals(policyCase)) {
                    String policy = casePolicy(policyCase, "sns:Publish", topic);
                    sns.setTopicAttributes(request -> request.topicArn(topic).attributeName("Policy")
                            .attributeValue(policy));
                }
                if ("revoked".equals(policyCase)) {
                    s3.putObject(request -> request.bucket(bucket).key("event"), RequestBody.fromString("first"));
                    assertEquals(1, sqs.receiveMessage(request -> request.queueUrl(queueUrl)).messages().size());
                    sqs.purgeQueue(request -> request.queueUrl(queueUrl));
                    sns.setTopicAttributes(request -> request.topicArn(topic).attributeName("Policy")
                            .attributeValue("{\"Statement\":[]}"));
                }
                s3.putObject(request -> request.bucket(bucket).key("event"), RequestBody.fromString("event"));
                assertEquals("event", s3.getObjectAsBytes(request -> request.bucket(bucket).key("event")).asUtf8String());
                int delivered = sqs.receiveMessage(request -> request.queueUrl(queueUrl)).messages().size();
                assertEquals("allow".equals(policyCase) ? 1 : 0, delivered, policyCase);
            } finally {
                s3.deleteObject(request -> request.bucket(bucket).key("event"));
                if (queue != null) {
                    String queueUrl = queue;
                    sqs.deleteQueue(request -> request.queueUrl(queueUrl));
                }
                sns.deleteTopic(request -> request.topicArn(topic));
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "principal", "sourceArn", "sourceAccount", "deny", "allow"})
    void objectNotificationsRequireTheQueuesServiceGrant(String policyCase) {
        try (SqsClient sqs = AwsTestClients.create(SqsClient.builder(), OTHER_ACCOUNT, Region.of(REGION), endpoint);
             S3Client s3 = AwsTestClients.create(S3Client.builder().forcePathStyle(true), BUCKET_ACCOUNT,
                     Region.of(REGION), endpoint)) {
            String queueUrl = sqs.createQueue(request -> request.queueName("direct-" + UUID.randomUUID())).queueUrl();
            try {
                String queueArn = sqs.getQueueAttributes(request -> request.queueUrl(queueUrl)
                        .attributeNames(QueueAttributeName.QUEUE_ARN)).attributes().get(QueueAttributeName.QUEUE_ARN);
                if (!"missing".equals(policyCase)) {
                    String policy = casePolicy(policyCase, "sqs:SendMessage", queueArn);
                    sqs.setQueueAttributes(request -> request.queueUrl(queueUrl)
                            .attributes(Map.of(QueueAttributeName.POLICY, policy)));
                }
                // Stored without destination validation, so the delivery-time check is the one exercised.
                putNotification(queueArn, true).statusCode(200);
                s3.putObject(request -> request.bucket(bucket).key("event"), RequestBody.fromString("event"));
                assertEquals("event", s3.getObjectAsBytes(request -> request.bucket(bucket).key("event")).asUtf8String());
                int delivered = sqs.receiveMessage(request -> request.queueUrl(queueUrl)).messages().size();
                assertEquals("allow".equals(policyCase) ? 1 : 0, delivered, policyCase);
            } finally {
                s3.deleteObject(request -> request.bucket(bucket).key("event"));
                sqs.deleteQueue(request -> request.queueUrl(queueUrl));
            }
        }
    }

    /**
     * The grant each case of the service-grant tests sets on a destination: S3's grant for this bucket and its
     * owner, with one part wrong ({@code principal}, {@code sourceArn} or {@code sourceAccount}), as a deny
     * ({@code deny}), or as it should be ({@code allow} and {@code revoked}).
     */
    private String casePolicy(String policyCase, String action, String resourceArn) {
        String principal = "principal".equals(policyCase) ? "events.amazonaws.com" : "s3.amazonaws.com";
        String sourceArn = "arn:aws:s3:::" + bucket + ("sourceArn".equals(policyCase) ? "-wrong" : "");
        String account = "sourceAccount".equals(policyCase) ? OTHER_ACCOUNT : BUCKET_ACCOUNT;
        String policy = s3Grant(action, resourceArn, principal, sourceArn, account);
        return "deny".equals(policyCase) ? policy.replace("\"Allow\"", "\"Deny\"") : policy;
    }

    private String s3Grant(String action, String resourceArn, String principal, String sourceArn, String account) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"%s"},
                "Action":"%s","Resource":"%s","Condition":{"ArnEquals":{"aws:SourceArn":"%s"},
                "StringEquals":{"aws:SourceAccount":"%s"}}}]}""".formatted(principal, action, resourceArn,
                sourceArn, account);
    }

    @Test
    void topicGrantForAnotherAccountDoesNotAllowObjectEvents() {
        String topic = createTopic(BUCKET_ACCOUNT, "delivery-" + UUID.randomUUID());
        String auth = authorization(BUCKET_ACCOUNT, "s3");
        try {
            allowTopic(BUCKET_ACCOUNT, topic);
            putTopicNotification(topic).statusCode(200);
            EnforcementFixtures.setTopicPolicy(RestAssured.port, authorization(BUCKET_ACCOUNT, "sns"), topic,
                    S3NotificationPolicies.allowBucket("sns:Publish", topic, bucket, OTHER_ACCOUNT));
            putTopicNotification(topic).statusCode(400)
                    .body("Error.Code", equalTo("InvalidArgument"))
                    .body("Error.Message", equalTo("Unable to validate the following destination configurations"))
                    .body("Error.ArgumentName1", equalTo(topic))
                    .body("Error.ArgumentValue1", equalTo(
                            "Permissions on the destination topic do not allow S3 to publish notifications from this bucket"));
            given().header("Authorization", auth).body("data").put("/" + bucket + "/blocked").then().statusCode(200);
            verify(snsService, never()).publish(eq(topic), isNull(), contains("ObjectCreated:Put"),
                    eq("Amazon S3 Notification"), eq(REGION));
        } finally {
            given().header("Authorization", auth).delete("/" + bucket + "/blocked").then().statusCode(204);
            deleteTopic(BUCKET_ACCOUNT, topic);
        }
    }

    private void allowQueue(String account, String url, String arn) {
        String policy = S3NotificationPolicies.allowBucket("sqs:SendMessage", arn, bucket, BUCKET_ACCOUNT);
        RequestScopes.runAs(account, () -> sqsService.setQueueAttributes(url, Map.of("Policy", policy), REGION));
    }

    private static String createQueue(String accountId, String queueName) {
        return given().header("Authorization", authorization(accountId, "sqs"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateQueue").formParam("QueueName", queueName)
                .when().post("/").then().statusCode(200)
                .extract().xmlPath().getString("CreateQueueResponse.CreateQueueResult.QueueUrl");
    }

    private static void deleteQueue(String accountId, String queueUrl) {
        given().header("Authorization", authorization(accountId, "sqs"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteQueue").formParam("QueueUrl", queueUrl)
                .when().post("/").then().statusCode(200);
    }

    private void allowTopic(String account, String topic) {
        EnforcementFixtures.setTopicPolicy(RestAssured.port, authorization(account, "sns"), topic,
                S3NotificationPolicies.allowBucket("sns:Publish", topic, bucket, BUCKET_ACCOUNT));
    }

    private static String createTopic(String accountId, String topicName) {
        return given().header("Authorization", authorization(accountId, "sns"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "CreateTopic").formParam("Name", topicName)
                .when().post("/").then().statusCode(200)
                .extract().xmlPath().getString("CreateTopicResponse.CreateTopicResult.TopicArn");
    }

    private static void deleteTopic(String accountId, String topicArn) {
        given().header("Authorization", authorization(accountId, "sns"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "DeleteTopic").formParam("TopicArn", topicArn)
                .when().post("/").then().statusCode(200);
    }

    private ValidatableResponse putNotification(String queueArn) {
        return putNotification(queueArn, false);
    }

    private ValidatableResponse putNotification(String queueArn, boolean skipValidation) {
        String xml = "<NotificationConfiguration><QueueConfiguration><Queue>" + queueArn
                + "</Queue><Event>s3:ObjectCreated:*</Event></QueueConfiguration></NotificationConfiguration>";
        return putNotificationXml(xml, skipValidation);
    }

    private ValidatableResponse putNotificationXml(String xml, boolean skipValidation) {
        return given().header("Authorization", authorization(BUCKET_ACCOUNT, "s3"))
                .header("x-amz-skip-destination-validation", Boolean.toString(skipValidation))
                .contentType("application/xml").body(xml)
                .when().put("/" + bucket + "?notification").then();
    }

    /** The policy AWS documents for S3 event notifications: the S3 principal, for this bucket and its owner. */
    private void grantS3ToQueue(String accountId, String queueUrl, String queueArn) {
        setQueuePolicy(accountId, queueUrl,
                s3Grant("sqs:SendMessage", queueArn, "s3.amazonaws.com", "arn:aws:s3:::" + bucket, BUCKET_ACCOUNT));
    }

    private static void setQueuePolicy(String accountId, String queueUrl, String policy) {
        given().header("Authorization", authorization(accountId, "sqs"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SetQueueAttributes").formParam("QueueUrl", queueUrl)
                .formParam("Attribute.1.Name", "Policy").formParam("Attribute.1.Value", policy)
                .when().post("/").then().statusCode(200);
    }

    private void grantS3ToTopic(String accountId, String topicArn) {
        setTopicPolicy(accountId, topicArn,
                s3Grant("sns:Publish", topicArn, "s3.amazonaws.com", "arn:aws:s3:::" + bucket, BUCKET_ACCOUNT));
    }

    private static void setTopicPolicy(String accountId, String topicArn, String policy) {
        given().header("Authorization", authorization(accountId, "sns"))
                .contentType("application/x-www-form-urlencoded")
                .formParam("Action", "SetTopicAttributes").formParam("TopicArn", topicArn)
                .formParam("AttributeName", "Policy").formParam("AttributeValue", policy)
                .when().post("/").then().statusCode(200);
    }

    private ValidatableResponse putTopicNotification(String topicArn) {
        return putTopicNotification(topicArn, false);
    }

    private ValidatableResponse putTopicNotification(String topicArn, boolean skipValidation) {
        String xml = "<NotificationConfiguration><TopicConfiguration><Topic>" + topicArn
                + "</Topic><Event>s3:ObjectCreated:*</Event></TopicConfiguration></NotificationConfiguration>";
        return putNotificationXml(xml, skipValidation);
    }

    private ValidatableResponse getNotification() {
        return given().header("Authorization", authorization(BUCKET_ACCOUNT, "s3"))
                .when().get("/" + bucket + "?notification").then().statusCode(200);
    }

    private static String queueArn(String accountId, String queueName) {
        return "arn:aws:sqs:" + REGION + ":" + accountId + ":" + queueName;
    }

    private static String topicArn(String accountId, String topicName) {
        return "arn:aws:sns:" + REGION + ":" + accountId + ":" + topicName;
    }

    private static String authorization(String accountId, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + accountId + "/20261001/" + REGION
                + "/" + service + "/aws4_request, SignedHeaders=host, Signature=abc";
    }
}
