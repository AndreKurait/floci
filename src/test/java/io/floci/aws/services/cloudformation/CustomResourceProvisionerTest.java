package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.cloudformation.provisioners.CfnRollback;
import io.floci.aws.services.cloudformation.provisioners.UpdateCleanupResult;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.sns.SnsService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Hermetic test of the custom-resource provisioning path. The backing Lambda is mocked: when
 * invoked it parses the event, extracts the ResponseURL token, and completes the response store
 * exactly as a real handler's HTTP PUT would. No Docker / Quarkus involved.
 */
class CustomResourceProvisionerTest {

    private static final String SERVICE_TOKEN =
            "arn:aws:lambda:us-east-1:000000000000:function:MyHandler";

    private static final String STACK_ID =
            "arn:aws:cloudformation:us-east-1:000000000000:stack/my-stack/1b2c3d4e-0000-0000-0000-000000000001";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private LambdaService lambdaService;
    private CustomResourceResponseStore store;
    private CfnResourceDispatcher provisioner;
    private SnsService snsService;

    @BeforeEach
    void setUp() {
        lambdaService = mock(LambdaService.class);
        snsService = mock(SnsService.class);
        store = new CustomResourceResponseStore(new ProviderFrameworkDetector(lambdaService));
        provisioner = provisionerWithStore();
    }

    private CfnResourceDispatcher provisionerWithStore() {
        ContainerReachableEndpoint endpoint = mock(ContainerReachableEndpoint.class);
        when(endpoint.baseUrl()).thenReturn("http://floci:4566");
        when(endpoint.customResourceResponseBaseUrl(any())).thenReturn("https://floci:4566");
        return CfnProvisionerFixture.builder()
                .lambda(lambdaService)
                .sns(snsService)
                .objectMapper(mapper)
                .customResourceResponseStore(store)
                .reachableEndpoint(endpoint)
                .build();
    }

