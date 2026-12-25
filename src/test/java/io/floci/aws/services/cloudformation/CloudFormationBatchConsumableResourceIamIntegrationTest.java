package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.batch.BatchClient;
import software.amazon.awssdk.services.batch.model.ConsumableResourceProperties;
import software.amazon.awssdk.services.batch.model.ConsumableResourceRequirement;
import software.amazon.awssdk.services.batch.model.NodeOverrides;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Who may make, change, read and need a consumable resource, by a stack or by the API. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationBatchConsumableResourceIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String TYPE = "AWS::Batch::ConsumableResource";
    private static final String CREATE = "batch:CreateConsumableResource";
    private static final String UPDATE = "batch:UpdateConsumableResource";
    private static final String DELETE = "batch:DeleteConsumableResource";

    private BatchClient batch;

    @BeforeEach
    void open() {
        batch = AwsTestClients.create(BatchClient.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        batch.close();
    }

    @Test
    void aStackMakesAndChangesAResourceOnlyForWhoMayDoSoDirectly() {
        String here = statement("Allow", "batch:*", arn("here"));
        assertCreateRefused(caller(STACKS_ONLY, here), tokens("other", 1, ""), CREATE, arn("other"));
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow(CREATE, DELETE)), tokens("here", 1, "\"team\":\"a\""),
                "batch:TagResource", arn("here"));
        deleteStack(root);
        assertEquals(List.of(), batch.listConsumableResources(all -> { }).consumableResources());

        deploy("CreateStack", caller(STACKS_ONLY, here), tokens("here", 1, "\"team\":\"a\""), "CREATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, allow(CREATE, "batch:TagResource")),
                tokens("here", 2, "\"team\":\"a\""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + UPDATE));
        assertEquals(1L, total("here"));
        // New tags alone don't set the quantity.
        deploy("UpdateStack", caller(STACKS_ONLY, allow("batch:TagResource")), tokens("here", 1, "\"team\":\"b\""),
                "UPDATE_COMPLETE");
        deploy("UpdateStack", caller(STACKS_ONLY, statement("Allow", UPDATE, arn("here"))),
                tokens("here", 2, "\"team\":\"b\""), "UPDATE_COMPLETE");
        assertEquals(2L, total("here"));
        deleteStack(caller(STACKS_ONLY, statement("Allow", DELETE, arn("here"))));
        assertEquals(List.of(), batch.listConsumableResources(all -> { }).consumableResources());
    }

    @Test
    void eachRequestAsksItsOwnActionOnTheResource() {
        batch.createConsumableResource(request -> request.consumableResourceName("other").totalQuantity(3L));
        try (BatchClient client = client(caller(statement("Allow", "batch:*", arn("here"))))) {
            client.createConsumableResource(request -> request.consumableResourceName("here"));
            assertRefused(CREATE, () -> client.createConsumableResource(
                    request -> request.consumableResourceName("more")));
            client.updateConsumableResource(request -> request.consumableResource("here").quantity(1L));
            assertRefused(UPDATE, () -> client.updateConsumableResource(
                    request -> request.consumableResource("other").quantity(1L)));
            client.describeConsumableResource(request -> request.consumableResource(arn("here")));
            assertRefused("batch:DescribeConsumableResource", () -> client.describeConsumableResource(
                    request -> request.consumableResource(arn("other"))));
            client.listJobsByConsumableResource(request -> request.consumableResource("here"));
            assertRefused("batch:ListJobsByConsumableResource", () -> client.listJobsByConsumableResource(
                    request -> request.consumableResource("other")));
            client.deleteConsumableResource(request -> request.consumableResource("here"));
            assertRefused(DELETE, () -> client.deleteConsumableResource(
                    request -> request.consumableResource("other")));
            assertRefused("batch:ListConsumableResources", () -> client.listConsumableResources(all -> { }));
        }
        assertEquals(3L, total("other"));
    }

    @Test
    void aJobAndItsDefinitionNeedOnlyWhatTheirCallerMayUse() {
        String environment = batch.createComputeEnvironment(request -> request.computeEnvironmentName("e")
                .type("UNMANAGED")).computeEnvironmentArn();
        batch.createJobQueue(request -> request.jobQueueName("q").priority(1)
                .computeEnvironmentOrder(order -> order.order(1).computeEnvironment(environment)));
        try (BatchClient client = client(caller(allow("batch:RegisterJobDefinition", "batch:SubmitJob"),
                statement("Deny", "batch:*", arn("closed"))))) {
            register(client, "open");
            assertRefused("batch:RegisterJobDefinition", () -> register(client, "closed"));
            assertRefused("batch:RegisterJobDefinition", () -> registerNodes(client, arn("closed")));
            registerNodes(client, "open");

            client.submitJob(request -> request.jobName("j").jobQueue("q").jobDefinition("d")
                    .consumableResourcePropertiesOverride(needs("open")));
            for (String closed : List.of("closed", arn("closed"))) {
                assertRefused("batch:SubmitJob", () -> client.submitJob(request -> request.jobName("j").jobQueue("q")
                        .jobDefinition("d").consumableResourcePropertiesOverride(needs("open", closed))));
                assertRefused("batch:SubmitJob", () -> client.submitJob(request -> request.jobName("j").jobQueue("q")
                        .jobDefinition("n").nodeOverrides(NodeOverrides.builder().nodePropertyOverrides(node ->
                                node.targetNodes("0").consumableResourcePropertiesOverride(needs(closed))).build())));
            }
        }
    }

    @Test
    void aStacksJobDefinitionNeedsOnlyWhatItsCallerMayUse() {
        String[] caller = {STACKS_ONLY, allow("batch:RegisterJobDefinition", "batch:DeregisterJobDefinition"),
                statement("Deny", "batch:*", arn("closed"))};
        String register = "batch:RegisterJobDefinition";
        assertCreateRefused(caller(caller), containerJob("closed"), register, arn("closed"));
        deleteStack(root);
        assertCreateRefused(caller(caller), nodesJob("closed"), register, arn("closed"));
        deleteStack(root);
        deploy("CreateStack", caller(caller), nodesJob("open"), "CREATE_COMPLETE");
        assertEquals("open", batch.describeJobDefinitions(all -> { }).jobDefinitions().getFirst().nodeProperties()
                .nodeRangeProperties().getFirst().consumableResourceProperties().consumableResourceList().getFirst()
                .consumableResource());
        deploy("UpdateStack", caller(caller), nodesJob("closed"), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString("is not authorized to perform: " + register));
    }

    private static String containerJob(String resource) {
        return resource("AWS::Batch::JobDefinition", "\"Type\":\"container\",\"ContainerProperties\":"
                + "{\"Image\":\"job:latest\"}," + needed(resource));
    }

    private static String nodesJob(String resource) {
        return resource("AWS::Batch::JobDefinition", "\"Type\":\"multinode\",\"NodeProperties\":{\"NumNodes\":1,"
                + "\"MainNode\":0,\"NodeRangeProperties\":[{\"TargetNodes\":\"0:\",\"Container\":"
                + "{\"Image\":\"job:latest\"}," + needed(resource) + "}]}");
    }

    private static String needed(String resource) {
        return "\"ConsumableResourceProperties\":{\"ConsumableResourceList\":[{\"ConsumableResource\":\""
                + resource + "\",\"Quantity\":1}]}";
    }

    private static void register(BatchClient client, String resource) {
        client.registerJobDefinition(request -> request.jobDefinitionName("d").type("container")
                .containerProperties(container -> container.image("job:latest"))
                .consumableResourceProperties(needs(resource)));
    }

    private static void registerNodes(BatchClient client, String resource) {
        client.registerJobDefinition(request -> request.jobDefinitionName("n").type("multinode")
                .nodeProperties(nodes -> nodes.numNodes(1).mainNode(0).nodeRangeProperties(range ->
                        range.targetNodes("0:").container(container -> container.image("job:latest"))
                                .consumableResourceProperties(needs(resource)))));
    }

    private static ConsumableResourceProperties needs(String... resources) {
        return ConsumableResourceProperties.builder().consumableResourceList(Stream.of(resources)
                .map(resource -> ConsumableResourceRequirement.builder()
                        .consumableResource(resource).quantity(1L).build()).toList()).build();
    }

    private long total(String name) {
        return batch.describeConsumableResource(request -> request.consumableResource(name)).totalQuantity();
    }

    private String arn(String name) {
        return "arn:aws:batch:us-east-1:" + account + ":consumable-resource/" + name;
    }

    private static String tokens(String name, long total, String tags) {
        return resource(TYPE, "\"ConsumableResourceName\":\"" + name + "\",\"ResourceType\":\"REPLENISHABLE\","
                + "\"TotalQuantity\":" + total + ",\"Tags\":{" + tags + "}");
    }

    private static void assertRefused(String action, Executable call) {
        assertThat(AwsSdkErrors.assertAwsError("AccessDeniedException", 403, call).getMessage(),
                containsString("is not authorized to perform: " + action));
    }

    private static BatchClient client(Map<String, String> caller) {
        String signed = caller.get("Authorization");
        String id = signed.substring(signed.indexOf("Credential=") + "Credential=".length(), signed.indexOf('/'));
        return AwsTestClients.create(BatchClient.builder(), id, Region.US_EAST_1);
    }
}
