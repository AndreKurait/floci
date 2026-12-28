package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.ApiKey;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.BiConsumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** The API Gateway API key CFN provisioner in isolation, against a mocked {@link ApiGatewayService}. */
class ApiGatewayApiKeyCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::ApiGateway::ApiKey";

    private final ApiGatewayService apiGateway = mock(ApiGatewayService.class);
    private final ApiGatewayApiKeyCfnProvisioner provisioner = new ApiGatewayApiKeyCfnProvisioner(apiGateway);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        return ctx(null);
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null || node.isMissingNode() || node.isNull() ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId);
    }

    private static StackResource resource(String priorPhysicalId) {
        StackResource r = new StackResource();
        r.setLogicalId("MyKey");
        r.setResourceType(TYPE);
        r.setPhysicalId(priorPhysicalId);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private static ApiKey key(String id, String name, String value, boolean enabled, String description,
                              Map<String, String> tags) {
        ApiKey key = new ApiKey();
        key.setId(id);
        key.setName(name);
        key.setValue(value);
        key.setEnabled(enabled);
        key.setDescription(description);
        key.setTags(new HashMap<>(tags));
        return key;
    }

    private ObjectNode tags(String k, String v) {
        ObjectNode props = mapper.createObjectNode();
        props.putArray("Tags").addObject().put("Key", k).put("Value", v);
        return props;
    }

    /**
     * Stubs the key's lookups and writes the way the in-memory store behaves: every call sees the one
     * stored key object, and a write changes that object in place.
     */
    private void storeHolds(ApiKey stored) {
        when(apiGateway.findApiKey(REGION, stored.getId())).thenReturn(Optional.of(stored));
        when(apiGateway.getApiKey(REGION, stored.getId())).thenReturn(stored);
        doAnswer(inv -> {
            List<String> keys = inv.getArgument(2);
            keys.forEach(stored.getTags()::remove);
            return null;
        }).when(apiGateway).untagApiKey(eq(REGION), eq(stored.getId()), anyList());
        when(apiGateway.restoreApiKeyTags(eq(REGION), eq(stored.getId()), anyMap())).thenAnswer(inv -> {
            Map<String, String> restored = inv.getArgument(2);
            stored.setTags(new HashMap<>(restored));
            return stored;
        });
        when(apiGateway.updateApiKey(eq(REGION), eq(stored.getId()), anyList())).thenAnswer(inv -> {
            applyPatches(stored, inv.getArgument(2));
            return stored;
        });
    }

    /** Applies patch operations to the key the way {@code ApiGatewayService.updateApiKey} does. */
    private static void applyPatches(ApiKey key, List<Map<String, String>> ops) {
        for (Map<String, String> op : ops) {
            if ("/stages".equals(op.get("path"))) {
                List<String> stages = new ArrayList<>(key.getStageKeys());
                if ("add".equals(op.get("op"))) {
                    stages.add(op.get("value"));
                } else {
                    stages.remove(op.get("value"));
                }
                key.setStageKeys(stages);
                continue;
            }
            BiConsumer<ApiKey, String> setter = switch (op.get("path")) {
                case "/customerId" -> ApiKey::setCustomerId;
                case "/description" -> ApiKey::setDescription;
                case "/enabled" -> (k, v) -> k.setEnabled(Boolean.parseBoolean(v));
                default -> throw new IllegalArgumentException(op.toString());
            };
            setter.accept(key, op.get("value"));
        }
    }

    private ObjectNode stageKeys(ObjectNode props, String... apiAndStage) {
        ArrayNode list = props.putArray("StageKeys");
        for (int i = 0; i < apiAndStage.length; i += 2) {
            list.addObject().put("RestApiId", apiAndStage[i]).put("StageName", apiAndStage[i + 1]);
        }
        return props;
    }

    private static ApiKey keyWithStages(String... stages) {
        ApiKey key = key("abc123", "my-key", "abc123", true, null, Map.of());
        key.setStageKeys(new ArrayList<>(List.of(stages)));
        return key;
    }

    @Test
    void createSendsTheTemplatePropertiesAndRecordsTheId() {
        when(apiGateway.createApiKey(eq(REGION), anyMap()))
                .thenReturn(key("abc123", "my-key", "0123456789abcdef0123", false, "a key", Map.of("team", "core")));
        ObjectNode props = tags("team", "core")
                .put("Name", "my-key")
                .put("CustomerId", "marketplace-customer-1")
                .put("Description", "a key")
                .put("Enabled", "false")
                .put("GenerateDistinctId", "true")
                .put("Value", "0123456789abcdef0123");
        StackResource r = resource(null);

        provisioner.provision(r, props, ctx());

        assertEquals("abc123", r.getPhysicalId());
        assertEquals("abc123", r.getAttributes().get("APIKeyId"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(apiGateway).createApiKey(eq(REGION), request.capture());
        assertEquals("my-key", request.getValue().get("name"));
        assertEquals("marketplace-customer-1", request.getValue().get("customerId"));
        assertEquals("a key", request.getValue().get("description"));
        assertEquals(Boolean.FALSE, request.getValue().get("enabled"));
        assertEquals(Boolean.TRUE, request.getValue().get("generateDistinctId"));
        assertEquals("0123456789abcdef0123", request.getValue().get("value"));
        assertEquals(Map.of("team", "core"), request.getValue().get("tags"));
    }

    @Test
    void createSendsTheStageKeysOnceEach() {
        when(apiGateway.createApiKey(eq(REGION), anyMap()))
                .thenReturn(key("abc123", "my-key", "abc123", true, null, Map.of()));
        ObjectNode props = stageKeys(mapper.createObjectNode().put("Name", "my-key"),
                "api1", "live", "api2", "test", "api1", "live");

        provisioner.provision(resource(null), props, ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(apiGateway).createApiKey(eq(REGION), request.capture());
        assertEquals(List.of(Map.of("restApiId", "api1", "stageName", "live"),
                Map.of("restApiId", "api2", "stageName", "test")), request.getValue().get("stageKeys"));
    }

    @Test
    void createWithoutStageKeysSendsNone() {
        when(apiGateway.createApiKey(eq(REGION), anyMap()))
                .thenReturn(key("abc123", "my-key", "abc123", true, null, Map.of()));

        provisioner.provision(resource(null), stageKeys(mapper.createObjectNode().put("Name", "my-key")), ctx());
        provisioner.provision(resource(null), mapper.createObjectNode().put("Name", "my-key"), ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(apiGateway, times(2)).createApiKey(eq(REGION), request.capture());
        assertFalse(request.getAllValues().get(0).containsKey("stageKeys"), "an empty list");
        assertFalse(request.getAllValues().get(1).containsKey("stageKeys"), "no property");
    }

    @Test
    void aStageKeyNeedsBothTheApiAndTheStageName() {
        ObjectNode onlyApi = mapper.createObjectNode().put("Name", "my-key");
        onlyApi.putArray("StageKeys").addObject().put("RestApiId", "api1");
        ObjectNode onlyStage = mapper.createObjectNode().put("Name", "my-key");
        onlyStage.putArray("StageKeys").addObject().put("StageName", "live");

        for (ObjectNode props : List.of(onlyApi, onlyStage)) {
            AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(resource(null), props, ctx()));

            assertEquals("ValidationError", e.getErrorCode());
            assertTrue(e.getMessage().contains("StageKeys"), e.getMessage());
        }
        verify(apiGateway, never()).createApiKey(any(), anyMap());
    }

    @Test
    void stageKeysThatAreNotAListAreRefused() {
        ObjectNode props = mapper.createObjectNode().put("Name", "my-key");
        props.putObject("StageKeys").put("RestApiId", "api1");

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(resource(null), props, ctx()));

        assertTrue(e.getMessage().contains("StageKeys"), e.getMessage());
        verify(apiGateway, never()).createApiKey(any(), anyMap());
    }

    @Test
    void anUpdateMakesTheKeysStagesTheTemplateList() {
        ApiKey existing = keyWithStages("api1/old", "api1/keep");
        storeHolds(existing);
        ObjectNode props = stageKeys(mapper.createObjectNode().put("Name", "my-key").put("Enabled", "true"),
                "api1", "keep", "api2", "new");

        provisioner.provision(resource("abc123"), props, ctx("abc123"));

        verify(apiGateway).updateApiKey(REGION, "abc123", List.of(
                Map.of("op", "remove", "path", "/stages", "value", "api1/old"),
                Map.of("op", "add", "path", "/stages", "value", "api2/new")));
        assertEquals(List.of("api1/keep", "api2/new"), existing.getStageKeys());
    }

    @Test
    void anEmptyStageKeysListRemovesEveryStage() {
        ApiKey existing = keyWithStages("api1/live", "api2/test");
        storeHolds(existing);

        provisioner.provision(resource("abc123"),
                stageKeys(mapper.createObjectNode().put("Name", "my-key").put("Enabled", "true")), ctx("abc123"));

        assertEquals(List.of(), existing.getStageKeys());
    }

    @Test
    void aTemplateThatDropsStageKeysKeepsTheKeysStages() {
        ApiKey existing = keyWithStages("api1/live");
        storeHolds(existing);

        provisioner.provision(resource("abc123"), mapper.createObjectNode().put("Name", "my-key").put("Enabled", "true"),
                ctx("abc123"));

        verify(apiGateway, never()).updateApiKey(any(), any(), anyList());
        assertEquals(List.of("api1/live"), existing.getStageKeys());
    }

    @Test
    void theSameStagesAreNotPatchedAgain() {
        ApiKey existing = keyWithStages("api1/live");
        storeHolds(existing);

        provisioner.provision(resource("abc123"),
                stageKeys(mapper.createObjectNode().put("Name", "my-key").put("Enabled", "true"), "api1", "live"),
                ctx("abc123"));

        verify(apiGateway, never()).updateApiKey(any(), any(), anyList());
    }

    @Test
    void aFailedStackUpdatePutsBackTheStagesTheUpdateChanged() {
        ApiKey existing = keyWithStages("api1/old", "api1/keep");
        storeHolds(existing);
        StackResource r = resource("abc123");
        provisioner.provision(r, stageKeys(mapper.createObjectNode().put("Name", "my-key").put("Enabled", "true"),
                "api1", "keep", "api2", "new"), ctx("abc123"));
        assertEquals(List.of("api1/keep", "api2/new"), existing.getStageKeys());
        clearInvocations(apiGateway);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(apiGateway).updateApiKey(REGION, "abc123", List.of(
                Map.of("op", "remove", "path", "/stages", "value", "api2/new"),
                Map.of("op", "add", "path", "/stages", "value", "api1/old")));
        assertEquals(List.of("api1/keep", "api1/old"), existing.getStageKeys());
    }

    @Test
    void unnamedKeyGetsAGeneratedName() {
        when(apiGateway.createApiKey(eq(REGION), anyMap()))
                .thenReturn(key("abc123", "generated", "abc123", true, null, Map.of()));

        provisioner.provision(resource(null), mapper.createObjectNode(), ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(apiGateway).createApiKey(eq(REGION), request.capture());
        String name = (String) request.getValue().get("name");
        assertTrue(name.startsWith("my-stack-MyKey-"), name);
        assertEquals(Map.of(), request.getValue().get("tags"));
    }

    @Test
    void createWithEnabledOmittedLeavesTheServiceDefault() {
        when(apiGateway.createApiKey(eq(REGION), anyMap()))
                .thenReturn(key("abc123", "my-key", "abc123", false, null, Map.of()));

        provisioner.provision(resource(null), mapper.createObjectNode().put("Name", "my-key"), ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> request = ArgumentCaptor.forClass(Map.class);
        verify(apiGateway).createApiKey(eq(REGION), request.capture());
        assertFalse(request.getValue().containsKey("enabled"), request.getValue().toString());
    }

    @Test
    void updateWithEnabledOmittedDisablesAnEnabledKey() {
        ApiKey existing = key("abc123", "my-key", "abc123", true, null, Map.of());
        when(apiGateway.findApiKey(REGION, "abc123")).thenReturn(Optional.of(existing));
        when(apiGateway.getApiKey(REGION, "abc123")).thenReturn(existing);
        when(apiGateway.updateApiKey(eq(REGION), eq("abc123"), anyList())).thenReturn(existing);

        provisioner.provision(resource("abc123"), mapper.createObjectNode().put("Name", "my-key"), ctx("abc123"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, String>>> patches = ArgumentCaptor.forClass(List.class);
        verify(apiGateway).updateApiKey(eq(REGION), eq("abc123"), patches.capture());
        assertTrue(patches.getValue().stream().anyMatch(op ->
                "/enabled".equals(op.get("path")) && "false".equals(op.get("value"))), patches.getValue().toString());
    }

    @Test
    void updatePatchesDescriptionAndEnabledInPlace() {
        ApiKey existing = key("abc123", "my-key", "abc123", false, "old", Map.of());
        existing.setCustomerId("marketplace-customer-1");
        when(apiGateway.findApiKey(REGION, "abc123")).thenReturn(Optional.of(existing));
        when(apiGateway.getApiKey(REGION, "abc123")).thenReturn(existing);
        when(apiGateway.updateApiKey(eq(REGION), eq("abc123"), anyList())).thenReturn(existing);
        ObjectNode props = mapper.createObjectNode()
                .put("Name", "my-key")
                .put("CustomerId", "marketplace-customer-2")
                .put("Description", "new")
                .put("Enabled", "true");
        StackResource r = resource("abc123");

        provisioner.provision(r, props, ctx("abc123"));

        verify(apiGateway, never()).createApiKey(any(), anyMap());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, String>>> patches = ArgumentCaptor.forClass(List.class);
        verify(apiGateway).updateApiKey(eq(REGION), eq("abc123"), patches.capture());
        assertTrue(patches.getValue().stream().anyMatch(op ->
                "/description".equals(op.get("path")) && "new".equals(op.get("value"))));
        assertTrue(patches.getValue().stream().anyMatch(op ->
                "/enabled".equals(op.get("path")) && "true".equals(op.get("value"))));
        assertTrue(patches.getValue().stream().anyMatch(op ->
                "/customerId".equals(op.get("path")) && "marketplace-customer-2".equals(op.get("value"))));
        assertEquals("abc123", r.getPhysicalId());
        assertEquals("abc123", r.getAttributes().get("APIKeyId"));
    }

    @Test
    void droppingDescriptionClearsItOnTheKey() {
        ApiKey existing = key("abc123", "my-key", "abc123", true, "old", Map.of());
        when(apiGateway.findApiKey(REGION, "abc123")).thenReturn(Optional.of(existing));
        when(apiGateway.getApiKey(REGION, "abc123")).thenReturn(existing);
        when(apiGateway.updateApiKey(eq(REGION), eq("abc123"), anyList())).thenReturn(existing);

        provisioner.provision(resource("abc123"), mapper.createObjectNode().put("Name", "my-key"), ctx("abc123"));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, String>>> patches = ArgumentCaptor.forClass(List.class);
        verify(apiGateway).updateApiKey(eq(REGION), eq("abc123"), patches.capture());
        assertTrue(patches.getValue().stream().anyMatch(op ->
                "/description".equals(op.get("path")) && op.get("value") == null), patches.getValue().toString());
    }

    @Test
    void anUnchangedUpdateTouchesNothing() {
        ApiKey existing = key("abc123", "my-key", "abc123", false, "same", Map.of("team", "core"));
        when(apiGateway.findApiKey(REGION, "abc123")).thenReturn(Optional.of(existing));
        when(apiGateway.getApiKey(REGION, "abc123")).thenReturn(existing);
        ObjectNode props = tags("team", "core").put("Name", "my-key").put("Description", "same");
        StackResource r = resource("abc123");

        provisioner.provision(r, props, ctx("abc123"));

        verify(apiGateway, never()).createApiKey(any(), anyMap());
        verify(apiGateway, never()).updateApiKey(any(), any(), anyList());
        verify(apiGateway, never()).untagApiKey(any(), any(), anyList());
        verify(apiGateway, never()).restoreApiKeyTags(any(), any(), anyMap());
        assertEquals("abc123", r.getAttributes().get("APIKeyId"));
    }

    @Test
    void changedTagsLeaveTheOnesGivenOutsideTheStack() {
        ApiKey existing = key("abc123", "my-key", "abc123", false, null,
                Map.of("team", "core", "stale", "x", "by-hand", "y"));
        storeHolds(existing);
        StackResource r = resource("abc123");
        TagFixtures.gave(r, "stale");

        provisioner.provision(r, tags("team", "platform").put("Name", "my-key"), ctx("abc123"));

        verify(apiGateway).untagApiKey(REGION, "abc123", List.of("stale"));
        assertEquals(Map.of("team", "platform", "by-hand", "y"), existing.getTags());
        verify(apiGateway, never()).updateApiKey(any(), any(), anyList());
    }

    @ParameterizedTest
    @CsvSource({"Name, other-key", "Value, fedcba9876543210fedc", "GenerateDistinctId, false"})
    void anotherNameValueOrDistinctIdMakesANewKeyAndTheOldOneGoesOnceTheUpdateIsDone(String property, String changed) {
        when(apiGateway.createApiKey(eq(REGION), anyMap()))
                .thenReturn(key("new1", "other-key", "new1", true, null, Map.of()));
        ObjectNode before = mapper.createObjectNode().put("Name", "my-key").put("Value", "0123456789abcdef0123");

        StackResource r = ProvisionContexts.provisionUpdate(provisioner, resource("abc123"),
                before.deepCopy().put(property, changed), ProvisionContexts.standalone("abc123", before));

        assertEquals("new1", r.getPhysicalId());
        assertEquals("new1", r.getAttributes().get("APIKeyId"));
        verify(apiGateway, never()).updateApiKey(any(), any(), anyList());
        verify(apiGateway, never()).deleteApiKey(any(), any());

        assertTrue(provisioner.completeUpdate(r).complete());
        verify(apiGateway).deleteApiKey(REGION, "abc123");
    }

    @Test
    void aTemplateThatDropsTheNameMakesAKeyWithAGeneratedOne() {
        when(apiGateway.createApiKey(eq(REGION), anyMap()))
                .thenReturn(key("new1", "generated", "new1", true, null, Map.of()));

        ProvisionContexts.provisionUpdate(provisioner, resource("abc123"), mapper.createObjectNode(),
                ProvisionContexts.standalone("abc123", mapper.createObjectNode().put("Name", "my-key")));

        verify(apiGateway).createApiKey(eq(REGION),
                argThat(request -> String.valueOf(request.get("name")).startsWith("my-stack-MyKey-")));
    }

    @Test
    void aKeyDeletedOutOfBandIsCreatedAgain() {
        when(apiGateway.findApiKey(REGION, "gone")).thenReturn(Optional.empty());
        when(apiGateway.createApiKey(eq(REGION), anyMap()))
                .thenReturn(key("new1", "my-key", "new1", true, null, Map.of()));
        StackResource r = resource("gone");

        provisioner.provision(r, mapper.createObjectNode().put("Name", "my-key"), ctx("gone"));

        assertEquals("new1", r.getPhysicalId());
        assertEquals("new1", r.getAttributes().get("APIKeyId"));
    }

    @Test
    void aFailedStackUpdatePutsBackEveryValueTheUpdateChanged() {
        ApiKey existing = key("abc123", "my-key", "abc123", true, "old", Map.of("team", "core"));
        existing.setCustomerId("customer-1");
        storeHolds(existing);
        ObjectNode props = tags("team", "platform")
                .put("Name", "my-key")
                .put("CustomerId", "customer-2")
                .put("Description", "new");
        StackResource r = resource("abc123");
        provisioner.provision(r, props, ctx("abc123"));
        clearInvocations(apiGateway);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(apiGateway).restoreApiKeyTags(REGION, "abc123", Map.of("team", "core"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, String>>> patches = ArgumentCaptor.forClass(List.class);
        verify(apiGateway).updateApiKey(eq(REGION), eq("abc123"), patches.capture());
        assertTrue(patches.getValue().stream().anyMatch(op ->
                "/customerId".equals(op.get("path")) && "customer-1".equals(op.get("value"))), patches.getValue().toString());
        assertTrue(patches.getValue().stream().anyMatch(op ->
                "/description".equals(op.get("path")) && "old".equals(op.get("value"))), patches.getValue().toString());
        assertTrue(patches.getValue().stream().anyMatch(op ->
                "/enabled".equals(op.get("path")) && "true".equals(op.get("value"))), patches.getValue().toString());
    }

    @Test
    void anUnchangedUpdateLeavesNothingForARollbackToUndo() {
        ApiKey existing = key("abc123", "my-key", "abc123", true, "old", Map.of());
        when(apiGateway.findApiKey(REGION, "abc123")).thenReturn(Optional.of(existing));
        when(apiGateway.getApiKey(REGION, "abc123")).thenReturn(existing);
        when(apiGateway.updateApiKey(eq(REGION), eq("abc123"), anyList())).thenReturn(existing);
        StackResource r = resource("abc123");
        // An earlier update that changed the key and committed, then one that changes nothing.
        provisioner.provision(r, mapper.createObjectNode().put("Name", "my-key"), ctx("abc123"));
        ObjectNode unchanged = mapper.createObjectNode()
                .put("Name", "my-key")
                .put("Description", "old")
                .put("Enabled", "true");
        provisioner.provision(r, unchanged, ctx("abc123"));
        clearInvocations(apiGateway);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(apiGateway, never()).updateApiKey(any(), any(), anyList());
        verify(apiGateway, never()).restoreApiKeyTags(any(), any(), anyMap());
    }

    @Test
    void aRollbackWritesOnlyTheValuesThatDiffer() {
        ApiKey existing = key("abc123", "my-key", "abc123", true, "old", Map.of("team", "core"));
        storeHolds(existing);
        ObjectNode props = tags("team", "core").put("Name", "my-key").put("Description", "new").put("Enabled", "true");
        StackResource r = resource("abc123");
        provisioner.provision(r, props, ctx("abc123"));
        clearInvocations(apiGateway);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(apiGateway, never()).restoreApiKeyTags(any(), any(), anyMap());
        verify(apiGateway).updateApiKey(REGION, "abc123",
                List.of(Map.of("op", "replace", "path", "/description", "value", "old")));
        assertEquals("old", existing.getDescription());
    }

    @Test
    void aRollbackPutsBackAReservedTagTheUpdateRemoved() {
        ApiKey existing = key("abc123", "my-key", "abc123", true, "old", Map.of("_custom_id_", "pinned", "team", "core"));
        storeHolds(existing);
        ObjectNode props = tags("team", "core").put("Name", "my-key").put("Description", "old").put("Enabled", "true");
        StackResource r = resource("abc123");
        TagFixtures.gave(r, "_custom_id_", "team");
        provisioner.provision(r, props, ctx("abc123"));
        clearInvocations(apiGateway);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(apiGateway).restoreApiKeyTags(REGION, "abc123", Map.of("_custom_id_", "pinned", "team", "core"));
        verify(apiGateway, never()).untagApiKey(any(), any(), anyList());
    }

    @Test
    void aRefusedTagChangeLeavesTheOtherValuesUnpatched() {
        ApiKey existing = key("abc123", "my-key", "abc123", true, "old", Map.of());
        storeHolds(existing);
        ObjectNode props = tags("_custom_id_", "other").put("Name", "my-key").put("Description", "new");

        assertThrows(AwsException.class, () -> provisioner.provision(resource("abc123"), props, ctx("abc123")));

        verify(apiGateway, never()).updateApiKey(any(), any(), anyList());
        verify(apiGateway, never()).untagApiKey(any(), any(), anyList());
        verify(apiGateway, never()).restoreApiKeyTags(any(), any(), anyMap());
    }

    @Test
    void aFailedPatchPutsTheWholeKeyBack() {
        ApiKey existing = key("abc123", "my-key", "abc123", true, "old", Map.of("team", "core"));
        existing.setCustomerId("customer-1");
        storeHolds(existing);
        RuntimeException failure = new IllegalStateException("store write failed");
        // The first patch changes the stored key and then fails to save it, as a failing store write does.
        doAnswer(inv -> {
            applyPatches(existing, inv.getArgument(2));
            throw failure;
        }).doAnswer(inv -> {
            applyPatches(existing, inv.getArgument(2));
            return existing;
        }).when(apiGateway).updateApiKey(eq(REGION), eq("abc123"), anyList());
        ObjectNode props = tags("team", "platform")
                .put("Name", "my-key")
                .put("CustomerId", "customer-2")
                .put("Description", "new");
        StackResource r = resource("abc123");

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> provisioner.provision(r, props, ctx("abc123")));

        assertSame(failure, thrown);
        InOrder order = inOrder(apiGateway);
        order.verify(apiGateway).restoreApiKeyTags(REGION, "abc123", Map.of("team", "platform"));
        order.verify(apiGateway).restoreApiKeyTags(REGION, "abc123", Map.of("team", "core"));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<Map<String, String>>> patches = ArgumentCaptor.forClass(List.class);
        verify(apiGateway, times(2)).updateApiKey(eq(REGION), eq("abc123"), patches.capture());
        List<Map<String, String>> restore = patches.getAllValues().get(1);
        assertTrue(restore.stream().anyMatch(op ->
                "/customerId".equals(op.get("path")) && "customer-1".equals(op.get("value"))), restore.toString());
        assertTrue(restore.stream().anyMatch(op ->
                "/description".equals(op.get("path")) && "old".equals(op.get("value"))), restore.toString());
        assertTrue(restore.stream().anyMatch(op ->
                "/enabled".equals(op.get("path")) && "true".equals(op.get("value"))), restore.toString());
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aFailedUndoOfAFailedUpdateMarksTheRollbackFailed() {
        ApiKey existing = key("abc123", "my-key", "abc123", true, "old", Map.of("team", "core"));
        storeHolds(existing);
        RuntimeException restoreFailure = new IllegalStateException("store write failed again");
        doThrow(restoreFailure).when(apiGateway).restoreApiKeyTags(REGION, "abc123", Map.of("team", "core"));
        RuntimeException failure = new IllegalStateException("store write failed");
        doThrow(failure).when(apiGateway).updateApiKey(eq(REGION), eq("abc123"), anyList());
        ObjectNode props = tags("team", "platform").put("Name", "my-key").put("Description", "new");
        StackResource r = resource("abc123");

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> provisioner.provision(r, props, ctx("abc123")));

        assertSame(failure, thrown);
        assertTrue(List.of(thrown.getSuppressed()).contains(restoreFailure));
        String reason = r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR);
        assertTrue(reason != null && reason.contains("abc123") && reason.contains("store write failed again"),
                String.valueOf(reason));
    }

    @Test
    void aRestoreRethrowingTheUpdateFailureIsNotSuppressedInItself() {
        ApiKey existing = key("abc123", "my-key", "abc123", true, "old", Map.of());
        storeHolds(existing);
        RuntimeException failure = new IllegalStateException("store write failed");
        // Every patch changes the stored key and then fails to save it with the same exception object.
        doAnswer(inv -> {
            applyPatches(existing, inv.getArgument(2));
            throw failure;
        }).when(apiGateway).updateApiKey(eq(REGION), eq("abc123"), anyList());
        ObjectNode props = mapper.createObjectNode().put("Name", "my-key").put("Description", "new").put("Enabled", "true");
        StackResource r = resource("abc123");

        RuntimeException thrown = assertThrows(RuntimeException.class,
                () -> provisioner.provision(r, props, ctx("abc123")));

        assertSame(failure, thrown);
        assertEquals(0, thrown.getSuppressed().length);
        assertTrue(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aRollbackOfAKeyDeletedSinceTheUpdateFails() {
        ApiKey existing = key("abc123", "my-key", "abc123", true, "old", Map.of());
        when(apiGateway.findApiKey(REGION, "abc123")).thenReturn(Optional.of(existing));
        when(apiGateway.getApiKey(REGION, "abc123")).thenReturn(existing);
        when(apiGateway.updateApiKey(eq(REGION), eq("abc123"), anyList())).thenReturn(existing);
        StackResource r = resource("abc123");
        provisioner.provision(r, mapper.createObjectNode().put("Name", "my-key"), ctx("abc123"));
        AwsException gone = new AwsException("NotFoundException", "Invalid API Key identifier specified", 404);
        doThrow(gone).when(apiGateway).getApiKey(REGION, "abc123");
        doThrow(gone).when(apiGateway).updateApiKey(eq(REGION), eq("abc123"), anyList());
        doThrow(gone).when(apiGateway).restoreApiKeyTags(eq(REGION), eq("abc123"), anyMap());

        AwsException e = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("NotFoundException", e.getErrorCode());
    }

    @Test
    void aFailedStackUpdateDeletesTheKeyItCreatedInPlaceOfOneDeletedOutOfBand() {
        when(apiGateway.findApiKey(REGION, "gone")).thenReturn(Optional.empty());
        when(apiGateway.createApiKey(eq(REGION), anyMap()))
                .thenReturn(key("new1", "my-key", "new1", true, null, Map.of()));
        StackResource gone = resource("gone");
        gone.getAttributes().put("APIKeyId", "gone");
        ObjectNode props = mapper.createObjectNode().put("Name", "my-key");
        StackResource r = ProvisionContexts.provisionUpdate(provisioner, gone, props,
                ProvisionContexts.standalone("gone", props));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(apiGateway).deleteApiKey(REGION, "new1");
        assertEquals("gone", r.getPhysicalId());
        assertEquals("gone", r.getAttributes().get("APIKeyId"));
    }

    @Test
    void deleteDelegatesToTheService() {
        provisioner.delete(TYPE, "abc123", REGION);
        verify(apiGateway).deleteApiKey(REGION, "abc123");
    }

    @Test
    void deleteToleratesAKeyThatIsAlreadyGone() {
        doThrow(new AwsException("NotFoundException", "Invalid API Key identifier specified", 404))
                .when(apiGateway).deleteApiKey(REGION, "gone");

        assertDoesNotThrow(() -> provisioner.delete(TYPE, "gone", REGION));
    }
}
