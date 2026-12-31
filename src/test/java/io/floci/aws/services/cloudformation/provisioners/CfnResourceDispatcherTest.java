package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.testing.PartitionMatrix;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentMatchers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The dispatch itself: what reaches the owning provisioner and how Cloud Control's stack-less
 * path is wired. The stub arm and strict mode are pinned by
 * {@code CloudFormationUnsupportedResourceTypeTest}.
 */
class CfnResourceDispatcherTest {

    private static final String TYPE = "AWS::Test::Thing";
    /** A type whose failed update is undone by writing the previous properties. */
    private static final String REPLAYED = "AWS::SNS::Topic";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final CloudFormationResourceRegistry registry = mock(CloudFormationResourceRegistry.class);
    private final CfnDynamicReferences dynamicReferences = mock(CfnDynamicReferences.class);
    private final CloudFormationTemplateEngine templates = mock(CloudFormationTemplateEngine.class);
    private final CfnResourceDispatcher dispatcher =
            new CfnResourceDispatcher(mapper, registry, dynamicReferences, null, CfnResourceAccesses.unchecked());

    @Test
    void publicIdProjectionIsIndependentOfRefAndPreservesLifecycleIdentity() {
        AtomicReference<String> deleted = new AtomicReference<>();
        CfnResourceProvisioner owner = new CfnResourceProvisioner() {
            @Override
            public Set<String> resourceTypes() {
                return Set.of(TYPE);
            }

            @Override
            public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            }

            @Override
            public String referenceValue(String physicalId) {
                return "reference:" + physicalId;
            }

            @Override
            public String publicPhysicalId(String physicalId) {
                return "public:" + physicalId;
            }

            @Override
            public void delete(String resourceType, String physicalId, String region) {
                deleted.set(physicalId);
            }
        };
        CfnResourceDispatcher routed = new CfnResourceDispatcher(mapper,
                new CloudFormationResourceRegistry(List.of(owner)), dynamicReferences, null,
                CfnResourceAccesses.unchecked());
        StackResource resource = new StackResource();
        resource.setResourceType(TYPE);
        resource.setPhysicalId("application|profile|7");

