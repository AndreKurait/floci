package io.floci.aws.services.sns;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.sns.SnsClient;
import software.amazon.awssdk.services.sns.model.Tag;

import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Requests SNS refuses for their ARN or their tags, with AWS's texts. */
@QuarkusTest
class SnsRefusedRequestsIntegrationTest {

    private static final String LENGTHS = "Member must satisfy constraint: [Member must have length less than or equal"
            + " to 128, Member must have length greater than or equal to 1]";

    private final SnsClient sns = AwsTestClients.create(SnsClient.builder(), "test", Region.US_EAST_1);
    private String topic;

    @BeforeAll
    static void configureAwsContentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void createTopic() {
        topic = sns.createTopic(request -> request.name("refused-" + UUID.randomUUID())).topicArn();
    }

    @AfterEach
    void deleteTopic() {
        sns.deleteTopic(request -> request.topicArn(topic));
        sns.close();
    }

    @Test
    void aTagKeyHasOneTo128CharactersAndAValueUpTo256() {
        String name = "refused-tags-" + UUID.randomUUID();
        String longKey = "k".repeat(129);
        String longValue = "v".repeat(257);

        refused("ValidationError", "1 validation error detected: Value '' at 'tags.1.member.key' failed to satisfy"
                        + " constraint: Member must have length greater than or equal to 1",
                () -> sns.createTopic(request -> request.name(name).tags(tag("", "no-key"))));
        refused("ValidationError", "1 validation error detected: Value '" + longKey + "' at 'tags.1.member.key' failed"
                        + " to satisfy constraint: Member must have length less than or equal to 128",
                () -> sns.createTopic(request -> request.name(name).tags(tag(longKey, "past-limit"))));
        refused("ValidationError", "1 validation error detected: Value '" + longValue + "' at 'tags.2.member.value'"
                        + " failed to satisfy constraint: Member must have length less than or equal to 256",
                () -> sns.tagResource(request -> request.resourceArn(topic).tags(tag("a", "b"), tag("c", longValue))));
        refused("ValidationError", "1 validation error detected: Value '[]' at 'tagKeys' failed to satisfy constraint: "
                + LENGTHS, () -> sns.untagResource(request -> request.resourceArn(topic).tagKeys("")));
        refused("ValidationError", "1 validation error detected: Value '[" + longKey + "]' at 'tagKeys' failed to"
                        + " satisfy constraint: " + LENGTHS,
                () -> sns.untagResource(request -> request.resourceArn(topic).tagKeys(longKey)));

        assertTrue(sns.listTopicsPaginator().topics().stream().noneMatch(made -> made.topicArn().endsWith(name)));
        assertEquals(0, sns.listTagsForResource(request -> request.resourceArn(topic)).tags().size());
        sns.tagResource(request -> request.resourceArn(topic).tags(tag("k".repeat(128), "v".repeat(256))));
        sns.untagResource(request -> request.resourceArn(topic).tagKeys("k".repeat(128)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"TagResource", "CreateTopic", "UntagResource"})
    void aJsonRequestIsHeldToTheSameTagLengths(String action) {
        given().contentType("application/x-amz-json-1.0").header("X-Amz-Target", "SNS_20100331." + action)
                .body(Map.of("ResourceArn", topic, "Name", "refused-json", "Tags",
                        new Object[]{Map.of("Key", "", "Value", "v")}, "TagKeys", new String[]{""}))
                .when().post("/").then().statusCode(400).body(containsString("ValidationError"));
    }

    @Test
    void anArnHasSixElements() {
        String reason = "Reason: An ARN must have at least 6 elements, not 1";

        refused("InvalidParameter", "Invalid parameter: TopicArn " + reason,
                () -> sns.deleteTopic(request -> request.topicArn("orders")));
        refused("InvalidParameter", "Invalid parameter: TopicArn " + reason,
                () -> sns.listSubscriptionsByTopic(request -> request.topicArn("orders")));
        refused("InvalidParameter", "Invalid parameter: TopicArn Reason: no value for required parameter",
                () -> sns.listSubscriptionsByTopic(request -> { }));
        refused("InvalidParameter", "Invalid parameter: ResourceArn " + reason,
                () -> sns.listTagsForResource(request -> request.resourceArn("")));
        refused("InvalidParameter", "Invalid parameter: SubscriptionArn " + reason,
                () -> sns.unsubscribe(request -> request.subscriptionArn("orders")));
        refused("InvalidParameter", "Invalid parameter: SubscriptionId",
                () -> sns.getSubscriptionAttributes(request -> request.subscriptionArn(topic)));
    }

    private static Tag tag(String key, String value) {
        return Tag.builder().key(key).value(value).build();
    }

    private static void refused(String code, String message, Executable request) {
        assertAwsError(code, 400, message, request);
    }
}
