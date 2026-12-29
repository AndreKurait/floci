package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.ChangeSetType;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sts.StsClient;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * With IAM enforcement on, a stack's events reach a topic only where the operation's service role or caller may publish
 * to it. The operation itself ends the same way. Events are published in order, so nothing of a stack comes after the
 * last event of a later one.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationStackNotificationsIamIntegrationTest {

    private static final String ACCOUNT = "444444444412";
    private static final String TEMPLATE = """
            {"Resources":{"Handle":{"Type":"AWS::CloudFormation::WaitConditionHandle"}}}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final List<String> stacks = new ArrayList<>();
    private CloudFormationClient root;
    private CloudFormationClient caller;
    private SnsClient sns;
    private SqsClient sqs;
    private String user;
    private String userId;
    private String topic;
    private String queue;

    @BeforeEach
    void subscribe() {
        root = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, Region.US_EAST_1);
        sns = AwsTestClients.create(SnsClient.builder(), ACCOUNT, Region.US_EAST_1);
        sqs = AwsTestClients.create(SqsClient.builder(), ACCOUNT, Region.US_EAST_1);
        int port = RestAssured.port;
        topic = EnforcementFixtures.createTopic(cleanup, port, auth(ACCOUNT, "sns"), uniqueName("events-"));
        queue = EnforcementFixtures.createQueue(cleanup, port, auth(ACCOUNT, "sqs"), uniqueName("events-"));
        EnforcementFixtures.setQueuePolicy(port, auth(ACCOUNT, "sqs"), queue,
                EnforcementFixtures.snsDeliveryPolicy(topic));
        sns.subscribe(request -> request.topicArn(topic).protocol("sqs")
                .endpoint(EnforcementFixtures.queueArn("us-east-1", queue))
                .attributes(Map.of("RawMessageDelivery", "true")));

        user = uniqueName("cfn-");
        EnforcementFixtures.UserCredentials credentials =
                EnforcementFixtures.createUser(cleanup, port, auth(ACCOUNT, "iam"), user);
        caller = AwsTestClients.create(CloudFormationClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1);
        try (StsClient sts = AwsTestClients.create(StsClient.builder(), credentials.accessKeyId(),
                credentials.secretAccessKey(), Region.US_EAST_1)) {
            userId = sts.getCallerIdentity().userId();
        }
    }

    @AfterEach
    void close() {
        stacks.forEach(stack -> CfnStackWaits.deleteStack(root, stack));
        root.close();
        caller.close();
        sns.close();
        sqs.close();
    }

    @Test
    void theCallerHasToBeAllowedToPublish() {
        allow(statement("Allow", "cloudformation:*", "*"));
        create(null);

        allow(statement("Allow", "cloudformation:*", "*") + "," + statement("Allow", "sns:Publish", topic));
        assertPublishedAlone(create(null), userId);

        allow(statement("Allow", List.of("cloudformation:*", "sns:*"), "*") + ","
                + statement("Deny", "sns:Publish", topic));
        create(null);
        allow(statement("Allow", List.of("cloudformation:*", "sns:*"), "*"));
        assertPublishedAlone(create(null), userId);
    }

    @Test
    void theServiceRoleOfTheStackDecidesWhereThereIsOne() {
        String name = uniqueName("deploys-");
        String role = role(name, statement("Allow", "sns:Publish", topic + "-other"));
        allow(statement("Allow", List.of("cloudformation:*", "iam:PassRole", "sns:Publish"), "*"));
        create(role);

        allow(statement("Allow", List.of("cloudformation:*", "iam:PassRole"), "*"));
        EnforcementFixtures.query(RestAssured.port, auth(ACCOUNT, "iam"), "PutRolePolicy", "RoleName", name,
                "PolicyName", "p", "PolicyDocument", policyOf(statement("Allow", "sns:Publish", topic)))
                .statusCode(200);
        assertPublishedAlone(create(role), null);

        String reviewed = uniqueName("notified-");
        String id = caller.createChangeSet(request -> request.stackName(reviewed).changeSetName("first")
                .changeSetType(ChangeSetType.CREATE).templateBody(TEMPLATE).notificationARNs(topic).roleARN(role))
                .stackId();
        try {
            assertPublishedAlone(id, null);
        } finally {
            root.deleteStack(request -> request.stackName(reviewed));
        }
    }

    @Test
    void theKeyOfAnEncryptedTopicIsAskedToo() {
        String key = EnforcementFixtures.createKmsKeyNamed(RestAssured.port, auth(ACCOUNT, "kms"),
                "alias/" + uniqueName("events-"));
        sns.setTopicAttributes(request -> request.topicArn(topic).attributeName("KmsMasterKeyId").attributeValue(key));
        allow(statement("Allow", List.of("cloudformation:*", "sns:Publish"), "*"));
        create(null);

        allow(statement("Allow", List.of("cloudformation:*", "sns:Publish"), "*") + ","
                + statement("Allow", List.of("kms:GenerateDataKey*", "kms:Decrypt"), key));
        assertPublishedAlone(create(null), userId);
    }

    private String role(String name, String statements) {
        return EnforcementFixtures.createRole(cleanup, RestAssured.port, ACCOUNT, "/", name,
                EnforcementFixtures.serviceTrust("cloudformation.amazonaws.com"), policyOf(statements));
    }

    /** Creates a stack with the topic as the user, and returns its ID. */
    private String create(String role) {
        String name = uniqueName("notified-");
        String id = caller.createStack(request -> request.stackName(name).templateBody(TEMPLATE)
                .notificationARNs(topic).roleARN(role)).stackId();
        stacks.add(name);
        CfnStackWaits.awaitStatus(root, name, "CREATE_COMPLETE");
        return id;
    }

    /** What has come to the queue by the time the stack's last event has, is each of its events and nothing else. */
    private void assertPublishedAlone(String stackId, String principalId) {
        Set<String> events = root.describeStackEvents(request -> request.stackName(stackId)).stackEvents().stream()
                .map(StackEvent::eventId).collect(Collectors.toSet());
        Map<String, Map<String, String>> published = new LinkedHashMap<>();
        await().atMost(Duration.ofSeconds(30)).until(() -> {
            for (Message message : sqs.receiveMessage(request -> request.queueUrl(queue).maxNumberOfMessages(10)
                    .waitTimeSeconds(1)).messages()) {
                Map<String, String> lines = lines(message.body());
                published.put(lines.get("EventId"), lines);
                sqs.deleteMessage(request -> request.queueUrl(queue).receiptHandle(message.receiptHandle()));
            }
            return published.keySet().containsAll(events);
        });
        assertEquals(events, published.keySet());
        for (Map<String, String> lines : published.values()) {
            boolean ofTheStack = "AWS::CloudFormation::Stack".equals(lines.get("ResourceType"));
            assertEquals(ofTheStack, lines.containsKey("PrincipalId"));
            if (ofTheStack && principalId != null) {
                assertEquals(principalId, lines.get("PrincipalId"));
            }
            assertEquals(stackId, lines.get("StackId"));
            assertEquals(ACCOUNT, lines.get("Namespace"));
        }
    }

    private static Map<String, String> lines(String message) {
        return message.lines().collect(Collectors.toMap(line -> line.substring(0, line.indexOf('=')),
                line -> line.substring(line.indexOf('=') + 2, line.length() - 1)));
    }

    private void allow(String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "stacks",
                policyOf(statements));
    }
}
