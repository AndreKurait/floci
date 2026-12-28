package io.floci.aws.services.autoscaling;

import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingException;
import software.amazon.awssdk.services.autoscaling.model.DescribeNotificationConfigurationsResponse;
import software.amazon.awssdk.services.autoscaling.model.NotificationConfiguration;
import software.amazon.awssdk.services.sns.SnsClient;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * PutNotificationConfiguration, DescribeNotificationConfigurations and DeleteNotificationConfiguration through the
 * AWS SDK: one entry per group, topic and event type, paged by MaxRecords and NextToken.
 */
@QuarkusTest
class AutoScalingNotificationConfigurationIntegrationTest {

    // A dedicated account keeps these groups out of every other test's unfiltered describe.
    private static final String ACCOUNT = "616161616161";
    private static final Region REGION = Region.US_EAST_1;
    private static final String LAUNCH = "autoscaling:EC2_INSTANCE_LAUNCH";
    private static final String TERMINATE = "autoscaling:EC2_INSTANCE_TERMINATE";
    private static final String TOPIC_A = "arn:aws:sns:us-east-1:616161616161:topic-a";
    private static final String TOPIC_B = "arn:aws:sns:us-east-1:616161616161:topic-b";

    /** A group can name only a topic there is, whichever Region the group is in. */
    @BeforeEach
    void createTheTopics() {
        try (SnsClient sns = AwsTestClients.create(SnsClient.builder(), ACCOUNT, REGION)) {
            sns.createTopic(r -> r.name("topic-a"));
            sns.createTopic(r -> r.name("topic-b"));
        }
    }