    private CloudFormationTemplateEngine engine() {
        return new CloudFormationTemplateEngine("000000000000", "us-east-1", "my-stack",
                STACK_ID, Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), mapper,
                (Function<String, String>) name -> null);
    }

    private ObjectNode props() {
        ObjectNode props = mapper.createObjectNode();
        props.put("ServiceToken", SERVICE_TOKEN);
        props.put("Message", "hi");
        props.put("Prune", true); // CloudFormation stringifies scalars; handler expects "true"
        return props;
    }

    /** Stubs the Lambda to behave like a handler that PUTs a SUCCESS response to the ResponseURL. */
    private void stubHandler(String physicalId, Map<String, String> data) {
        respond(event -> success(physicalId, data));
    }

    /** Stubs the Lambda to PUT, for each event it is sent, the response {@code answer} builds. */
    private void respond(Function<JsonNode, ObjectNode> answer) {
        when(lambdaService.invokeEvent(any(), eq(SERVICE_TOKEN), any()))
                .thenAnswer(inv -> {
                    JsonNode event = mapper.readTree((byte[]) inv.getArgument(2));
                    String responseUrl = event.get("ResponseURL").asString();
                    String token = responseUrl.substring(responseUrl.lastIndexOf('/') + 1);
                    store.complete(token, answer.apply(event));
                    return CompletableFuture.completedFuture(new InvokeResult(200, null, "null".getBytes(), null, "req-1"));
                });
    }

    private ObjectNode success(String physicalId, Map<String, String> data) {
        ObjectNode response = mapper.createObjectNode();
        response.put("Status", "SUCCESS");
        response.put("PhysicalResourceId", physicalId);
        ObjectNode dataNode = response.putObject("Data");
        data.forEach(dataNode::put);
        return response;
    }

    private ObjectNode failed(String reason) {
        ObjectNode response = mapper.createObjectNode();
        response.put("Status", "FAILED");
        response.put("Reason", reason);
        return response;
    }

    private StackResource create() {
        return provisioner.provision("MyCr", "Custom::Test", props(),
                engine(), "us-east-1", "000000000000", "my-stack");
    }

    private StackResource update(StackResource current, String message) {
        ObjectNode changed = props();
        changed.put("Message", message);
        return provisioner.provision("MyCr", "Custom::Test", changed,
                engine(), "us-east-1", "000000000000", "my-stack",
                current.getPhysicalId(), current.getAttributes());
    }

    private static String message(JsonNode event, String properties) {
        return event.path(properties).path("Message").asString(null);
    }

    @Test
    void aHandlerThatAnswersAfterItsInvocationReturnedIsWaitedForUntilServiceTimeout() throws Exception {
        ScheduledExecutorService later = Executors.newSingleThreadScheduledExecutor();
        try {
            when(lambdaService.invokeEvent(any(), eq(SERVICE_TOKEN), any()))
                    .thenAnswer(inv -> {
                        JsonNode event = mapper.readTree((byte[]) inv.getArgument(2));
                        String responseUrl = event.get("ResponseURL").asString();
                        String token = responseUrl.substring(responseUrl.lastIndexOf('/') + 1);
                        later.schedule(() -> store.complete(token, success("late-1", Map.of("K", "v"))),
                                1500, TimeUnit.MILLISECONDS);
                        return CompletableFuture.completedFuture(new InvokeResult(200, null, "null".getBytes(), null, "req-1"));
                    });
            ObjectNode withTimeout = props();
            withTimeout.put("ServiceTimeout", 20);

            StackResource created = provisioner.provision("MyCr", "Custom::Test", withTimeout,
                    engine(), "us-east-1", "000000000000", "my-stack");

            assertEquals("late-1", created.getPhysicalId());
            assertEquals("v", created.getAttributes().get("K"));
        } finally {
            later.shutdownNow();
        }
    }

    /** Lambda repeats a failed asynchronous invocation, so the answer can come from any attempt. */
    @Test
    void anAnswerIsTakenWhenItComesWhateverBecomesOfTheInvocation() {
        CompletableFuture<InvokeResult> running = new CompletableFuture<>();
        InvokeResult failed = new InvokeResult(200, "Unhandled", "{}".getBytes(), null, "req-1");
        for (CompletableFuture<InvokeResult> invocation : List.of(running, CompletableFuture.completedFuture(failed))) {
            when(lambdaService.invokeEvent(any(), eq(SERVICE_TOKEN), any())).thenAnswer(inv -> {
                String responseUrl = mapper.readTree((byte[]) inv.getArgument(2)).get("ResponseURL").asString();
                store.complete(responseUrl.substring(responseUrl.lastIndexOf('/') + 1), success("phys-1", Map.of("K", "v")));
                return invocation;
            });

            StackResource created = create();

            assertEquals("CREATE_COMPLETE", created.getStatus(), created.getStatusReason());
            assertEquals("phys-1", created.getPhysicalId());
        }
        assertFalse(running.isDone(), "the handler may run on after its answer");
    }

    @Test
    void aHandlerWhoseLastAttemptFailsWithoutAnAnswerFailsTheResourceWithItsError() {
        when(lambdaService.invokeEvent(any(), eq(SERVICE_TOKEN), any())).thenReturn(CompletableFuture.completedFuture(
                new InvokeResult(200, "Unhandled", "{\"errorMessage\":\"exit status 1\"}".getBytes(), null, "req-1")));

        StackResource failed = create();

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertTrue(failed.getStatusReason().contains("exit status 1"), failed.getStatusReason());
    }

    @Test
    void serviceTimeoutAlsoEndsTheWaitForAnInvocationThatIsStillRepeated() {
        when(lambdaService.invokeEvent(any(), eq(SERVICE_TOKEN), any())).thenReturn(new CompletableFuture<>());
        ObjectNode withTimeout = props();
        withTimeout.put("ServiceTimeout", 1);

        StackResource failed = provisioner.provision("MyCr", "Custom::Test",
                withTimeout, engine(), "us-east-1", "000000000000", "my-stack");

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertTrue(failed.getStatusReason().contains("ServiceTimeout of 1 seconds"), failed.getStatusReason());
    }

    @Test
    void aHandlerThatNeverAnswersFailsAtItsServiceTimeoutNamingTheRequest() {
        when(lambdaService.invokeEvent(any(), eq(SERVICE_TOKEN), any()))
                .thenReturn(CompletableFuture.completedFuture(new InvokeResult(200, null, "null".getBytes(), null, "req-1")));
        ObjectNode withTimeout = props();
        withTimeout.put("ServiceTimeout", 1);

        long started = System.nanoTime();
        StackResource failed = provisioner.provision("MyCr", "Custom::Test",
                withTimeout, engine(), "us-east-1", "000000000000", "my-stack");

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertTrue(failed.getStatusReason().contains("did not receive a response from your Custom Resource")
                        && failed.getStatusReason().contains("ServiceTimeout of 1 seconds")
                        && failed.getStatusReason().contains("requestId ["), failed.getStatusReason());
        assertTrue(Duration.ofNanos(System.nanoTime() - started).toSeconds() < 8,
                "the wait is the 1 s ServiceTimeout, not the default hour");
    }

    @Test
    void anInvalidServiceTimeoutIsRefusedBeforeAnythingIsSent() {
        for (Object bad : new Object[] {0, 3601, -5, "soon"}) {
            ObjectNode invalid = props();
            if (bad instanceof String text) {
                invalid.put("ServiceTimeout", text);
            } else {
                invalid.put("ServiceTimeout", (int) bad);
            }
            StackResource failed = provisioner.provision("MyCr", "Custom::Test",
                    invalid, engine(), "us-east-1", "000000000000", "my-stack");
            assertEquals("CREATE_FAILED", failed.getStatus(), String.valueOf(bad));
            assertTrue(failed.getStatusReason().contains("invalid ServiceTimeout"), failed.getStatusReason());
        }
        verify(lambdaService, times(0)).invokeEvent(any(), any(), any());
    }

    @Test
    void anSnsTopicServiceTokenReceivesTheRequestAndItsAnswerCompletesTheResource() throws Exception {
        String topic = "arn:aws:sns:us-east-1:000000000000:cr-requests";
        List<JsonNode> published = new ArrayList<>();
        when(snsService.publish(eq(topic), any(), any(String.class), any(), eq("us-east-1"))).thenAnswer(inv -> {
            JsonNode event = mapper.readTree((String) inv.getArgument(2));
            published.add(event);
            String responseUrl = event.get("ResponseURL").asString();
            store.complete(responseUrl.substring(responseUrl.lastIndexOf('/') + 1),
                    success("sns-phys", Map.of("Via", "sns")));
            return "message-id";
        });
        ObjectNode viaTopic = props();
        viaTopic.put("ServiceToken", topic);

        StackResource created = provisioner.provision("MyCr", "Custom::Test", viaTopic,
                engine(), "us-east-1", "000000000000", "my-stack");

        assertEquals("sns-phys", created.getPhysicalId());
        assertEquals("sns", created.getAttributes().get("Via"));
        assertEquals(1, published.size());
        assertEquals("Create", published.get(0).get("RequestType").asString());
        assertEquals(topic, published.get(0).get("ServiceToken").asString());
        verify(lambdaService, times(0)).invokeEvent(any(), any(), any());
    }

    @Test
    void createInvokesHandlerAndCapturesPhysicalIdAndData() {
        stubHandler("phys-123", Map.of("Greeting", "hello"));

        StackResource r = provisioner.provision("MyCr", "Custom::Test", props(),
                engine(), "us-east-1", "000000000000", "my-stack");

        assertEquals("CREATE_COMPLETE", r.getStatus());
        assertEquals("phys-123", r.getPhysicalId());
        assertEquals("hello", r.getAttributes().get("Greeting"));

        // The event carried the expected request shape.
        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invokeEvent(eq("us-east-1"), eq(SERVICE_TOKEN), payload.capture());
        JsonNode event = readEvent(payload);
        assertEquals("Create", event.get("RequestType").asString());
        // The real stack id, so a handler can DescribeStacks(event.StackId).
        assertEquals(STACK_ID, event.get("StackId").asString());
        assertTrue(event.get("ResponseURL").asString().startsWith("https://floci:4566/cfn-response/"));
        assertEquals("hi", event.get("ResourceProperties").get("Message").asString());
        // CloudFormation carries ServiceToken both at the top level and inside ResourceProperties.
        assertEquals(SERVICE_TOKEN, event.get("ServiceToken").asString());
        assertEquals(SERVICE_TOKEN, event.get("ResourceProperties").get("ServiceToken").asString());
        // Scalars are stringified to match CloudFormation (true -> "true"), not native JSON booleans.
        JsonNode prune = event.get("ResourceProperties").get("Prune");
        assertTrue(prune.isString(), "Prune should be stringified");
        assertEquals("true", prune.asString());
    }

    @Test
    void updateInvokesHandlerWithOldResourceProperties() {
        stubHandler("phys-123", Map.of("Greeting", "hello"));

        // Seed the prior create's stashed ResourceProperties so this provision is an Update.
        ObjectNode oldProps = mapper.createObjectNode();
        oldProps.put("ServiceToken", SERVICE_TOKEN);
        oldProps.put("Message", "old");
        Map<String, String> existingAttributes =
                Map.of("__FlociResourceProperties", oldProps.toString());

        StackResource r = provisioner.provision("MyCr", "Custom::Test", props(),
                engine(), "us-east-1", "000000000000", "my-stack", "phys-123", existingAttributes);

        assertEquals("CREATE_COMPLETE", r.getStatus());

        ArgumentCaptor<byte[]> payload = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService).invokeEvent(eq("us-east-1"), eq(SERVICE_TOKEN), payload.capture());
        JsonNode event = readEvent(payload);
        assertEquals("Update", event.get("RequestType").asString());
        assertEquals(STACK_ID, event.get("StackId").asString());
        assertEquals("phys-123", event.get("PhysicalResourceId").asString());
        assertEquals("hi", event.get("ResourceProperties").get("Message").asString());
        // CloudFormation includes the previous properties on Update so handlers can diff.
        assertEquals("old", event.get("OldResourceProperties").get("Message").asString());
    }

    @Test
    void handlerFailureMarksResourceCreateFailed() {
        when(lambdaService.invokeEvent(any(), eq(SERVICE_TOKEN), any()))
                .thenAnswer(inv -> {
                    JsonNode event = mapper.readTree((byte[]) inv.getArgument(2));
                    String responseUrl = event.get("ResponseURL").asString();
                    String token = responseUrl.substring(responseUrl.lastIndexOf('/') + 1);
                    ObjectNode response = mapper.createObjectNode();
                    response.put("Status", "FAILED");
                    response.put("Reason", "boom");
                    store.complete(token, response);
                    return CompletableFuture.completedFuture(new InvokeResult(200, null, "null".getBytes(), null, "req-1"));
                });

        StackResource r = provisioner.provision("MyCr", "Custom::Test", props(),
                engine(), "us-east-1", "000000000000", "my-stack");

        assertEquals("CREATE_FAILED", r.getStatus());
        assertTrue(r.getStatusReason().contains("boom"));
    }

    @Test
    void updateWithUnchangedResolvedPropertiesSkipsHandlerInvocation() {
        stubHandler("phys-123", Map.of("Greeting", "hello"));

        // Initial Create — stashes the resolved ResourceProperties on the resource.
        StackResource created = provisioner.provision("MyCr", "Custom::Test", props(),
                engine(), "us-east-1", "000000000000", "my-stack");
        assertEquals("phys-123", created.getPhysicalId());

        // "Update" with byte-identical resolved properties: real CloudFormation would not send
        // any request to the custom resource at all (UserGuide/template-custom-resources-sns.md:
        // "During a stack update, if no changes are made to a custom resource, CloudFormation
        // will not send any requests to it.").
        StackResource updated = provisioner.provision("MyCr", "Custom::Test", props(),
                engine(), "us-east-1", "000000000000", "my-stack",
                created.getPhysicalId(), created.getAttributes());

        verify(lambdaService, times(1)).invokeEvent(any(), eq(SERVICE_TOKEN), any());
        assertEquals("CREATE_COMPLETE", updated.getStatus());
        assertEquals("phys-123", updated.getPhysicalId());
        assertEquals("hello", updated.getAttributes().get("Greeting"));
    }

    @Test
    void updateWithChangedResolvedPropertiesStillInvokesHandler() {
        stubHandler("phys-123", Map.of("Greeting", "hello"));

        StackResource created = provisioner.provision("MyCr", "Custom::Test", props(),
                engine(), "us-east-1", "000000000000", "my-stack");

        ObjectNode changedProps = props();
        changedProps.put("Message", "bye");
        provisioner.provision("MyCr", "Custom::Test", changedProps,
                engine(), "us-east-1", "000000000000", "my-stack",
                created.getPhysicalId(), created.getAttributes());

        verify(lambdaService, times(2)).invokeEvent(any(), eq(SERVICE_TOKEN), any());
    }

    @Test
    void deleteReinvokesHandlerWithDeleteRequestType() {
        stubHandler("phys-123", Map.of("Greeting", "hello"));
        StackResource r = provisioner.provision("MyCr", "Custom::Test", props(),
                engine(), "us-east-1", "000000000000", "my-stack");

        provisioner.delete(r, "us-east-1");

        ArgumentCaptor<byte[]> payloads = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService, times(2)).invokeEvent(any(), eq(SERVICE_TOKEN), payloads.capture());
        JsonNode deleteEvent = readEvent(() -> payloads.getAllValues().get(1));
        assertEquals("Delete", deleteEvent.get("RequestType").asString());
        assertEquals(STACK_ID, deleteEvent.get("StackId").asString());
        assertEquals("phys-123", deleteEvent.get("PhysicalResourceId").asString());
        assertEquals("hi", deleteEvent.get("ResourceProperties").get("Message").asString());
    }

    /** "If a FAILED response or no response is returned, the operation fails". A function that is gone sends none. */
    @ParameterizedTest
    @CsvSource({"FAILED, still in use", "SILENT, ServiceTimeout of 1 seconds", "GONE, Function not found"})
    void aDeleteThatTheHandlerDoesNotDoFails(String handler, String reason) {
        StackResource r = created();
        r.getAttributes().put("__FlociServiceTimeoutSeconds", "1");
        switch (handler) {
            case "FAILED" -> respond(event -> failed("still in use"));
            case "SILENT" -> when(lambdaService.invokeEvent(any(), eq(SERVICE_TOKEN), any())).thenReturn(
                    CompletableFuture.completedFuture(new InvokeResult(200, null, "null".getBytes(), null, "req-1")));
            default -> when(lambdaService.invokeEvent(any(), eq(SERVICE_TOKEN), any()))
                    .thenThrow(new AwsException("ResourceNotFoundException", "Function not found", 404));
        }

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.delete(r, "us-east-1"));

        assertTrue(failure.getMessage().contains(reason), failure.getMessage());
        assertEquals(400, failure.getHttpStatus(), "a stack takes a resource whose delete answers 404 as gone");
    }

    /** The wait of a Delete is that of a Create: seconds after the function returned, and not the default hour. */
    @Test
    void aDeleteWithoutAServiceTimeoutDoesNotWaitForAnHour() {
        AtomicLong clock = new AtomicLong();
        store = new CustomResourceResponseStore(new ProviderFrameworkDetector(lambdaService),
                () -> clock.getAndAdd(Duration.ofSeconds(11).toNanos()), CompletableFuture::new);
        provisioner = provisionerWithStore();
        when(lambdaService.invokeEvent(any(), eq(SERVICE_TOKEN), any())).thenReturn(
                CompletableFuture.completedFuture(new InvokeResult(200, null, "null".getBytes(), null, "req-1")));

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.delete(created(), "us-east-1"));

        assertTrue(failure.getMessage().contains("No custom-resource activity for PT10S"), failure.getMessage());
    }

    private static StackResource created() {
        StackResource r = new StackResource();
        r.setLogicalId("MyCr");
        r.setResourceType("Custom::Test");
        r.setPhysicalId("phys-123");
        r.getAttributes().put("__FlociServiceToken", SERVICE_TOKEN);
        return r;
    }

    @Test
    void resourceOutsideAStackGetsOneStackIdForCreateAndDelete() {
        stubHandler("phys-123", Map.of());
        // Cloud Control's engine has no stack, so its stack id is not an ARN.
        CloudFormationTemplateEngine standalone = CloudFormationTemplateEngine.standalone(
                "000000000000", "us-east-1", "cloudcontrol", mapper, null);
        StackResource r = provisioner.provision("resource", "Custom::Test", props(),
                standalone, "us-east-1", "000000000000", "cloudcontrol");

        provisioner.delete(r, "us-east-1");

        List<JsonNode> events = capturedEvents(2);
        String createStackId = events.get(0).get("StackId").asString();
        assertTrue(AwsArnUtils.isArnFor(createStackId, "cloudformation"), createStackId);
        assertEquals(createStackId, events.get(1).get("StackId").asString());
    }

    @Test
    void deleteOfAResourceWithNoRecordedStackIdStillSendsAStackArn() {
        stubHandler("phys-123", Map.of());
        // Stashed by a release that did not record the stack id.
        StackResource legacy = new StackResource();
        legacy.setLogicalId("MyCr");
        legacy.setResourceType("Custom::Test");
        legacy.setPhysicalId("phys-123");
        legacy.getAttributes().put("__FlociServiceToken", SERVICE_TOKEN);
        legacy.getAttributes().put("__FlociResourceProperties", props().toString());

        provisioner.delete(legacy, "us-east-1");

        String stackId = capturedEvents(1).get(0).get("StackId").asString();
        assertTrue(AwsArnUtils.isArnFor(stackId, "cloudformation"), stackId);
    }

    @Test
    void changedUpdateRecordsTheRollbackSnapshotBeforeTheHandlerRuns() {
        respond(event -> "Update".equals(event.get("RequestType").asString())
                ? failed("boom") : success("phys-123", Map.of()));

        StackResource updated = update(create(), "bye");

        assertEquals("CREATE_FAILED", updated.getStatus());
        assertTrue(updated.getAttributes().containsKey(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void rollbackUpdateSendsTheOldPropertiesBackToTheSamePhysicalId() {
        respond(event -> {
            String message = message(event, "ResourceProperties");
            return success("phys-123", "bye".equals(message)
                    ? Map.of("Greeting", message, "Farewell", "yes")
                    : Map.of("Greeting", message));
        });
        StackResource created = create();
        String createdStash = created.getAttributes().get("__FlociResourceProperties");
        StackResource updated = update(created, "bye");
        List<String> progress = new ArrayList<>();

        assertTrue(provisioner.rollbackUpdate(updated, "us-east-1", event -> progress.add(event.getResourceStatus())));

        JsonNode rollback = capturedEvents(3).get(2);
        assertEquals("Update", rollback.get("RequestType").asString());
        assertEquals("phys-123", rollback.get("PhysicalResourceId").asString());
        assertEquals("hi", message(rollback, "ResourceProperties"));
        assertEquals("bye", message(rollback, "OldResourceProperties"));
        assertEquals(STACK_ID, rollback.get("StackId").asString());
        assertEquals(List.of("UPDATE_IN_PROGRESS"), progress);
        assertEquals("phys-123", updated.getPhysicalId());
        assertEquals(createdStash, updated.getAttributes().get("__FlociResourceProperties"));
        assertEquals("hi", updated.getAttributes().get("Greeting"));
        assertFalse(updated.getAttributes().containsKey("Farewell"));
        assertFalse(updated.getAttributes().containsKey(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void rollbackUpdateThatTheHandlerFailsThrowsItsReasonAndKeepsTheSnapshot() {
        respond(event -> "bye".equals(message(event, "OldResourceProperties"))
                ? failed("cannot undo") : success("phys-123", Map.of()));
        StackResource updated = update(create(), "bye");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.rollbackUpdate(updated, "us-east-1", event -> { }));

        assertTrue(failure.getMessage().contains("cannot undo"), failure.getMessage());
        assertTrue(updated.getAttributes().containsKey(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void retryOfAFailedRollbackSendsTheSameUpdateAgain() {
        respond(event -> "bye".equals(message(event, "OldResourceProperties"))
                ? failed("cannot undo") : success("phys-123", Map.of()));
        StackResource updated = update(create(), "bye");
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(updated, "us-east-1", event -> { }));

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(updated, "us-east-1", event -> { }));

        JsonNode retry = capturedEvents(4).get(3);
        assertEquals("Update", retry.get("RequestType").asString());
        assertEquals("hi", message(retry, "ResourceProperties"));
        assertEquals("bye", message(retry, "OldResourceProperties"));
    }

    @Test
    void deleteAfterAFailedRollbackCarriesTheOldProperties() {
        // AWS treats the rollback target as the resource's properties even though the handler failed it.
        respond(event -> "bye".equals(message(event, "OldResourceProperties"))
                ? failed("cannot undo") : success("phys-123", Map.of()));
        StackResource updated = update(create(), "bye");
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(updated, "us-east-1", event -> { }));

        provisioner.delete(updated, "us-east-1");

        JsonNode delete = capturedEvents(4).get(3);
        assertEquals("Delete", delete.get("RequestType").asString());
        assertEquals("phys-123", delete.get("PhysicalResourceId").asString());
        assertEquals("hi", message(delete, "ResourceProperties"));
    }

    @Test
    void failedUpdateIsRetainedForRollbackOnlyWhenItReachedTheHandler() {
        respond(event -> "bye".equals(message(event, "ResourceProperties"))
                ? failed("forced failure") : success("phys-123", Map.of()));
        StackResource created = create();

        StackResource failed = update(created, "bye");

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertTrue(provisioner.retainsFailedUpdateState(failed));
        assertFalse(provisioner.retainsFailedUpdateState(created));
    }

    @Test
    void updateThatChangesTheServiceTokenFailsBeforeAnyHandlerIsSent() {
        stubHandler("phys-123", Map.of());
        StackResource created = create();
        ObjectNode otherToken = props();
        otherToken.put("ServiceToken", "arn:aws:lambda:us-east-1:000000000000:function:OtherHandler");

        StackResource failed = provisioner.provision("MyCr", "Custom::Test", otherToken,
                engine(), "us-east-1", "000000000000", "my-stack",
                created.getPhysicalId(), created.getAttributes());

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertEquals("Modifying service token is not allowed.", failed.getStatusReason());
        assertFalse(provisioner.retainsFailedUpdateState(failed));
        verify(lambdaService, times(1)).invokeEvent(any(), any(), any());
    }

    @Test
    void updateOfAResourceWithNoStashedPropertiesHasNothingToRollBack() {
        stubHandler("phys-123", Map.of());
        StackResource created = create();
        created.getAttributes().remove("__FlociResourceProperties");

        StackResource updated = update(created, "bye");

        assertFalse(updated.getAttributes().containsKey(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR));
        assertTrue(provisioner.rollbackUpdate(updated, "us-east-1", event -> { }));
        capturedEvents(2);
    }

    @Test
    void rollbackOfAnUpdateTheHandlerFailedSendsTheAttemptedPropertiesAsOld() {
        respond(event -> "bye".equals(message(event, "ResourceProperties"))
                ? failed("forced failure") : success("phys-123", Map.of()));
        StackResource created = create();
        String createdStash = created.getAttributes().get("__FlociResourceProperties");
        StackResource failed = update(created, "bye");

        assertTrue(provisioner.rollbackUpdate(failed, "us-east-1", event -> { }));

        JsonNode rollback = capturedEvents(3).get(2);
        assertEquals("Update", rollback.get("RequestType").asString());
        assertEquals("phys-123", rollback.get("PhysicalResourceId").asString());
        assertEquals("hi", message(rollback, "ResourceProperties"));
        assertEquals("bye", message(rollback, "OldResourceProperties"));
        assertEquals("phys-123", failed.getPhysicalId());
        assertEquals(createdStash, failed.getAttributes().get("__FlociResourceProperties"));
        assertFalse(failed.getAttributes().containsKey(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void rollbackSendsTheStackIdTheFailedUpdateWasSent() {
        respond(event -> "bye".equals(message(event, "ResourceProperties"))
                ? failed("forced failure") : success("phys-123", Map.of()));
        StackResource created = create();
        created.getAttributes().remove("__FlociStackId");
        StackResource failed = update(created, "bye");

        assertTrue(provisioner.rollbackUpdate(failed, "us-east-1", event -> { }));

        List<JsonNode> events = capturedEvents(3);
        assertEquals(STACK_ID, events.get(1).get("StackId").asString());
        assertEquals(STACK_ID, events.get(2).get("StackId").asString());
    }

    @Test
    void dataUnderTheReservedPrefixIsNotKept() {
        stubHandler("phys-123", Map.of("__FlociStackId", "forged", "Greeting", "hi"));

        StackResource created = create();

        assertEquals(STACK_ID, created.getAttributes().get("__FlociStackId"));
        assertEquals("hi", created.getAttributes().get("Greeting"));
    }

    @Test
    void rollbackOfAReplacingUpdateDeletesTheReplacementAndSendsNoUpdate() {
        respond(event -> {
            String message = message(event, "ResourceProperties");
            return success("bye".equals(message) ? "phys-456" : "phys-123", Map.of("Greeting", message));
        });
        StackResource created = create();
        String createdStash = created.getAttributes().get("__FlociResourceProperties");
        StackResource updated = update(created, "bye");
        assertEquals("phys-456", updated.getPhysicalId());

        assertTrue(provisioner.rollbackUpdate(updated, "us-east-1", event -> { }));

        JsonNode delete = capturedEvents(3).get(2);
        assertEquals("Delete", delete.get("RequestType").asString());
        assertEquals("phys-456", delete.get("PhysicalResourceId").asString());
        assertEquals("bye", message(delete, "ResourceProperties"));
        assertEquals("phys-123", updated.getPhysicalId());
        assertEquals(createdStash, updated.getAttributes().get("__FlociResourceProperties"));
        assertEquals("hi", updated.getAttributes().get("Greeting"));
        assertFalse(updated.getAttributes().containsKey(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void rollbackResponseNamingAnotherPhysicalIdIsTakenAndTheIdSentIsDeleted() {
        respond(event -> success("bye".equals(message(event, "OldResourceProperties"))
                ? "phys-789" : "phys-123", Map.of()));
        StackResource updated = update(create(), "bye");

        assertTrue(provisioner.rollbackUpdate(updated, "us-east-1", event -> { }));

        List<JsonNode> events = capturedEvents(4);
        assertEquals("Update", events.get(2).get("RequestType").asString());
        JsonNode delete = events.get(3);
        assertEquals("Delete", delete.get("RequestType").asString());
        assertEquals("phys-123", delete.get("PhysicalResourceId").asString());
        assertEquals("bye", message(delete, "ResourceProperties"));
        assertEquals("phys-789", updated.getPhysicalId());
    }

    @Test
    void rollbackAfterAnUpdateThatSentNothingSendsNothing() {
        stubHandler("phys-123", Map.of());
        StackResource changed = update(create(), "bye");
        StackResource unchanged = update(changed, "bye");

        assertTrue(provisioner.rollbackUpdate(unchanged, "us-east-1", event -> { }));

        capturedEvents(2);
    }

    @Test
    void committedReplacementSendsTheReplacedIdADeleteWithItsOldProperties() {
        respond(event -> success(replacingId(event), Map.of()));
        StackResource updated = update(create(), "bye");

        assertTrue(provisioner.hasReplacementUpdate(updated));
        assertEquals("phys-123", provisioner.updateCleanupPhysicalId(updated));
        UpdateCleanupResult result = provisioner.completeUpdate(updated, "us-east-1");

        assertTrue(result.applicable());
        assertTrue(result.complete());
        assertEquals("phys-123", result.previousPhysicalId());
        JsonNode delete = capturedEvents(3).get(2);
        assertEquals("Delete", delete.get("RequestType").asString());
        assertEquals("phys-123", delete.get("PhysicalResourceId").asString());
        assertEquals("hi", message(delete, "ResourceProperties"));
        assertEquals(SERVICE_TOKEN, delete.path("ResourceProperties").path("ServiceToken").asString());
        assertFalse(delete.has("OldResourceProperties"));
        assertEquals(STACK_ID, delete.get("StackId").asString());
        assertEquals("phys-456", updated.getPhysicalId());
    }

    @Test
    void cleanupDeleteTheHandlerFailsCountsEachAttemptWithItsReason() {
        respond(event -> "Delete".equals(event.get("RequestType").asString())
                ? failed("still in use") : success(replacingId(event), Map.of()));
        StackResource updated = update(create(), "bye");

        UpdateCleanupResult first = provisioner.completeUpdate(updated, "us-east-1");
        UpdateCleanupResult second = provisioner.completeUpdate(updated, "us-east-1");

        assertTrue(first.applicable());
        assertFalse(first.complete());
        assertEquals("phys-123", first.previousPhysicalId());
        assertEquals(1, first.attempts());
        assertTrue(first.failureReason().contains("still in use"), first.failureReason());
        assertEquals(2, second.attempts());
        capturedEvents(4);
    }

    /** An update that another resource failed and that stays: the stack may still go back to the id it replaced. */
    @Test
    void aReplacedIdOfAFailedUpdateGetsItsDeleteWithTheNextUpdateThatGetsThrough() {
        respond(event -> success("phys-" + message(event, "ResourceProperties"), Map.of()));
        StackResource resource = update(create(), "bye");
        provisioner.oweReplaced(resource);
        resource = update(resource, "ciao");
        provisioner.oweReplaced(resource);
        capturedEvents(3);

        assertTrue(provisioner.hasReplacementUpdate(resource));
        assertEquals("phys-hi", provisioner.updateCleanupPhysicalId(resource));
        assertTrue(provisioner.completeUpdate(resource, "us-east-1").complete());
        provisioner.clearUpdate(resource);

        List<JsonNode> events = capturedEvents(5);
        assertEquals(List.of("phys-hi hi", "phys-bye bye"), events.subList(3, 5).stream().map(event ->
                event.get("PhysicalResourceId").asString() + " " + message(event, "ResourceProperties")).toList());
        assertEquals("phys-ciao", resource.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(resource));
    }

    @Test
    void theIdAResourceWentBackToGetsNoDelete() {
        respond(event -> success("phys-" + message(event, "ResourceProperties"), Map.of()));
        StackResource resource = update(create(), "bye");
        provisioner.oweReplaced(resource);
        resource = update(resource, "hi");

        assertTrue(provisioner.completeUpdate(resource, "us-east-1").complete());

        assertEquals("phys-bye", capturedEvents(4).get(3).get("PhysicalResourceId").asString());
        assertEquals("phys-hi", resource.getPhysicalId());
    }

    @Test
    void clearedReplacementOwesNoCleanup() {
        respond(event -> success(replacingId(event), Map.of()));
        StackResource updated = update(create(), "bye");

        provisioner.clearUpdate(updated);

        assertFalse(provisioner.hasReplacementUpdate(updated));
        assertFalse(updated.getAttributes().containsKey(CfnRollback.CUSTOM_RESOURCE_UPDATE_SNAPSHOT_ATTR));
    }

    @Test
    void replacementUnderUpdateReplacePolicyRetainSendsNoDelete() {
        respond(event -> success(replacingId(event), Map.of()));
        StackResource updated = update(create(), "bye");
        updated.setUpdateReplacePolicy("Retain");

        assertTrue(provisioner.hasReplacementUpdate(updated));
        assertNull(provisioner.updateCleanupPhysicalId(updated));
        UpdateCleanupResult result = provisioner.completeUpdate(updated, "us-east-1");

        assertTrue(result.applicable());
        assertTrue(result.complete());
        capturedEvents(2);
    }

    @Test
    void committedInPlaceUpdateOwesNoCleanup() {
        stubHandler("phys-123", Map.of());
        StackResource updated = update(create(), "bye");

        assertFalse(provisioner.hasReplacementUpdate(updated));
        assertNull(provisioner.updateCleanupPhysicalId(updated));
        UpdateCleanupResult result = provisioner.completeUpdate(updated, "us-east-1");

        assertTrue(result.applicable());
        assertTrue(result.complete());
        assertNull(result.previousPhysicalId());
        capturedEvents(2);
    }

    /** The id a handler that replaces its resource on the "bye" update answers. */
    private static String replacingId(JsonNode event) {
        return "bye".equals(message(event, "ResourceProperties")) ? "phys-456" : "phys-123";
    }

    private List<JsonNode> capturedEvents(int count) {
        ArgumentCaptor<byte[]> payloads = ArgumentCaptor.forClass(byte[].class);
        verify(lambdaService, times(count)).invokeEvent(any(), eq(SERVICE_TOKEN), payloads.capture());
        List<JsonNode> events = new ArrayList<>();
        for (byte[] payload : payloads.getAllValues()) {
            events.add(readEvent(() -> payload));
        }
        return events;
    }

    private JsonNode readEvent(ArgumentCaptor<byte[]> captor) {
        return readEvent(captor::getValue);
    }

    private JsonNode readEvent(Supplier<byte[]> supplier) {
        try {
            return mapper.readTree(supplier.get());
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }
}
