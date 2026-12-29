package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.bedrock.BedrockService;
import io.floci.aws.services.bedrock.GuardrailKeyAccess;
import io.floci.aws.services.bedrock.model.Guardrail;
import io.floci.aws.services.cloudformation.CfnOperationCaller;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.kms.KmsService;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.Map;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionUpdate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class BedrockGuardrailCfnProvisionerTest {

    private static final String GUARDRAIL = "AWS::Bedrock::Guardrail";
    private static final String VERSION = "AWS::Bedrock::GuardrailVersion";
    private static final String REGION = "us-east-1";
    private static final String POLICY = "{\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":"
            + "\"arn:aws:iam::000000000000:root\"},\"Action\":\"bedrock:ApplyGuardrail\",\"Resource\":\"%s\"}]}";
    private static final JsonNode BEFORE = json("""
            {"Name":"before","Description":"one","BlockedInputMessaging":"in","BlockedOutputsMessaging":"out",
             "ContextualGroundingPolicyConfig":{"FiltersConfig":[
               {"Type":"GROUNDING","Threshold":"0.5","Enabled":"true"}]},
             "WordPolicyConfig":{"WordsConfig":[{"Text":7}]},
             "Tags":[{"Key":"stage","Value":"old"},{"Key":"dropped","Value":"x"}]}""");
    private static final JsonNode AFTER = json("""
            {"Name":"after","BlockedInputMessaging":"no","BlockedOutputsMessaging":"none",
             "TopicPolicyConfig":{"TopicsConfig":[{"Name":"money","Definition":"Advice on money","Type":"DENY"}]},
             "Tags":[{"Key":"stage","Value":"new"},{"Key":"added","Value":"y"}]}""");

    @TempDir
    Path directory;

    private StorageFactory storage;
    private BedrockService bedrock;
    private final GuardrailKeyAccess keyAccess = mock(GuardrailKeyAccess.class);
    private final CfnOperationCaller operationCaller = mock(CfnOperationCaller.class);
    private BedrockGuardrailCfnProvisioner provisioner;

    @BeforeEach
    void openBedrock() {
        storage = StorageFactories.open(StorageFactories.config(directory, "000000000000"), "memory");
        bedrock = new BedrockService(storage, new RegionResolver(REGION, "000000000000"), JacksonConfig.jsonMapper(),
                mock(KmsService.class));
        provisioner = new BedrockGuardrailCfnProvisioner(bedrock, CfnResourceAccesses.unchecked(), keyAccess,
                operationCaller);
    }

    @AfterEach
    void closeStorage() {
        storage.shutdownAll();
    }

    /** A parameter gives a number or a flag as text, and YAML gives a word that looks like a number as one. */
    @Test
    void aCreateSendsEachValueAsTheTypeBedrockReads() {
        StackResource resource = created(GUARDRAIL, BEFORE);
        Guardrail guardrail = guardrail(resource);

        assertEquals(guardrail.getGuardrailArn(), resource.getPhysicalId());
        assertEquals(guardrail.getGuardrailId(), resource.getAttributes().get("GuardrailId"));
        assertEquals("DRAFT", resource.getAttributes().get("Version"));
        JsonNode filter = guardrail.getContextualGroundingPolicy().path("filters").path(0);
        assertEquals(0.5, filter.path("threshold").doubleValue());
        assertTrue(filter.path("enabled").booleanValue());
        assertEquals("7", guardrail.getWordPolicy().path("words").path(0).path("text").stringValue());
        assertEquals(Map.of("stage", "old", "dropped", "x"), tags(resource));
    }

    @Test
    void anUpdateLeavesWhatTheTemplateDoesNotNameAndARollbackPutsTheRestBack() {
        StackResource resource = created(GUARDRAIL, BEFORE);
        String arn = resource.getPhysicalId();
        bedrock.tagResource(arn, Map.of("outside", "z"), REGION);

        StackResource updated = provisionUpdate(provisioner, resource, AFTER, standalone(arn, BEFORE));
        bedrock.putResourcePolicy(arn, POLICY.formatted(arn), REGION);

        Guardrail after = guardrail(updated);
        assertEquals("after", after.getName());
        assertNull(after.getDescription());
        assertNull(after.getWordPolicy());
        assertNull(after.getContextualGroundingPolicy());
        assertEquals("money", after.getTopicPolicy().path("topics").path(0).path("name").stringValue());
        assertEquals(Map.of("stage", "new", "added", "y", "outside", "z"), tags(updated));

        assertTrue(provisioner.rollbackUpdate(updated));
        Guardrail restored = guardrail(updated);
        assertEquals("before", restored.getName());
        assertEquals("one", restored.getDescription());
        assertNull(restored.getTopicPolicy());
        assertEquals("7", restored.getWordPolicy().path("words").path(0).path("text").stringValue());
        assertEquals(Map.of("stage", "old", "dropped", "x", "outside", "z"), tags(updated));
        assertEquals(POLICY.formatted(arn), bedrock.getResourcePolicy(arn, REGION));
    }

    /** The settings are set before the tags, which are over the limit of 50 here. */
    @Test
    void anUpdateWhoseTagsAreRefusedPutsTheSettingsBack() {
        StackResource resource = created(GUARDRAIL, BEFORE);
        String arn = resource.getPhysicalId();
        bedrock.tagResource(arn, IntStream.range(0, 48).boxed()
                .collect(Collectors.toMap(number -> "outside" + number, number -> "z")), REGION);
        JsonNode more = json(AFTER.toString().replace("\"Tags\":[",
                "\"Tags\":[{\"Key\":\"another\",\"Value\":\"y\"},"));

        StackResource failed = provisionUpdate(provisioner, resource, more, standalone(arn, BEFORE));

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertEquals("before", guardrail(resource).getName());
        assertEquals("old", tags(resource).get("stage"));
        assertEquals("x", tags(resource).get("dropped"));
        assertEquals(50, tags(resource).size());
    }

    @Test
    void aVersionKeepsTheGuardrailAsItWas() {
        StackResource guardrail = created(GUARDRAIL, BEFORE);
        String id = guardrail.getAttributes().get("GuardrailId");
        JsonNode first = json("{\"GuardrailIdentifier\":\"" + guardrail.getPhysicalId()
                + "\",\"Description\":\"first\"}");
        StackResource version = created(VERSION, first);
        assertEquals(id + "|1", version.getPhysicalId());
        assertEquals("1", version.getAttributes().get("Version"));

        StackResource next = provisionUpdate(provisioner, version,
                json("{\"GuardrailIdentifier\":\"" + id + "\",\"Description\":\"second\"}"),
                standalone(version.getPhysicalId(), first));
        assertEquals(id + "|2", next.getPhysicalId());
        assertEquals("second", bedrock.getGuardrail(id, "2", REGION).getDescription());

        assertTrue(provisioner.rollbackUpdate(next));
        assertEquals(id + "|1", next.getPhysicalId());
        assertThrows(AwsException.class, () -> bedrock.getGuardrail(id, "2", REGION));

        provisioner.delete(next, REGION);
        assertThrows(AwsException.class, () -> bedrock.getGuardrail(id, "1", REGION));
        assertEquals("before", guardrail(guardrail).getName());
        provisioner.delete(guardrail, REGION);
        provisioner.delete(guardrail, REGION);
        assertThrows(AwsException.class, () -> guardrail(guardrail));
    }

    /** The key is asked for as the stack's caller before anything is made or changed, not for new tags alone. */
    @Test
    void aCallerWhoMayNotUseTheKeyMakesAndChangesNothing() {
        Caller caller = Caller.signer("caller");
        when(operationCaller.caller(REGION)).thenReturn(caller);
        AwsException refused = new AwsException("AccessDeniedException", "no key", 403);
        StackResource resource = created(GUARDRAIL, BEFORE);
        doThrow(refused).when(keyAccess).requireNamed(any(), eq(caller), any(), eq(REGION));
        doThrow(refused).when(keyAccess).require(eq("CreateGuardrailVersion"), eq(caller), any());

        assertSame(refused, assertThrows(AwsException.class, () -> created(GUARDRAIL, AFTER)));
        assertEquals(1, bedrock.listGuardrails(null, null, null, REGION).items().size());
        assertSame(refused, assertThrows(AwsException.class, () -> created(VERSION,
                json("{\"GuardrailIdentifier\":\"" + resource.getPhysicalId() + "\"}"))));
        assertThrows(AwsException.class, () -> bedrock.getGuardrail(resource.getPhysicalId(), "1", REGION));

        StackResource updated = provisionUpdate(provisioner, resource, AFTER,
                standalone(resource.getPhysicalId(), BEFORE));
        assertEquals("CREATE_FAILED", updated.getStatus());
        assertEquals("before", guardrail(resource).getName());
        verify(keyAccess).requireNamed(eq("UpdateGuardrail"), eq(caller), any(), eq(REGION));
    }

    /** A stack from before the types were provisioned names a guardrail that was never made. */
    @Test
    void anUpdateOfAStubMakesTheGuardrail() {
        StackResource stub = ProvisionContexts.resource(GUARDRAIL, "Guardrail");
        stub.setPhysicalId("Guardrail-1a2b3c4d");
        stub.getAttributes().put("Arn", "arn:aws:stub:::Guardrail");
        provisioner.delete(stub, REGION);

        StackResource updated = provisionUpdate(provisioner, stub, BEFORE, standalone("Guardrail-1a2b3c4d", BEFORE));

        assertEquals("before", guardrail(updated).getName());
    }

    private StackResource created(String type, JsonNode props) {
        StackResource resource = ProvisionContexts.resource(type, "Resource");
        provisioner.provision(resource, props, standalone(null, null));
        return resource;
    }

    private Guardrail guardrail(StackResource resource) {
        return bedrock.getGuardrail(resource.getPhysicalId(), null, REGION);
    }

    private Map<String, String> tags(StackResource resource) {
        return bedrock.listTags(resource.getPhysicalId(), REGION);
    }
}
