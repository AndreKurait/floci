package io.floci.aws.services.autoscaling;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.autoscaling.AutoScalingClient;
import software.amazon.awssdk.services.autoscaling.model.AutoScalingGroup;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Instance;
import software.amazon.awssdk.services.eventbridge.EventBridgeClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.Message;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.function.Consumer;
import java.util.stream.Collectors;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A group whose success events a rule sends to a queue, in an account of its own; for mock and native EC2. */
final class AutoScalingEventSdkFixture implements AutoCloseable {
    static final String LAUNCH = "EC2 Instance Launch Successful";
    static final String TERMINATE = "EC2 Instance Terminate Successful";
    static final String NAME = "asg-events";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    final AutoScalingClient scaling;
    final Ec2Client ec2;
    final EventBridgeClient events;
    final Set<String> instances = new LinkedHashSet<>();
    Consumer<JsonNode> onEvent = ignored -> {
        // Native-profile tests inspect physical instance cleanup at event receipt.
    };
    /** Runs before each check of {@link #until}; a test may run the reconciler here instead of waiting for it. */
    Runnable beforeCheck = () -> {
        // By default the background reconciler, every ten seconds, moves the group.
    };
    private final String account;
    private final Region region;
    private final SqsClient sqs;
    private final List<JsonNode> messages = new ArrayList<>();
    private final Set<String> eventIds = new HashSet<>();
    private String groupArn;
    private String queueUrl;

