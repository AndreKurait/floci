package io.floci.aws.services.batch;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.ConsumableResourceProperties;
import software.amazon.awssdk.services.batch.model.ConsumableResourceSummary;
import software.amazon.awssdk.services.batch.model.DescribeConsumableResourceResponse;
import software.amazon.awssdk.services.batch.model.JobDetail;
import software.amazon.awssdk.services.batch.model.JobStatus;
import software.amazon.awssdk.services.batch.model.ListConsumableResourcesResponse;
import software.amazon.awssdk.services.batch.model.ListJobsByConsumableResourceSummary;

import java.time.Duration;
import java.util.List;
import java.util.Map;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Consumable resources and the jobs that wait for them, by the AWS SDK. */
@QuarkusTest
class BatchConsumableResourceIntegrationTest {

    private static final String ACCOUNT = "555566668160";
    private static final String ARN = "arn:aws:batch:us-east-1:" + ACCOUNT + ":consumable-resource/";

    private BatchClient batch;

    @BeforeEach
    void open() {
        batch = AwsTestClients.create(BatchClient.builder(), ACCOUNT, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        batch.close();
    }

    @Test
    void aResourceIsMadeReadChangedTaggedAndDeleted() {
        String arn = ARN + "seats";
        assertEquals(arn, batch.createConsumableResource(request -> request.consumableResourceName("seats")
                .totalQuantity(4L).tags(Map.of("team", "red"))).consumableResourceArn());
        AwsSdkErrors.assertAwsError("ClientException", 409,
                () -> batch.createConsumableResource(request -> request.consumableResourceName("seats")));

        DescribeConsumableResourceResponse made = describe("seats");
        assertEquals(made.toString(), describe(arn).toString());
        assertEquals(List.of("seats", arn, "REPLENISHABLE", 4L, 0L, 4L, Map.of("team", "red")),
                List.of(made.consumableResourceName(), made.consumableResourceArn(), made.resourceType(),
                        made.totalQuantity(), made.inUseQuantity(), made.availableQuantity(), made.tags()));
        assertTrue(made.createdAt() > 0);

        assertEquals(7L, batch.updateConsumableResource(request -> request.consumableResource("seats")
                .operation("ADD").quantity(3L)).totalQuantity());
        batch.tagResource(request -> request.resourceArn(arn).tags(Map.of("cost", "1")));
        batch.untagResource(request -> request.resourceArn(arn).tagKeys("team"));
        assertEquals(Map.of("cost", "1"), batch.listTagsForResource(request -> request.resourceArn(arn)).tags());
        assertEquals(7L, describe("seats").totalQuantity());
        assertEquals(made.createdAt(), describe("seats").createdAt());

        try (BatchClient west = AwsTestClients.create(BatchClient.builder(), ACCOUNT, Region.US_WEST_2)) {
            AwsSdkErrors.assertAwsError("ClientException", 400,
                    () -> west.describeConsumableResource(request -> request.consumableResource(arn)));
        }
        batch.deleteConsumableResource(request -> request.consumableResource("seats"));
        AwsSdkErrors.assertAwsError("ClientException", 400, () -> describe("seats"));
    }

    @Test
    void theListIsFilteredByNameAndComesInPages() {
        for (String name : List.of("list-a", "list-b", "other-list")) {
            batch.createConsumableResource(request -> request.consumableResourceName(name)
                    .resourceType("NON_REPLENISHABLE").totalQuantity(1L));
        }
        assertEquals(List.of("list-a", "list-b"), names(named("LIST-*", null, null)));
        assertEquals(List.of("list-b"), names(named("list-B", null, null)));
        assertEquals(List.of(), names(named("list", null, null)));

        ListConsumableResourcesResponse first = named("list-*", 1, null);
        assertEquals(List.of("list-a"), names(first));
        ListConsumableResourcesResponse second = named("list-*", 1, first.nextToken());
        assertEquals(List.of("list-b"), names(second));
        assertNull(second.nextToken());
        ConsumableResourceSummary listed = first.consumableResources().getFirst();
        assertEquals(List.of(ARN + "list-a", "NON_REPLENISHABLE", 1L, 0L), List.of(listed.consumableResourceArn(),
                listed.resourceType(), listed.totalQuantity(), listed.inUseQuantity()));
    }

    @Test
    void aJobWaitsForWhatItsDefinitionOrItsRequestNeeds() {
        batch.createConsumableResource(request -> request.consumableResourceName("tokens")
                .resourceType("NON_REPLENISHABLE").totalQuantity(1L));
        String environment = batch.createComputeEnvironment(request -> request.computeEnvironmentName("waits")
                .type("UNMANAGED")).computeEnvironmentArn();
        batch.createJobQueue(request -> request.jobQueueName("waits").priority(1)
                .computeEnvironmentOrder(order -> order.order(1).computeEnvironment(environment)));
        batch.registerJobDefinition(request -> request.jobDefinitionName("waits").type("container")
                .containerProperties(container -> container.image("job:latest"))
                .consumableResourceProperties(needs("tokens", 2)));
        assertEquals(needs("tokens", 2), batch.describeJobDefinitions(request -> request.jobDefinitionName("waits"))
                .jobDefinitions().getFirst().consumableResourceProperties());

        String waits = submit("two", null);
        String runs = submit("one", needs("absent", 0));
        assertEquals(JobStatus.RUNNABLE, job(waits).status());
        assertEquals(needs("tokens", 2), job(waits).consumableResourceProperties());
        assertEquals(JobStatus.SUCCEEDED, job(runs).status());

        List<ListJobsByConsumableResourceSummary> listed = batch.listJobsByConsumableResource(request ->
                request.consumableResource("tokens")
                        .filters(filter -> filter.name("JOB_STATUS").values("RUNNABLE"))).jobs();
        assertEquals(1, listed.size());
        assertEquals(List.of("two", "RUNNABLE", 2L, needs(ARN + "tokens", 2)), List.of(listed.getFirst().jobName(),
                listed.getFirst().jobStatus(), listed.getFirst().quantity(),
                listed.getFirst().consumableResourceProperties()));

        batch.updateConsumableResource(request -> request.consumableResource("tokens").operation("ADD").quantity(2L));
        await().atMost(Duration.ofSeconds(20)).until(() -> job(waits).status() == JobStatus.SUCCEEDED);
        assertEquals(List.of(1L, 0L, 1L), List.of(describe("tokens").totalQuantity(),
                describe("tokens").inUseQuantity(), describe("tokens").availableQuantity()));
    }

    private static ConsumableResourceProperties needs(String resource, long quantity) {
        return ConsumableResourceProperties.builder()
                .consumableResourceList(need -> need.consumableResource(resource).quantity(quantity)).build();
    }

    private String submit(String name, ConsumableResourceProperties needs) {
        return batch.submitJob(request -> request.jobName(name).jobQueue("waits").jobDefinition("waits")
                .consumableResourcePropertiesOverride(needs)).jobId();
    }

    private JobDetail job(String id) {
        return batch.describeJobs(request -> request.jobs(id)).jobs().getFirst();
    }

    private DescribeConsumableResourceResponse describe(String resource) {
        return batch.describeConsumableResource(request -> request.consumableResource(resource));
    }

    private ListConsumableResourcesResponse named(String name, Integer max, String token) {
        return batch.listConsumableResources(request -> request.maxResults(max).nextToken(token)
                .filters(filter -> filter.name("CONSUMABLE_RESOURCE_NAME").values(name)));
    }

    private static List<String> names(ListConsumableResourcesResponse listed) {
        return listed.consumableResources().stream().map(ConsumableResourceSummary::consumableResourceName).toList();
    }
}