        assertEquals("public:application|profile|7", routed.publicPhysicalId(TYPE, resource.getPhysicalId()));
        assertEquals("reference:application|profile|7", routed.referenceValue(TYPE, resource.getPhysicalId()));
        assertNull(routed.publicPhysicalId(TYPE, null));
        routed.delete(resource, "us-east-1");
        assertEquals("application|profile|7", deleted.get());
        assertEquals("application|profile|7", resource.getPhysicalId());
    }

    @Test
    void publicIdsKeepDefaultCustomUnownedAndDisabledRepresentations() {
        CfnResourceDispatcher routed = new CfnResourceDispatcher(mapper,
                new CloudFormationResourceRegistry(List.of(serving(TYPE),
                        serving("AWS::CloudFormation::CustomResource"))), dynamicReferences, null,
                        CfnResourceAccesses.unchecked());
        for (String type : Arrays.asList(TYPE, "AWS::Unknown::Thing", "Custom::Namer", null)) {
            assertEquals("owner|resource", routed.publicPhysicalId(type, "owner|resource"));
            assertNull(routed.publicPhysicalId(type, null));
        }
        DisabledServiceProvisioner disabled = new DisabledServiceProvisioner(TYPE);
        assertEquals("owner|resource", disabledDispatcher(disabled).publicPhysicalId(TYPE, "owner|resource"));
    }

    /** The provisioner never runs for a role that may not be passed, and gets the role that was checked. */
    @Test
    void theRolesOfATemplateAreAskedForBeforeTheProvisionerRunsAndAreTheOnesItGets() {
        String allowed = "arn:aws:iam::000000000000:role/allowed";
        List<String> given = new ArrayList<>();
        CfnResourceProvisioner pipes = new CfnResourceProvisioner() {
            @Override
            public Set<String> resourceTypes() {
                return Set.of("AWS::Pipes::Pipe");
            }

            @Override
            public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
                given.add(ctx.resolveOptional(properties, "RoleArn"));
                resource.setPhysicalId("pipe");
            }

            @Override
            public void delete(String resourceType, String physicalId, String region) {
            }
        };
        CfnResourceDispatcher enforcing = new CfnResourceDispatcher(mapper,
                new CloudFormationResourceRegistry(List.of(pipes)), dynamicReferences, null,
                CfnResourceAccesses.enforcing("""
                        {"Statement":[{"Effect":"Allow","Action":"pipes:CreatePipe","Resource":"*"},
                         {"Effect":"Allow","Action":"iam:PassRole","Resource":"%s","Condition":{
                         "StringEquals":{"iam:PassedToService":"pipes.amazonaws.com"}}}]}""".formatted(allowed)));
        List<String> parameter = new ArrayList<>(List.of(allowed, "arn:aws:iam::000000000000:role/other"));
        CloudFormationTemplateEngine changing = CloudFormationTemplateEngine.standalone("000000000000", "us-east-1",
                "stack", mapper, value -> parameter.size() > 1 ? parameter.removeFirst() : parameter.getFirst());
        JsonNode properties = mapper.readTree("{\"RoleArn\":\"{{resolve:ssm:/role}}\"}");

        StackResource created = enforcing.provision("Pipe", "AWS::Pipes::Pipe", properties, changing, "us-east-1",
                "000000000000", "stack");
        StackResource refused = enforcing.provision("Pipe", "AWS::Pipes::Pipe", properties, changing, "us-east-1",
                "000000000000", "stack");

        assertEquals("CREATE_COMPLETE", created.getStatus(), created.getStatusReason());
        assertEquals("CREATE_FAILED", refused.getStatus());
        assertTrue(refused.getStatusReason().contains("iam:PassRole on resource: arn:aws:iam::000000000000:role/other"),
                refused.getStatusReason());
        assertEquals(List.of(allowed), given);
    }

    /**
     * A type the registry routes to the generic custom-resource handler is a custom resource: the
     * handler's own type and an unregistered {@code Custom::} type. An exactly registered
     * {@code Custom::} type with its own provisioner, any other type, a missing type, and every type
     * of a registry without the handler, are not.
     */
    @Test
    void onlyTypesRoutedToTheCustomResourceHandlerAreCustomResources() {
        CfnResourceDispatcher routed = new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(
                List.of(serving("AWS::CloudFormation::CustomResource"), serving("Custom::DynamoDBReplica"),
                        serving(TYPE))), dynamicReferences, null, CfnResourceAccesses.unchecked());
        CfnResourceDispatcher withoutHandler = new CfnResourceDispatcher(mapper,
                new CloudFormationResourceRegistry(List.of(serving(TYPE))), dynamicReferences, null,
                CfnResourceAccesses.unchecked());

        assertTrue(routed.isCustomResourceType("AWS::CloudFormation::CustomResource"));
        assertTrue(routed.isCustomResourceType("Custom::Namer"));
        assertFalse(routed.isCustomResourceType("Custom::DynamoDBReplica"));
        assertFalse(routed.isCustomResourceType(TYPE));
        assertFalse(routed.isCustomResourceType(null));
        assertFalse(withoutHandler.isCustomResourceType("Custom::Namer"));
    }

    /**
     * Each provisioner says how its own types' physical ids relate to a parent's: a bucket policy,
     * secret target attachment, function URL and capacity provider associations take their
     * parent's id; a web ACL, IP set and custom action type id names no parent. Every other type,
     * a missing type and a type nothing serves keep the defaults.
     */
    @Test
    void provisionersSayHowTheirIdsRelateToAParent() {
        CfnResourceDispatcher routed = new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(
                List.of(real(S3CfnProvisioner.class), real(SecretTargetAttachmentCfnProvisioner.class),
                        real(LambdaAddressingCfnProvisioner.class), real(EcsCapacityCfnProvisioner.class),
                        real(WafV2CfnProvisioner.class), real(CodePipelineCfnProvisioner.class),
                        real(AcmPcaCertificateCfnProvisioner.class),
                        serving("AWS::CloudFormation::CustomResource"))),
                dynamicReferences, null, CfnResourceAccesses.unchecked());

        for (String type : List.of("AWS::S3::BucketPolicy", "AWS::SecretsManager::SecretTargetAttachment",
                "AWS::Lambda::Url", "AWS::ECS::ClusterCapacityProviderAssociations",
                "AWS::ACMPCA::CertificateAuthorityActivation")) {
            assertTrue(routed.takesParentPhysicalId(type), type);
            assertTrue(routed.idPrefixCanNameParent(type), type);
        }
        for (String type : List.of("AWS::WAFv2::WebACL", "AWS::WAFv2::IPSet", "AWS::CodePipeline::CustomActionType")) {
            assertFalse(routed.takesParentPhysicalId(type), type);
            assertFalse(routed.idPrefixCanNameParent(type), type);
        }
        for (String type : Arrays.asList("AWS::S3::Bucket", "AWS::Lambda::Permission", "AWS::ECS::CapacityProvider",
                "AWS::WAFv2::WebACLAssociation", "AWS::CodePipeline::Pipeline", "AWS::ACMPCA::Certificate",
                "Custom::Namer", TYPE, null)) {
            assertFalse(routed.takesParentPhysicalId(type), String.valueOf(type));
            assertTrue(routed.idPrefixCanNameParent(type), String.valueOf(type));
        }
    }

    /** A provisioner built without its dependencies: only what it says of its types is called on it. */
    private static <T extends CfnResourceProvisioner> T real(Class<T> type) {
        return mock(type, CALLS_REAL_METHODS);
    }

    @Test
    void provisionStandaloneResolvesDynamicReferencesThroughTheService() {
        // Cloud Control desired state can carry {{resolve:...}}; the throwaway engine must reach
        // the same resolver a stack's engine does.
        when(dynamicReferences.resolveDynamicReferences("{{resolve:ssm:/p}}", "us-east-1", false))
                .thenReturn("resolved");
        AtomicReference<String> seen = new AtomicReference<>();
        when(registry.forType(TYPE)).thenReturn(Optional.of(provisioner((resource, ctx) -> {
            seen.set(ctx.engine().resolve(mapper.getNodeFactory().textNode("{{resolve:ssm:/p}}")));
            resource.setPhysicalId("thing-1");
        })));

        StackResource resource = dispatcher.provisionStandalone(TYPE, mapper.createObjectNode(),
                "us-east-1", "000000000000", null);

        assertEquals("resolved", seen.get());
        assertEquals("thing-1", resource.getPhysicalId());
        assertEquals("CREATE_COMPLETE", resource.getStatus());
    }

    @Test
    void updateStandaloneProvisionsOverThePriorIdentityAndProperties() {
        AtomicReference<ProvisionContext> seen = new AtomicReference<>();
        when(registry.forType(TYPE)).thenReturn(Optional.of(provisioner((resource, ctx) -> {
            seen.set(ctx);
            resource.getAttributes().put("Size", "2");
        })));

        StackResource updated = dispatcher.updateStandalone(TYPE, mapper.createObjectNode().put("Size", 2),
                mapper.createObjectNode().put("Size", 1), "us-east-1", "000000000000", "thing-1",
                Map.of("Arn", "arn-1"), null);

        assertEquals("thing-1", seen.get().priorPhysicalId());
        assertEquals("thing-1", updated.getPhysicalId());
        assertEquals("CREATE_COMPLETE", updated.getStatus());
        assertEquals(Map.of("Arn", "arn-1", "Size", "2"), updated.getAttributes());
    }

    @Test
    void aFailedStandaloneUpdateKeepsThePriorIdentityAndAttributes() {
        when(registry.forType(TYPE)).thenReturn(Optional.of(provisioner((resource, ctx) -> {
            resource.setPhysicalId("thing-2");
            resource.getAttributes().put("Arn", "arn-2");
            throw new IllegalStateException("refused");
        })));

        StackResource updated = dispatcher.updateStandalone(TYPE, mapper.createObjectNode().put("Size", 2),
                mapper.createObjectNode().put("Size", 1), "us-east-1", "000000000000", "thing-1",
                Map.of("Arn", "arn-1"), null);

        assertEquals("CREATE_FAILED", updated.getStatus());
        assertEquals("refused", updated.getStatusReason());
        assertEquals("thing-1", updated.getPhysicalId());
        assertEquals(Map.of("Arn", "arn-1"), updated.getAttributes());
    }

    @Test
    void aStandaloneUpdateThatWouldReplaceTheResourceIsRefused() {
        when(registry.forType(TYPE)).thenReturn(Optional.of(provisioner((resource, ctx) -> {
            ctx.requireReplacement(resource, true);
            resource.setPhysicalId("thing-2");
        })));

        StackResource updated = dispatcher.updateStandalone(TYPE, mapper.createObjectNode().put("Size", 2),
                mapper.createObjectNode().put("Size", 1), "us-east-1", "000000000000", "thing-1",
                Map.of("Arn", "arn-1"), null);

        assertEquals("CREATE_FAILED", updated.getStatus());
        assertEquals("The change needs a new resource, which UpdateResource does not make.",
                updated.getStatusReason());
        assertEquals("thing-1", updated.getPhysicalId());
        assertEquals(Map.of("Arn", "arn-1"), updated.getAttributes());
    }

    /** What the first of two updates left half done is not what its properties say, so the second trusts neither. */
    @Test
    void theStandaloneUpdateAfterAFailedOneWritesEveryProperty() {
        List<Set<String>> written = new ArrayList<>();
        when(registry.forType(REPLAYED)).thenReturn(Optional.of(provisioner((resource, ctx) -> {
            written.add(ctx.changes(REPLAYED, mapper.createObjectNode()).written());
            if (written.size() == 1) {
                throw new IllegalStateException("failed half way");
            }
        })));
        JsonNode before = mapper.createObjectNode().put("DisplayName", "a").put("KmsMasterKeyId", "key");
        JsonNode after = mapper.createObjectNode().put("DisplayName", "b").put("KmsMasterKeyId", "key");

        StackResource failed = dispatcher.updateStandalone(REPLAYED, after, before, "us-east-1", "000000000000",
                "topic", Map.of(), null);
        StackResource updated = dispatcher.updateStandalone(REPLAYED, after, before, "us-east-1", "000000000000",
                "topic", failed.getAttributes(), null);
        dispatcher.updateStandalone(REPLAYED, before, after, "us-east-1", "000000000000", "topic",
                updated.getAttributes(), null);

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        assertEquals(List.of(Set.of("DisplayName"), Set.of("DisplayName", "KmsMasterKeyId"), Set.of("DisplayName")),
                written);
    }

    /** As for a stack, the role that an update newly passes is asked for, and before anything is written. */
    @Test
    void aStandaloneUpdatePassesARoleOnlyForWhoMayPassIt() {
        String pipe = "AWS::Pipes::Pipe";
        AtomicReference<String> given = new AtomicReference<>();
        when(registry.forType(pipe)).thenReturn(Optional.of(provisioner((resource, ctx) ->
                given.set(resource.getPhysicalId()))));
        CfnResourceDispatcher enforcing = new CfnResourceDispatcher(mapper, registry, dynamicReferences, null,
                CfnResourceAccesses.enforcing("""
                        {"Statement":[{"Effect":"Allow","Action":"pipes:*","Resource":"*"},
                         {"Effect":"Allow","Action":"iam:PassRole",
                          "Resource":"arn:aws:iam::000000000000:role/allowed"}]}"""));
        JsonNode before = mapper.createObjectNode().put("Name", "pipe")
                .put("RoleArn", "arn:aws:iam::000000000000:role/before");

        StackResource refused = enforcing.updateStandalone(pipe, mapper.createObjectNode().put("Name", "pipe")
                .put("RoleArn", "arn:aws:iam::000000000000:role/other"), before, "us-east-1", "000000000000", "pipe",
                Map.of(), null);

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertTrue(refused.getStatusReason().contains("iam:PassRole on resource: arn:aws:iam::000000000000:role/other"),
                refused.getStatusReason());
        assertNull(given.get());
        StackResource updated = enforcing.updateStandalone(pipe, mapper.createObjectNode().put("Name", "pipe")
                .put("RoleArn", "arn:aws:iam::000000000000:role/allowed"), before, "us-east-1", "000000000000", "pipe",
                Map.of(), null);
        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        assertEquals("pipe", given.get());
    }

    @Test
    void aStandaloneUpdateOfTheTagsNeedsTheTaggingCall() {
        AtomicReference<String> given = new AtomicReference<>();
        when(registry.forType(REPLAYED)).thenReturn(Optional.of(provisioner((resource, ctx) ->
                given.set(resource.getPhysicalId()))));
        String topic = "arn:aws:sns:us-east-1:000000000000:topic";
        JsonNode tagged = mapper.readTree("{\"Tags\":[{\"Key\":\"team\",\"Value\":\"a\"}]}");

        List<String> answers = new ArrayList<>();
        for (String action : List.of("sns:SetTopicAttributes", "sns:TagResource")) {
            CfnResourceDispatcher enforcing = new CfnResourceDispatcher(mapper, registry, dynamicReferences, null,
                    CfnResourceAccesses.enforcing("""
                            {"Statement":{"Effect":"Allow","Action":"%s","Resource":"*"}}""".formatted(action)));
            StackResource updated = enforcing.updateStandalone(REPLAYED, tagged, mapper.createObjectNode(),
                    "us-east-1", "000000000000", topic, Map.of(), null);
            answers.add(updated.getStatus() + " " + given.get());
        }

        assertEquals(List.of("CREATE_FAILED null", "CREATE_COMPLETE " + topic), answers);
    }

    @Test
    void aStandaloneUpdateGivesNoNewReservedTagKey() {
        when(registry.forType(REPLAYED)).thenReturn(Optional.of(provisioner((resource, ctx) -> { })));
        JsonNode none = mapper.createObjectNode();
        JsonNode reserved = mapper.readTree("{\"Tags\":[{\"Key\":\"aws:x\",\"Value\":\"v\"}]}");

        assertThrows(AwsException.class, () -> dispatcher.updateStandalone(REPLAYED, reserved, none, "us-east-1",
                "000000000000", "topic", Map.of(), null));

        assertEquals("CREATE_COMPLETE", dispatcher.updateStandalone(REPLAYED, reserved, reserved, "us-east-1",
                "000000000000", "topic", Map.of(), null).getStatus());
    }

    @Test
    void provisionSeedsTheResourceAndTheContextWithThePriorIdentity() {
        AtomicReference<ProvisionContext> seenContext = new AtomicReference<>();
        AtomicReference<Map<String, String>> seenAttributes = new AtomicReference<>();
        when(registry.forType(TYPE)).thenReturn(Optional.of(provisioner((resource, ctx) -> {
            seenContext.set(ctx);
            seenAttributes.set(Map.copyOf(resource.getAttributes()));
        })));

        StackResource resource = dispatcher.provision("Thing", TYPE, mapper.createObjectNode(), templates,
                "us-east-1", "000000000000", "my-stack", "thing-prior", Map.of("Arn", "arn-prior"));

        assertEquals("thing-prior", seenContext.get().priorPhysicalId());
        assertEquals("my-stack", seenContext.get().stackName());
        assertEquals(Map.of("Arn", "arn-prior"), seenAttributes.get());
        assertEquals("thing-prior", resource.getPhysicalId(), "an owner that sets nothing keeps the prior id");
        assertEquals("CREATE_COMPLETE", resource.getStatus());
    }

    @Test
    void provisionHandsThePriorPropertiesToTheContext() {
        AtomicReference<ProvisionContext> seenContext = new AtomicReference<>();
        when(registry.forType(TYPE)).thenReturn(Optional.of(provisioner((resource, ctx) -> seenContext.set(ctx))));
        JsonNode prior = mapper.createObjectNode().put("Removed", "value");

        dispatcher.provision("Thing", TYPE, mapper.createObjectNode(), templates, "us-east-1", "000000000000",
                "my-stack", "thing-prior", Map.of(), event -> { }, prior);

        assertEquals(prior, seenContext.get().priorProperties());
    }

    @Test
    void provisionCombinesPreviousDeploymentAndUpdatePolicyContext() {
        AtomicReference<ProvisionContext> seenContext = new AtomicReference<>();
        when(registry.forType(TYPE)).thenReturn(Optional.of(provisioner((resource, ctx) -> seenContext.set(ctx))));
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        CloudFormationTemplateEngine priorEngine = mock(CloudFormationTemplateEngine.class);
        JsonNode prior = mapper.createObjectNode().put("Removed", "value");
        JsonNode properties = mapper.createObjectNode().put("Added", "new-value");
        JsonNode policy = mapper.createObjectNode().put("AutoScalingRollingUpdate", true);
        JsonNode priorPolicy = mapper.createObjectNode().put("AutoScalingRollingUpdate", false);
        PropertyChanges changes = PropertyChanges.between(TYPE, true, prior, properties, null, null, false);

        StackResource resource = dispatcher.provision("Thing", TYPE, properties, engine,
                "us-east-1", "000000000000", "my-stack", "thing-prior", Map.of(), event -> { },
                prior, changes, "boundary-arn", priorEngine, policy, priorPolicy);

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        ProvisionContext context = seenContext.get();
        assertSame(engine, context.engine());
        assertSame(priorEngine, context.priorEngine());
        assertSame(changes, context.changes());
        assertSame(prior, context.priorProperties());
        assertEquals("boundary-arn", context.delegatedRoleBoundaryArn());
        assertSame(policy, context.updatePolicy());
        assertSame(priorPolicy, context.priorUpdatePolicy());
    }

    @Test
    void aProvisionerThatMigratesAStubWithoutWritingAnArnDropsTheStubArn() {
        when(registry.forType(TYPE)).thenReturn(Optional.of(provisioner((resource, ctx) ->
                resource.setPhysicalId("dash-real"))));

        StackResource resource = dispatcher.provision("Dash", TYPE, mapper.createObjectNode(), templates,
                "us-east-1", "000000000000", "my-stack", "Dash-1a2b3c4d", Map.of("Arn", "arn:aws:stub:::Dash"));

        assertFalse(resource.getAttributes().containsKey("Arn"),
                "the real resource must not read as a stub on its next update");
        assertEquals("dash-real", resource.getPhysicalId());
        assertEquals("CREATE_COMPLETE", resource.getStatus());
    }

    @Test
    void aProvisionerThatMigratesAStubOfADisabledServiceDropsTheDisabledMarker() {
        when(registry.forType(TYPE)).thenReturn(Optional.of(provisioner((resource, ctx) -> {
            resource.setPhysicalId("dash-real");
            resource.getAttributes().put("Arn", "arn:aws:ecr:us-east-1:000000000000:repository/dash-real");
        })));

        StackResource resource = dispatcher.provision("Dash", TYPE, mapper.createObjectNode(), templates,
                "us-east-1", "000000000000", "my-stack", "Dash-1a2b3c4d",
                Map.of("Arn", "arn:aws:stub:::Dash", CloudFormationTemplateEngine.SERVICE_DISABLED_ATTR, "true"));

        assertFalse(resource.getAttributes().containsKey(CloudFormationTemplateEngine.SERVICE_DISABLED_ATTR),
                "the real resource must not keep refusing its own attributes");
        assertEquals("dash-real", resource.getPhysicalId());
    }

    @Test
    void aProvisionerThatMigratesAStubAndWritesOtherAttributesStillDropsTheStubArn() {
        when(registry.forType(TYPE)).thenReturn(Optional.of(provisioner((resource, ctx) ->
                resource.getAttributes().put("FlociThingNameMode", "generated"))));

        StackResource resource = dispatcher.provision("Dash", TYPE, mapper.createObjectNode(), templates,
                "us-east-1", "000000000000", "my-stack", "Dash-1a2b3c4d", Map.of("Arn", "arn:aws:stub:::Dash"));

        assertEquals(Map.of("FlociThingNameMode", "generated"), resource.getAttributes());
    }

    @Test
    void aProvisionerThatMigratesAStubKeepsTheArnItWrites() {
        when(registry.forType(TYPE)).thenReturn(Optional.of(provisioner((resource, ctx) -> {
            resource.setPhysicalId("dash-real");
            resource.getAttributes().put("Arn", "arn:aws:test:us-east-1:000000000000:thing/dash-real");
        })));

        StackResource resource = dispatcher.provision("Dash", TYPE, mapper.createObjectNode(), templates,
                "us-east-1", "000000000000", "my-stack", "Dash-1a2b3c4d", Map.of("Arn", "arn:aws:stub:::Dash"));

        assertEquals("arn:aws:test:us-east-1:000000000000:thing/dash-real", resource.getAttributes().get("Arn"));
        assertEquals("CREATE_COMPLETE", resource.getStatus());
    }

    @Test
    void aProvisionerThatThrowsLeavesTheResourceCreateFailed() {
        when(registry.forType(TYPE)).thenReturn(Optional.of(provisioner((resource, ctx) -> {
            throw new AwsException("ValidationError", "Thing requires Name", 400);
        })));

        StackResource resource = dispatcher.provision("Thing", TYPE, mapper.createObjectNode(), templates,
                "us-east-1", "000000000000", "my-stack");

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals("Thing requires Name", resource.getStatusReason());
    }

    @Test
    void deleteHandsTheOwnerTheWholeResource() {
        CfnResourceProvisioner owner = mock(CfnResourceProvisioner.class);
        when(registry.forType(TYPE)).thenReturn(Optional.of(owner));
        StackResource resource = new StackResource();
        resource.setResourceType(TYPE);
        resource.setPhysicalId("thing-1");

        dispatcher.delete(resource, "us-east-1");

        verify(owner).delete(resource, "us-east-1");
        verify(owner, never()).delete(anyString(), anyString(), anyString());
    }

    @Test
    void deleteHandsTheOwnerThePeersItWasGiven() {
        CfnResourceProvisioner owner = mock(CfnResourceProvisioner.class);
        when(registry.forType(TYPE)).thenReturn(Optional.of(owner));
        StackResource resource = new StackResource();
        resource.setResourceType(TYPE);
        resource.setPhysicalId("thing-1");
        StackResource peer = new StackResource();
        peer.setResourceType(TYPE);
        peer.setPhysicalId("thing-2");

        dispatcher.delete(resource, "us-east-1", List.of(peer));

        verify(owner).delete(resource, "us-east-1", List.of(peer));
        verify(owner, never()).delete(resource, "us-east-1");
    }

    /** Only a peer still in the stack that kept a claim on what it wrote can keep a policy from being taken off. */
    @Test
    void claimingPeersAreTheOtherResourcesStillInTheStackThatKeptAClaim() {
        StackResource resource = claimingResource("Old", "CREATE_COMPLETE", true);
        StackResource claiming = claimingResource("New", "UPDATE_COMPLETE", true);
        StackResource unclaiming = claimingResource("Plain", "CREATE_COMPLETE", false);
        StackResource deleted = claimingResource("Gone", "DELETE_COMPLETE", true);

        Stack stack = new Stack();
        for (StackResource each : List.of(resource, claiming, unclaiming, deleted)) {
            stack.getResources().put(each.getLogicalId(), each);
        }

        List<StackResource> peers = dispatcher.claimingPeers(resource, stack);

        assertEquals(List.of(claiming), peers);
    }

    /** Asked for every resource a stack deletes or updates, so the others are not copied each time. */
    @Test
    void theOtherResourcesOfTheStackAreLookedAtWithoutACopy() {
        StackResource resource = claimingResource("Old", "CREATE_COMPLETE", true);
        StackResource claiming = claimingResource("New", "UPDATE_COMPLETE", true);
        Stack stack = spy(new Stack());
        stack.getResources().put("Old", resource);
        stack.getResources().put("New", claiming);

        assertEquals(List.of(claiming), dispatcher.claimingPeers(resource, stack));

        assertFalse(dispatcher.isDeclaredElsewhere(resource, "us-east-1", stack));
        verify(stack, never()).resourcesSnapshot();
    }

    /** A topic stored before it claimed what its list names has the marks of those subscriptions and no claims. */
    @Test
    void aTopicStoredWithTheMarksOfItsSubscriptionsAndNoClaimsIsAClaimingPeer() {
        StackResource resource = claimingResource("Sub", "CREATE_COMPLETE", false);
        StackResource marked = claimingResource("Topic", "CREATE_COMPLETE", false);
        marked.getAttributes().put(CfnWrittenPolicy.INLINE_SUBSCRIPTION_MARK + "arn:sub", "true");
        StackResource unclaiming = claimingResource("Plain", "CREATE_COMPLETE", false);

        Stack stack = new Stack();
        for (StackResource each : List.of(resource, marked, unclaiming)) {
            stack.getResources().put(each.getLogicalId(), each);
        }

        assertEquals(List.of(marked), dispatcher.claimingPeers(resource, stack));
    }

    private static StackResource claimingResource(String logicalId, String status, boolean claims) {
        StackResource resource = new StackResource();
        resource.setLogicalId(logicalId);
        resource.setResourceType(TYPE);
        resource.setPhysicalId(logicalId.toLowerCase());
        resource.setStatus(status);
        resource.setAttributes(new HashMap<>());
        if (claims) {
            resource.getAttributes().put(CfnWrittenPolicy.CLAIMS_ATTR, "digest\tkey");
        }
        return resource;
    }

    /** A stack made while its type was a stub has nothing in the service, which could refuse the stub's id. */
    @Test
    void deletingAStubAsksNoProvisioner() {
        CfnResourceProvisioner owner = mock(CfnResourceProvisioner.class);
        when(registry.forType(TYPE)).thenReturn(Optional.of(owner));
        StackResource resource = ProvisionContexts.resource(TYPE, "Dash");
        resource.setPhysicalId("Dash-1a2b3c4d");
        resource.getAttributes().put("Arn", "arn:aws:stub:::Dash");

        dispatcher.delete(resource, "us-east-1");

        verifyNoInteractions(owner);
    }

    /** A stub names nothing that exists, so what tells an entity of a delete that failed is neither kept nor read. */
    @Test
    void aStubKeepsNoIdentityAndIsNeverToldFromALaterEntity() {
        CfnEntityIdentities identities = mock(CfnEntityIdentities.class);
        CfnResourceDispatcher routed = new CfnResourceDispatcher(mapper, registry, dynamicReferences, null,
                CfnResourceAccesses.unchecked(), identities);
        StackResource stub = ProvisionContexts.resource(TYPE, "Dash");
        stub.setPhysicalId("Dash-1a2b3c4d");
        stub.getAttributes().put("Arn", "arn:aws:stub:::Dash");
        StackResource real = ProvisionContexts.resource(TYPE, "Dash");
        real.setPhysicalId("thing-1");

        routed.recordIdentity(stub, "us-east-1", "000000000000");
        assertEquals(Optional.empty(), routed.replacedSinceDeleteFailed(stub, "us-east-1", "000000000000"));
        verifyNoInteractions(identities);

        routed.recordIdentity(real, "us-east-1", "000000000000");
        routed.replacedSinceDeleteFailed(real, "us-east-1", "000000000000");
        verify(identities).record(real, "us-east-1", "000000000000");
        verify(identities).replacedSince(real, "us-east-1", "000000000000");
    }

    @Test
    void deleteStandaloneCarriesTheRecordedAttributes() {
        CfnResourceProvisioner owner = mock(CfnResourceProvisioner.class);
        when(registry.forType(TYPE)).thenReturn(Optional.of(owner));

        dispatcher.deleteStandalone(TYPE, "thing-1", "us-east-1", Map.of("Role", "r"));

        verify(owner).delete(any(StackResource.class), anyString());
        verify(owner).delete(ArgumentMatchers.argThat((StackResource r) ->
                "thing-1".equals(r.getPhysicalId()) && "r".equals(r.getAttributes().get("Role"))), any());
    }

    /**
     * A provisioner whose service is turned off serves none of its types: the dispatcher stubs
     * the resource instead of provisioning it, so a disabled service is never reached.
     */
    @Test
    void aProvisionerWhoseServiceIsDisabledIsStubbedNotProvisioned() {
        DisabledServiceProvisioner disabled = new DisabledServiceProvisioner(TYPE);
        CfnResourceDispatcher routed = new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(
                List.of(disabled)), dynamicReferences, null, CfnResourceAccesses.unchecked());

        StackResource resource = routed.provision("Thing", TYPE, mapper.createObjectNode(), templates,
                "us-east-1", "000000000000", "my-stack");

        assertFalse(disabled.provisioned, "a disabled service must not be provisioned");
        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals("arn:aws:stub:::Thing", resource.getAttributes().get("Arn"));
    }

    @Test
    void deletingAResourceOfADisabledServiceReachesNoProvisioner() {
        DisabledServiceProvisioner disabled = new DisabledServiceProvisioner(TYPE);
        CfnResourceDispatcher routed = new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(
                List.of(disabled)), dynamicReferences, null, CfnResourceAccesses.unchecked());

        routed.delete(TYPE, "thing-1", "us-east-1");

        assertFalse(disabled.deleted, "a disabled service must not be deleted from");
    }

    @Test
    void aStubbedResourceOfADisabledServiceIsMarkedSoItsMissingAttributesAreRefused() {
        CfnResourceDispatcher routed = disabledDispatcher(new DisabledServiceProvisioner(TYPE));

        StackResource resource = routed.provision("Thing", TYPE, mapper.createObjectNode(), templates,
                "us-east-1", "000000000000", "my-stack");

        assertEquals("true", resource.getAttributes().get(CloudFormationTemplateEngine.SERVICE_DISABLED_ATTR));
    }

    /** The rollback that is continued undoes the second update alone. */
    @Test
    void aResourceThatOwedAnUndoOwesItAgainOnceAnotherOneIsDone() {
        StackResource previous = new StackResource();
        previous.setResourceType(TYPE);
        CfnHandlerWork.oweUndo(previous);
        StackResource attempted = new StackResource();
        attempted.setResourceType(TYPE);
        attempted.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR, "Refused by the test");

        CfnHandlerWork.carry(previous, attempted, () -> { });
        assertFalse(CfnHandlerWork.owesUndo(previous));
        CfnHandlerWork.endOwedUndo(previous);

        assertTrue(CfnHandlerWork.owesUndo(previous));
    }

    @Test
    void anUpdateThatFailsBeforeItsProvisionerRunsLeavesTheResourceAsItWas() {
        CfnResourceDispatcher routed = disabledDispatcher(new DisabledServiceProvisioner(TYPE));
        StackResource kept = new StackResource();
        kept.setAttributes(new HashMap<>(Map.of("Arn", "arn:aws:ecr:us-east-1:000000000000:repository/real-repo",
                CfnHandlerWork.WORK_ATTR, "DELETE")));
        CfnHandlerWork.oweUndo(kept);

        StackResource resource = routed.provision("Thing", TYPE, mapper.createObjectNode(), templates,
                "us-east-1", "000000000000", "my-stack", "real-repo", kept.getAttributes());

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals(CfnRollback.WROTE_NOTHING,
                resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR));
        assertEquals(kept.getAttributes(), resource.getAttributes());
    }

    @Test
    void updatingARealResourceWhileItsServiceIsDisabledFailsAndKeepsItsPhysicalId() {
        DisabledServiceProvisioner disabled = new DisabledServiceProvisioner(TYPE);
        CfnResourceDispatcher routed = disabledDispatcher(disabled);

        StackResource resource = routed.provision("Thing", TYPE, mapper.createObjectNode(), templates,
                "us-east-1", "000000000000", "my-stack", "real-repo",
                Map.of("Arn", "arn:aws:ecr:us-east-1:000000000000:repository/real-repo"));

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals("real-repo", resource.getPhysicalId());
        assertFalse(resource.getAttributes().containsKey(CloudFormationTemplateEngine.SERVICE_DISABLED_ATTR));
        assertFalse(disabled.provisioned);
    }

    @Test
    void updatingAStubWhileItsServiceIsDisabledStaysStubbed() {
        CfnResourceDispatcher routed = disabledDispatcher(new DisabledServiceProvisioner(TYPE));

        StackResource resource = routed.provision("Thing", TYPE, mapper.createObjectNode(), templates,
                "us-east-1", "000000000000", "my-stack", "Thing-1a2b3c4d",
                Map.of("Arn", "arn:aws:stub:::Thing", CloudFormationTemplateEngine.SERVICE_DISABLED_ATTR, "true"));

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals("arn:aws:stub:::Thing", resource.getAttributes().get("Arn"));
    }

    @Test
    void deletingARealResourceWhileItsServiceIsDisabledFailsInsteadOfDroppingIt() {
        DisabledServiceProvisioner disabled = new DisabledServiceProvisioner(TYPE);
        CfnResourceDispatcher routed = disabledDispatcher(disabled);
        StackResource real = new StackResource();
        real.setResourceType(TYPE);
        real.setPhysicalId("real-repo");
        real.setAttributes(Map.of("Arn", "arn:aws:ecr:us-east-1:000000000000:repository/real-repo"));

        AwsException failure = assertThrows(AwsException.class, () -> routed.delete(real, "us-east-1"));

        assertEquals(400, failure.getHttpStatus());
        assertFalse(disabled.deleted);
    }

    /** A stub's ARN is in the partition of the stack's Region, and reads as a stub there. */
    @ParameterizedTest
    @MethodSource(PartitionMatrix.NON_COMMERCIAL_CASES)
    void aStubInANonCommercialRegionCarriesThatRegionsPartition(PartitionMatrix.PartitionCase partitionCase) {
        StackResource resource = dispatcher.provision("Thing", TYPE, mapper.createObjectNode(), templates,
                partitionCase.region(), PartitionMatrix.ACCOUNT, "my-stack");

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals("arn:" + partitionCase.partition() + ":stub:::Thing", resource.getAttributes().get("Arn"));
        assertTrue(CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes()));
    }

    /**
     * A stub is known by its ARN's {@code stub} service, whatever the partition: a stack an older Floci
     * stubbed in a non-commercial Region carries {@code aws}. An ARN of a real service, a regional or
     * account-owned ARN, and a value that is no ARN are not stubs.
     */
    @Test
    void aStubIsRecognisedByItsServiceSegmentInAnyPartition() {
        assertEquals("Thing", CfnResourceDispatcher.stubLogicalId("arn:aws:stub:::Thing"));
        assertEquals("Thing", CfnResourceDispatcher.stubLogicalId("arn:aws-cn:stub:::Thing"));
        assertTrue(CfnResourceDispatcher.isStub("Thing-1a2b3c4d", Map.of("Arn", "arn:aws-us-gov:stub:::Thing")));

        assertNull(CfnResourceDispatcher.stubLogicalId("arn:aws:sqs:::Thing"));
        assertNull(CfnResourceDispatcher.stubLogicalId("arn:aws:stub:us-east-1::Thing"));
        assertNull(CfnResourceDispatcher.stubLogicalId("arn:aws:stub::000000000000:Thing"));
        assertNull(CfnResourceDispatcher.stubLogicalId("arn:aws:stub:::"));
        assertNull(CfnResourceDispatcher.stubLogicalId("arn:aws:stub"));
        assertNull(CfnResourceDispatcher.stubLogicalId("Thing"));
        assertNull(CfnResourceDispatcher.stubLogicalId(null));
        assertFalse(CfnResourceDispatcher.isStub("Other-1a2b3c4d", Map.of("Arn", "arn:aws-cn:stub:::Thing")));
    }

    @Test
    void deletingAStubWhileItsServiceIsDisabledSucceeds() {
        CfnResourceDispatcher routed = disabledDispatcher(new DisabledServiceProvisioner(TYPE));
        StackResource stub = new StackResource();
        stub.setResourceType(TYPE);
        stub.setPhysicalId("Thing-1a2b3c4d");
        stub.setAttributes(Map.of("Arn", "arn:aws:stub:::Thing",
                CloudFormationTemplateEngine.SERVICE_DISABLED_ATTR, "true"));

        assertDoesNotThrow(() -> routed.delete(stub, "us-east-1"));
    }

    @Test
    void aStubbedResourceOfADisabledServiceSaysTheServiceIsDisabledAndNamesItsFlag() {
        CfnResourceDispatcher routed = disabledDispatcher(new DisabledServiceProvisioner(TYPE));

        StackResource resource = routed.provision("Thing", TYPE, mapper.createObjectNode(), templates,
                "us-east-1", "000000000000", "my-stack");

        assertEquals("Resource type " + TYPE + " is not provisioned because its Floci service is disabled. "
                + "Set floci.services.thing.enabled=true to provision it. "
                + "It was stubbed and nothing was created for it.", resource.getStatusReason());
    }

    @Test
    void aDisabledServiceFailsWithTheDisabledMessageWhenStubbingIsOff() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().cloudformation().allowStubUnsupportedResourceTypes()).thenReturn(false);
        CfnResourceDispatcher strict = new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(
                List.of(new DisabledServiceProvisioner(TYPE))), dynamicReferences, config,
                CfnResourceAccesses.unchecked());

        StackResource resource = strict.provision("Thing", TYPE, mapper.createObjectNode(), templates,
                "us-east-1", "000000000000", "my-stack");

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals("Resource type " + TYPE + " is not provisioned because its Floci service is disabled. "
                + "Set floci.services.thing.enabled=true to provision it.", resource.getStatusReason());
    }

    private CfnResourceDispatcher disabledDispatcher(DisabledServiceProvisioner disabled) {
        return new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(List.of(disabled)),
                dynamicReferences, null, CfnResourceAccesses.unchecked());
    }

    /** A provisioner whose service is disabled, recording whether it was ever asked to act. */
    private static final class DisabledServiceProvisioner implements CfnResourceProvisioner {
        private final String type;
        private boolean provisioned;
        private boolean deleted;

        private DisabledServiceProvisioner(String type) {
            this.type = type;
        }

        @Override
        public Set<String> resourceTypes() {
            return Set.of(type);
        }

        @Override
        public boolean serviceDisabled() {
            return true;
        }

        @Override
        public String serviceEnabledFlag() {
            return "floci.services.thing.enabled";
        }

        @Override
        public String publicPhysicalId(String physicalId) {
            throw new AssertionError("A disabled owner must not project response IDs");
        }

        @Override
        public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            provisioned = true;
        }

        @Override
        public void delete(String resourceType, String physicalId, String region) {
            deleted = true;
        }
    }

    /** A provisioner that serves {@code type} and does nothing, for routing through a real registry. */
    private static CfnResourceProvisioner serving(String type) {
        return new CfnResourceProvisioner() {
            @Override
            public Set<String> resourceTypes() {
                return Set.of(type);
            }

            @Override
            public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
            }
        };
    }

    private static CfnResourceProvisioner provisioner(Provision body) {
        return new CfnResourceProvisioner() {
            @Override
            public Set<String> resourceTypes() {
                return Set.of(TYPE);
            }

            @Override
            public void provision(StackResource resource, JsonNode properties, ProvisionContext ctx) {
                body.run(resource, ctx);
            }
        };
    }

    @FunctionalInterface
    private interface Provision {
        void run(StackResource resource, ProvisionContext ctx);
    }
}
