package io.floci.aws.services.cloudformation;

import io.floci.aws.services.sns.SnsService;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.apigatewayv2.ApiGatewayV2Client;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Subscription;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The rollback of an update takes back what that one did, and nothing of an update before it that is done. A stack
 * that an earlier version stored may still have a record of what such an update found.
 */
@QuarkusTest
class CloudFormationUpdateAfterADoneOneIntegrationTest {

    private static final String REGION = "us-east-1";
    /** A template may not give a tag of AWS, so an update with this one fails before it writes the resource. */
    private static final String REFUSED = "\"Tags\": [{\"Key\": \"aws:team\", \"Value\": \"red\"}]";
    /** The topic's provisioner refuses it before it writes anything. */
    private static final String TOO_LONG = "\"DisplayName\": \"" + "x".repeat(101) + "\"";
    private static final String WAITING = "\"CreationPolicy\": {\"ResourceSignal\": {\"Count\": 1}}";
    private static final String IMPORTING = "\"Metadata\": {\"read\": {\"Fn::ImportValue\": \"not-there\"}}";
    private static final String STATEMENT = """
            {"Version": "2012-10-17", "Statement": [{"Sid": "put", "Effect": "Allow", "Principal": %s,
              "Action": "events:PutEvents",
              "Resource": {"Fn::Sub": "arn:aws:events:*:*:event-bus/${AWS::StackName}"}}]}""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("done-update");

    @Inject
    CloudFormationService service;

    @Inject
    SnsService snsService;

    @Inject
    ObjectMapper mapper;

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void aQueueStaysAsTheLastUpdateThatIsDoneLeftIt(boolean storedByAnEarlierVersion) {
        String queue = "AWS::SQS::Queue";
        stack.create(resource(queue, "\"VisibilityTimeout\": 30"));
        stack.update(resource(queue, "\"VisibilityTimeout\": 47"), "UPDATE_COMPLETE");
        String url = stack.resources(stack.name()).get("Resource");
        if (storedByAnEarlierVersion) {
            ObjectNode found = mapper.createObjectNode().put("queueUrl", url).put("region", REGION);
            found.putObject("attributes").put("VisibilityTimeout", "30");
            store(Map.of("__FlociSqsUpdateSnapshot", found.toString()));
        }

        stack.update(resource(queue, "\"VisibilityTimeout\": 47, " + REFUSED), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("47", visibilityTimeout(url));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theStricterPolicyOfAnEventBusStays(boolean storedByAnEarlierVersion) {
        String bus = "AWS::Events::EventBus";
        String name = "\"Name\": \"" + stack.name() + "\", \"Policy\": ";
        String strict = name + STATEMENT.formatted("{\"AWS\": \"111122223333\"}");
        stack.create(resource(bus, name + STATEMENT.formatted("\"*\"")));
        String open = policy();
        stack.update(resource(bus, strict), "UPDATE_COMPLETE");
        String stricter = policy();
        if (storedByAnEarlierVersion) {
            ObjectNode found = mapper.createObjectNode().put("region", REGION)
                    .put("arn", "arn:aws:events:" + REGION + ":000000000000:event-bus/" + stack.name())
                    .put("name", stack.name()).put("policy", open).put("managedPolicy", open);
            for (String none : new String[] {"managedTagKeys", "kmsKeyIdentifier", "deadLetterConfig", "logConfig"}) {
                found.putNull(none);
            }
            found.putArray("tagKeys");
            found.putObject("tags");
            store(Map.of("__FlociEventBusUpdateSnapshot", found.toString()));
        }

        stack.update(resource(bus, strict + ", " + REFUSED), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals(stricter, policy());
    }

    /** The name is too long in one update, and in the last one a resource after the topic fails. */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theDisplayNameOfATopicStays(boolean storedByAnEarlierVersion) {
        String topic = "AWS::SNS::Topic";
        String two = "\"DisplayName\": \"two\"";
        stack.create(resource(topic, "\"DisplayName\": \"one\""));
        String arn = stack.resources(stack.name()).get("Resource");
        Map<String, String> found = Map.of("__FlociSnsDisplayUndo:Arn", arn, "__FlociSnsDisplayUndo:Region", REGION,
                "__FlociSnsDisplayUndo:Account", "000000000000", "__FlociSnsDisplayUndo:CreatedAt",
                snsService.readTopicForDrift(arn, REGION, "000000000000").createdAt().toString(),
                "__FlociSnsDisplayUndo:Value", "one");
        stack.update(resource(topic, two), "UPDATE_COMPLETE");
        if (storedByAnEarlierVersion) {
            store(found);
        }

        stack.update(resource(topic, TOO_LONG), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("two", displayName(arn));

        stack.update(resource(topic, two + ", " + subscription()), "UPDATE_COMPLETE");
        if (storedByAnEarlierVersion) {
            store(found);
        }

        stack.update(resource(topic, two, CfnStackWaits.failingResourceAfter("Resource")), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("two", displayName(arn));
        assertEquals(1, subscriptions(arn).size());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void theKeyAndTheSubscriptionOfATopicStay(boolean storedByAnEarlierVersion) {
        String topic = "AWS::SNS::Topic";
        String given = "\"KmsMasterKeyId\": \"alias/aws/sns\", " + subscription();
        stack.create(resource(topic, ""));
        String arn = stack.resources(stack.name()).get("Resource");
        stack.update(resource(topic, given), "UPDATE_COMPLETE");
        if (storedByAnEarlierVersion) {
            ObjectNode found = mapper.createObjectNode().put("topicArn", arn).put("region", REGION);
            found.putObject("attributes").putNull("KmsMasterKeyId");
            found.putArray("subscriptions").add(subscriptions(arn).getFirst().subscriptionArn());
            store(Map.of("__FlociSnsAdoptedTopicUpdateSnapshot", found.toString()));
        }

        stack.update(resource(topic, given + ", " + TOO_LONG), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("alias/aws/sns", stack.client(SnsClient.builder()).getTopicAttributes(
                request -> request.topicArn(arn)).attributes().get("KmsMasterKeyId"));
        assertEquals(1, subscriptions(arn).size());
    }

    @Test
    void aQueueInANestedStackStaysAsTheLastUpdateThatIsDoneLeftIt() {
        S3Client s3 = stack.client(S3Client.builder());
        s3.createBucket(request -> request.bucket(stack.name()));
        put(s3, "\"VisibilityTimeout\": 30");
        String root = resource("AWS::CloudFormation::Stack",
                "\"TemplateURL\": \"http://localhost/" + stack.name() + "/child.json\"");
        stack.create(root);
        String url = stack.resources(stack.resources(stack.name()).get("Resource")).get("Resource");
        put(s3, "\"VisibilityTimeout\": 47");
        stack.update(root, "UPDATE_COMPLETE");
        put(s3, "\"VisibilityTimeout\": 47, " + REFUSED);

        stack.update(root, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("47", visibilityTimeout(url));
    }

    /** What fails an update before anything looks at the resource: a queue takes no signals, and nothing exports it. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        WAITING + " | CreationPolicy resource signals are not supported for AWS::SQS::Queue.",
        IMPORTING + " | No export named not-there found"})
    void anUpdateThatFailsBeforeTheResourceTakesNothingBack(String attribute, String reason) {
        String queue = "AWS::SQS::Queue";
        String refused = with(attribute, resource(queue, "\"VisibilityTimeout\": 60"));
        stack.create(resource(queue, "\"VisibilityTimeout\": 30"));
        stack.update(resource(queue, "\"VisibilityTimeout\": 47"), "UPDATE_COMPLETE");
        String url = stack.resources(stack.name()).get("Resource");

        stack.update(refused, "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("47", visibilityTimeout(url));

        stack.updateWithoutRollback(refused, "UPDATE_FAILED");

        assertEquals(reason, stack.reasonOf(stack.name(), "Resource"));
        assertEquals("47", visibilityTimeout(url));

        stack.updateWithoutRollback(resource(queue, "\"VisibilityTimeout\": 60"), "UPDATE_COMPLETE");

        assertEquals("60", visibilityTimeout(url));
    }

    @ParameterizedTest
    @ValueSource(strings = {WAITING, IMPORTING})
    void anIntegrationWhoseUpdateFailsBeforeItStays(String attribute) {
        String integration = "AWS::ApiGatewayV2::Integration";
        String properties = "\"ApiId\": {\"Ref\": \"Api\"}, \"IntegrationType\": \"HTTP_PROXY\", "
                + "\"IntegrationMethod\": \"GET\", \"IntegrationUri\": \"https://example.com\", "
                + "\"PayloadFormatVersion\": \"1.0\", \"TimeoutInMillis\": ";
        String api = ", \"Api\": {\"Type\": \"AWS::ApiGatewayV2::Api\", \"Properties\": {\"Name\": \"" + stack.name()
                + "\", \"ProtocolType\": \"HTTP\"}}";
        stack.create(resource(integration, properties + 1000, api));
        stack.update(resource(integration, properties + 2000, api), "UPDATE_COMPLETE");

        stack.update(with(attribute, resource(integration, properties + 3000, api)), "UPDATE_ROLLBACK_COMPLETE");

        Map<String, String> ids = stack.resources(stack.name());
        assertEquals(2000, stack.client(ApiGatewayV2Client.builder()).getIntegration(request -> request
                .apiId(ids.get("Api")).integrationId(ids.get("Resource"))).timeoutInMillis());
    }

    @ParameterizedTest
    @ValueSource(strings = {WAITING, IMPORTING})
    void aNestedStackWhoseUpdateFailsBeforeItStays(String attribute) {
        S3Client s3 = stack.client(S3Client.builder());
        s3.createBucket(request -> request.bucket(stack.name()));
        put(s3, "\"VisibilityTimeout\": 30");
        String root = resource("AWS::CloudFormation::Stack",
                "\"TemplateURL\": \"http://localhost/" + stack.name() + "/child.json\"");
        stack.create(root);
        String url = stack.resources(stack.resources(stack.name()).get("Resource")).get("Resource");
        put(s3, "\"VisibilityTimeout\": 47");
        stack.update(root, "UPDATE_COMPLETE");
        put(s3, "\"VisibilityTimeout\": 60");

        stack.update(with(attribute, root), "UPDATE_ROLLBACK_COMPLETE");

        assertEquals("47", visibilityTimeout(url));
    }

    /** {@code template} with {@code attribute} on its resource. */
    private static String with(String attribute, String template) {
        return template.replaceFirst("\"Type\"", attribute + ", \"Type\"");
    }

    private void put(S3Client s3, String properties) {
        s3.putObject(request -> request.bucket(stack.name()).key("child.json"),
                RequestBody.fromString(resource("AWS::SQS::Queue", properties)));
    }

    /** Has the resource keep {@code record}, as an earlier version did when the update was done. */
    private void store(Map<String, String> record) {
        service.describeStacks(stack.name(), REGION).getFirst().getResources().get("Resource").getAttributes()
                .putAll(record);
    }

    private static String resource(String type, String properties) {
        return resource(type, properties, "");
    }

    private static String resource(String type, String properties, String more) {
        return "{\"Resources\": {\"Resource\": {\"Type\": \"" + type + "\", \"Properties\": {" + properties + "}}"
                + more + "}}";
    }

    private String visibilityTimeout(String url) {
        return stack.client(SqsClient.builder()).getQueueAttributes(request -> request.queueUrl(url)
                .attributeNames(QueueAttributeName.VISIBILITY_TIMEOUT)).attributes()
                .get(QueueAttributeName.VISIBILITY_TIMEOUT);
    }

    private String policy() {
        return stack.client(EventBridgeClient.builder()).describeEventBus(request -> request.name(stack.name()))
                .policy();
    }

    private String subscription() {
        return "\"Subscription\": [{\"Protocol\": \"sqs\", \"Endpoint\": \"arn:aws:sqs:" + REGION + ":000000000000:"
                + stack.name() + "\"}]";
    }

    private List<Subscription> subscriptions(String arn) {
        return stack.client(SnsClient.builder()).listSubscriptionsByTopic(request -> request.topicArn(arn))
                .subscriptions();
    }

    private String displayName(String arn) {
        return stack.client(SnsClient.builder()).getTopicAttributes(request -> request.topicArn(arn)).attributes()
                .get("DisplayName");
    }
}
