package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.EventSubscription;
import software.amazon.awssdk.services.rds.model.SubscriptionNotFoundException;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::RDS::EventSubscription}: it follows the template, and a failed update puts it back. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class CloudFormationRdsEventSubscriptionIntegrationTest {

    private static final String DATABASES = """
            , "SourceType": "db-instance", "SourceIds": ["one", "two"], "EventCategories": ["failure"],
            "Enabled": false, "Tags": [{"Key": "env", "Value": "dev"}]""";
    private static final String CHANGED = """
            , "SourceType": "db-instance", "SourceIds": ["two", "three"], "EventCategories": ["failover", "failure"],
            "Tags": [{"Key": "env", "Value": "prod"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-rds-events");

    @Test
    void theSubscriptionFollowsTheTemplateAndAnotherTopicReplacesIt() {
        String name = output(stack.create(template("First", DATABASES, "")), "Name");
        EventSubscription created = subscription(name);
        assertTrue(created.snsTopicArn().endsWith(stack.name() + "-First"));
        assertEquals("db-instance", created.sourceType());
        assertEquals(List.of("one", "two"), created.sourceIdsList());
        assertEquals(List.of("failure"), created.eventCategoriesList());
        assertFalse(created.enabled());
        assertEquals(Map.of("env", "dev"), tags(created));

        rds().addSourceIdentifierToSubscription(request -> request.subscriptionName(name).sourceIdentifier("outside"));
        assertEquals(name, output(stack.update(template("First", CHANGED, ""), "UPDATE_COMPLETE"), "Name"));
        EventSubscription changed = subscription(name);
        assertEquals(List.of("two", "outside", "three"), changed.sourceIdsList());
        assertEquals(List.of("failover", "failure"), changed.eventCategoriesList());
        assertTrue(changed.enabled());
        assertEquals(Map.of("env", "prod"), tags(changed));

        String replacement = output(stack.update(template("Second", CHANGED, ""), "UPDATE_COMPLETE"), "Name");
        assertTrue(subscription(replacement).snsTopicArn().endsWith(stack.name() + "-Second"));
        assertEquals(List.of("two", "three"), subscription(replacement).sourceIdsList());
        assertThrows(SubscriptionNotFoundException.class, () -> subscription(name));
    }

    @Test
    void aFailedUpdatePutsTheSubscriptionBackAndRemovesAReplacement() {
        String name = output(stack.create(template("First", DATABASES, "")), "Name");
        EventSubscription before = subscription(name);
        String failing = CfnStackWaits.failingResourceAfter("Alerts");

        stack.update(template("First", CHANGED, failing), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, subscription(name));
        assertEquals(Map.of("env", "dev"), tags(before));

        stack.update(template("Second", CHANGED, failing), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, subscription(name));
        assertEquals(List.of(name), rds().describeEventSubscriptionsPaginator().eventSubscriptionsList().stream()
                .map(EventSubscription::custSubscriptionId).filter(id -> id.startsWith(stack.name())).toList());
    }

    private String template(String topic, String properties, String more) {
        return """
                {"Resources": {
                  "First": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%1$s-First"}},
                  "Second": {"Type": "AWS::SNS::Topic", "Properties": {"TopicName": "%1$s-Second"}},
                  "Alerts": {"Type": "AWS::RDS::EventSubscription",
                    "Properties": {"SnsTopicArn": {"Ref": "%2$s"}%3$s}}%4$s},
                 "Outputs": {"Name": {"Value": {"Ref": "Alerts"}}}}"""
                .formatted(stack.name(), topic, properties, more);
    }

    private EventSubscription subscription(String name) {
        return rds().describeEventSubscriptions(request -> request.subscriptionName(name)).eventSubscriptionsList()
                .getFirst();
    }

    private Map<String, String> tags(EventSubscription subscription) {
        return rds().listTagsForResource(request -> request.resourceName(subscription.eventSubscriptionArn())).tagList()
                .stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private RdsClient rds() {
        return stack.client(RdsClient.builder());
    }
}
