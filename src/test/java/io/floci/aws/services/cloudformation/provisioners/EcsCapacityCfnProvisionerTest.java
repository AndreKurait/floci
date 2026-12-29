package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.CapacityProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The ECS capacity CFN provisioner in isolation: one mocked service, no Quarkus boot.
 */
class EcsCapacityCfnProvisionerTest {

    private static final String PROVIDER_TYPE = "AWS::ECS::CapacityProvider";
    private static final String ASSOCIATIONS_TYPE = "AWS::ECS::ClusterCapacityProviderAssociations";
    private static final String ASG_ARN =
            "arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:x:autoScalingGroupName/asg-x";

    private final EcsService ecs = mock(EcsService.class);
    private final EcsCapacityCfnProvisioner provisioner = new EcsCapacityCfnProvisioner(ecs);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        return ctx("us-east-1");
    }

    private ProvisionContext ctx(String region) {
        // Scalars only: resolve returns the node's text and resolveNode is structure-preserving,
        // which is what the engine does for templates without intrinsics.
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        return new ProvisionContext(engine, region, "000000000000", "my-stack");
    }

    /** An update whose previous template declared {@code prior}, of the provider the stack holds as
     * {@code priorPhysicalId}. */
    private ProvisionContext update(String region, String priorPhysicalId, ObjectNode prior) {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), region, "000000000000", "my-stack",
                priorPhysicalId, event -> { }, prior);
    }

    private ProvisionContext update(String priorPhysicalId, ObjectNode prior) {
        return update("us-east-1", priorPhysicalId, prior);
    }

    /** Properties of a provider with the Auto Scaling group {@link #ASG_ARN}, named when {@code name} is given. */
    private ObjectNode providerProps(String name) {
        return providerProps(name, ASG_ARN);
    }

    private ObjectNode providerProps(String name, String asgArn) {
        ObjectNode props = mapper.createObjectNode();
        if (name != null) {
            props.put("Name", name);
        }
        props.putObject("AutoScalingGroupProvider").put("AutoScalingGroupArn", asgArn);
        return props;
    }

    @Test
    void capacityProviderUsesDeclaredName() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        props.putObject("AutoScalingGroupProvider").put("AutoScalingGroupArn", ASG_ARN);

        provisioner.provision(r, props, ctx());

        assertEquals("the-provider", r.getPhysicalId());
        verify(ecs).createCapacityProvider(eq("the-provider"), any(), any(), any(), any(),
                eq("us-east-1"));
    }

    @Test
    void capacityProviderWithoutNameGeneratesPhysicalName() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");

        provisioner.provision(r, mapper.createObjectNode(), ctx());

        assertEquals("my-stack-Provider", r.getPhysicalId().replaceAll("-[0-9a-f]{12}$", ""));
    }

    private CapacityProvider stored(String name, String asgArn, Map<String, String> tags) {
        CapacityProvider cp = new CapacityProvider();
        cp.setName(name);
        cp.setCapacityProviderArn("arn:aws:ecs:us-east-1:000000000000:capacity-provider/" + name);
        Map<String, Object> asg = new HashMap<>();
        asg.put("autoScalingGroupArn", asgArn);
        cp.setAutoScalingGroupProvider(asg);
        cp.setTags(new HashMap<>(tags));
        return cp;
    }

    @Test
    void updateReusesTheExistingProviderInsteadOfCreatingIt() {
        // UpdateStack re-executes the resource with the physical id it already has, and
        // createCapacityProvider rejects an existing name, so this used to fail the whole update.
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1"))
                .thenReturn(stored("the-provider", ASG_ARN, Map.of()));
        ObjectNode props = providerProps("the-provider");
        ((ObjectNode) props.get("AutoScalingGroupProvider")).put("ManagedDraining", "ENABLED");

        provisioner.provision(r, props, update("the-provider", providerProps("the-provider")));

        assertEquals("the-provider", r.getPhysicalId());
        verify(ecs, never()).createCapacityProvider(anyString(), any(), any(), any(), any(), anyString());
        ArgumentCaptor<Map<String, Object>> asgCaptor = ArgumentCaptor.forClass(Map.class);
        verify(ecs).updateCapacityProvider(eq("the-provider"), asgCaptor.capture(), any(), eq("us-east-1"));
        assertEquals("ENABLED", asgCaptor.getValue().get("managedDraining"));
    }

    @Test
    void aStackOutsideTheDefaultRegionUpdatesAndDeletesItsProviderInItsOwnRegion() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        CapacityProvider existing = stored("the-provider", ASG_ARN, Map.of());
        existing.setCapacityProviderArn("arn:aws:ecs:eu-west-1:000000000000:capacity-provider/the-provider");
        when(ecs.findActiveCapacityProvider("the-provider", "eu-west-1")).thenReturn(existing);
        ObjectNode props = providerProps("the-provider");

        provisioner.provision(r, props, update("eu-west-1", "the-provider", providerProps("the-provider")));
        provisioner.delete(PROVIDER_TYPE, "the-provider", "eu-west-1");

        verify(ecs, never()).createCapacityProvider(anyString(), any(), any(), any(), any(), anyString());
        verify(ecs).updateCapacityProvider(eq("the-provider"), any(), any(), eq("eu-west-1"));
        verify(ecs).deleteCapacityProvider("the-provider", "eu-west-1");
        verify(ecs, never()).findActiveCapacityProvider(anyString(), eq("us-east-1"));
    }

    @Test
    void anUnnamedProviderKeepsItsGeneratedNameAcrossUpdates() {
        // A fresh generated name on every pass created a second provider and orphaned the first.
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("my-stack-Provider-abcdef123456");
        when(ecs.findActiveCapacityProvider("my-stack-Provider-abcdef123456", "us-east-1"))
                .thenReturn(stored("my-stack-Provider-abcdef123456", null, Map.of()));

        provisioner.provision(r, mapper.createObjectNode(),
                update("my-stack-Provider-abcdef123456", mapper.createObjectNode()));

        assertEquals("my-stack-Provider-abcdef123456", r.getPhysicalId());
        verify(ecs, never()).createCapacityProvider(anyString(), any(), any(), any(), any(), anyString());
        verify(ecs).updateCapacityProvider(eq("my-stack-Provider-abcdef123456"), any(), any(),
                eq("us-east-1"));
    }

    @Test
    void aProviderRemovedOutOfBandIsRecreated() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1")).thenReturn(null);

        provisioner.provision(r, providerProps("the-provider"),
                update("the-provider", providerProps("the-provider")));

        verify(ecs).createCapacityProvider(eq("the-provider"), any(), any(), any(), any(),
                eq("us-east-1"));
        verify(ecs, never()).updateCapacityProvider(anyString(), any(), any(), anyString());
    }

    @Test
    void aNewNameReplacesTheProviderAndTheOldOneIsDeletedWhenTheUpdateCompletes() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1"))
                .thenReturn(stored("the-provider", ASG_ARN, Map.of()));

        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, r,
                providerProps("a-different-provider"), update("the-provider", providerProps("the-provider")));

        assertEquals("a-different-provider", updated.getPhysicalId());
        verify(ecs).createCapacityProvider(eq("a-different-provider"), any(), any(), any(), any(),
                eq("us-east-1"));
        verify(ecs, never()).updateCapacityProvider(anyString(), any(), any(), anyString());
        verify(ecs, never()).deleteCapacityProvider(anyString(), anyString());
        assertTrue(provisioner.hasReplacementUpdate(updated));
        assertEquals("the-provider", provisioner.updateCleanupPhysicalId(updated));

        provisioner.completeUpdate(updated);

        verify(ecs).deleteCapacityProvider("the-provider", "us-east-1");
        verify(ecs, never()).deleteCapacityProvider(eq("a-different-provider"), anyString());
    }

    @Test
    void changingAutoScalingGroupArnReplacesAnUnnamedProviderUnderANewGeneratedName() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("my-stack-Provider-abcdef123456");
        ObjectNode props = providerProps(null, ASG_ARN.replace("asg-x", "asg-y"));

        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, r, props,
                update("my-stack-Provider-abcdef123456", providerProps(null)));

        String replacement = updated.getPhysicalId();
        assertTrue(replacement.startsWith("my-stack-Provider-"), replacement);
        assertNotEquals("my-stack-Provider-abcdef123456", replacement);
        verify(ecs).createCapacityProvider(eq(replacement), any(), any(), any(), any(), eq("us-east-1"));
        verify(ecs, never()).updateCapacityProvider(anyString(), any(), any(), anyString());
        assertEquals("my-stack-Provider-abcdef123456", provisioner.updateCleanupPhysicalId(updated));
    }

    @Test
    void aProviderWithANameOfItsOwnCannotBeReplacedUnderThatName() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        ObjectNode props = providerProps("the-provider", ASG_ARN.replace("asg-x", "asg-y"));

        StackResource failed = ProvisionContexts.provisionUpdate(provisioner, r, props,
                update("the-provider", providerProps("the-provider")));

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename the-provider and update the stack again.", failed.getStatusReason());
        verify(ecs, never()).createCapacityProvider(anyString(), any(), any(), any(), any(), anyString());
        verify(ecs, never()).updateCapacityProvider(anyString(), any(), any(), anyString());
    }

    @Test
    void rollingBackAReplacementDeletesTheNewProviderAndKeepsTheOldOne() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        when(ecs.findActiveCapacityProvider("a-different-provider", "us-east-1"))
                .thenReturn(stored("a-different-provider", ASG_ARN, Map.of()));
        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, r,
                providerProps("a-different-provider"), update("the-provider", providerProps("the-provider")));

        assertTrue(provisioner.rollbackUpdate(updated));

        verify(ecs).deleteCapacityProvider("a-different-provider", "us-east-1");
        verify(ecs, never()).deleteCapacityProvider(eq("the-provider"), anyString());
    }

    @Test
    void updateAppliesTagChangesAndRemovesTheOnesTheTemplateDropped() {
        // updateCapacityProvider carries only the Auto Scaling settings, so a dropped tag would
        // otherwise survive the update.
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        String arn = "arn:aws:ecs:us-east-1:000000000000:capacity-provider/the-provider";
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1"))
                .thenReturn(stored("the-provider", ASG_ARN, Map.of("keep", "1", "drop", "2")));
        when(ecs.storedTags(arn)).thenReturn(Map.of("keep", "1", "drop", "2"));
        ObjectNode props = providerProps("the-provider");
        ArrayNode tags = props.putArray("Tags");
        tags.addObject().put("Key", "keep").put("Value", "1");

        TagFixtures.gave(r, "drop");
        provisioner.provision(r, props, update("the-provider", providerProps("the-provider")));

        verify(ecs).untagResource(arn, List.of("drop"));
        verify(ecs, never()).tagResource(any(), any());
    }

    /** Greptile P1: ManagedScaling / ManagedTerminationProtection / ManagedDraining were dropped. */
    @Test
    void capacityProviderCarriesFullAutoScalingGroupProvider() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        ObjectNode asg = props.putObject("AutoScalingGroupProvider");
        asg.put("AutoScalingGroupArn", ASG_ARN);
        asg.put("ManagedTerminationProtection", "ENABLED");
        asg.put("ManagedDraining", "ENABLED");
        ObjectNode scaling = asg.putObject("ManagedScaling");
        scaling.put("Status", "ENABLED");
        scaling.put("TargetCapacity", 80);
        scaling.put("MinimumScalingStepSize", 1);
        scaling.put("MaximumScalingStepSize", 10);
        scaling.put("InstanceWarmupPeriod", 300);

        provisioner.provision(r, props, ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(ecs).createCapacityProvider(eq("the-provider"), any(), captor.capture(), any(), any(),
                eq("us-east-1"));
        Map<String, Object> asgProvider = captor.getValue();

        // Stored in the ECS JSON API's camelCase shape, the same one CreateCapacityProvider writes.
        assertEquals(ASG_ARN, asgProvider.get("autoScalingGroupArn"));
        assertEquals("ENABLED", asgProvider.get("managedTerminationProtection"));
        assertEquals("ENABLED", asgProvider.get("managedDraining"));
        @SuppressWarnings("unchecked")
        Map<String, Object> managedScaling = (Map<String, Object>) asgProvider.get("managedScaling");
        assertEquals("ENABLED", managedScaling.get("status"));
        assertEquals(80, managedScaling.get("targetCapacity"));
        assertEquals(1, managedScaling.get("minimumScalingStepSize"));
        assertEquals(10, managedScaling.get("maximumScalingStepSize"));
        assertEquals(300, managedScaling.get("instanceWarmupPeriod"));
    }

    /** Greptile P1: Tags were replaced with an empty map. */
    @Test
    void capacityProviderCarriesTags() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        ArrayNode tags = props.putArray("Tags");
        tags.addObject().put("Key", "env").put("Value", "prod");
        tags.addObject().put("Key", "team").put("Value", "platform");

        provisioner.provision(r, props, ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(ecs).createCapacityProvider(eq("the-provider"), any(), any(), any(), captor.capture(),
                eq("us-east-1"));
        assertEquals(Map.of("env", "prod", "team", "platform"), captor.getValue());
    }

    /** The keys CloudFormation gives every resource of a stack, which the dispatcher lets through while it writes. */
    private static final Set<String> STACK_KEYS = Set.of("aws:cloudformation:stack-name",
            "aws:cloudformation:stack-id", "aws:cloudformation:logical-id");

    /** Adds the three keys CloudFormation gives a resource, to the Tags the properties already have. */
    private static void stackTags(ObjectNode props) {
        ArrayNode tags = props.withArray("Tags");
        tags.addObject().put("Key", "aws:cloudformation:stack-name").put("Value", "my-stack");
        tags.addObject().put("Key", "aws:cloudformation:stack-id")
                .put("Value", "arn:aws:cloudformation:us-east-1:000000000000:stack/my-stack/1");
        tags.addObject().put("Key", "aws:cloudformation:logical-id").put("Value", "Provider");
    }

    @Test
    void aProviderOfAStackCarriesTheTagsCloudFormationGivesItBesideItsOwn() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        props.putArray("Tags").addObject().put("Key", "env").put("Value", "prod");
        stackTags(props);

        SystemTags.during(STACK_KEYS, () -> provisioner.provision(r, props, ctx()));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, String>> captor = ArgumentCaptor.forClass(Map.class);
        verify(ecs).createCapacityProvider(eq("the-provider"), any(), any(), any(), captor.capture(),
                eq("us-east-1"));
        assertEquals(Map.of("env", "prod", "aws:cloudformation:stack-name", "my-stack",
                "aws:cloudformation:stack-id", "arn:aws:cloudformation:us-east-1:000000000000:stack/my-stack/1",
                "aws:cloudformation:logical-id", "Provider"), captor.getValue());
    }

    @Test
    void aProviderOfAStackCountsItsTagsWithoutTheOnesCloudFormationGives() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        ArrayNode tags = props.putArray("Tags");
        IntStream.range(0, 50).forEach(i -> tags.addObject().put("Key", "key-" + i).put("Value", "v"));
        stackTags(props);

        SystemTags.during(STACK_KEYS, () -> provisioner.provision(r, props, ctx()));

        verify(ecs).createCapacityProvider(eq("the-provider"), any(), any(), any(), any(), eq("us-east-1"));
    }

    @Test
    void aTemplatesAwsKeyIsStillRefusedWhileCloudFormationGivesItsOwn() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        props.putArray("Tags").addObject().put("Key", "aws:team").put("Value", "core");
        stackTags(props);

        AwsException refused = assertThrows(AwsException.class,
                () -> SystemTags.during(STACK_KEYS, () -> provisioner.provision(r, props, ctx())));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals("Tag key must not start with aws:", refused.getMessage());
        verify(ecs, never()).createCapacityProvider(anyString(), any(), any(), any(), any(), anyString());
    }

    @Test
    void aTemplateGivingItselfAStackKeyIsRefusedOutsideTheStacksWrite() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        stackTags(props);

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        assertEquals("Tag key must not start with aws:", refused.getMessage());
        verify(ecs, never()).createCapacityProvider(anyString(), any(), any(), any(), any(), anyString());
    }

    private static ObjectNode managedInstancesProvider(ObjectNode props, String propagateTags) {
        ObjectNode managed = props.putObject("ManagedInstancesProvider");
        managed.put("InfrastructureRoleArn", "arn:aws:iam::000000000000:role/infra");
        managed.put("PropagateTags", propagateTags);
        ObjectNode template = managed.putObject("InstanceLaunchTemplate");
        template.put("Ec2InstanceProfileArn", "arn:aws:iam::000000000000:instance-profile/ecs");
        template.putObject("NetworkConfiguration").putArray("Subnets").add("subnet-1");
        return managed;
    }

    @Test
    void createCarriesTheClusterNameAndTheManagedInstancesProviderInApiShape() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        props.put("ClusterName", "the-cluster");
        managedInstancesProvider(props, "CAPACITY_PROVIDER");

        provisioner.provision(r, props, ctx());

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> managedCaptor = ArgumentCaptor.forClass(Map.class);
        verify(ecs).createCapacityProvider(eq("the-provider"), eq("the-cluster"), any(),
                managedCaptor.capture(), any(), eq("us-east-1"));
        Map<String, Object> managed = managedCaptor.getValue();
        assertEquals("arn:aws:iam::000000000000:role/infra", managed.get("infrastructureRoleArn"));
        assertEquals("CAPACITY_PROVIDER", managed.get("propagateTags"));
        @SuppressWarnings("unchecked")
        Map<String, Object> template = (Map<String, Object>) managed.get("instanceLaunchTemplate");
        assertEquals("arn:aws:iam::000000000000:instance-profile/ecs", template.get("ec2InstanceProfileArn"));
        @SuppressWarnings("unchecked")
        Map<String, Object> network = (Map<String, Object>) template.get("networkConfiguration");
        assertEquals(List.of("subnet-1"), network.get("subnets"));
    }

    @Test
    void aTemplateWithoutAutoScalingGroupProviderOrManagedInstancesProviderPassesNeither() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");

        provisioner.provision(r, props, ctx());

        verify(ecs).createCapacityProvider(eq("the-provider"), isNull(), isNull(), isNull(), any(),
                eq("us-east-1"));
    }

    @Test
    void updateCarriesTheManagedInstancesProviderToTheService() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        CapacityProvider existing = stored("the-provider", null, Map.of());
        existing.setCluster("the-cluster");
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1")).thenReturn(existing);
        ObjectNode props = mapper.createObjectNode();
        props.put("Name", "the-provider");
        props.put("ClusterName", "the-cluster");
        managedInstancesProvider(props, "NONE");
        ObjectNode prior = mapper.createObjectNode();
        prior.put("Name", "the-provider");
        prior.put("ClusterName", "the-cluster");
        managedInstancesProvider(prior, "CAPACITY_PROVIDER");

        provisioner.provision(r, props, update("the-provider", prior));

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> managedCaptor = ArgumentCaptor.forClass(Map.class);
        verify(ecs).updateCapacityProvider(eq("the-provider"), any(), managedCaptor.capture(),
                eq("us-east-1"));
        assertEquals("NONE", managedCaptor.getValue().get("propagateTags"));
        verify(ecs, never()).createCapacityProvider(anyString(), any(), any(), any(), any(), anyString());
    }

    @Test
    void changingClusterNameReplacesAnUnnamedProviderUnderANewGeneratedName() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("my-stack-Provider-abcdef123456");
        ObjectNode prior = mapper.createObjectNode().put("ClusterName", "the-cluster");
        ObjectNode props = mapper.createObjectNode().put("ClusterName", "another-cluster");

        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, r, props,
                update("my-stack-Provider-abcdef123456", prior));

        String replacement = updated.getPhysicalId();
        assertNotEquals("my-stack-Provider-abcdef123456", replacement);
        verify(ecs).createCapacityProvider(eq(replacement), eq("another-cluster"), any(), any(), any(),
                eq("us-east-1"));
        verify(ecs, never()).updateCapacityProvider(anyString(), any(), any(), anyString());
        assertTrue(provisioner.hasReplacementUpdate(updated));
        assertEquals("my-stack-Provider-abcdef123456", provisioner.updateCleanupPhysicalId(updated));
    }

    @Test
    void droppingClusterNameReplacesAnUnnamedProvider() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("my-stack-Provider-abcdef123456");
        ObjectNode prior = mapper.createObjectNode().put("ClusterName", "the-cluster");

        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, r, mapper.createObjectNode(),
                update("my-stack-Provider-abcdef123456", prior));

        assertNotEquals("my-stack-Provider-abcdef123456", updated.getPhysicalId());
        verify(ecs).createCapacityProvider(eq(updated.getPhysicalId()), isNull(), any(), any(), any(),
                eq("us-east-1"));
        assertEquals("my-stack-Provider-abcdef123456", provisioner.updateCleanupPhysicalId(updated));
    }

    @Test
    void aProviderWithANameOfItsOwnIsRefusedAChangedClusterName() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        ObjectNode prior = mapper.createObjectNode().put("Name", "the-provider").put("ClusterName", "the-cluster");
        ObjectNode props = mapper.createObjectNode().put("Name", "the-provider")
                .put("ClusterName", "another-cluster");

        StackResource failed = ProvisionContexts.provisionUpdate(provisioner, r, props,
                update("the-provider", prior));

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertEquals("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename the-provider and update the stack again.", failed.getStatusReason());
        verify(ecs, never()).createCapacityProvider(anyString(), any(), any(), any(), any(), anyString());
        verify(ecs, never()).updateCapacityProvider(anyString(), any(), any(), anyString());
    }

    @Test
    void anUnchangedClusterNameIsUpdatedInPlace() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("my-stack-Provider-abcdef123456");
        CapacityProvider existing = stored("my-stack-Provider-abcdef123456", null, Map.of());
        existing.setCluster("the-cluster");
        when(ecs.findActiveCapacityProvider("my-stack-Provider-abcdef123456", "us-east-1")).thenReturn(existing);
        ObjectNode props = mapper.createObjectNode().put("ClusterName", "the-cluster");

        StackResource updated = ProvisionContexts.provisionUpdate(provisioner, r, props,
                update("my-stack-Provider-abcdef123456", props.deepCopy()));

        assertEquals("my-stack-Provider-abcdef123456", updated.getPhysicalId());
        verify(ecs).updateCapacityProvider(eq("my-stack-Provider-abcdef123456"), any(), any(), eq("us-east-1"));
        verify(ecs, never()).createCapacityProvider(anyString(), any(), any(), any(), any(), anyString());
        assertFalse(provisioner.hasReplacementUpdate(updated));
    }

    @ParameterizedTest
    @MethodSource("refusedTags")
    void tagsTheEcsApiRefusesFailTheUpdateBeforeItChangesTheProvider(Map<String, String> declared, String message) {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1"))
                .thenReturn(stored("the-provider", ASG_ARN, Map.of()));
        ObjectNode props = mapper.createObjectNode();
        props.putObject("AutoScalingGroupProvider").put("AutoScalingGroupArn", ASG_ARN);
        ArrayNode tags = props.putArray("Tags");
        declared.forEach((key, value) -> tags.addObject().put("Key", key).put("Value", value));

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
        verify(ecs, never()).updateCapacityProvider(anyString(), any(), any(), anyString());
        verify(ecs, never()).tagResource(anyString(), any());
    }

    /** A stack declares every tag in each update, also one a version before the character rule took. */
    @Test
    void aTagTheProviderHasKeepsItsCharacters() {
        StackResource r = resource(PROVIDER_TYPE, "Provider");
        r.setPhysicalId("the-provider");
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1"))
                .thenReturn(stored("the-provider", ASG_ARN, Map.of("team", "a,b")));
        ObjectNode props = mapper.createObjectNode();
        props.putObject("AutoScalingGroupProvider").put("AutoScalingGroupArn", ASG_ARN);
        ObjectNode tag = props.putArray("Tags").addObject().put("Key", "team").put("Value", "a,b");
        ProvisionContext ctx = update("the-provider", props.deepCopy());

        provisioner.provision(r, props, ctx);
        verify(ecs).updateCapacityProvider(eq("the-provider"), any(), any(), eq("us-east-1"));

        tag.put("Value", "c,d");
        assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx));
        verify(ecs).updateCapacityProvider(anyString(), any(), any(), anyString());
    }

    static Stream<Arguments> refusedTags() {
        return Stream.of(
                Arguments.of(Map.of("aws:team", "core"),
                        "Tag key must not start with aws:"),
                Arguments.of(Map.of("team", "aws:core"),
                        "Tag value must not start with aws:"),
                Arguments.of(Map.of("k".repeat(129), "core"), "Tag keys must be between 1 and 128 characters long."),
                Arguments.of(Map.of("team", "v".repeat(257)), "Tag values can be up to 256 characters long."),
                Arguments.of(IntStream.range(0, 51).boxed().collect(Collectors.toMap(i -> "key-" + i, i -> "v")),
                        "Too many tags specified. A resource takes at most 50 tags."));
    }

    @Test
    void associationsPutProvidersAndStrategy() {
        StackResource r = resource(ASSOCIATIONS_TYPE, "Assoc");
        ObjectNode props = mapper.createObjectNode();
        props.put("Cluster", "the-cluster");
        ArrayNode providers = props.putArray("CapacityProviders");
        providers.add("the-provider");
        providers.add("FARGATE");
        ArrayNode strategy = props.putArray("DefaultCapacityProviderStrategy");
        strategy.addObject().put("CapacityProvider", "the-provider").put("Weight", 2).put("Base", 1);

        provisioner.provision(r, props, ctx());

        assertEquals("the-cluster", r.getPhysicalId());
        verify(ecs).putClusterCapacityProviders("the-cluster",
                List.of("the-provider", "FARGATE"),
                List.of(Map.of("capacityProvider", "the-provider", "weight", 2, "base", 1)),
                "us-east-1");
    }

    @Test
    void aStrategyTakesItsWeightAndBaseFromParameters() {
        ObjectNode props = mapper.createObjectNode().put("Cluster", "the-cluster");
        props.putArray("CapacityProviders").add("FARGATE");
        ObjectNode item = props.putArray("DefaultCapacityProviderStrategy").addObject()
                .put("CapacityProvider", "FARGATE");
        ObjectNode weightRef = item.putObject("Weight").put("Ref", "Weight");
        ObjectNode baseRef = item.putObject("Base").put("Ref", "Base");
        CloudFormationTemplateEngine engine = ProvisionContexts.passthroughEngine();
        when(engine.resolve(weightRef)).thenReturn("3");
        when(engine.resolve(baseRef)).thenReturn("2");

        provisioner.provision(resource(ASSOCIATIONS_TYPE, "Assoc"), props,
                new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack"));

        verify(ecs).putClusterCapacityProviders("the-cluster", List.of("FARGATE"),
                List.of(Map.of("capacityProvider", "FARGATE", "weight", 3, "base", 2)), "us-east-1");
    }

    @Test
    void unhandledTypeThrows() {
        StackResource r = resource("AWS::ECS::Cluster", "Cluster");
        assertThrows(IllegalStateException.class,
                () -> provisioner.provision(r, mapper.createObjectNode(), ctx()));
    }

    /** Greptile P1: stack delete and rollback left the capacity provider registered. */
    @Test
    void deleteCapacityProviderDelegatesToService() {
        CapacityProvider existing = new CapacityProvider();
        existing.setName("the-provider");
        when(ecs.findActiveCapacityProvider("the-provider", "us-east-1")).thenReturn(existing);

        provisioner.delete(PROVIDER_TYPE, "the-provider", "us-east-1");

        verify(ecs).deleteCapacityProvider("the-provider", "us-east-1");
    }

    @Test
    void deleteCapacityProviderAlreadyGoneIsDeleteComplete() {
        when(ecs.findActiveCapacityProvider(anyString(), anyString())).thenReturn(null);

        provisioner.delete(PROVIDER_TYPE, "the-provider", "us-east-1");

        verify(ecs, never()).deleteCapacityProvider(anyString(), anyString());
    }

    /** Greptile P1: the cluster kept its associations after the stack was deleted. */
    @Test
    void deleteAssociationsDetachesProvidersFromCluster() {
        provisioner.delete(ASSOCIATIONS_TYPE, "the-cluster", "us-east-1");

        verify(ecs).putClusterCapacityProviders("the-cluster", List.of(), List.of(), "us-east-1");
    }

    @Test
    void deleteAssociationsToleratesAMissingCluster() {
        when(ecs.putClusterCapacityProviders(anyString(), anyList(), anyList(), anyString()))
                .thenThrow(new AwsException("ClusterNotFoundException", "Cluster not found: gone", 400));

        provisioner.delete(ASSOCIATIONS_TYPE, "gone", "us-east-1");
    }

    @Test
    void deleteAssociationsPropagatesOtherFailures() {
        when(ecs.putClusterCapacityProviders(anyString(), anyList(), anyList(), anyString()))
                .thenThrow(new AwsException("ServerException", "boom", 500));

        AwsException thrown = assertThrows(AwsException.class,
                () -> provisioner.delete(ASSOCIATIONS_TYPE, "the-cluster", "us-east-1"));
        assertEquals("ServerException", thrown.getErrorCode());
    }

    @Test
    void deleteWithoutAPhysicalIdIsANoOp() {
        provisioner.delete(PROVIDER_TYPE, null, "us-east-1");
        provisioner.delete(ASSOCIATIONS_TYPE, "  ", "us-east-1");
        verifyNoInteractions(ecs);
    }

    @Test
    void resourceTypesCoverBothCapacityTypes() {
        assertTrue(provisioner.resourceTypes().containsAll(List.of(PROVIDER_TYPE, ASSOCIATIONS_TYPE)));
        assertEquals(2, provisioner.resourceTypes().size());
    }
}
