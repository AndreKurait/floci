package io.floci.aws.services.lambda;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.services.sqs.SqsService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.LambdaCodeFixtures;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SqsTestQueue;
import io.floci.aws.testing.StartGate;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.lambda.LambdaClient;
import software.amazon.awssdk.services.lambda.model.EventSourceMappingConfiguration;
import software.amazon.awssdk.services.lambda.model.InvalidParameterValueException;
import software.amazon.awssdk.services.lambda.model.ResourceConflictException;

import java.net.URI;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.UniqueNames.Hex8.suffix;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A function has one mapping of a queue: CreateEventSourceMapping refuses another with the answer AWS's evaluation
 * suite records (https://github.com/aws/aws-emulator-evaluation-suite,
 * "create-event-source-mapping-duplicate-conflict").
 */
@QuarkusTest
class SqsEventSourceMappingConflictIntegrationTest {

    private static final String ACCOUNT = "741681430003";
    private static final Region REGION = Region.US_EAST_1;

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    SqsService queues;

    @Inject
    EsmStore mappings;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private LambdaClient lambda;
    private String function;
    private String queueArn;

    @BeforeEach
    void prepare() {
        lambda = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, REGION, endpoint);
        cleanup.register(lambda::close);
        function = "esm-conflict-" + suffix();
        lambda.createFunction(r -> r.functionName(function).runtime("nodejs22.x").handler("index.handler")
                .role("arn:aws:iam::" + ACCOUNT + ":role/lambda")
                .code(code -> code.zipFile(SdkBytes.fromByteArray(LambdaCodeFixtures.nodeJsZip(
                        "exports.handler = async () => 'ok';")))));
        cleanup.register(() -> lambda.deleteFunction(r -> r.functionName(function)));
        cleanup.register(() -> mapped().forEach(this::delete));
        queueArn = queue();
    }

    @Test
    void aSecondMappingOfTheQueueIsRefusedUntilTheFirstIsDeleted() {
        String first = map(function, queueArn);

        assertRefused(first, function);
        assertRefused(first, "arn:aws:lambda:" + REGION.id() + ":" + ACCOUNT + ":function:" + function);
        assertEquals(Set.of(first), mapped());

        delete(first);
        assertEquals(Set.of(map(function, queueArn)), mapped());
    }

    /** A mapping is made in the Region its request is sent to and checked in, never in that of the ARNs it gives. */
    @Test
    void aFunctionAndAQueueOfAnotherRegionAreNotMapped() {
        try (LambdaClient elsewhere = AwsTestClients.create(LambdaClient.builder(), ACCOUNT, Region.EU_WEST_1,
                endpoint)) {
            String arn = "arn:aws:lambda:" + REGION.id() + ":" + ACCOUNT + ":function:" + function;

            InvalidParameterValueException refused = assertThrows(InvalidParameterValueException.class,
                    () -> elsewhere.createEventSourceMapping(r -> r.functionName(arn).eventSourceArn(queueArn)));

            assertEquals("Region 'us-east-1' in ARN does not match request region 'eu-west-1'",
                    refused.awsErrorDetails().errorMessage());
            assertEquals(Set.of(), mapped());
        }
    }

    @Test
    void anotherQueueAndAnAliasOfTheFunctionAreMappedBesideIt() {
        String version = lambda.publishVersion(r -> r.functionName(function)).version();
        lambda.createAlias(r -> r.functionName(function).name("live").functionVersion(version));
        String first = map(function, queueArn);

        String ofTheAlias = map(function + ":live", queueArn);
        String ofAnotherQueue = map(function, queue());

        assertEquals(Set.of(first, ofTheAlias, ofAnotherQueue), mapped());
        assertRefused(ofTheAlias, function + ":live");
    }

    @Test
    void twoMappingsStoredBeforeTheCheckAreStillUpdatedAndDeleted() {
        String first = map(function, queueArn);
        EventSourceMapping stored = JacksonConfig.jsonMapper().convertValue(
                mappings.getForAccount(ACCOUNT, first).orElseThrow(), EventSourceMapping.class);
        String second = UUID.randomUUID().toString();
        stored.setUuid(second);
        mappings.saveForAccount(ACCOUNT, stored);
        assertEquals(Set.of(first, second), mapped());

        for (String uuid : List.of(first, second)) {
            assertEquals(5, lambda.updateEventSourceMapping(r -> r.uuid(uuid).batchSize(5)).batchSize());
        }
        delete(first);
        assertRefused(second, function);
        delete(second);
        assertEquals(Set.of(map(function, queueArn)), mapped());
    }

    @Test
    void ofMappingsCreatedAtOnceOneIsStored() throws InterruptedException {
        StartGate.Results<String> results = StartGate.runConcurrently(8, task -> map(function, queueArn));

        assertEquals(Set.of(results.values().stream().filter(Objects::nonNull).findFirst().orElseThrow()), mapped());
        assertEquals(7, results.errors().size());
        results.errors().forEach(error -> assertInstanceOf(ResourceConflictException.class, error));
    }

    /** CloudFormation makes what a template adds before it deletes what the template no longer has. */
    @Test
    void aStackUpdateThatRenamesTheMappingIsRolledBackAndKeepsIt() {
        CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION, endpoint);
        cleanup.register(stacks::close);
        String stack = "esm-conflict-" + suffix();
        cleanup.register(() -> CfnStackWaits.deleteStack(stacks, stack));
        CfnStackWaits.createStack(stacks, stack, template("Mapping", queueArn, 5, ""), "CREATE_COMPLETE");
        Set<String> before = mapped();
        CfnStackWaits.updateStack(stacks, stack, template("Mapping", queueArn, 6, ""), "UPDATE_COMPLETE");

        CfnStackWaits.updateStack(stacks, stack, template("Renamed", queueArn, 6, ""), "UPDATE_ROLLBACK_COMPLETE");

        assertThat(CfnStackWaits.failedResourceReason(stack, auth(ACCOUNT, REGION.id(), "cloudformation")),
                containsString(conflict(before.iterator().next())));
        assertEquals(before, mapped());
    }

    @Test
    void aStackUpdateToAnotherQueueReplacesTheMappingAndAFailedOneKeepsIt() {
        CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT, REGION, endpoint);
        cleanup.register(stacks::close);
        String stack = "esm-replaced-" + suffix();
        cleanup.register(() -> CfnStackWaits.deleteStack(stacks, stack));
        String otherQueue = queue();
        CfnStackWaits.createStack(stacks, stack, template("Mapping", queueArn, 5, ""), "CREATE_COMPLETE");
        Set<String> before = mapped();

        CfnStackWaits.updateStack(stacks, stack, template("Mapping", otherQueue, 5,
                CfnStackWaits.failingResourceAfter("Mapping")), "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(before, mapped());

        CfnStackWaits.updateStack(stacks, stack, template("Mapping", otherQueue, 5, ""), "UPDATE_COMPLETE");
        List<EventSourceMappingConfiguration> after =
                lambda.listEventSourceMappings(r -> r.functionName(function)).eventSourceMappings();
        assertEquals(List.of(otherQueue), after.stream().map(EventSourceMappingConfiguration::eventSourceArn).toList());
        assertNotEquals(before, mapped());
    }

    private String template(String logicalId, String queue, int batchSize, String moreResources) {
        return """
                {"Resources": {"%s": {"Type": "AWS::Lambda::EventSourceMapping", "Properties": {
                  "FunctionName": "%s", "EventSourceArn": "%s", "BatchSize": %d, "Enabled": false}}%s}}
                """.formatted(logicalId, function, queue, batchSize, moreResources);
    }

    private void assertRefused(String existing, String functionName) {
        ResourceConflictException refused =
                assertThrows(ResourceConflictException.class, () -> map(functionName, queueArn));
        assertEquals(409, refused.statusCode());
        assertEquals(conflict(existing), refused.awsErrorDetails().errorMessage());
    }

    private String conflict(String existing) {
        return "An event source mapping with SQS arn (\" " + queueArn + " \") and function (\" " + function
                + " \") already exists. Please update or delete the existing mapping with UUID " + existing;
    }

    private String map(String functionName, String queue) {
        return lambda.createEventSourceMapping(r -> r.functionName(functionName).eventSourceArn(queue).enabled(false))
                .uuid();
    }

    private Set<String> mapped() {
        return lambda.listEventSourceMappings(r -> r.functionName(function)).eventSourceMappings().stream()
                .map(EventSourceMappingConfiguration::uuid).collect(Collectors.toSet());
    }

    private void delete(String uuid) {
        lambda.deleteEventSourceMapping(r -> r.uuid(uuid));
    }

    private String queue() {
        SqsTestQueue queue = SqsTestQueue.create(queues, ACCOUNT, REGION.id(), "esm-conflict-");
        cleanup.register(queue::delete);
        return queue.arn();
    }
}