    AutoScalingEventSdkFixture(String account, Region region) {
        this.account = account;
        this.region = region;
        scaling = AwsTestClients.create(AutoScalingClient.builder(), account, region);
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, region);
        events = AwsTestClients.create(EventBridgeClient.builder(), account, region);
        sqs = AwsTestClients.create(SqsClient.builder(), account, region);
    }

    void create(String image) {
        queueUrl = sqs.createQueue(b -> b.queueName(NAME)).queueUrl();
        String ruleArn = rule("\"" + LAUNCH + "\",\"" + TERMINATE + "\"");
        assertEquals(arn("events", "rule/" + NAME), ruleArn);
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"events.amazonaws.com"},
                "Action":"sqs:SendMessage","Resource":"%s","Condition":{"ArnEquals":{"aws:SourceArn":"%s"}}}]}
                """.formatted(arn("sqs", NAME), ruleArn);
        sqs.setQueueAttributes(b -> b.queueUrl(queueUrl).attributes(Map.of(QueueAttributeName.POLICY, policy)));
        assertEquals(0, events.putTargets(b -> b.rule(NAME).targets(t -> t.id("queue").arn(arn("sqs", NAME))))
                .failedEntryCount());
        scaling.createLaunchConfiguration(b -> b.launchConfigurationName(NAME).imageId(image)
                .instanceType("t3.micro"));
        scaling.createAutoScalingGroup(b -> b.autoScalingGroupName(NAME).launchConfigurationName(NAME)
                .minSize(0).maxSize(2).desiredCapacity(0).availabilityZones(region.id() + "a"));
        groupArn = group().autoScalingGroupARN();
        assertTrue(groupArn.startsWith(arn("autoscaling", "autoScalingGroup:")));
    }

    /** Creates the group's rule, or changes it, for {@code detailTypes}, a list of JSON strings. */
    String rule(String detailTypes) {
        return events.putRule(b -> b.name(NAME).eventPattern("""
                {"source":["aws.autoscaling"],"detail-type":[%s],"detail":{"AutoScalingGroupName":["%s"]}}
                """.formatted(detailTypes, NAME))).ruleArn();
    }

    void desired(int capacity) {
        scaling.setDesiredCapacity(b -> b.autoScalingGroupName(NAME).desiredCapacity(capacity)
                .honorCooldown(false));
    }

    AutoScalingGroup group() {
        AutoScalingGroup group = scaling.describeAutoScalingGroups(b -> b.autoScalingGroupNames(NAME))
                .autoScalingGroups().getFirst();
        group.instances().forEach(i -> instances.add(i.instanceId()));
        return group;
    }

    List<String> ready(int count) {
        until(() -> {
            AutoScalingGroup group = group();
            return group.instances().size() == count
                    && group.instances().stream().allMatch(i -> "InService".equals(i.lifecycleStateAsString()));
        });
        return group().instances().stream().map(i -> i.instanceId()).sorted().toList();
    }

    /** Raises the capacity to one and returns the instance after its launch event. */
    String launchOne() {
        desired(1);
        String instance = ready(1).getFirst();
        receive(LAUNCH, Set.of(instance));
        return instance;
    }

    String state(String instance) {
        return ec2.describeInstances(b -> b.instanceIds(instance)).reservations().getFirst()
                .instances().getFirst().state().nameAsString();
    }

    void receive(String type, Set<String> expectedIds) {
        int offset = messages.size();
        until(() -> {
            drain();
            return instancesOf(type, offset).equals(expectedIds);
        });
        assertEquals(expectedIds.size(), messages.stream().skip(offset)
                .filter(e -> type.equals(e.path("detail-type").asText())).count());
    }

    /** Waits until another instance has taken {@code original}'s place, with one event for each of the two. */
    void receiveReplacement(String original) {
        int offset = messages.size();
        until(() -> group().instances().size() == 1
                && !original.equals(group().instances().getFirst().instanceId()));
        String replacement = ready(1).getFirst();
        until(() -> {
            drain();
            return instancesOf(TERMINATE, offset).contains(original)
                    && instancesOf(LAUNCH, offset).contains(replacement);
        });
        assertEquals(2, messages.size() - offset);
        assertEquals("terminated", state(original));
        assertEquals("running", state(replacement));
    }

    private Set<String> instancesOf(String type, int offset) {
        return messages.stream().skip(offset).filter(e -> type.equals(e.path("detail-type").asText()))
                .map(e -> e.path("detail").path("EC2InstanceId").asText()).collect(Collectors.toSet());
    }

    /** No success event for two seconds, for an unchanged or rejected lifecycle state. */
    void quiet() {
        int before = messages.size();
        Instant end = Instant.now().plusSeconds(2);
        await().pollInSameThread().pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(200)).until(() -> {
            drain();
            assertEquals(before, messages.size());
            return Instant.now().isAfter(end);
        });
    }

    private void drain() {
        for (Message message : sqs.receiveMessage(b -> b.queueUrl(queueUrl).maxNumberOfMessages(10)
                .waitTimeSeconds(0)).messages()) {
            JsonNode event = MAPPER.readTree(message.body());
            assertEquals("0", event.path("version").asText());
            assertEquals("aws.autoscaling", event.path("source").asText());
            assertEquals(account, event.path("account").asText());
            assertEquals(region.id(), event.path("region").asText());
            assertNotNull(Instant.parse(event.path("time").asText()));
            String type = event.path("detail-type").asText();
            assertTrue(Set.of(LAUNCH, TERMINATE).contains(type));
            JsonNode detail = event.path("detail");
            assertEquals(NAME, detail.path("AutoScalingGroupName").asText());
            String id = detail.path("EC2InstanceId").asText();
            assertTrue(id.startsWith("i-"));
            instances.add(id);
            assertEquals(groupArn, event.path("resources").get(0).asText());
            assertEquals(arn("ec2", "instance/" + id), event.path("resources").get(1).asText());
            assertEquals(type.equals(LAUNCH) ? "EC2" : "AutoScalingGroup", detail.path("Origin").asText());
            assertEquals(type.equals(LAUNCH) ? "AutoScalingGroup" : "EC2", detail.path("Destination").asText());
            assertFalse(detail.path("ActivityId").asText().isBlank());
            assertTrue(scaling.describeScalingActivities(b -> b.autoScalingGroupName(NAME)
                    .includeDeletedGroups(true)).activities().stream()
                    .anyMatch(activity -> detail.path("ActivityId").asText().equals(activity.activityId())),
                    "Event ActivityId names an actual recorded scaling activity");
            assertFalse(detail.path("RequestId").asText().isBlank());
            assertFalse(Instant.parse(detail.path("EndTime").asText())
                    .isBefore(Instant.parse(detail.path("StartTime").asText())));
            onEvent.accept(event);
            if (eventIds.add(event.path("id").asText())) {
                messages.add(event);
            }
            sqs.deleteMessage(b -> b.queueUrl(queueUrl).receiptHandle(message.receiptHandle()));
        }
    }

    void deleteGroup() {
        scaling.deleteAutoScalingGroup(b -> b.autoScalingGroupName(NAME).forceDelete(true));
        until(() -> scaling.describeAutoScalingGroups().autoScalingGroups().isEmpty());
    }

    void until(Callable<Boolean> condition) {
        await("the group's lifecycle").atMost(Duration.ofSeconds(90)).pollInSameThread().pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(200)).until(() -> {
                    beforeCheck.run();
                    return condition.call();
                });
    }

    private String arn(String service, String resource) {
        return "arn:aws:" + service + ":" + region.id() + ":" + account + ":" + resource;
    }

    /** Leaves no group for the reconciler and no native instance behind. */
    @Override
    public void close() {
        try (scaling; ec2; events; sqs) {
            if (!scaling.describeAutoScalingGroups().autoScalingGroups().isEmpty()) {
                deleteGroup();
            }
            List<String> left = running();
            if (!left.isEmpty()) {
                ec2.terminateInstances(b -> b.instanceIds(left));
            }
            until(() -> running().isEmpty());
        }
    }

    private List<String> running() {
        return ec2.describeInstances().reservations().stream().flatMap(r -> r.instances().stream())
                .filter(i -> !"terminated".equals(i.state().nameAsString())).map(Instance::instanceId).toList();
    }
}