    @Test
    void putDescribeAndDeleteRoundTrip() {
        try (AutoScalingClient client = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, REGION)) {
            createGroup(client, "rt-asg");
            client.putNotificationConfiguration(r -> r.autoScalingGroupName("rt-asg")
                    .topicARN(TOPIC_A).notificationTypes(LAUNCH, TERMINATE));
            client.putNotificationConfiguration(r -> r.autoScalingGroupName("rt-asg")
                    .topicARN(TOPIC_B).notificationTypes(LAUNCH));

            assertEquals(List.of("rt-asg|" + TOPIC_A + "|" + LAUNCH, "rt-asg|" + TOPIC_A + "|" + TERMINATE,
                    "rt-asg|" + TOPIC_B + "|" + LAUNCH), described(client, "rt-asg"));

            // Putting a topic again replaces what it had.
            client.putNotificationConfiguration(r -> r.autoScalingGroupName("rt-asg")
                    .topicARN(TOPIC_A).notificationTypes(TERMINATE));
            assertEquals(List.of("rt-asg|" + TOPIC_A + "|" + TERMINATE, "rt-asg|" + TOPIC_B + "|" + LAUNCH),
                    described(client, "rt-asg"));

            client.deleteNotificationConfiguration(r -> r.autoScalingGroupName("rt-asg").topicARN(TOPIC_A));
            assertEquals(List.of("rt-asg|" + TOPIC_B + "|" + LAUNCH), described(client, "rt-asg"));
            AutoScalingException unknown = assertThrows(AutoScalingException.class, () -> client
                    .deleteNotificationConfiguration(r -> r.autoScalingGroupName("rt-asg").topicARN(TOPIC_A)));
            assertEquals("Notification Topic '" + TOPIC_A + "' doesn't exist for '" + ACCOUNT + "'",
                    unknown.awsErrorDetails().errorMessage());
        }
    }

    @Test
    void describePagesAndLimitsToTheNamedGroups() {
        try (AutoScalingClient client = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            createGroup(client, "pg-one");
            createGroup(client, "pg-two");
            client.putNotificationConfiguration(r -> r.autoScalingGroupName("pg-one")
                    .topicARN(TOPIC_A).notificationTypes(LAUNCH, TERMINATE));
            client.putNotificationConfiguration(r -> r.autoScalingGroupName("pg-two")
                    .topicARN(TOPIC_B).notificationTypes(LAUNCH));

            List<String> seen = new ArrayList<>();
            String token = null;
            int pages = 0;
            do {
                String next = token;
                DescribeNotificationConfigurationsResponse page = client.describeNotificationConfigurations(
                        r -> r.maxRecords(2).nextToken(next));
                page.notificationConfigurations().forEach(c -> seen.add(entry(c)));
                token = page.nextToken();
                pages++;
            } while (token != null);
            assertEquals(List.of("pg-one|" + TOPIC_A + "|" + LAUNCH, "pg-one|" + TOPIC_A + "|" + TERMINATE,
                    "pg-two|" + TOPIC_B + "|" + LAUNCH), seen);
            assertEquals(2, pages);

            assertEquals(List.of("pg-two|" + TOPIC_B + "|" + LAUNCH), described(client, "pg-two"));
            assertNull(client.describeNotificationConfigurations(r -> r.autoScalingGroupNames("pg-two"))
                    .nextToken());
        }
    }

    @Test
    void anUnknownGroupAnAnUnknownEventTypeAndABadTokenAreRefused() {
        try (AutoScalingClient client = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, Region.US_EAST_2)) {
            createGroup(client, "bad-asg");
            AutoScalingException e = assertThrows(AutoScalingException.class,
                    () -> client.putNotificationConfiguration(r -> r.autoScalingGroupName("no-such-asg")
                            .topicARN(TOPIC_A).notificationTypes(LAUNCH)));
            assertEquals(400, e.statusCode());
            assertEquals("ValidationError", e.awsErrorDetails().errorCode());

            e = assertThrows(AutoScalingException.class,
                    () -> client.putNotificationConfiguration(r -> r.autoScalingGroupName("bad-asg")
                            .topicARN(TOPIC_A).notificationTypes("autoscaling:NOT_AN_EVENT")));
            assertEquals("ValidationError", e.awsErrorDetails().errorCode());
            assertEquals(List.of(), described(client, "bad-asg"));

            e = assertThrows(AutoScalingException.class,
                    () -> client.describeNotificationConfigurations(r -> r.nextToken("not-a-token")));
            assertEquals("InvalidNextToken", e.awsErrorDetails().errorCode());
            e = assertThrows(AutoScalingException.class,
                    () -> client.describeNotificationConfigurations(r -> r.maxRecords(101)));
            assertEquals("ValidationError", e.awsErrorDetails().errorCode());
        }
    }

    @Test
    void deletingTheGroupDropsItsNotificationConfigurations() {
        try (AutoScalingClient client = AwsTestClients.create(AutoScalingClient.builder(), ACCOUNT, Region.EU_WEST_1)) {
            createGroup(client, "del-asg");
            client.putNotificationConfiguration(r -> r.autoScalingGroupName("del-asg")
                    .topicARN(TOPIC_A).notificationTypes(LAUNCH));
            assertEquals(1, described(client, "del-asg").size());

            client.deleteAutoScalingGroup(r -> r.autoScalingGroupName("del-asg").forceDelete(true));
            assertEquals(List.of(), client.describeNotificationConfigurations(r -> { }).notificationConfigurations()
                    .stream().map(AutoScalingNotificationConfigurationIntegrationTest::entry).toList());
        }
    }

    private static List<String> described(AutoScalingClient client, String group) {
        return client.describeNotificationConfigurations(r -> r.autoScalingGroupNames(group))
                .notificationConfigurations().stream()
                .map(AutoScalingNotificationConfigurationIntegrationTest::entry).toList();
    }

    private static String entry(NotificationConfiguration c) {
        return c.autoScalingGroupName() + "|" + c.topicARN() + "|" + c.notificationType();
    }

    private static void createGroup(AutoScalingClient client, String name) {
        String lc = name + "-lc";
        client.createLaunchConfiguration(r -> r.launchConfigurationName(lc)
                .imageId("ami-12345678").instanceType("t3.micro"));
        client.createAutoScalingGroup(r -> r.autoScalingGroupName(name).launchConfigurationName(lc)
                .minSize(0).maxSize(1).desiredCapacity(0)
                .availabilityZones(client.serviceClientConfiguration().region().id() + "a"));
    }
}
