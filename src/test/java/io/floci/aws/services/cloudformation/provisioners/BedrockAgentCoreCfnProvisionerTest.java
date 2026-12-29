package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.bedrockagentcorecontrol.AgentRuntimeSettings;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreControlService;
import io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreMemoryService;
import io.floci.aws.services.bedrockagentcorecontrol.MemorySettings;
import io.floci.aws.services.bedrockagentcorecontrol.model.AgentRuntime;
import io.floci.aws.services.bedrockagentcorecontrol.model.AgentRuntimeEndpoint;
import io.floci.aws.services.bedrockagentcorecontrol.model.Memory;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.testutil.LogCapture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.LogRecord;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The AgentCore provisioner in isolation, with both services mocked and a real template engine so
 * conditions and {@code AWS::NoValue} resolve the way they do in a stack.
 */
class BedrockAgentCoreCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String RUNTIME_ID = "agent-abcdefghij";
    private static final String RUNTIME_ARN = "arn:aws:bedrock-agentcore:us-east-1:000000000000:runtime/" + RUNTIME_ID;
    private static final String CAPACITY_PROVIDER_ARN =
            "arn:aws:bedrock-agentcore:us-east-1:123456789012:capacity-provider/pool-a1B2c3D4e5";
    private static final String OTHER_CAPACITY_PROVIDER_ARN =
            "arn:aws:bedrock-agentcore:us-east-1:123456789012:capacity-provider/pool-z9Y8x7W6v5";
    private static final String MEMORY_ID = "mem-abcdefghij";
    private static final String MEMORY_ARN = "arn:aws:bedrock-agentcore:us-east-1:000000000000:memory/" + MEMORY_ID;
    private static final String ENDPOINT_ARN = RUNTIME_ARN + "/runtime-endpoint/prod";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/agent";

    private final BedrockAgentCoreControlService runtimes = mock(BedrockAgentCoreControlService.class);
    private final BedrockAgentCoreMemoryService memories = mock(BedrockAgentCoreMemoryService.class);
    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private final BedrockAgentCoreCfnProvisioner provisioner =
            new BedrockAgentCoreCfnProvisioner(runtimes, memories, operationCaller);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    /** A real engine (conditions and intrinsics resolve as in a stack) with no conditions defined. */
    private ProvisionContext ctx(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone("000000000000", REGION,
                "my-stack", mapper, value -> value);
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId);
    }

    private static StackResource resource(String type) {
        StackResource r = new StackResource();
        r.setLogicalId("Res");
        r.setResourceType(type);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private JsonNode json(String text) {
        try {
            return mapper.readTree(text);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private AgentRuntime runtime(String description, Map<String, String> environment) {
        AgentRuntime runtime = new AgentRuntime();
        runtime.setAgentRuntimeId(RUNTIME_ID);
        runtime.setAgentRuntimeName("agent");
        runtime.setUuid("uuid");
        runtime.setRoleArn(ROLE_ARN);
        runtime.setDescription(description);
        runtime.setStatus("READY");
        runtime.setLatestVersion(1);
        runtime.setCreatedAt(Instant.EPOCH);
        runtime.setLastUpdatedAt(Instant.EPOCH);
        runtime.setAgentRuntimeArtifact(json("{\"containerConfiguration\":{\"containerUri\":\"img:1\"}}"));
        runtime.setNetworkConfiguration(json("{\"networkMode\":\"PUBLIC\"}"));
        runtime.setEnvironmentVariables(new HashMap<>(environment));
        runtime.setWorkloadIdentityArn("arn:wi");
        return runtime;
    }

    private Memory memory(String description, String roleArn) {
        Memory memory = new Memory();
        memory.setMemoryId(MEMORY_ID);
        memory.setName("mem");
        memory.setStatus("ACTIVE");
        memory.setDescription(description);
        memory.setEventExpiryDuration(30);
        memory.setMemoryExecutionRoleArn(roleArn);
        memory.setCreatedAt(Instant.EPOCH);
        memory.setUpdatedAt(Instant.EPOCH);
        return memory;
    }

    private static AgentRuntimeEndpoint endpoint(String description) {
        AgentRuntimeEndpoint endpoint = new AgentRuntimeEndpoint();
        endpoint.setName("prod");
        endpoint.setUuid("ep-uuid");
        endpoint.setTargetVersion("1");
        endpoint.setLiveVersion("1");
        endpoint.setStatus("READY");
        endpoint.setDescription(description);
        endpoint.setCreatedAt(Instant.EPOCH);
        endpoint.setLastUpdatedAt(Instant.EPOCH);
        return endpoint;
    }

    private ObjectNode endpointProps(String description, Map<String, String> tags) {
        ObjectNode props = mapper.createObjectNode();
        props.put("AgentRuntimeId", RUNTIME_ID);
        props.put("Name", "prod");
        if (description != null) {
            props.put("Description", description);
        }
        if (tags != null) {
            ObjectNode tagNode = props.putObject("Tags");
            tags.forEach(tagNode::put);
        }
        return props;
    }

    /** An endpoint the stack already owns at {@code arn:ep}, carrying the given tags. */
    private StackResource existingEndpoint(AgentRuntimeEndpoint existing, Map<String, String> tags) {
        AgentRuntime runtime = runtime(null, Map.of());
        when(runtimes.findEndpointByArn(REGION, ENDPOINT_ARN))
                .thenReturn(Optional.of(new BedrockAgentCoreControlService.EndpointLocation(runtime, existing)));
        when(runtimes.endpointArn(RUNTIME_ID, existing, REGION)).thenReturn(ENDPOINT_ARN);
        when(runtimes.getEndpoint(RUNTIME_ID, "prod", REGION)).thenReturn(existing);
        when(runtimes.getAgentRuntime(RUNTIME_ID, REGION)).thenReturn(runtime);
        when(runtimes.arn(any(), eq(REGION))).thenReturn(RUNTIME_ARN);
        when(runtimes.getEndpointTagsByArn(REGION, ENDPOINT_ARN)).thenAnswer(invocation -> new HashMap<>(tags));
        doAnswer(TagFixtures.takenFrom(tags)).when(runtimes)
                .untagEndpointByArn(eq(REGION), eq(ENDPOINT_ARN), anyList());
        doAnswer(TagFixtures.addedTo(tags)).when(runtimes).tagEndpointByArn(eq(REGION), eq(ENDPOINT_ARN), anyMap());
        StackResource r = resource("AWS::BedrockAgentCore::RuntimeEndpoint");
        r.setPhysicalId(ENDPOINT_ARN);
        return r;
    }

    private static ObjectNode runtimeProps(ObjectMapper mapper, String description, String tag) {
        ObjectNode props = mapper.createObjectNode();
        props.put("AgentRuntimeName", "agent");
        props.put("RoleArn", ROLE_ARN);
        props.putObject("AgentRuntimeArtifact").putObject("ContainerConfiguration").put("ContainerUri", "img:1");
        props.putObject("NetworkConfiguration").put("NetworkMode", "PUBLIC");
        if (description != null) {
            props.put("Description", description);
        }
        props.putObject("Tags").put("team", tag);
        return props;
    }

    @Test
    void unsupportedRuntimeHooksAndResourcesWarnOnceWithoutLoggingValues() {
        when(runtimes.createAgentRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any()))
                .thenReturn(runtime(null, Map.of()));
        when(runtimes.arn(any(), eq(REGION))).thenReturn(RUNTIME_ARN);
        ObjectNode props = runtimeProps(mapper, null, "agents");
        props.putNull("HooksConfiguration");
        props.putNull("ResourceConfigurations");
        List<LogRecord> absent = LogCapture.captureFromThisThread(BedrockAgentCoreCfnProvisioner.class,
                () -> provisioner.provision(resource("AWS::BedrockAgentCore::Runtime"), props, ctx(null)));
        assertTrue(absent.stream().noneMatch(record -> record.getLevel().intValue() >= Level.WARNING.intValue()));
        props.putObject("HooksConfiguration").put("private-value", "must-not-be-logged");
        props.putObject("ResourceConfigurations").put("private-value", "must-not-be-logged");
        List<LogRecord> logs = LogCapture.captureFromThisThread(BedrockAgentCoreCfnProvisioner.class, () -> {
            provisioner.provision(resource("AWS::BedrockAgentCore::Runtime"), props, ctx(null));
            provisioner.provision(resource("AWS::BedrockAgentCore::Runtime"), props, ctx(null));
        });
        for (String property : List.of("HooksConfiguration", "ResourceConfigurations")) {
            assertEquals(1, logs.stream().filter(record -> record.getLevel().intValue() >= Level.WARNING.intValue()
                    && LogCapture.formatted(record).contains("AWS::BedrockAgentCore::Runtime " + property
                    + " is accepted but not stored")).count(), property);
        }
        assertTrue(logs.stream().noneMatch(record -> LogCapture.formatted(record).contains("must-not-be-logged")));
    }

    @Test
    void aFnIfSelectingNoValueInsideNetworkConfigurationIsOmitted() {
        when(runtimes.createAgentRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any()))
                .thenReturn(runtime(null, Map.of()));
        when(runtimes.arn(any(), eq(REGION))).thenReturn(RUNTIME_ARN);
        ObjectNode props = runtimeProps(mapper, null, "agents");
        // No condition is defined, so Fn::If takes its else branch, as an undefined condition does.
        props.set("NetworkConfiguration", json("""
                {"NetworkMode": "PUBLIC",
                 "NetworkModeConfig": {"Fn::If": ["UseVpc", {"Subnets": ["subnet-1"]}, {"Ref": "AWS::NoValue"}]}}
                """));

        provisioner.provision(resource("AWS::BedrockAgentCore::Runtime"), props, ctx(null));

        ArgumentCaptor<JsonNode> network = ArgumentCaptor.forClass(JsonNode.class);
        verify(runtimes).createAgentRuntime(eq("agent"), any(), network.capture(), eq(ROLE_ARN), isNull(), any(),
                isNull(), isNull(), any(), isNull(), isNull(), eq(REGION));
        assertEquals(json("{\"networkMode\":\"PUBLIC\"}"), network.getValue(),
                "the NoValue member must be omitted, not resolved to an empty string");
    }

    @Test
    void aFailedTaggingAfterCreateDeletesTheRuntimeBeforePropagating() {
        when(runtimes.createAgentRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any()))
                .thenReturn(runtime(null, Map.of()));
        when(runtimes.arn(any(), eq(REGION))).thenReturn(RUNTIME_ARN);
        doThrow(new AwsException("ThrottlingException", "slow down", 429))
                .when(runtimes).tagByArn(eq(REGION), eq(RUNTIME_ARN), anyMap());
        StackResource r = resource("AWS::BedrockAgentCore::Runtime");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(r, runtimeProps(mapper, null, "agents"), ctx(null)));

        assertEquals("ThrottlingException", failure.getErrorCode());
        verify(runtimes).deleteAgentRuntime(RUNTIME_ID, null, REGION);
        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR),
                "the undo succeeded, so the engine must not try to delete the runtime again");
    }

    @Test
    void aFailedRuntimeLookupAfterCreateDeletesTheEndpoint() {
        AgentRuntimeEndpoint endpoint = endpoint(null);
        when(runtimes.createEndpoint(RUNTIME_ID, "prod", null, null, Map.of(), null, REGION)).thenReturn(endpoint);
        when(runtimes.endpointArn(RUNTIME_ID, endpoint, REGION)).thenReturn("arn:ep");
        when(runtimes.getAgentRuntime(RUNTIME_ID, REGION))
                .thenThrow(new AwsException("InternalServerException", "boom", 500));
        ObjectNode props = mapper.createObjectNode();
        props.put("AgentRuntimeId", RUNTIME_ID);
        props.put("Name", "prod");

        assertThrows(AwsException.class,
                () -> provisioner.provision(resource("AWS::BedrockAgentCore::RuntimeEndpoint"), props, ctx(null)));

        verify(runtimes).deleteEndpoint(RUNTIME_ID, "prod", null, REGION);
    }

    @Test
    void rollbackUpdateRestoresAnInPlaceRuntimeChangeAsANewVersion() {
        AgentRuntime prior = runtime("one", Map.of("K", "v"));
        when(runtimes.getAgentRuntime(RUNTIME_ID, REGION)).thenReturn(prior);
        when(runtimes.arn(any(), eq(REGION))).thenReturn(RUNTIME_ARN);
        Map<String, String> live = new HashMap<>(Map.of("team", "agents"));
        when(runtimes.getTagsByArn(REGION, RUNTIME_ARN)).thenAnswer(invocation -> new HashMap<>(live));
        doAnswer(TagFixtures.addedTo(live)).when(runtimes).tagByArn(eq(REGION), eq(RUNTIME_ARN), anyMap());
        when(runtimes.updateAgentRuntime(eq(RUNTIME_ID), any(), any(), any(), any(), any(), any(), any(), any(),
                eq(REGION)))
                .thenReturn(prior);
        StackResource r = resource("AWS::BedrockAgentCore::Runtime");
        r.setPhysicalId(RUNTIME_ID);
        // The update drops the environment and the description's value changes; the tag changes too.
        provisioner.provision(r, runtimeProps(mapper, "two", "ml"), ctx(RUNTIME_ID));
        verify(runtimes).updateAgentRuntime(eq(RUNTIME_ID), any(), any(), eq(ROLE_ARN), eq("two"), eq(Map.of()),
                isNull(), isNull(), eq(AgentRuntimeSettings.NONE), eq(REGION));
        assertTrue(r.getAttributes().containsKey(BedrockAgentCoreCfnProvisioner.IN_PLACE_PRIOR_ATTR));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(runtimes).updateAgentRuntime(eq(RUNTIME_ID), eq(prior.getAgentRuntimeArtifact()),
                eq(prior.getNetworkConfiguration()), eq(ROLE_ARN), eq("one"), eq(Map.of("K", "v")), isNull(), isNull(),
                eq(AgentRuntimeSettings.NONE), eq(REGION));
        verify(runtimes).tagByArn(REGION, RUNTIME_ARN, Map.of("team", "agents"));
        assertNull(r.getAttributes().get(BedrockAgentCoreCfnProvisioner.IN_PLACE_PRIOR_ATTR),
                "a spent snapshot is removed so a later rollback does not restore stale state");
    }

    @Test
    void aCreateOnlyChangeToARuntimeThatKeptItsNameIsRejected() {
        AgentRuntime prior = runtime("one", Map.of());
        when(runtimes.getAgentRuntime(RUNTIME_ID, REGION)).thenReturn(prior);
        StackResource r = resource("AWS::BedrockAgentCore::Runtime");
        r.setPhysicalId(RUNTIME_ID);
        ObjectNode before = runtimeProps(mapper, "one", "agents");
        before.putArray("CpuConfigurations").addObject().put("Architecture", "ARM64");
        ObjectNode after = runtimeProps(mapper, "one", "agents");
        after.putArray("CpuConfigurations").addObject().put("Architecture", "X86_64");
        ProvisionContext update = new ProvisionContext(ctx(null).engine(), REGION, "000000000000", "my-stack",
                RUNTIME_ID, event -> { }, before,
                PropertyChanges.between("AWS::BedrockAgentCore::Runtime", true, before, after));

        AwsException e = assertThrows(AwsException.class, () -> provisioner.provision(r, after, update));

        assertEquals("ValidationError", e.getErrorCode());
        assertTrue(e.getMessage().contains("custom-named resource requires replacing"), e.getMessage());
        verify(runtimes, never()).updateAgentRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
        verify(runtimes, never()).createAgentRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any());
    }

    @Test
    void anUnchangedRuntimeIsNeitherUpdatedNorSnapshotted() {
        AgentRuntime prior = runtime("one", Map.of());
        when(runtimes.getAgentRuntime(RUNTIME_ID, REGION)).thenReturn(prior);
        when(runtimes.arn(any(), eq(REGION))).thenReturn(RUNTIME_ARN);
        when(runtimes.getTagsByArn(REGION, RUNTIME_ARN)).thenReturn(new HashMap<>(Map.of("team", "agents")));
        StackResource r = resource("AWS::BedrockAgentCore::Runtime");
        r.setPhysicalId(RUNTIME_ID);

        provisioner.provision(r, runtimeProps(mapper, "one", "agents"), ctx(RUNTIME_ID));

        verify(runtimes, never()).updateAgentRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
        assertFalse(r.getAttributes().containsKey(BedrockAgentCoreCfnProvisioner.IN_PLACE_PRIOR_ATTR));
        assertEquals("1", r.getAttributes().get("AgentRuntimeVersion"));
    }

    /** The runtime with the five stored settings, and the same five as a template writes them. */
    private AgentRuntime runtimeWithSettings() {
        AgentRuntime prior = runtime("one", Map.of());
        prior.setLifecycleConfiguration(json("{\"idleRuntimeSessionTimeout\":900,\"maxLifetime\":3600}"));
        prior.setRequestHeaderConfiguration(json("{\"requestHeaderAllowlist\":[\"X-Tenant\"]}"));
        prior.setFilesystemConfigurations(json("[{\"sessionStorage\":{\"mountPath\":\"/mnt/work\"}}]"));
        prior.setPlatformVersion("V1");
        prior.setCapacityProviderConfiguration(json("{\"capacityProviderArn\":\"" + CAPACITY_PROVIDER_ARN + "\"}"));
        when(runtimes.getAgentRuntime(RUNTIME_ID, REGION)).thenReturn(prior);
        when(runtimes.arn(any(), eq(REGION))).thenReturn(RUNTIME_ARN);
        when(runtimes.getTagsByArn(REGION, RUNTIME_ARN)).thenReturn(new HashMap<>(Map.of("team", "agents")));
        when(runtimes.updateAgentRuntime(eq(RUNTIME_ID), any(), any(), any(), any(), any(), any(), any(), any(),
                eq(REGION))).thenReturn(prior);
        return prior;
    }

    private ObjectNode runtimePropsWithSettings(int maxLifetime) {
        ObjectNode props = runtimeProps(mapper, "one", "agents");
        props.set("LifecycleConfiguration", json("{\"IdleRuntimeSessionTimeout\": 900, \"MaxLifetime\": "
                + maxLifetime + "}"));
        props.set("RequestHeaderConfiguration", json("{\"RequestHeaderAllowlist\": [\"X-Tenant\"]}"));
        props.set("FilesystemConfigurations", json("[{\"SessionStorage\": {\"MountPath\": \"/mnt/work\"}}]"));
        props.put("PlatformVersion", "V1");
        props.set("CapacityProviderConfiguration", json("{\"CapacityProviderArn\": \"" + CAPACITY_PROVIDER_ARN + "\"}"));
        return props;
    }

    @Test
    void aPlatformVersionAndCapacityProviderAreStoredAndTheOperatingSystemConfigurationIsWarnedAboutOnce() {
        when(runtimes.createAgentRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any())).thenReturn(runtime(null, Map.of()));
        when(runtimes.arn(any(), eq(REGION))).thenReturn(RUNTIME_ARN);
        ObjectNode props = runtimeProps(mapper, null, "agents");
        props.put("PlatformVersion", "V2");
        props.set("CapacityProviderConfiguration", json("{\"CapacityProviderArn\": \"" + CAPACITY_PROVIDER_ARN
                + "\", \"OperatingSystemConfiguration\": {\"Family\": \"must-not-be-logged\"}}"));

        List<LogRecord> logs = LogCapture.captureFromThisThread(BedrockAgentCoreCfnProvisioner.class, () -> {
            provisioner.provision(resource("AWS::BedrockAgentCore::Runtime"), props, ctx(null));
            provisioner.provision(resource("AWS::BedrockAgentCore::Runtime"), props, ctx(null));
        });

        ArgumentCaptor<AgentRuntimeSettings> settings = ArgumentCaptor.forClass(AgentRuntimeSettings.class);
        verify(runtimes, times(2)).createAgentRuntime(eq("agent"), any(), any(), eq(ROLE_ARN), isNull(), any(),
                isNull(), isNull(), settings.capture(), isNull(), isNull(), eq(REGION));
        assertEquals("V2", settings.getValue().platformVersion());
        assertEquals(json("{\"capacityProviderArn\":\"" + CAPACITY_PROVIDER_ARN + "\"}"),
                settings.getValue().capacityProviderConfiguration(), "only the member the API takes is stored");
        assertEquals(1, logs.stream().filter(record -> record.getLevel().intValue() >= Level.WARNING.intValue()
                && LogCapture.formatted(record).contains("CapacityProviderConfiguration.OperatingSystemConfiguration"
                + " is accepted but not stored")).count());
        assertTrue(logs.stream().noneMatch(record -> LogCapture.formatted(record).contains("must-not-be-logged")));
    }

    @Test
    void aChangedPlatformVersionOrCapacityProviderIsUpdatedInPlaceAndRollbackPutsThePriorOnesBack() {
        AgentRuntime prior = runtimeWithSettings();
        StackResource r = resource("AWS::BedrockAgentCore::Runtime");
        r.setPhysicalId(RUNTIME_ID);
        ObjectNode props = runtimePropsWithSettings(3600);
        props.put("PlatformVersion", "V2");
        props.set("CapacityProviderConfiguration", json("{\"CapacityProviderArn\": \"" + OTHER_CAPACITY_PROVIDER_ARN
                + "\"}"));

        provisioner.provision(r, props, ctx(RUNTIME_ID));

        AgentRuntimeSettings changed = new AgentRuntimeSettings(prior.getLifecycleConfiguration(),
                prior.getRequestHeaderConfiguration(), prior.getFilesystemConfigurations(), "V2",
                json("{\"capacityProviderArn\":\"" + OTHER_CAPACITY_PROVIDER_ARN + "\"}"));
        verify(runtimes).updateAgentRuntime(eq(RUNTIME_ID), any(), any(), eq(ROLE_ARN), eq("one"), any(), isNull(),
                isNull(), eq(changed), eq(REGION));

        assertTrue(provisioner.rollbackUpdate(r));

        AgentRuntimeSettings restored = new AgentRuntimeSettings(prior.getLifecycleConfiguration(),
                prior.getRequestHeaderConfiguration(), prior.getFilesystemConfigurations(), "V1",
                json("{\"capacityProviderArn\":\"" + CAPACITY_PROVIDER_ARN + "\"}"));
        verify(runtimes).updateAgentRuntime(eq(RUNTIME_ID), any(), any(), eq(ROLE_ARN), eq("one"), any(), isNull(),
                isNull(), eq(restored), eq(REGION));
    }

    @Test
    void lifecycleRequestHeadersAndFilesystemsAreStoredWithTheCreatedRuntime() {
        when(runtimes.createAgentRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any())).thenReturn(runtime(null, Map.of()));
        when(runtimes.arn(any(), eq(REGION))).thenReturn(RUNTIME_ARN);
        ObjectNode props = runtimeProps(mapper, null, "agents");
        props.set("LifecycleConfiguration", json("{\"IdleRuntimeSessionTimeout\": \"900\", \"MaxLifetime\": 3600}"));
        props.set("RequestHeaderConfiguration", json("{\"RequestHeaderAllowlist\": [\"X-Tenant\", \"X-Trace\"]}"));
        props.set("FilesystemConfigurations", json("[{\"SessionStorage\": {\"MountPath\": \"/mnt/work\"}}]"));

        List<LogRecord> logs = LogCapture.captureFromThisThread(BedrockAgentCoreCfnProvisioner.class,
                () -> provisioner.provision(resource("AWS::BedrockAgentCore::Runtime"), props, ctx(null)));

        ArgumentCaptor<AgentRuntimeSettings> settings = ArgumentCaptor.forClass(AgentRuntimeSettings.class);
        verify(runtimes).createAgentRuntime(eq("agent"), any(), any(), eq(ROLE_ARN), isNull(), any(), isNull(),
                isNull(), settings.capture(), isNull(), isNull(), eq(REGION));
        assertEquals(json("{\"idleRuntimeSessionTimeout\":900,\"maxLifetime\":3600}"),
                settings.getValue().lifecycleConfiguration(), "a number written as text is stored as a number");
        assertEquals(json("{\"requestHeaderAllowlist\":[\"X-Tenant\",\"X-Trace\"]}"),
                settings.getValue().requestHeaderConfiguration());
        assertEquals(json("[{\"sessionStorage\":{\"mountPath\":\"/mnt/work\"}}]"),
                settings.getValue().filesystemConfigurations());
        assertTrue(logs.stream().noneMatch(record -> record.getLevel().intValue() >= Level.WARNING.intValue()),
                "a stored property is not reported as dropped");
    }

    @Test
    void aChangedSettingIsUpdatedInPlaceAndRollbackPutsThePriorSettingsBack() {
        AgentRuntime prior = runtimeWithSettings();
        StackResource r = resource("AWS::BedrockAgentCore::Runtime");
        r.setPhysicalId(RUNTIME_ID);

        provisioner.provision(r, runtimePropsWithSettings(7200), ctx(RUNTIME_ID));

        AgentRuntimeSettings changed = new AgentRuntimeSettings(
                json("{\"idleRuntimeSessionTimeout\":900,\"maxLifetime\":7200}"),
                prior.getRequestHeaderConfiguration(), prior.getFilesystemConfigurations(),
                prior.getPlatformVersion(), prior.getCapacityProviderConfiguration());
        verify(runtimes).updateAgentRuntime(eq(RUNTIME_ID), any(), any(), eq(ROLE_ARN), eq("one"), any(), isNull(),
                isNull(), eq(changed), eq(REGION));

        assertTrue(provisioner.rollbackUpdate(r));

        AgentRuntimeSettings restored = new AgentRuntimeSettings(prior.getLifecycleConfiguration(),
                prior.getRequestHeaderConfiguration(), prior.getFilesystemConfigurations(),
                prior.getPlatformVersion(), prior.getCapacityProviderConfiguration());
        verify(runtimes).updateAgentRuntime(eq(RUNTIME_ID), any(), any(), eq(ROLE_ARN), eq("one"), any(), isNull(),
                isNull(), eq(restored), eq(REGION));
    }

    @Test
    void settingsTheTemplateNoLongerCarriesAreClearedOnTheRuntime() {
        runtimeWithSettings();
        StackResource r = resource("AWS::BedrockAgentCore::Runtime");
        r.setPhysicalId(RUNTIME_ID);

        provisioner.provision(r, runtimeProps(mapper, "one", "agents"), ctx(RUNTIME_ID));

        verify(runtimes).updateAgentRuntime(eq(RUNTIME_ID), any(), any(), eq(ROLE_ARN), eq("one"), any(), isNull(),
                isNull(), eq(AgentRuntimeSettings.NONE), eq(REGION));
    }

    @Test
    void unchangedSettingsLeaveTheRuntimeAlone() {
        runtimeWithSettings();
        StackResource r = resource("AWS::BedrockAgentCore::Runtime");
        r.setPhysicalId(RUNTIME_ID);

        provisioner.provision(r, runtimePropsWithSettings(3600), ctx(RUNTIME_ID));

        verify(runtimes, never()).updateAgentRuntime(any(), any(), any(), any(), any(), any(), any(), any(), any(),
                any());
        assertFalse(r.getAttributes().containsKey(BedrockAgentCoreCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void aFailedTagReconcileAfterAnInPlaceMemoryUpdateRestoresTheMemoryBeforePropagating() {
        Memory prior = memory("one", ROLE_ARN);
        when(memories.getByArn(REGION, MEMORY_ARN)).thenReturn(prior);
        when(memories.get(MEMORY_ID, REGION)).thenReturn(prior);
        when(memories.arn(any(), eq(REGION))).thenReturn(MEMORY_ARN);
        when(memories.getTagsByArn(REGION, MEMORY_ARN)).thenReturn(new HashMap<>(Map.of("team", "agents")));
        when(memories.update(eq(MEMORY_ID), any(), anyInt(), any(), any(MemorySettings.class), anyBoolean(), eq(REGION)))
                .thenReturn(prior);
        doThrow(new AwsException("ThrottlingException", "slow down", 429))
                .when(memories).untagByArn(eq(REGION), eq(MEMORY_ARN), eq(List.of("team")));
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "mem");
        props.put("EventExpiryDuration", 45);
        StackResource r = resource("AWS::BedrockAgentCore::Memory");
        r.setPhysicalId(MEMORY_ARN);

        TagFixtures.gave(r, "team");
        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx(MEMORY_ARN)));

        // The template dropped the description and the role, so the update cleared them; the
        // restore puts both back with the prior expiry, before the engine discards this attempt.
        verify(memories).update(MEMORY_ID, null, 45, null, MemorySettings.NONE, true, REGION);
        verify(memories).update(MEMORY_ID, "one", 30, ROLE_ARN, MemorySettings.NONE, true, REGION);
        verify(memories, never()).tagByArn(any(), any(), anyMap());
        assertFalse(r.getAttributes().containsKey(BedrockAgentCoreCfnProvisioner.IN_PLACE_PRIOR_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    private static final String MEMORY_STREAM_ARN = "arn:aws:kinesis:us-east-1:000000000000:stream/records";

    private ObjectNode memoryPropsWithSettings(String indexedKeys, String namespaceKeys, boolean stream) {
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "mem");
        props.put("EventExpiryDuration", 30);
        if (indexedKeys != null) {
            props.set("IndexedKeys", json(indexedKeys));
        }
        if (namespaceKeys != null) {
            props.set("NamespaceKeys", json(namespaceKeys));
        }
        if (stream) {
            props.set("StreamDeliveryResources", json("{\"Resources\":[{\"Kinesis\":{\"DataStreamArn\":\""
                    + MEMORY_STREAM_ARN + "\",\"ContentConfigurations\":[{\"Type\":\"MEMORY_RECORDS\","
                    + "\"Level\":\"METADATA_ONLY\"}]}}]}"));
        }
        return props;
    }

    private static final String MEMORY_STREAM_API = "{\"resources\":[{\"kinesis\":{\"dataStreamArn\":\""
            + MEMORY_STREAM_ARN + "\",\"contentConfigurations\":[{\"type\":\"MEMORY_RECORDS\","
            + "\"level\":\"METADATA_ONLY\"}]}}]}";

    private Memory memoryWithSettings() {
        Memory prior = memory(null, null);
        prior.setIndexedKeys(json("[{\"key\":\"tier\",\"type\":\"STRING\"}]"));
        prior.setNamespaceKeys(json("[{\"key\":\"team\"}]"));
        prior.setStreamDeliveryResources(json(MEMORY_STREAM_API));
        when(memories.getByArn(REGION, MEMORY_ARN)).thenReturn(prior);
        when(memories.arn(any(), eq(REGION))).thenReturn(MEMORY_ARN);
        when(memories.getTagsByArn(REGION, MEMORY_ARN)).thenReturn(new HashMap<>());
        when(memories.update(eq(MEMORY_ID), any(), anyInt(), any(), any(MemorySettings.class), anyBoolean(),
                eq(REGION))).thenReturn(prior);
        return prior;
    }

    @Test
    void aCreatedMemoryCarriesItsIndexedKeysNamespaceKeysAndStreamDeliveryInTheApiShape() {
        Memory created = memory(null, null);
        Caller caller = Caller.role(ROLE_ARN);
        when(operationCaller.caller(REGION)).thenReturn(caller);
        when(memories.create(any(), any(), any(), any(), any(), any(MemorySettings.class), any(), any(), eq(REGION),
                any())).thenReturn(created);
        when(memories.arn(any(), eq(REGION))).thenReturn(MEMORY_ARN);
        StackResource r = resource("AWS::BedrockAgentCore::Memory");

        provisioner.provision(r, memoryPropsWithSettings("[{\"Key\":\"tier\",\"Type\":\"STRING\"}]",
                "[{\"Key\":\"team\",\"Validation\":{\"AllowedValues\":[\"a\",\"b\"]}}]", true), ctx(null));

        ArgumentCaptor<MemorySettings> settings = ArgumentCaptor.forClass(MemorySettings.class);
        verify(memories).create(eq("mem"), eq(30), isNull(), isNull(), isNull(), settings.capture(), anyMap(),
                isNull(), eq(REGION), eq(caller));
        assertEquals(json("[{\"key\":\"tier\",\"type\":\"STRING\"}]"), settings.getValue().indexedKeys());
        assertEquals(json("[{\"key\":\"team\",\"validation\":{\"allowedValues\":[\"a\",\"b\"]}}]"),
                settings.getValue().namespaceKeys());
        assertEquals(json(MEMORY_STREAM_API), settings.getValue().streamDeliveryResources());
    }

    @Test
    void anUpdateAddsTheNewIndexedKeysAndReplacesTheNamespaceKeysAndStreamDelivery() {
        memoryWithSettings();
        StackResource r = resource("AWS::BedrockAgentCore::Memory");
        r.setPhysicalId(MEMORY_ARN);

        provisioner.provision(r, memoryPropsWithSettings("[{\"Key\":\"region\",\"Type\":\"NUMBER\"}]",
                "[{\"Key\":\"env\"}]", false), ctx(MEMORY_ARN));

        ArgumentCaptor<MemorySettings> settings = ArgumentCaptor.forClass(MemorySettings.class);
        verify(memories).update(eq(MEMORY_ID), isNull(), eq(30), isNull(), settings.capture(), eq(true), eq(REGION));
        assertEquals(json("[{\"key\":\"tier\",\"type\":\"STRING\"},{\"key\":\"region\",\"type\":\"NUMBER\"}]"),
                settings.getValue().indexedKeys());
        assertEquals(json("[{\"key\":\"env\"}]"), settings.getValue().namespaceKeys());
        assertNull(settings.getValue().streamDeliveryResources(), "a stream the template drops is cleared");
    }

    @Test
    void anIndexedKeyTheTemplateDropsStaysIndexedAndChangesNothing() {
        memoryWithSettings();
        StackResource r = resource("AWS::BedrockAgentCore::Memory");
        r.setPhysicalId(MEMORY_ARN);

        provisioner.provision(r, memoryPropsWithSettings(null, "[{\"Key\":\"team\"}]", true), ctx(MEMORY_ARN));

        verify(memories, never()).update(any(), any(), any(), any(), any(MemorySettings.class), anyBoolean(), any());
        assertFalse(r.getAttributes().containsKey(BedrockAgentCoreCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void aFailedMemoryUpdateRestoresTheSettingsTheMemoryHad() {
        Memory prior = memoryWithSettings();
        when(memories.getTagsByArn(REGION, MEMORY_ARN)).thenReturn(new HashMap<>(Map.of("team", "agents")));
        doThrow(new AwsException("ThrottlingException", "slow down", 429))
                .when(memories).untagByArn(eq(REGION), eq(MEMORY_ARN), eq(List.of("team")));
        StackResource r = resource("AWS::BedrockAgentCore::Memory");
        r.setPhysicalId(MEMORY_ARN);

        TagFixtures.gave(r, "team");
        assertThrows(AwsException.class, () -> provisioner.provision(r,
                memoryPropsWithSettings("[{\"Key\":\"region\",\"Type\":\"NUMBER\"}]", null, false),
                ctx(MEMORY_ARN)));

        verify(memories).update(MEMORY_ID, null, 30, null,
                new MemorySettings(prior.getIndexedKeys(), prior.getNamespaceKeys(),
                        prior.getStreamDeliveryResources()), true, REGION);
    }

    @Test
    void anOmittedEndpointDescriptionIsClearedThroughTheReplacingUpdate() {
        AgentRuntime runtime = runtime(null, Map.of());
        AgentRuntimeEndpoint existing = endpoint("old");
        when(runtimes.findEndpointByArn(REGION, "arn:ep"))
                .thenReturn(Optional.of(new BedrockAgentCoreControlService.EndpointLocation(runtime, existing)));
        when(runtimes.updateEndpoint(eq(RUNTIME_ID), eq("prod"), any(), any(), anyBoolean(), eq(REGION)))
                .thenReturn(existing);
        when(runtimes.endpointArn(RUNTIME_ID, existing, REGION)).thenReturn("arn:ep");
        when(runtimes.arn(any(), eq(REGION))).thenReturn(RUNTIME_ARN);
        ObjectNode props = mapper.createObjectNode();
        props.put("AgentRuntimeId", RUNTIME_ID);
        props.put("Name", "prod");
        StackResource r = resource("AWS::BedrockAgentCore::RuntimeEndpoint");
        r.setPhysicalId("arn:ep");

        provisioner.provision(r, props, ctx("arn:ep"));

        verify(runtimes).updateEndpoint(RUNTIME_ID, "prod", null, null, true, REGION);
        assertEquals("arn:ep", r.getPhysicalId());
    }

    @Test
    void endpointTagsAreStoredWithTheCreatedEndpoint() {
        AgentRuntimeEndpoint created = endpoint(null);
        when(runtimes.createEndpoint(any(), any(), any(), any(), anyMap(), any(), any())).thenReturn(created);
        when(runtimes.endpointArn(RUNTIME_ID, created, REGION)).thenReturn(ENDPOINT_ARN);
        when(runtimes.getAgentRuntime(RUNTIME_ID, REGION)).thenReturn(runtime(null, Map.of()));
        when(runtimes.arn(any(), eq(REGION))).thenReturn(RUNTIME_ARN);
        StackResource r = resource("AWS::BedrockAgentCore::RuntimeEndpoint");

        provisioner.provision(r, endpointProps(null, Map.of("team", "agents")), ctx(null));

        verify(runtimes).createEndpoint(RUNTIME_ID, "prod", null, null, Map.of("team", "agents"), null, REGION);
        assertEquals(ENDPOINT_ARN, r.getPhysicalId());
    }

    @Test
    void aTagOnlyEndpointChangeIsReconciledWithoutUpdatingTheEndpoint() {
        StackResource r = existingEndpoint(endpoint("same"),
                new HashMap<>(Map.of("team", "agents", "stage", "beta")));

        TagFixtures.gave(r, "stage");
        provisioner.provision(r, endpointProps("same", Map.of("team", "ml")), ctx(ENDPOINT_ARN));

        verify(runtimes, never()).updateEndpoint(any(), any(), any(), any(), anyBoolean(), any());
        verify(runtimes).untagEndpointByArn(REGION, ENDPOINT_ARN, List.of("stage"));
        verify(runtimes).tagEndpointByArn(REGION, ENDPOINT_ARN, Map.of("team", "ml"));
        assertFalse(r.getAttributes().containsKey(BedrockAgentCoreCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void omittingEndpointTagsRemovesTheStoredOnes() {
        StackResource r = existingEndpoint(endpoint("same"), new HashMap<>(Map.of("team", "agents")));

        TagFixtures.gave(r, "team");
        provisioner.provision(r, endpointProps("same", null), ctx(ENDPOINT_ARN));

        verify(runtimes).untagEndpointByArn(REGION, ENDPOINT_ARN, List.of("team"));
        verify(runtimes, never()).tagEndpointByArn(any(), any(), anyMap());
    }

    @Test
    void anEndpointWithUnchangedTagsIsNeitherRetaggedNorSnapshotted() {
        StackResource r = existingEndpoint(endpoint("same"), new HashMap<>(Map.of("team", "agents")));

        provisioner.provision(r, endpointProps("same", Map.of("team", "agents")), ctx(ENDPOINT_ARN));

        verify(runtimes, never()).tagEndpointByArn(any(), any(), anyMap());
        verify(runtimes, never()).untagEndpointByArn(any(), any(), any());
        assertFalse(r.getAttributes().containsKey(BedrockAgentCoreCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void rollbackUpdateRestoresTheEndpointsPriorTags() {
        AgentRuntimeEndpoint existing = endpoint("same");
        Map<String, String> stored = new HashMap<>(Map.of("team", "agents"));
        StackResource r = existingEndpoint(existing, stored);
        TagFixtures.gave(r, "team");
        provisioner.provision(r, endpointProps("same", Map.of("owner", "ml")), ctx(ENDPOINT_ARN));
        assertEquals(Map.of("owner", "ml"), stored);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(runtimes).untagEndpointByArn(REGION, ENDPOINT_ARN, List.of("owner"));
        verify(runtimes).tagEndpointByArn(REGION, ENDPOINT_ARN, Map.of("team", "agents"));
        verify(runtimes, never()).updateEndpoint(any(), any(), any(), any(), anyBoolean(), any());
        assertNull(r.getAttributes().get(BedrockAgentCoreCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void aFailedEndpointTagWriteRestoresTheKeysRemovedBeforeIt() {
        AgentRuntimeEndpoint existing = endpoint("old");
        Map<String, String> stored = new HashMap<>(Map.of("team", "agents"));
        StackResource r = existingEndpoint(existing, stored);
        when(runtimes.updateEndpoint(eq(RUNTIME_ID), eq("prod"), any(), any(), anyBoolean(), eq(REGION)))
                .thenReturn(existing);
        doThrow(new AwsException("ThrottlingException", "slow down", 429))
                .when(runtimes).tagEndpointByArn(REGION, ENDPOINT_ARN, Map.of("owner", "ml"));

        TagFixtures.gave(r, "team");
        assertThrows(AwsException.class,
                () -> provisioner.provision(r, endpointProps("new", Map.of("owner", "ml")), ctx(ENDPOINT_ARN)));

        verify(runtimes).untagEndpointByArn(REGION, ENDPOINT_ARN, List.of("team"));
        verify(runtimes).updateEndpoint(RUNTIME_ID, "prod", null, "new", true, REGION);
        verify(runtimes).updateEndpoint(RUNTIME_ID, "prod", "1", "old", true, REGION);
        verify(runtimes).tagEndpointByArn(REGION, ENDPOINT_ARN, Map.of("team", "agents"));
        assertFalse(r.getAttributes().containsKey(BedrockAgentCoreCfnProvisioner.IN_PLACE_PRIOR_ATTR));
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
    }

    @Test
    void aTagRestoreThatFailedIsRetriedFromTheSnapshot() {
        Map<String, String> stored = new HashMap<>(Map.of("team", "agents"));
        StackResource attempt = existingEndpoint(endpoint("same"), stored);
        doThrow(new AwsException("ThrottlingException", "slow down", 429))
                .when(runtimes).tagEndpointByArn(eq(REGION), eq(ENDPOINT_ARN), anyMap());

        TagFixtures.gave(attempt, "team");
        assertThrows(AwsException.class,
                () -> provisioner.provision(attempt, endpointProps("same", Map.of("owner", "ml")), ctx(ENDPOINT_ARN)));
        assertTrue(attempt.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));

        doNothing().when(runtimes).tagEndpointByArn(eq(REGION), eq(ENDPOINT_ARN), anyMap());
        assertTrue(provisioner.rollbackUpdate(attempt));

        verify(runtimes, times(2)).tagEndpointByArn(REGION, ENDPOINT_ARN, Map.of("team", "agents"));
        assertNull(attempt.getAttributes().get(BedrockAgentCoreCfnProvisioner.IN_PLACE_PRIOR_ATTR));
    }

    @Test
    void anEndpointUndoThatCompletedLeavesThePreviousResourceAlone() {
        StackResource attempt = existingEndpoint(endpoint("same"), new HashMap<>(Map.of("team", "agents")));
        StackResource committed = resource("AWS::BedrockAgentCore::RuntimeEndpoint");
        provisioner.provision(attempt, endpointProps("same", Map.of("team", "ml")), ctx(ENDPOINT_ARN));

        provisioner.mergeFailedUpdateResourceTracking(committed, attempt);

        assertTrue(committed.getAttributes().isEmpty());
    }
}
