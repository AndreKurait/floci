package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.lambda.model.EventSourceMapping;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static io.floci.aws.testing.InlineMocks.inlineMock;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class LambdaEventSourceMappingCfnProvisionerTest {

    private static final List<String> CLEARABLE_OPTIONS = List.of(
            "MaximumBatchingWindowInSeconds", "MaximumRetryAttempts", "MaximumRecordAgeInSeconds",
            "BisectBatchOnFunctionError", "FilterCriteria", "DestinationConfig", "ScalingConfig", "MetricsConfig");

    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:";
    private static final String STREAM = "arn:aws:kinesis:us-east-1:000000000000:stream/orders";
    private static final Caller CALLER = Caller.role("arn:aws:iam::000000000000:role/stack");

    private final LambdaService lambdaService = mock(LambdaService.class);
    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private final LambdaEventSourceMappingCfnProvisioner provisioner =
            new LambdaEventSourceMappingCfnProvisioner(lambdaService, operationCaller);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    LambdaEventSourceMappingCfnProvisionerTest() {
        when(operationCaller.caller("us-east-1")).thenReturn(CALLER);
        when(lambdaService.updateEventSourceMapping(anyString(), any(), any()))
                .thenAnswer(inv -> storedMapping(inv.getArgument(0), "us-east-1"));
    }

    private static EventSourceMapping storedMapping(String uuid, String region) {
        EventSourceMapping esm = new EventSourceMapping();
        esm.setUuid(uuid);
        esm.setRegion(region);
        esm.setAccountId("000000000000");
        return esm;
    }

    private ProvisionContext ctx() {
        return ctx(false, null);
    }

    private ProvisionContext ctx(boolean isUpdate, String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            if (node == null) {
                return null;
            }
            if (node.isObject() && node.has("Ref")) {
                return "resolved-" + node.get("Ref").asString();
            }
            if (node.isObject() && node.has("Fn::GetAtt")) {
                JsonNode getAtt = node.get("Fn::GetAtt");
                return "resolved-" + getAtt.get(0).asString() + "." + getAtt.get(1).asString();
            }
            return node.asString();
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> resolveMockNode((JsonNode) inv.getArgument(0), engine));

        ProvisionContext context = inlineMock(ProvisionContext.class);
        when(context.engine()).thenReturn(engine);
        when(context.region()).thenReturn("us-east-1");
        when(context.accountId()).thenReturn("000000000000");
        when(context.stackName()).thenReturn("test-stack");
        when(context.isUpdate()).thenReturn(isUpdate);
        when(context.priorPhysicalId()).thenReturn(priorPhysicalId);

        when(context.resolveOptional(any(), anyString())).thenAnswer(inv -> {
            JsonNode props = inv.getArgument(0);
            String propName = inv.getArgument(1);
            return (props != null && props.has(propName)) ? engine.resolve(props.get(propName)) : null;
        });
        when(context.resolveTags(any(), anyString())).thenAnswer(inv ->
                ProvisionContext.resolveTags(inv.getArgument(0), inv.getArgument(1), engine));
        when(context.givenTags(any(), any())).thenAnswer(inv -> inv.getArgument(1));
        when(context.resolveStringList(any(), anyString())).thenAnswer(inv -> {
            JsonNode props = inv.getArgument(0);
            String propName = inv.getArgument(1);
            if (props == null || !props.has(propName) || !props.get(propName).isArray()) {
                return List.of();
            }
            List<String> list = new ArrayList<>();
            for (JsonNode elem : props.get(propName)) {
                list.add(elem.isString() ? elem.asString() : engine.resolve(elem));
            }
            return list;
        });

        return context;
    }

    private JsonNode resolveMockNode(JsonNode node, CloudFormationTemplateEngine engine) {
        if (node == null || node.isNull() || node.isMissingNode() || node.isValueNode()) {
            return node;
        }
        if (node.isObject()) {
            if (node.has("Ref") || node.has("Fn::GetAtt")) {
                return mapper.getNodeFactory().textNode(engine.resolve(node));
            }
            ObjectNode resolved = mapper.createObjectNode();
            node.properties().iterator().forEachRemaining(e -> resolved.set(e.getKey(), resolveMockNode(e.getValue(), engine)));
            return resolved;
        }
        if (node.isArray()) {
            ArrayNode arr = mapper.createArrayNode();
            for (JsonNode item : node) {
                arr.add(resolveMockNode(item, engine));
            }
            return arr;
        }
        return node;
    }

    @Test
    void resourceTypesReturnsEventSourceMapping() {
        assertEquals(Set.of("AWS::Lambda::EventSourceMapping"), provisioner.resourceTypes());
    }

    @Test
    void provisionCreatesConventionalEventSourceMapping() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:my-queue");
        props.put("BatchSize", "5");
        props.put("Enabled", "true");
        props.put("StartingPosition", "TRIM_HORIZON");

        EventSourceMapping esm = storedMapping("test-esm-uuid-1234", "us-east-1");
        when(lambdaService.createEventSourceMapping(eq("us-east-1"), any(), any())).thenReturn(esm);

        provisioner.provision(r, props, ctx());

        assertEquals("test-esm-uuid-1234", r.getPhysicalId());
        assertEquals("test-esm-uuid-1234", r.getAttributes().get("Id"));
        assertEquals("arn:aws:lambda:us-east-1:000000000000:event-source-mapping:test-esm-uuid-1234",
                r.getAttributes().get("EventSourceMappingArn"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).createEventSourceMapping(eq("us-east-1"), captor.capture(), eq(CALLER));
        Map<String, Object> req = captor.getValue();
        assertEquals("my-function", req.get("FunctionName"));
        assertEquals("arn:aws:sqs:us-east-1:000000000000:my-queue", req.get("EventSourceArn"));
        assertEquals(5, req.get("BatchSize"));
        assertEquals(true, req.get("Enabled"));
        assertEquals("TRIM_HORIZON", req.get("StartingPosition"));
    }

    @Test
    void eventSourceMappingArnUsesTheRegionTheMappingIsStoredIn() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:eu-west-1:000000000000:my-queue");

        EventSourceMapping esm = storedMapping("cross-region-esm-uuid", "eu-west-1");
        when(lambdaService.createEventSourceMapping(eq("us-east-1"), any(), any())).thenReturn(esm);

        provisioner.provision(r, props, ctx());

        assertEquals("arn:aws:lambda:eu-west-1:000000000000:event-source-mapping:cross-region-esm-uuid",
                r.getAttributes().get("EventSourceMappingArn"));
    }

    @Test
    void provisionResolvesNestedIntrinsicsForKafka() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-kafka-function");

        ObjectNode selfManaged = mapper.createObjectNode();
        ObjectNode endpoints = mapper.createObjectNode();
        endpoints.putObject("KAFKA_BOOTSTRAP_SERVERS");
        // Nested Ref in Endpoints
        ObjectNode refNode = mapper.createObjectNode();
        refNode.put("Ref", "MyBootstrapParam");
        endpoints.set("KAFKA_BOOTSTRAP_SERVERS", mapper.createArrayNode().add(refNode));
        selfManaged.set("Endpoints", endpoints);
        props.set("SelfManagedEventSource", selfManaged);

        props.set("Topics", mapper.createArrayNode().add("my-topic"));

        EventSourceMapping esm = storedMapping("kafka-esm-uuid", "us-east-1");
        when(lambdaService.createEventSourceMapping(eq("us-east-1"), any(), any())).thenReturn(esm);

        provisioner.provision(r, props, ctx());

        assertEquals("kafka-esm-uuid", r.getPhysicalId());
        assertEquals("kafka-esm-uuid", r.getAttributes().get("Id"));
        assertEquals("arn:aws:lambda:us-east-1:000000000000:event-source-mapping:kafka-esm-uuid",
                r.getAttributes().get("EventSourceMappingArn"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).createEventSourceMapping(eq("us-east-1"), captor.capture(), eq(CALLER));
        Map<String, Object> req = captor.getValue();

        @SuppressWarnings("unchecked")
        Map<String, Object> source = (Map<String, Object>) req.get("SelfManagedEventSource");
        assertNotNull(source);
        @SuppressWarnings("unchecked")
        Map<String, Object> eps = (Map<String, Object>) source.get("Endpoints");
        assertNotNull(eps);
        @SuppressWarnings("unchecked")
        List<String> servers = (List<String>) eps.get("KAFKA_BOOTSTRAP_SERVERS");
        assertEquals(List.of("resolved-MyBootstrapParam"), servers);
    }

    @Test
    void theBootstrapServersArePassedOnUnderTheNameOfTheApi() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-kafka-function");
        props.putObject("SelfManagedEventSource").putObject("Endpoints").putArray("KafkaBootstrapServers")
                .add("broker-1.example.com:9092");

        assertEquals(Map.of("Endpoints", Map.of("KAFKA_BOOTSTRAP_SERVERS", List.of("broker-1.example.com:9092"))),
                provisionAndCaptureCreateRequest(props).get("SelfManagedEventSource"));
    }

    @Test
    void provisionUpdatesExistingEventSourceMapping() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-esm-uuid");
        r.getAttributes().put("Id", "existing-esm-uuid");

        EventSourceMapping existing = new EventSourceMapping();
        existing.setUuid("existing-esm-uuid");
        existing.setFunctionName("my-function");
        when(lambdaService.getEventSourceMapping("existing-esm-uuid")).thenReturn(existing);

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("BatchSize", "20");
        props.put("Enabled", "false");

        provisioner.provision(r, props, ctx(true, "existing-esm-uuid"));

        assertEquals("existing-esm-uuid", r.getPhysicalId());
        assertEquals("existing-esm-uuid", r.getAttributes().get("Id"));
        assertEquals("arn:aws:lambda:us-east-1:000000000000:event-source-mapping:existing-esm-uuid",
                r.getAttributes().get("EventSourceMappingArn"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).updateEventSourceMapping(eq("existing-esm-uuid"), captor.capture(), eq(CALLER));
        verify(lambdaService, never()).createEventSourceMapping(anyString(), any(), any());
        Map<String, Object> req = captor.getValue();
        assertEquals(20, req.get("BatchSize"));
        assertEquals(false, req.get("Enabled"));
    }

    @Test
    void parallelizationFactorIsPassedOn() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:kinesis:us-east-1:000000000000:stream/orders");
        props.put("ParallelizationFactor", "4");

        assertEquals(4, provisionAndCaptureCreateRequest(props).get("ParallelizationFactor"));
    }

    @Test
    void tumblingWindowIsPassedOn() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:kinesis:us-east-1:000000000000:stream/orders");
        props.put("TumblingWindowInSeconds", "120");

        assertEquals(120, provisionAndCaptureCreateRequest(props).get("TumblingWindowInSeconds"));
    }

    @Test
    void provisionedPollersArePassedOnAsNumbers() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:orders");
        props.putObject("ProvisionedPollerConfig").put("MinimumPollers", "5").put("MaximumPollers", 100);

        assertEquals(Map.of("MinimumPollers", 5, "MaximumPollers", 100),
                provisionAndCaptureCreateRequest(props).get("ProvisionedPollerConfig"));
    }

    @Test
    void theLoggingConfigIsPassedOn() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.putObject("LoggingConfig").put("SystemLogLevel", "WARN");

        assertEquals(Map.of("SystemLogLevel", "WARN"), provisionAndCaptureCreateRequest(props).get("LoggingConfig"));
    }

    @Test
    void theKeyOfTheFilterCriteriaIsPassedOnUnderTheNameOfTheApi() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("KmsKeyArn", "arn:aws:kms:us-east-1:000000000000:key/k");

        assertEquals("arn:aws:kms:us-east-1:000000000000:key/k",
                provisionAndCaptureCreateRequest(props).get("KMSKeyArn"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aKeyTheUpdateDropsIsTakenAway(boolean declaredBefore) {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        ProvisionContext context = ctx(true, "existing-esm-uuid");
        when(context.previouslyDeclared("KmsKeyArn")).thenReturn(declaredBefore);

        assertEquals(declaredBefore ? "" : null, provisionAndCaptureUpdateRequest(props, context).get("KMSKeyArn"));
    }

    /** A registry an update does not name stays, so the one the template dropped is named as an empty structure. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "AmazonManagedKafkaEventSourceConfig | true | none | {'SchemaRegistryConfig':{}}",
        "AmazonManagedKafkaEventSourceConfig | true | {'ConsumerGroupId':'g'} "
                + "| {'ConsumerGroupId':'g','SchemaRegistryConfig':{}}",
        "AmazonManagedKafkaEventSourceConfig | true | {'SchemaRegistryConfig':{'EventRecordFormat':'JSON'}} "
                + "| {'SchemaRegistryConfig':{'EventRecordFormat':'JSON'}}",
        "AmazonManagedKafkaEventSourceConfig | false | {'ConsumerGroupId':'g'} | {'ConsumerGroupId':'g'}",
        "AmazonManagedKafkaEventSourceConfig | false | none | null",
        "SelfManagedKafkaEventSourceConfig | true | none | {'SchemaRegistryConfig':{}}",
        "SelfManagedKafkaEventSourceConfig | false | {'ConsumptionMode':'Queue'} | {'ConsumptionMode':'Queue'}",
    })
    void aSchemaRegistryTheUpdateDropsIsEmptied(String property, boolean declaredBefore, String given,
                                                String expected) {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        if (!"none".equals(given)) {
            props.set(property, mapper.readTree(given.replace('\'', '"')));
        }
        ProvisionContext context = ctx(true, "existing-esm-uuid");
        when(context.previouslyDeclared(property)).thenReturn(declaredBefore);

        assertEquals(mapper.readValue(expected.replace('\'', '"'), Map.class),
                provisionAndCaptureUpdateRequest(props, context).get(property));
    }

    /** An empty structure is how UpdateEventSourceMapping is asked to remove one. */
    @ParameterizedTest
    @CsvSource({
        "ProvisionedPollerConfig, true",
        "ProvisionedPollerConfig, false",
        "LoggingConfig, true",
        "LoggingConfig, false",
        "DocumentDBEventSourceConfig, true",
        "DocumentDBEventSourceConfig, false",
    })
    void aStructureTheUpdateDropsIsEmptied(String property, boolean declaredBefore) {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        ProvisionContext context = ctx(true, "existing-esm-uuid");
        when(context.previouslyDeclared(property)).thenReturn(declaredBefore);

        provisioner.provision(r, props, context);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).updateEventSourceMapping(eq("existing-esm-uuid"), captor.capture(), eq(CALLER));
        assertEquals(declaredBefore ? Map.of() : null, captor.getValue().get(property));
    }

    @ParameterizedTest
    @CsvSource({
        "ParallelizationFactor, 1, true",
        "ParallelizationFactor, 1, false",
        "TumblingWindowInSeconds, 0, true",
        "TumblingWindowInSeconds, 0, false",
    })
    void aPropertyTheUpdateDropsGoesBackToItsDefault(String property, int defaultValue, boolean declaredBefore) {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        ProvisionContext context = ctx(true, "existing-esm-uuid");
        when(context.previouslyDeclared(property)).thenReturn(declaredBefore);

        provisioner.provision(r, props, context);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).updateEventSourceMapping(eq("existing-esm-uuid"), captor.capture(), eq(CALLER));
        assertEquals(declaredBefore ? defaultValue : null, captor.getValue().get(property));
    }

    @ParameterizedTest
    @CsvSource({
        "arn:aws:sqs:us-east-1:000000000000:orders, true, 10",
        "arn:aws:kinesis:us-east-1:000000000000:stream/orders, true, 100",
        "arn:aws:dynamodb:us-east-1:000000000000:table/orders/stream/2024-01-01T00:00:00.000, true, 100",
        "arn:aws:sqs:us-east-1:000000000000:orders, false,",
        "arn:aws:kinesis:us-east-1:000000000000:stream/orders, false,"
    })
    void aBatchSizeTheUpdateDropsGoesBackToTheDefaultOfItsSource(
            String eventSourceArn, boolean declaredBefore, Integer expected) {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", eventSourceArn);
        ProvisionContext context = ctx(true, "existing-esm-uuid");
        when(context.previouslyDeclared("BatchSize")).thenReturn(declaredBefore);

        assertEquals(expected, provisionAndCaptureUpdateRequest(props, context).get("BatchSize"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anEnabledFlagTheUpdateDropsGoesBackToTrue(boolean declaredBefore) {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        ProvisionContext context = ctx(true, "existing-esm-uuid");
        when(context.previouslyDeclared("Enabled")).thenReturn(declaredBefore);

        assertEquals(declaredBefore ? true : null, provisionAndCaptureUpdateRequest(props, context).get("Enabled"));
    }

    @Test
    void aBatchSizeAndEnabledFlagTheUpdateStillDeclaresAreSentAsGiven() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:orders");
        props.put("BatchSize", "5");
        props.put("Enabled", "false");
        ProvisionContext context = ctx(true, "existing-esm-uuid");
        when(context.previouslyDeclared("BatchSize")).thenReturn(true);
        when(context.previouslyDeclared("Enabled")).thenReturn(true);

        Map<String, Object> request = provisionAndCaptureUpdateRequest(props, context);

        assertEquals(5, request.get("BatchSize"));
        assertEquals(Boolean.FALSE, request.get("Enabled"));
    }

    @Test
    void aCreateSendsNoBatchSizeOrEnabledFlagTheTemplateLeavesOut() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:orders");

        Map<String, Object> request = provisionAndCaptureCreateRequest(props);

        assertFalse(request.containsKey("BatchSize"));
        assertFalse(request.containsKey("Enabled"));
    }

    @Test
    void aCreateSendsTheTagsTheTemplateDeclares() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:orders");
        withTags(props, "team", "data", "stage", "dev");

        assertEquals(Map.of("team", "data", "stage", "dev"), provisionAndCaptureCreateRequest(props).get("Tags"));
    }

    @Test
    void aCreateWithoutTagsSendsNoTagsMember() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:orders");

        assertFalse(provisionAndCaptureCreateRequest(props).containsKey("Tags"));
    }

    @Test
    void anUpdateUntagsAKeyTheTemplateDroppedAndRetagsTheRest() {
        String esmArn = "arn:aws:lambda:us-east-1:000000000000:event-source-mapping:existing-esm-uuid";
        when(lambdaService.listTags(esmArn)).thenReturn(new HashMap<>(Map.of("old", "1", "team", "data")));
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        withTags(props, "team", "ops");

        Map<String, Object> request = provisionAndCaptureUpdateRequest(props, ctx(true, "existing-esm-uuid"));

        verify(lambdaService).untagResource(esmArn, List.of("old"));
        verify(lambdaService).tagResource(esmArn, Map.of("team", "ops"));
        assertFalse(request.containsKey("Tags"));
    }

    @Test
    void anUpdateWithoutTagsLeavesTheMappingUntagged() {
        String esmArn = "arn:aws:lambda:us-east-1:000000000000:event-source-mapping:existing-esm-uuid";
        when(lambdaService.listTags(esmArn)).thenReturn(new HashMap<>(Map.of("team", "data")));
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");

        provisionAndCaptureUpdateRequest(props, ctx(true, "existing-esm-uuid"));

        verify(lambdaService).untagResource(esmArn, List.of("team"));
        verify(lambdaService, never()).tagResource(anyString(), any());
    }

    @Test
    void aRollbackGivesTheMappingBackAsItWas() {
        EventSourceMapping before = storedMapping("existing-esm-uuid", "us-east-1");
        before.setBatchSize(7);
        before.setTags(new HashMap<>(Map.of("team", "data")));
        when(lambdaService.getEventSourceMapping("existing-esm-uuid")).thenReturn(before);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-esm-uuid");
        provisioner.provision(r, mapper.createObjectNode().put("FunctionName", "my-function").put("BatchSize", "20"),
                ctx(true, "existing-esm-uuid"));
        // What the update makes of the stored mapping does not reach what the rollback has.
        before.setBatchSize(20);

        assertTrue(provisioner.rollbackUpdate(r));
        assertTrue(provisioner.rollbackUpdate(r));

        ArgumentCaptor<EventSourceMapping> restored = ArgumentCaptor.captor();
        verify(lambdaService).restoreEventSourceMapping(restored.capture(), eq(CALLER));
        assertEquals(7, restored.getValue().getBatchSize());
        assertEquals(Map.of("team", "data"), restored.getValue().getTags());
    }

    private static void withTags(ObjectNode props, String... keysAndValues) {
        ArrayNode tags = props.putArray("Tags");
        for (int i = 0; i < keysAndValues.length; i += 2) {
            tags.addObject().put("Key", keysAndValues[i]).put("Value", keysAndValues[i + 1]);
        }
    }

    private Map<String, Object> provisionAndCaptureUpdateRequest(ObjectNode props, ProvisionContext context) {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        TagFixtures.gave(r, "old", "team");
        provisioner.provision(r, props, context);

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).updateEventSourceMapping(eq("existing-esm-uuid"), captor.capture(), eq(CALLER));
        return captor.getValue();
    }

    @Test
    void deleteDeletesEventSourceMapping() {
        provisioner.delete("AWS::Lambda::EventSourceMapping", "uuid-to-delete", "us-east-1");
        verify(lambdaService).deleteEventSourceMapping("uuid-to-delete");
    }

    @Test
    void deleteToleratesResourceNotFound() {
        doThrow(new AwsException("ResourceNotFoundException", "ESM not found", 404))
                .when(lambdaService).deleteEventSourceMapping("absent-uuid");

        provisioner.delete("AWS::Lambda::EventSourceMapping", "absent-uuid", "us-east-1");
        verify(lambdaService).deleteEventSourceMapping("absent-uuid");
    }

    @Test
    void deletePropagatesNonResourceNotFoundExceptions() {
        doThrow(new AwsException("InternalError", "boom", 500))
                .when(lambdaService).deleteEventSourceMapping("broken-uuid");

        assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::Lambda::EventSourceMapping", "broken-uuid", "us-east-1"));
    }

    @Test
    void provisionRejectsMissingFunctionName() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        AwsException ex = assertThrows(AwsException.class,
                () -> provisioner.provision(r, mapper.createObjectNode(), ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("Property FunctionName is required for AWS::Lambda::EventSourceMapping", ex.getMessage());
    }

    @Test
    void provisionRejectsWrongResourceType() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::Function");
        assertThrows(IllegalStateException.class, () -> provisioner.provision(r, mapper.createObjectNode(), ctx()));
    }

    @Test
    void provisionRejectsInvalidBatchSize() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("BatchSize", "not-a-number");

        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("Value of property BatchSize must be an integer.", ex.getMessage());
    }

    private Map<String, Object> provisionAndCaptureCreateRequest(ObjectNode props) {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        EventSourceMapping esm = storedMapping("options-esm-uuid", "us-east-1");
        when(lambdaService.createEventSourceMapping(eq("us-east-1"), any(), any())).thenReturn(esm);

        provisioner.provision(r, props, ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).createEventSourceMapping(eq("us-east-1"), captor.capture(), eq(CALLER));
        return captor.getValue();
    }

    @Test
    void provisionForwardsBatchingRetryAndStructureOptionsOnCreate() {
        String pattern = "{\"body\":{\"kind\":[\"order\"]}}";
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:my-queue");
        props.put("MaximumBatchingWindowInSeconds", 10);
        props.put("MaximumRetryAttempts", 3);
        props.put("MaximumRecordAgeInSeconds", 120);
        props.put("BisectBatchOnFunctionError", true);
        props.putObject("FilterCriteria").putArray("Filters").addObject().put("Pattern", pattern);
        props.putObject("DestinationConfig").putObject("OnFailure")
                .put("Destination", "arn:aws:sqs:us-east-1:000000000000:my-dlq");
        props.putObject("ScalingConfig").put("MaximumConcurrency", 5);
        props.putObject("MetricsConfig").putArray("Metrics").add("EventCount");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertEquals(Integer.valueOf(10), req.get("MaximumBatchingWindowInSeconds"));
        assertEquals(Integer.valueOf(3), req.get("MaximumRetryAttempts"));
        assertEquals(Integer.valueOf(120), req.get("MaximumRecordAgeInSeconds"));
        assertEquals(Boolean.TRUE, req.get("BisectBatchOnFunctionError"));
        assertEquals(Map.of("Filters", List.of(Map.of("Pattern", pattern))), req.get("FilterCriteria"));
        assertEquals(Map.of("OnFailure", Map.of("Destination", "arn:aws:sqs:us-east-1:000000000000:my-dlq")),
                req.get("DestinationConfig"));
        assertEquals(Map.of("MaximumConcurrency", 5), req.get("ScalingConfig"));
        assertEquals(Map.of("Metrics", List.of("EventCount")), req.get("MetricsConfig"));
    }

    @Test
    void provisionResolvesGetAttInDestinationConfig() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        ObjectNode getAtt = mapper.createObjectNode();
        getAtt.set("Fn::GetAtt", mapper.createArrayNode().add("MyDlq").add("Arn"));
        props.putObject("DestinationConfig").putObject("OnFailure").set("Destination", getAtt);

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertEquals(Map.of("OnFailure", Map.of("Destination", "resolved-MyDlq.Arn")), req.get("DestinationConfig"));
    }

    @Test
    void provisionOmitsAbsentOptionsOnCreate() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:my-queue");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        for (String option : CLEARABLE_OPTIONS) {
            assertFalse(req.containsKey(option), option + " must not be sent when absent");
        }
    }

    @Test
    void provisionTreatsNoValueStructureAsAbsentOnCreate() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("DestinationConfig", "");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertFalse(req.containsKey("DestinationConfig"));
    }

    @Test
    void provisionClearsNoValueStructureOnUpdate() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-esm-uuid");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("DestinationConfig", "");

        provisioner.provision(r, props, ctx(true, "existing-esm-uuid"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).updateEventSourceMapping(eq("existing-esm-uuid"), captor.capture(), eq(CALLER));
        assertTrue(captor.getValue().containsKey("DestinationConfig"));
        assertNull(captor.getValue().get("DestinationConfig"));
    }

    @Test
    void provisionTreatsNoValueScalarsAsAbsentOnCreate() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("MaximumRetryAttempts", "");
        props.put("BisectBatchOnFunctionError", "");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertFalse(req.containsKey("MaximumRetryAttempts"));
        assertFalse(req.containsKey("BisectBatchOnFunctionError"));
    }

    @Test
    void provisionRejectsWhitespaceBatchSize() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("BatchSize", " ");

        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("Value of property BatchSize must be an integer.", ex.getMessage());
    }

    @Test
    void provisionRejectsNonBooleanBisectBatchOnFunctionError() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("BisectBatchOnFunctionError", "yes");

        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("BisectBatchOnFunctionError must be a boolean", ex.getMessage());
    }

    @Test
    void provisionRejectsNonObjectDestinationConfig() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("DestinationConfig", "arn:aws:sqs:us-east-1:000000000000:my-dlq");

        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("DestinationConfig must be an object", ex.getMessage());
    }

    @Test
    void provisionKeepsWhitespaceMemberForLambdaValidation() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.putObject("DestinationConfig").put("OnFailure", " ");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertEquals(Map.of("OnFailure", " "), req.get("DestinationConfig"));
    }

    @Test
    void provisionDropsNestedNoValueFromDestinationConfig() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.putObject("DestinationConfig").put("OnFailure", "");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        // LambdaService treats a DestinationConfig without OnFailure as no destination.
        assertEquals(Map.of(), req.get("DestinationConfig"));
    }

    @Test
    void provisionDropsNoValueFilterElement() {
        String pattern = "{\"body\":{\"kind\":[\"order\"]}}";
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        ArrayNode filters = props.putObject("FilterCriteria").putArray("Filters");
        filters.addObject().put("Pattern", pattern);
        filters.add("");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertEquals(Map.of("Filters", List.of(Map.of("Pattern", pattern))), req.get("FilterCriteria"));
    }

    @Test
    void provisionDropsNestedNoValueMaximumConcurrency() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("EventSourceArn", "arn:aws:sqs:us-east-1:000000000000:my-queue");
        props.putObject("ScalingConfig").put("MaximumConcurrency", "");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        // LambdaService treats an empty ScalingConfig on an SQS mapping as clearing the cap.
        assertEquals(Map.of(), req.get("ScalingConfig"));
    }

    @Test
    void provisionCoercesTextMaximumConcurrencyToInteger() {
        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.putObject("ScalingConfig").put("MaximumConcurrency", "5");

        Map<String, Object> req = provisionAndCaptureCreateRequest(props);

        assertEquals(Map.of("MaximumConcurrency", 5), req.get("ScalingConfig"));
    }

    @Test
    void provisionRejectsInvalidMaximumConcurrency() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.putObject("ScalingConfig").put("MaximumConcurrency", "many");

        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("Value of property ScalingConfig.MaximumConcurrency must be an integer.", ex.getMessage());
    }

    @Test
    void provisionRejectsInvalidMaximumRetryAttempts() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");
        props.put("MaximumRetryAttempts", "not-a-number");

        AwsException ex = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));
        assertEquals("ValidationError", ex.getErrorCode());
        assertEquals("Value of property MaximumRetryAttempts must be an integer.", ex.getMessage());
    }

    @Test
    void provisionUpdateClearsRemovedBatchingRetryAndStructureOptions() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-esm-uuid");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");

        provisioner.provision(r, props, ctx(true, "existing-esm-uuid"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).updateEventSourceMapping(eq("existing-esm-uuid"), captor.capture(), eq(CALLER));
        Map<String, Object> req = captor.getValue();
        for (String option : CLEARABLE_OPTIONS) {
            assertTrue(req.containsKey(option), option + " must be sent so the update clears it");
            assertNull(req.get(option), option + " must be cleared");
        }
    }

    @Test
    void provisionUpdatesClearsSourceAccessConfigurationsWhenRemoved() {
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-esm-uuid");

        ObjectNode props = mapper.createObjectNode();
        props.put("FunctionName", "my-function");

        provisioner.provision(r, props, ctx(true, "existing-esm-uuid"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).updateEventSourceMapping(eq("existing-esm-uuid"), captor.capture(), eq(CALLER));
        Map<String, Object> req = captor.getValue();
        assertTrue(req.containsKey("SourceAccessConfigurations"));
        assertNull(req.get("SourceAccessConfigurations"));
    }

    @Test
    void anotherQueueMakesAnotherMappingAndTheOldOneIsDeletedOnceTheUpdateIsDone() {
        StackResource updated = movedToAnotherQueue();
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.captor();
        verify(lambdaService).createEventSourceMapping(eq("us-east-1"), request.capture(), any());
        // Only what the template gives: an update's request also names what has to be cleared.
        assertEquals(Map.of("FunctionName", "my-function", "EventSourceArn", QUEUE + "new", "Tags", Map.of("a", "b")),
                request.getValue());
        verify(lambdaService, never()).deleteEventSourceMapping(anyString());

        assertNull(provisioner.completeUpdate(updated).failureReason());

        verify(lambdaService).deleteEventSourceMapping("old-uuid");
        verify(lambdaService, never()).deleteEventSourceMapping("new-uuid");
        assertEquals("new-uuid", updated.getPhysicalId());
    }

    @Test
    void aRollbackDeletesTheMappingOfTheOtherQueue() {
        StackResource updated = movedToAnotherQueue();

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(lambdaService).deleteEventSourceMapping("new-uuid");
        verify(lambdaService, never()).deleteEventSourceMapping("old-uuid");
        assertEquals("old-uuid", updated.getPhysicalId());
        assertEquals("old-uuid", updated.getAttributes().get("Id"));
        assertEquals("old-arn", updated.getAttributes().get("EventSourceMappingArn"));
    }

    /** The mapping of the queue old, whose template gave a batch size and a key too, moved to the queue new. */
    private StackResource movedToAnotherQueue() {
        EventSourceMapping existing = storedMapping("old-uuid", "us-east-1");
        existing.setEventSourceArn(QUEUE + "old");
        ObjectNode before = mapper.createObjectNode().put("FunctionName", "my-function")
                .put("EventSourceArn", QUEUE + "old").put("BatchSize", 5)
                .put("KmsKeyArn", "arn:aws:kms:us-east-1:000000000000:key/k");
        ObjectNode after = mapper.createObjectNode().put("FunctionName", "my-function")
                .put("EventSourceArn", QUEUE + "new");
        after.putArray("Tags").addObject().put("Key", "a").put("Value", "b");
        return replaced(existing, before, after);
    }

    private StackResource replaced(EventSourceMapping existing, ObjectNode before, ObjectNode after) {
        when(lambdaService.getEventSourceMapping("old-uuid")).thenReturn(existing);
        when(lambdaService.createEventSourceMapping(anyString(), any(), any()))
                .thenReturn(storedMapping("new-uuid", "us-east-1"));
        StackResource r = new StackResource();
        r.setLogicalId("Mapping");
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("old-uuid");
        r.setAttributes(new HashMap<>(Map.of("Id", "old-uuid", "EventSourceMappingArn", "old-arn")));
        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, r, after,
                ProvisionContexts.standalone("old-uuid", before));
        assertEquals("new-uuid", updated.getPhysicalId());
        assertEquals("new-uuid", updated.getAttributes().get("Id"));
        verify(lambdaService, never()).updateEventSourceMapping(anyString(), any(), any());
        return updated;
    }

    @ParameterizedTest
    @CsvSource({"LATEST,", "AT_TIMESTAMP, 2000000", "TRIM_HORIZON, 1000000"})
    void anotherStartingPositionMakesAnotherMapping(String position, String timestamp) {
        EventSourceMapping existing = storedMapping("old-uuid", "us-east-1");
        existing.setEventSourceArn(STREAM);
        existing.setStartingPosition("TRIM_HORIZON");

        replaced(existing, streamMapping("TRIM_HORIZON", null), streamMapping(position, timestamp));
    }

    @Test
    void otherBrokersMakeAnotherMapping() {
        EventSourceMapping existing = storedMapping("old-uuid", "us-east-1");
        existing.setSelfManagedEventSource(Map.of(
                "Endpoints", Map.of("KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092"))));

        replaced(existing, brokerMapping("localhost:9092"), brokerMapping("localhost:9093"));
    }

    private ObjectNode streamMapping(String position, String timestamp) {
        ObjectNode props = mapper.createObjectNode().put("FunctionName", "my-function").put("EventSourceArn", STREAM)
                .put("StartingPosition", position);
        if (timestamp != null) {
            props.put("StartingPositionTimestamp", timestamp);
        }
        return props;
    }

    private ObjectNode brokerMapping(String broker) {
        ObjectNode props = mapper.createObjectNode().put("FunctionName", "my-function");
        props.putObject("SelfManagedEventSource").putObject("Endpoints").putArray("KafkaBootstrapServers").add(broker);
        return props;
    }

    /** As {@link #replaced}, and returns the request the new mapping was created from. */
    private Map<String, Object> replacedRequest(EventSourceMapping existing, ObjectNode before, ObjectNode after) {
        replaced(existing, before, after);
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(lambdaService).createEventSourceMapping(anyString(), captor.capture(), any());
        return captor.getValue();
    }

    // Ported from main's tests (provisionReplaces..., provisionKeeps...): main's two-argument create becomes dev's
    // three-argument one, and the stored mapping they start from is stubbed, as dev's path reads it. NOT RUN.

    @Test
    void provisionReplacesTheMappingWhenUpdatingSelfManagedEventSource() {
        EventSourceMapping existing = storedMapping("old-uuid", "us-east-1");
        existing.setSelfManagedEventSource(Map.of(
                "Endpoints", Map.of("KAFKA_BOOTSTRAP_SERVERS", List.of("localhost:9092"))));

        Map<String, Object> req = replacedRequest(existing, brokerMapping("localhost:9092"),
                brokerMapping("localhost:9093"));

        assertTrue(String.valueOf(req.get("SelfManagedEventSource")).contains("localhost:9093"),
                String.valueOf(req.get("SelfManagedEventSource")));
    }

    @Test
    void provisionReplacesTheMappingWhenUpdatingEventSourceArn() {
        EventSourceMapping existing = storedMapping("old-uuid", "us-east-1");
        existing.setEventSourceArn(QUEUE + "old-queue");
        ObjectNode before = mapper.createObjectNode().put("FunctionName", "my-function")
                .put("EventSourceArn", QUEUE + "old-queue");
        ObjectNode after = mapper.createObjectNode().put("FunctionName", "my-function")
                .put("EventSourceArn", QUEUE + "new-queue");

        Map<String, Object> req = replacedRequest(existing, before, after);

        assertEquals(QUEUE + "new-queue", req.get("EventSourceArn"));
    }

    @Test
    void provisionReplacesTheMappingWhenUpdatingStartingPosition() {
        EventSourceMapping existing = storedMapping("old-uuid", "us-east-1");
        existing.setStartingPosition("TRIM_HORIZON");
        ObjectNode before = mapper.createObjectNode().put("FunctionName", "my-function")
                .put("StartingPosition", "TRIM_HORIZON");
        ObjectNode after = mapper.createObjectNode().put("FunctionName", "my-function")
                .put("StartingPosition", "LATEST");

        Map<String, Object> req = replacedRequest(existing, before, after);

        assertEquals("LATEST", req.get("StartingPosition"));
    }

    @Test
    void provisionReplacesTheMappingWhenUpdatingStartingPositionTimestamp() {
        EventSourceMapping existing = storedMapping("old-uuid", "us-east-1");
        existing.setStartingPositionTimestamp(1_000_000_000L);
        ObjectNode before = mapper.createObjectNode().put("FunctionName", "my-function")
                .put("StartingPositionTimestamp", "1000000");
        ObjectNode after = mapper.createObjectNode().put("FunctionName", "my-function")
                .put("StartingPositionTimestamp", "2000000");

        Map<String, Object> req = replacedRequest(existing, before, after);

        assertEquals(2000000.0, req.get("StartingPositionTimestamp"));
    }

    @Test
    void provisionKeepsTheMappingWhenNoCreateOnlyPropertyChanges() {
        EventSourceMapping existing = storedMapping("existing-esm-uuid", "us-east-1");
        existing.setEventSourceArn("arn:aws:dynamodb:us-east-1:000000000000:table/t/stream/1");
        existing.setStartingPosition("LATEST");
        existing.setStartingPositionTimestamp(1_500L);
        when(lambdaService.getEventSourceMapping("existing-esm-uuid")).thenReturn(existing);
        ObjectNode prior = mapper.createObjectNode();
        prior.put("EventSourceArn", "arn:aws:dynamodb:us-east-1:000000000000:table/t/stream/1");
        prior.put("StartingPosition", "LATEST");
        prior.put("StartingPositionTimestamp", "1.5");
        ObjectNode props = prior.deepCopy();
        props.put("FunctionName", "my-function");
        props.put("BatchSize", 7);
        StackResource r = new StackResource();
        r.setResourceType("AWS::Lambda::EventSourceMapping");
        r.setPhysicalId("existing-esm-uuid");

        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, r, props,
                ProvisionContexts.standalone("existing-esm-uuid", prior));

        assertEquals("existing-esm-uuid", updated.getPhysicalId());
        verify(lambdaService, never()).createEventSourceMapping(anyString(), any(), any());
    }
}
