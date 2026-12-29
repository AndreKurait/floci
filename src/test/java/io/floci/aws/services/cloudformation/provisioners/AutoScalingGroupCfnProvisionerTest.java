package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.autoscaling.AutoScalingService;
import io.floci.aws.services.autoscaling.AutoScalingService.TrafficSourceIdentifier;
import io.floci.aws.services.autoscaling.model.AsgOptionalFields;
import io.floci.aws.services.autoscaling.model.AutoScalingGroup;
import io.floci.aws.services.autoscaling.model.AvailabilityZoneDistribution;
import io.floci.aws.services.autoscaling.model.AvailabilityZoneImpairmentPolicy;
import io.floci.aws.services.autoscaling.model.CapacityReservationSpecification;
import io.floci.aws.services.autoscaling.model.InstanceLifecyclePolicy;
import io.floci.aws.services.autoscaling.model.InstanceMaintenancePolicy;
import io.floci.aws.services.autoscaling.model.LaunchConfiguration;
import io.floci.aws.services.autoscaling.model.LaunchConfigurationOptions;
import io.floci.aws.services.autoscaling.model.LifecycleHook;
import io.floci.aws.services.autoscaling.model.MixedInstancesPolicy;
import io.floci.aws.services.autoscaling.model.NotificationConfiguration;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The Auto Scaling group and launch configuration CFN provisioner in isolation, against a mocked
 * {@link AutoScalingService}.
 */
class AutoScalingGroupCfnProvisionerTest {

    private static final String REGION = "us-east-1";
    private static final String GROUP = "AWS::AutoScaling::AutoScalingGroup";
    private static final String LAUNCH_CONFIGURATION = "AWS::AutoScaling::LaunchConfiguration";
    private static final String ASG_ARN =
            "arn:aws:autoscaling:us-east-1:000000000000:autoScalingGroup:uuid:autoScalingGroupName/my-asg";
    private static final String TOPIC_A = "arn:aws:sns:us-east-1:000000000000:topic-a";
    private static final String TOPIC_B = "arn:aws:sns:us-east-1:000000000000:topic-b";
    private static final String TOPIC_C = "arn:aws:sns:us-east-1:000000000000:topic-c";
    private static final String LAUNCH = "autoscaling:EC2_INSTANCE_LAUNCH";
    private static final String TERMINATE = "autoscaling:EC2_INSTANCE_TERMINATE";

    private final AutoScalingService autoScaling = mock(AutoScalingService.class);
    private final AutoScalingGroupCfnProvisioner provisioner =
            new AutoScalingGroupCfnProvisioner(autoScaling);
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
        when(engine.resolveStringList(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            List<String> values = new ArrayList<>();
            if (node != null && node.isArray()) {
                node.forEach(element -> values.add(element.asString()));
            }
            return values;
        });
        return new ProvisionContext(engine, REGION, "000000000000", "my-stack", priorPhysicalId);
    }

    private static StackResource resource(String type, String logicalId, String priorPhysicalId) {
        StackResource r = new StackResource();
        r.setLogicalId(logicalId);
        r.setResourceType(type);
        r.setPhysicalId(priorPhysicalId);
        r.setAttributes(new HashMap<>());
        return r;
    }

    private static AutoScalingGroup group(String name) {
        AutoScalingGroup asg = new AutoScalingGroup();
        asg.setAutoScalingGroupName(name);
        asg.setAutoScalingGroupArn(ASG_ARN);
        return asg;
    }

    @Test
    void groupCreateRecordsTheSchemaArnAttribute() {
        // AutoScalingGroupARN is the schema's only readOnlyProperty, so it is the name real
        // CloudFormation resolves. The monolith only ever wrote "Arn", which meant
        // Fn::GetAtt [Asg, AutoScalingGroupARN] fell through to the literal "Asg.AutoScalingGroupARN".
        when(autoScaling.createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any()))
                .thenReturn(group("my-asg"));
        StackResource r = resource(GROUP, "Asg", null);
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("MinSize", "1")
                .put("MaxSize", "3");

        provisioner.provision(r, props, ctx());

        assertEquals("my-asg", r.getPhysicalId());
        assertEquals(ASG_ARN, r.getAttributes().get("AutoScalingGroupARN"));
        // Kept beside it: templates and the existing integration test read this name.
        assertEquals(ASG_ARN, r.getAttributes().get("Arn"));
    }

    @Test
    void groupCreateCarriesTheOptionalFieldsTheTemplateSet() {
        // #3494 added these four to the service but left the CloudFormation path passing
        // AsgOptionalFields.none(), so a template setting them was silently dropped.
        when(autoScaling.createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any()))
                .thenReturn(group("my-asg"));
        StackResource r = resource(GROUP, "Asg", null);
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("MinSize", "1")
                .put("MaxSize", "3")
                .put("DesiredCapacityType", "vcpu")
                .put("CapacityRebalance", "true")
                .put("MaxInstanceLifetime", "86400")
                .put("DefaultInstanceWarmup", "300");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<AsgOptionalFields> captor = ArgumentCaptor.forClass(AsgOptionalFields.class);
        verify(autoScaling).createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), captor.capture());
        AsgOptionalFields optional = captor.getValue();
        assertEquals("vcpu", optional.desiredCapacityType());
        assertEquals(Boolean.TRUE, optional.capacityRebalance());
        assertEquals(86400, optional.maxInstanceLifetime());
        assertEquals(300, optional.defaultInstanceWarmup());
    }

    @Test
    void groupOptionalFieldsStayNullWhenTheTemplateOmitsThem() {
        // Absent must stay null, not false or zero: applyToExistingGroup overwrites only the
        // members that are set, matching what UpdateAutoScalingGroup does on the Query path.
        when(autoScaling.createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any()))
                .thenReturn(group("my-asg"));
        StackResource r = resource(GROUP, "Asg", null);
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<AsgOptionalFields> captor = ArgumentCaptor.forClass(AsgOptionalFields.class);
        verify(autoScaling).createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), captor.capture());
        AsgOptionalFields optional = captor.getValue();
        assertNull(optional.desiredCapacityType());
        assertNull(optional.capacityRebalance());
        assertNull(optional.maxInstanceLifetime());
        assertNull(optional.defaultInstanceWarmup());
    }

    @Test
    void groupCreateCarriesTheSettingsTheTemplateSet() {
        when(autoScaling.createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any()))
                .thenReturn(group("my-asg"));
        StackResource r = resource(GROUP, "Asg", null);
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("InstanceId", "i-0123456789abcdef0")
                .put("MinSize", "1")
                .put("MaxSize", "3")
                .put("PlacementGroup", "spread-1")
                .put("NewInstancesProtectedFromScaleIn", "true")
                .put("DeletionProtection", "prevent-force-deletion")
                .put("Context", "ctx-a");
        props.putArray("AvailabilityZoneIds").add("use1-az1").add("use1-az2");
        props.putObject("AvailabilityZoneImpairmentPolicy")
                .put("ZonalShiftEnabled", true)
                .put("ImpairedZoneHealthCheckBehavior", "IgnoreUnhealthy");
        props.putObject("InstanceLifecyclePolicy").putObject("RetentionTriggers")
                .put("TerminateHookAbandon", "retain");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<AsgOptionalFields> captor = ArgumentCaptor.forClass(AsgOptionalFields.class);
        verify(autoScaling).createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), eq("i-0123456789abcdef0"),
                any(), any(), any(), any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(),
                anyList(), anyList(), any(), anyInt(), anyList(), anyMap(), anyMap(), captor.capture());
        AsgOptionalFields optional = captor.getValue();
        assertEquals("spread-1", optional.placementGroup());
        assertEquals(Boolean.TRUE, optional.newInstancesProtectedFromScaleIn());
        assertEquals("prevent-force-deletion", optional.deletionProtection());
        assertEquals("ctx-a", optional.context());
        assertEquals(List.of("use1-az1", "use1-az2"), optional.availabilityZoneIds());
        assertEquals(Boolean.TRUE, optional.availabilityZoneImpairmentPolicy().getZonalShiftEnabled());
        assertEquals("IgnoreUnhealthy",
                optional.availabilityZoneImpairmentPolicy().getImpairedZoneHealthCheckBehavior());
        assertEquals("retain", optional.instanceLifecyclePolicy().getTerminateHookAbandon());
    }

    @Test
    void groupCreateLeavesTheNewSettingsUnsetWhenTheTemplateOmitsThem() {
        when(autoScaling.createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any()))
                .thenReturn(group("my-asg"));
        StackResource r = resource(GROUP, "Asg", null);

        provisioner.provision(r, mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"), ctx());

        ArgumentCaptor<AsgOptionalFields> captor = ArgumentCaptor.forClass(AsgOptionalFields.class);
        verify(autoScaling).createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), isNull(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), captor.capture());
        AsgOptionalFields optional = captor.getValue();
        assertNull(optional.placementGroup());
        assertNull(optional.newInstancesProtectedFromScaleIn());
        assertNull(optional.deletionProtection());
        assertNull(optional.context());
        assertNull(optional.availabilityZoneIds());
        assertNull(optional.availabilityZoneImpairmentPolicy());
        assertNull(optional.instanceLifecyclePolicy());
    }

    @Test
    void groupUpdateClearsTheNewSettingsTheStackDroppedAndLeavesTheOthers() throws Exception {
        AutoScalingGroup existing = group("my-asg");
        existing.setPlacementGroup("spread-1");
        existing.setNewInstancesProtectedFromScaleIn(true);
        existing.setDeletionProtection("prevent-force-deletion");
        existing.setContext("ctx-a");
        existing.setAvailabilityZoneImpairmentPolicy(new AvailabilityZoneImpairmentPolicy(true, "ReplaceUnhealthy"));
        existing.setInstanceLifecyclePolicy(new InstanceLifecyclePolicy("retain"));
        when(autoScaling.describeAutoScalingGroups(REGION, List.of("my-asg"))).thenReturn(List.of(existing));
        StackResource r = resource(GROUP, "Asg", "my-asg");
        String before = """
                {"AutoScalingGroupName": "my-asg", "PlacementGroup": "spread-1", "Context": "ctx-a",
                 "NewInstancesProtectedFromScaleIn": true}
                """;

        provisioner.provision(r, mapper.createObjectNode().put("AutoScalingGroupName", "my-asg"),
                ProvisionContexts.update(REGION, "000000000000", "my-stack", "my-asg", before));

        assertNull(existing.getPlacementGroup());
        assertNull(existing.getContext());
        assertNull(existing.getNewInstancesProtectedFromScaleIn());
        assertEquals("prevent-force-deletion", existing.getDeletionProtection());
        assertEquals("ReplaceUnhealthy", existing.getAvailabilityZoneImpairmentPolicy().getImpairedZoneHealthCheckBehavior());
        assertEquals("retain", existing.getInstanceLifecyclePolicy().getTerminateHookAbandon());
        verify(autoScaling).saveAutoScalingGroupIfPresent(existing);
    }

    @Test
    void groupInstanceIdChangeUnderAnUnchangedExplicitNameIsRefusedBeforeAnyChange() throws Exception {
        StackResource r = resource(GROUP, "Asg", "my-asg");
        String before = """
                {"AutoScalingGroupName": "my-asg", "InstanceId": "i-0123456789abcdef0"}
                """;
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("InstanceId", "i-0fedcba9876543210");

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props,
                ProvisionContexts.update(REGION, "000000000000", "my-stack", "my-asg", before)));

        assertEquals("ValidationError", error.getErrorCode());
        verify(autoScaling, never()).createAutoScalingGroup(any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any());
    }

    @Test
    void groupInstanceIdChangeWithANewNameCreatesTheReplacementFromTheInstance() throws Exception {
        when(autoScaling.createAutoScalingGroup(eq(REGION), eq("my-asg-2"), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any()))
                .thenReturn(group("my-asg-2"));
        when(autoScaling.describeAutoScalingGroups(REGION, List.of("my-asg")))
                .thenReturn(List.of(group("my-asg")));
        StackResource r = resource(GROUP, "Asg", "my-asg");
        String before = """
                {"AutoScalingGroupName": "my-asg", "InstanceId": "i-0123456789abcdef0"}
                """;
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg-2")
                .put("InstanceId", "i-0fedcba9876543210");

        provisioner.provision(r, props, ProvisionContexts.update(REGION, "000000000000", "my-stack", "my-asg", before));

        verify(autoScaling).createAutoScalingGroup(eq(REGION), eq("my-asg-2"), any(), eq("i-0fedcba9876543210"),
                any(), any(), any(), any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(),
                anyList(), anyList(), any(), anyInt(), anyList(), anyMap(), anyMap(), any());
        assertEquals("my-asg-2", r.getPhysicalId());
    }

    @Test
    void rollbackUpdateRestoresTheNewSettings() throws Exception {
        AutoScalingGroup existing = group("my-asg");
        existing.setPlacementGroup("spread-1");
        existing.setDeletionProtection("none");
        when(autoScaling.describeAutoScalingGroups(REGION, List.of("my-asg"))).thenReturn(List.of(existing));
        StackResource r = resource(GROUP, "Asg", "my-asg");
        String before = """
                {"AutoScalingGroupName": "my-asg"}
                """;
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("PlacementGroup", "spread-2");

        provisioner.provision(r, props, ProvisionContexts.update(REGION, "000000000000", "my-stack", "my-asg", before));
        clearInvocations(autoScaling);

        assertTrue(provisioner.rollbackUpdate(r));

        ArgumentCaptor<AsgOptionalFields> restored = ArgumentCaptor.forClass(AsgOptionalFields.class);
        verify(autoScaling).updateAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), anyList(), anyList(), any(), any(), anyList(),
                restored.capture());
        assertEquals("spread-1", restored.getValue().placementGroup());
        assertEquals("none", restored.getValue().deletionProtection());
    }

    @Test
    void groupCreateCarriesTheOptionalStructuresAndMetricsCollection() {
        when(autoScaling.createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any()))
                .thenReturn(group("my-asg"));
        StackResource r = resource(GROUP, "Asg", null);
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("MinSize", "1")
                .put("MaxSize", "3")
                .put("ServiceLinkedRoleARN", "role-arn");
        props.putObject("InstanceMaintenancePolicy")
                .put("MinHealthyPercentage", 90)
                .put("MaxHealthyPercentage", 120);
        props.putObject("AvailabilityZoneDistribution").put("CapacityDistributionStrategy", "balanced-only");
        ObjectNode reservation = props.putObject("CapacityReservationSpecification")
                .put("CapacityReservationPreference", "capacity-reservations-only");
        reservation.putObject("CapacityReservationTarget").putArray("CapacityReservationIds").add("cr-1");
        ObjectNode metrics = props.putArray("MetricsCollection").addObject().put("Granularity", "1Minute");
        metrics.putArray("Metrics").add("GroupMinSize").add("GroupMaxSize");
        ObjectNode launchTemplate = props.putObject("MixedInstancesPolicy").putObject("LaunchTemplate");
        launchTemplate.putObject("LaunchTemplateSpecification").put("LaunchTemplateId", "lt-123");
        launchTemplate.putArray("Overrides").addObject()
                .put("InstanceType", "t3.micro")
                .put("WeightedCapacity", "2");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<MixedInstancesPolicy> policyCaptor = ArgumentCaptor.forClass(MixedInstancesPolicy.class);
        ArgumentCaptor<AsgOptionalFields> captor = ArgumentCaptor.forClass(AsgOptionalFields.class);
        verify(autoScaling).createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                policyCaptor.capture(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(),
                anyList(), any(), anyInt(), anyList(), anyMap(), anyMap(), captor.capture());
        AsgOptionalFields optional = captor.getValue();
        assertEquals("role-arn", optional.serviceLinkedRoleArn());
        assertEquals(90, optional.instanceMaintenancePolicy().getMinHealthyPercentage());
        assertEquals(120, optional.instanceMaintenancePolicy().getMaxHealthyPercentage());
        assertEquals("balanced-only", optional.availabilityZoneDistribution().getCapacityDistributionStrategy());
        assertEquals("capacity-reservations-only",
                optional.capacityReservationSpecification().getCapacityReservationPreference());
        assertEquals(List.of("cr-1"), optional.capacityReservationSpecification().getCapacityReservationIds());
        assertEquals("2", policyCaptor.getValue().getLaunchTemplate().getOverrides().getFirst().getWeightedCapacity());
        verify(autoScaling).enableMetricsCollection(REGION, "my-asg", List.of("GroupMinSize", "GroupMaxSize"), "1Minute");
    }

    /** With or without an instance type of its own, which alone makes an override of a stack's group. */
    @ParameterizedTest
    @ValueSource(strings = {"", "t3.micro"})
    void anOverridesLaunchTemplateVersionWithoutItsTemplateIsRefused(String instanceType) {
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        ObjectNode launchTemplate = props.putObject("MixedInstancesPolicy").putObject("LaunchTemplate");
        launchTemplate.putObject("LaunchTemplateSpecification").put("LaunchTemplateId", "lt-123");
        ObjectNode override = launchTemplate.putArray("Overrides").addObject();
        override.putObject("LaunchTemplateSpecification").put("Version", "3");
        if (!instanceType.isEmpty()) {
            override.put("InstanceType", instanceType);
        }

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(GROUP, "Asg", null), props, ctx()));

        assertEquals("LaunchTemplateVersion requires a LaunchTemplateId or LaunchTemplateName.", refused.getMessage());
        verifyNoInteractions(autoScaling);
    }

    @Test
    void groupCreateLeavesTheOptionalStructuresNullAndMetricsAloneWhenTheTemplateOmitsThem() {
        when(autoScaling.createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any()))
                .thenReturn(group("my-asg"));
        StackResource r = resource(GROUP, "Asg", null);
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<AsgOptionalFields> captor = ArgumentCaptor.forClass(AsgOptionalFields.class);
        verify(autoScaling).createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), captor.capture());
        AsgOptionalFields optional = captor.getValue();
        assertNull(optional.serviceLinkedRoleArn());
        assertNull(optional.instanceMaintenancePolicy());
        assertNull(optional.availabilityZoneDistribution());
        assertNull(optional.capacityReservationSpecification());
        verify(autoScaling, never()).enableMetricsCollection(anyString(), anyString(), anyList(), anyString());
    }

    @Test
    void groupCreateRejectsAMetricsCollectionEntryWithoutGranularity() {
        StackResource r = resource(GROUP, "Asg", null);
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        props.putArray("MetricsCollection").addObject().putArray("Metrics").add("GroupMinSize");

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        assertEquals("ValidationError", error.getErrorCode());
        verify(autoScaling, never()).createAutoScalingGroup(any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any());
    }

    @Test
    void groupCreateRejectsAnUnknownMetricBeforeCreatingTheGroup() {
        StackResource r = resource(GROUP, "Asg", null);
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        props.putArray("MetricsCollection").addObject().put("Granularity", "1Minute")
                .putArray("Metrics").add("CPUUtilization");

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        assertEquals("ValidationError", error.getErrorCode());
        verify(autoScaling, never()).createAutoScalingGroup(any(), any(), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any());
    }

    @Test
    void groupCreateRejectsACapacityReservationSpecificationWithoutPreference() {
        StackResource r = resource(GROUP, "Asg", null);
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        props.putObject("CapacityReservationSpecification").putObject("CapacityReservationTarget")
                .putArray("CapacityReservationIds").add("cr-1");

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props, ctx()));

        assertEquals("ValidationError", error.getErrorCode());
    }

    @Test
    void groupUpdateSetsEnabledMetricsToExactlyWhatTheTemplateLists() {
        when(autoScaling.describeAutoScalingGroups(REGION, List.of("my-asg")))
                .thenReturn(List.of(group("my-asg")));
        StackResource r = resource(GROUP, "Asg", "my-asg");
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        props.putArray("MetricsCollection").addObject().put("Granularity", "1Minute")
                .putArray("Metrics").add("GroupTotalInstances");

        provisioner.provision(r, props, ctx("my-asg"));

        verify(autoScaling).disableMetricsCollection(REGION, "my-asg", List.of());
        verify(autoScaling).enableMetricsCollection(REGION, "my-asg", List.of("GroupTotalInstances"), "1Minute");
    }

    @Test
    void groupUpdateReconcilesTheSameNameInsteadOfCreatingItAgain() {
        // provision() re-runs on every UpdateStack. createAutoScalingGroup throws AlreadyExists, so
        // a same-named group already on file has to go through updateAutoScalingGroup.
        when(autoScaling.describeAutoScalingGroups(REGION, List.of("my-asg")))
                .thenReturn(List.of(group("my-asg")));
        StackResource r = resource(GROUP, "Asg", "my-asg");
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("MinSize", "2")
                .put("MaxSize", "6")
                .put("DesiredCapacityType", "units");

        provisioner.provision(r, props, ctx("my-asg"));

        ArgumentCaptor<AsgOptionalFields> captor = ArgumentCaptor.forClass(AsgOptionalFields.class);
        verify(autoScaling).updateAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(),
                any(), eq(2), eq(6), isNull(), isNull(), anyList(), anyList(), any(), isNull(), anyList(),
                captor.capture());
        assertEquals("units", captor.getValue().desiredCapacityType());
        verify(autoScaling, never()).createAutoScalingGroup(anyString(), anyString(), any(), any(), any(), any(),
                any(), any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(),
                anyList(), any(), anyInt(), anyList(), anyMap(), anyMap(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void droppedGroupSettingsAreResetAndUndeclaredOnesAreLeftAlone(boolean declaredBefore) throws Exception {
        AutoScalingGroup existing = group("my-asg");
        existing.setDefaultCooldown(77);
        existing.setHealthCheckGracePeriod(12);
        existing.setCapacityRebalance(true);
        existing.setMaxInstanceLifetime(86400);
        existing.setEnabledMetrics(List.of("GroupTotalInstances"));
        when(autoScaling.describeAutoScalingGroups(REGION, List.of("my-asg"))).thenReturn(List.of(existing));
        StackResource r = resource(GROUP, "Asg", "my-asg");
        String before = declaredBefore ? """
                {"AutoScalingGroupName": "my-asg", "Cooldown": "77", "HealthCheckGracePeriod": 12,
                 "CapacityRebalance": true, "MaxInstanceLifetime": 86400,
                 "MetricsCollection": [{"Granularity": "1Minute", "Metrics": ["GroupTotalInstances"]}]}
                """ : """
                {"AutoScalingGroupName": "my-asg"}
                """;

        provisioner.provision(r, mapper.createObjectNode().put("AutoScalingGroupName", "my-asg").put("MinSize", 1),
                ProvisionContexts.update(REGION, "000000000000", "my-stack", "my-asg", before));

        verify(autoScaling).updateAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(),
                any(), any(), any(), isNull(), eq(declaredBefore ? 300 : null), anyList(), anyList(), any(),
                eq(declaredBefore ? 0 : null), anyList(), any());
        assertEquals(declaredBefore ? null : true, existing.getCapacityRebalance());
        assertEquals(declaredBefore ? null : 86400, existing.getMaxInstanceLifetime());
        verify(autoScaling, times(declaredBefore ? 1 : 0)).saveAutoScalingGroupIfPresent(existing);
        verify(autoScaling, times(declaredBefore ? 1 : 0)).disableMetricsCollection(REGION, "my-asg", List.of());

        clearInvocations(autoScaling);
        assertTrue(provisioner.rollbackUpdate(r));

        ArgumentCaptor<AsgOptionalFields> restored = ArgumentCaptor.forClass(AsgOptionalFields.class);
        verify(autoScaling).updateAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(),
                any(), any(), any(), any(), eq(77), anyList(), anyList(), any(), eq(12), anyList(), restored.capture());
        assertEquals(true, restored.getValue().capacityRebalance());
        assertEquals(86400, restored.getValue().maxInstanceLifetime());
        verify(autoScaling, times(declaredBefore ? 1 : 0))
                .enableMetricsCollection(REGION, "my-asg", List.of("GroupTotalInstances"), "1Minute");
    }

    @Test
    void launchConfigurationCreateSetsTheNameAsPhysicalId() {
        LaunchConfiguration lc = new LaunchConfiguration();
        lc.setLaunchConfigurationName("my-lc");
        lc.setLaunchConfigurationArn("arn:aws:autoscaling:us-east-1:000000000000:launchConfiguration:my-lc");
        when(autoScaling.createLaunchConfiguration(eq(REGION), eq("my-lc"), any(), eq("ami-1"),
                eq("t3.micro"), any(), anyList(), any(), any(), any(), any(), anyList(), any(), any()))
                .thenReturn(lc);
        StackResource r = resource(LAUNCH_CONFIGURATION, "Lc", null);
        ObjectNode props = mapper.createObjectNode()
                .put("LaunchConfigurationName", "my-lc")
                .put("ImageId", "ami-1")
                .put("InstanceType", "t3.micro");

        provisioner.provision(r, props, ctx());

        assertEquals("my-lc", r.getPhysicalId());
        assertEquals("arn:aws:autoscaling:us-east-1:000000000000:launchConfiguration:my-lc",
                r.getAttributes().get("Arn"));
    }

    @Test
    void launchConfigurationPassesTheSettingsToTheService() {
        LaunchConfiguration lc = new LaunchConfiguration();
        lc.setLaunchConfigurationName("my-lc");
        lc.setLaunchConfigurationArn("arn:aws:autoscaling:us-east-1:000000000000:launchConfiguration:my-lc");
        when(autoScaling.createLaunchConfiguration(anyString(), anyString(), any(), any(), any(), any(),
                anyList(), any(), any(), any(), any(), anyList(), any(), any())).thenReturn(lc);
        ObjectNode props = launchConfigurationSettings();

        provisioner.provision(resource(LAUNCH_CONFIGURATION, "Lc", null), props, ctx());

        ArgumentCaptor<Boolean> monitoring = ArgumentCaptor.forClass(Boolean.class);
        ArgumentCaptor<LaunchConfigurationOptions> options = ArgumentCaptor.forClass(LaunchConfigurationOptions.class);
        verify(autoScaling).createLaunchConfiguration(eq(REGION), eq("my-lc"), any(), eq("ami-1"), eq("m5.large"),
                any(), anyList(), any(), any(), any(), monitoring.capture(), anyList(), any(), options.capture());
        assertEquals(false, monitoring.getValue());
        assertEquals("vpc-0abc", options.getValue().classicLinkVpcId());
        assertEquals(List.of("sg-0abc", "sg-0def"), options.getValue().classicLinkVpcSecurityGroups());
        assertEquals(true, options.getValue().ebsOptimized());
        assertEquals("aki-1", options.getValue().kernelId());
        assertEquals("ari-1", options.getValue().ramDiskId());
        assertEquals("dedicated", options.getValue().placementTenancy());
        assertEquals("0.05", options.getValue().spotPrice());
    }

    @Test
    void launchConfigurationWithoutSettingsLeavesMonitoringToTheServiceDefault() {
        LaunchConfiguration lc = new LaunchConfiguration();
        lc.setLaunchConfigurationName("my-lc");
        lc.setLaunchConfigurationArn("arn:aws:autoscaling:us-east-1:000000000000:launchConfiguration:my-lc");
        when(autoScaling.createLaunchConfiguration(anyString(), anyString(), any(), any(), any(), any(),
                anyList(), any(), any(), any(), any(), anyList(), any(), any())).thenReturn(lc);
        ObjectNode props = mapper.createObjectNode()
                .put("LaunchConfigurationName", "my-lc").put("ImageId", "ami-1").put("InstanceType", "t3.micro");

        provisioner.provision(resource(LAUNCH_CONFIGURATION, "Lc", null), props, ctx());

        ArgumentCaptor<Boolean> monitoring = ArgumentCaptor.forClass(Boolean.class);
        ArgumentCaptor<LaunchConfigurationOptions> options = ArgumentCaptor.forClass(LaunchConfigurationOptions.class);
        verify(autoScaling).createLaunchConfiguration(eq(REGION), eq("my-lc"), any(), any(), any(), any(),
                anyList(), any(), any(), any(), monitoring.capture(), anyList(), any(), options.capture());
        assertNull(monitoring.getValue());
        assertNull(options.getValue().classicLinkVpcId());
        assertEquals(List.of(), options.getValue().classicLinkVpcSecurityGroups());
        assertNull(options.getValue().ebsOptimized());
        assertNull(options.getValue().spotPrice());
    }

    @Test
    void launchConfigurationSettingChangeReplacesTheConfiguration() {
        ObjectNode before = launchConfigurationSettings();
        before.remove("LaunchConfigurationName");
        ObjectNode after = before.deepCopy().put("SpotPrice", "0.10");

        StackResource resource = launchConfigurationUpdate("old-lc", before, after);

        assertNotEquals("old-lc", resource.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(resource));
        assertEquals("old-lc", provisioner.updateCleanupPhysicalId(resource));
        ArgumentCaptor<LaunchConfigurationOptions> options = ArgumentCaptor.forClass(LaunchConfigurationOptions.class);
        verify(autoScaling).createLaunchConfiguration(eq(REGION), anyString(), any(), any(), any(), any(),
                anyList(), any(), any(), any(), any(), anyList(), any(), options.capture());
        assertEquals("0.10", options.getValue().spotPrice());
    }

    @Test
    void launchConfigurationLegacyMatchComparesTheNewSettings() {
        LaunchConfiguration prior = new LaunchConfiguration();
        prior.setLaunchConfigurationName("my-lc");
        prior.setImageId("ami-1");
        prior.setInstanceType("m5.large");
        prior.setClassicLinkVpcId("vpc-0abc");
        prior.setClassicLinkVpcSecurityGroups(List.of("sg-0abc", "sg-0def"));
        prior.setEbsOptimized(true);
        prior.setKernelId("aki-1");
        prior.setRamDiskId("ari-1");
        prior.setPlacementTenancy("dedicated");
        prior.setSpotPrice("0.05");
        prior.setInstanceMonitoringEnabled(false);
        when(autoScaling.describeLaunchConfigurations(REGION, List.of("my-lc"))).thenReturn(List.of(prior));
        StackResource unchanged = resource(LAUNCH_CONFIGURATION, "Lc", "my-lc");

        provisioner.provision(unchanged, launchConfigurationSettings(), ctx("my-lc"));

        assertEquals("my-lc", unchanged.getPhysicalId());
        verify(autoScaling, never()).createLaunchConfiguration(anyString(), anyString(), any(), any(),
                any(), any(), anyList(), any(), any(), any(), any(), anyList(), any(), any());

        prior.setSpotPrice("0.01");
        StackResource changed = resource(LAUNCH_CONFIGURATION, "Lc", "my-lc");
        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(changed, launchConfigurationSettings(), ctx("my-lc")));
        assertEquals("ValidationError", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("Rename my-lc"));
    }

    private ObjectNode launchConfigurationSettings() {
        ObjectNode props = mapper.createObjectNode()
                .put("LaunchConfigurationName", "my-lc")
                .put("ImageId", "ami-1")
                .put("InstanceType", "m5.large")
                .put("ClassicLinkVPCId", "vpc-0abc")
                .put("EbsOptimized", true)
                .put("InstanceMonitoring", "false")
                .put("KernelId", "aki-1")
                .put("RamDiskId", "ari-1")
                .put("PlacementTenancy", "dedicated")
                .put("SpotPrice", "0.05");
        props.putArray("ClassicLinkVPCSecurityGroups").add("sg-0abc").add("sg-0def");
        return props;
    }

    @Test
    void launchConfigurationPropertyChangeReplacesAndDefersOldDeletion() {
        StackResource resource = launchConfigurationUpdate("old-lc", false);
        String replacement = resource.getPhysicalId();
        assertNotEquals("old-lc", replacement);
        assertTrue(provisioner.hasReplacementUpdate(resource));
        assertEquals("old-lc", provisioner.updateCleanupPhysicalId(resource));
        verify(autoScaling, never()).deleteLaunchConfiguration(REGION, "old-lc");
        provisioner.completeUpdate(resource);
        verify(autoScaling).deleteLaunchConfiguration(REGION, "old-lc");
    }

    @Test
    void launchConfigurationCleanupRetainsInUseFailureAndRetriesAfterRepair() {
        StackResource resource = launchConfigurationUpdate("old-lc", false);
        doThrow(new AwsException("ResourceInUse", "Launch configuration is attached", 400))
                .when(autoScaling).deleteLaunchConfiguration(REGION, "old-lc");
        UpdateCleanupResult failure = provisioner.completeUpdate(resource);
        assertFalse(failure.complete());
        assertEquals("old-lc", failure.previousPhysicalId());
        assertEquals(1, failure.attempts());
        doNothing().when(autoScaling).deleteLaunchConfiguration(REGION, "old-lc");
        assertTrue(provisioner.completeUpdate(resource).complete());
    }

    @Test
    void launchConfigurationDeleteDoesNotHideValidationErrorWhileResourceExists() {
        LaunchConfiguration existing = new LaunchConfiguration();
        when(autoScaling.describeLaunchConfigurations(REGION, List.of("existing"))).thenReturn(List.of(existing));
        doThrow(new AwsException("ValidationError", "Cannot delete an attached launch configuration", 400))
                .when(autoScaling).deleteLaunchConfiguration(REGION, "existing");
        assertThrows(AwsException.class, () -> provisioner.delete(LAUNCH_CONFIGURATION, "existing", REGION));
    }

    @Test
    void launchConfigurationReplacementRollbackRestoresPriorIdentity() {
        StackResource resource = launchConfigurationUpdate("old-lc", false);
        String replacement = resource.getPhysicalId();
        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals("old-lc", resource.getPhysicalId());
        verify(autoScaling).deleteLaunchConfiguration(REGION, replacement);
        verify(autoScaling, never()).deleteLaunchConfiguration(REGION, "old-lc");
    }

    @Test
    void launchConfigurationReplacementRejectsUnchangedExplicitNameBeforeMutation() {
        AwsException failure = assertThrows(AwsException.class, () -> launchConfigurationUpdate("old-lc", true));
        assertEquals("ValidationError", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("Rename old-lc"));
        verify(autoScaling, never()).createLaunchConfiguration(anyString(), anyString(), any(), any(),
                any(), any(), anyList(), any(), any(), any(), any(), anyList(), any(), any());
        verify(autoScaling, never()).deleteLaunchConfiguration(anyString(), anyString());
    }

    private StackResource launchConfigurationUpdate(String oldName, boolean explicit) {
        ObjectNode before = mapper.createObjectNode().put("ImageId", "ami-1").put("InstanceType", "t3.micro");
        if (explicit) {
            before.put("LaunchConfigurationName", oldName);
        }
        return launchConfigurationUpdate(oldName, before, before.deepCopy().put("InstanceType", "t3.small"));
    }

    private StackResource launchConfigurationUpdate(String oldName, ObjectNode before, ObjectNode after) {
        StackResource resource = resource(LAUNCH_CONFIGURATION, "Lc", oldName);
        resource.getAttributes().put(CfnRollback.USES_ATTR_PREFIX + "LaunchConfigurationProperties", before.toString());
        LaunchConfiguration old = new LaunchConfiguration();
        old.setLaunchConfigurationName(oldName);
        when(autoScaling.describeLaunchConfigurations(REGION, List.of(oldName))).thenReturn(List.of(old));
        when(autoScaling.createLaunchConfiguration(anyString(), anyString(), any(), any(), any(), any(),
                anyList(), any(), any(), any(), any(), anyList(), any(), any())).thenAnswer(invocation -> {
                    LaunchConfiguration created = new LaunchConfiguration();
                    created.setLaunchConfigurationName(invocation.getArgument(1));
                    created.setLaunchConfigurationArn("arn:aws:autoscaling:us-east-1:000000000000:launchConfiguration:new");
                    return created;
                });
        ProvisionContext original = ctx(oldName);
        ProvisionContext update = new ProvisionContext(original.engine(), REGION, "000000000000",
                "my-stack", oldName, event -> {}, before);
        provisioner.provision(resource, after, update);
        return resource;
    }

    @Test
    void launchConfigurationReusesUnchangedInstanceTemplateWithoutExtraSnapshot() {
        ObjectNode props = instanceProperties();
        StackResource resource = provisionExistingInstance(props, props.deepCopy(), null, false);
        assertEquals("my-lc", resource.getPhysicalId());
        assertEquals(props.toString(), resource.getAttributes().get(
                CfnRollback.USES_ATTR_PREFIX + "LaunchConfigurationProperties"));
    }

    @Test
    void launchConfigurationRejectsChangedInstanceBeforeMutation() {
        ObjectNode previous = instanceProperties();
        provisionExistingInstance(previous.deepCopy().put("InstanceId", "i-changed"), previous, null, true);
    }

    @Test
    void launchConfigurationRejectsOtherChangedInputsBeforeMutation() {
        ObjectNode previous = instanceProperties();
        provisionExistingInstance(previous.deepCopy().put("InstanceType", "t3.small"), previous, null, true);
    }

    @Test
    void launchConfigurationRejectsAddedCreateOnlyInputBeforeMutation() {
        ObjectNode previous = instanceProperties();
        ObjectNode current = previous.deepCopy().put("UserData", "IyEvYmluL3NoCmVjaG8gcmVhZHkK");
        provisionExistingInstance(current, previous, null, true);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void launchConfigurationUsesEngineDecisionForReferenceValues(boolean replacement) {
        ObjectNode previous = instanceProperties();
        previous.putObject("InstanceId").put("Ref", "SourceInstance");
        previous.putObject("InstanceType").put("Ref", "InstanceType");
        PropertyChanges changes = new PropertyChanges(Map.of(), replacement);
        provisionExistingInstance(instanceProperties(), previous, changes, replacement);
    }

    @Test
    void launchConfigurationRejectsRemovalOfTheInstanceSource() {
        ObjectNode previous = instanceProperties().put("ImageId", "ami-original");
        ObjectNode current = previous.deepCopy();
        current.remove("InstanceId");
        provisionExistingInstance(current, previous, null, true);
    }

    private ObjectNode instanceProperties() {
        return mapper.createObjectNode().put("LaunchConfigurationName", "my-lc")
                .put("InstanceId", "i-original").put("InstanceType", "t3.micro");
    }

    private StackResource provisionExistingInstance(ObjectNode current, JsonNode previous,
                                                    PropertyChanges changes, boolean rejected) {
        LaunchConfiguration lc = new LaunchConfiguration();
        lc.setLaunchConfigurationName("my-lc");
        lc.setImageId("ami-original");
        lc.setInstanceType("t3.micro");
        when(autoScaling.describeLaunchConfigurations(REGION, List.of("my-lc"))).thenReturn(List.of(lc));
        StackResource resource = resource(LAUNCH_CONFIGURATION, "Lc", "my-lc");
        ProvisionContext original = ctx("my-lc");
        ProvisionContext context = new ProvisionContext(original.engine(), REGION, "000000000000",
                "my-stack", "my-lc", event -> {}, previous, changes);
        if (rejected) {
            AwsException failure = assertThrows(AwsException.class,
                    () -> provisioner.provision(resource, current, context));
            assertEquals("ValidationError", failure.getErrorCode());
            assertTrue(failure.getMessage().contains("Rename my-lc"));
            assertTrue(resource.getAttributes().isEmpty());
        } else {
            provisioner.provision(resource, current, context);
        }
        verify(autoScaling, never()).createLaunchConfiguration(anyString(), anyString(), any(), any(),
                any(), any(), anyList(), any(), any(), any(), any(), anyList(), any(), any());
        verify(autoScaling, never()).deleteLaunchConfiguration(anyString(), anyString());
        return resource;
    }

    @Test
    void launchConfigurationUpdateLeavesTheExistingOneAlone() {
        // An unchanged legacy configuration keeps its physical identity.
        LaunchConfiguration lc = new LaunchConfiguration();
        lc.setLaunchConfigurationName("my-lc");
        lc.setImageId("ami-2");
        lc.setLaunchConfigurationArn("arn:aws:autoscaling:us-east-1:000000000000:launchConfiguration:my-lc");
        when(autoScaling.describeLaunchConfigurations(REGION, List.of("my-lc"))).thenReturn(List.of(lc));
        StackResource r = resource(LAUNCH_CONFIGURATION, "Lc", "my-lc");
        ObjectNode props = mapper.createObjectNode()
                .put("LaunchConfigurationName", "my-lc")
                .put("ImageId", "ami-2");

        provisioner.provision(r, props, ctx("my-lc"));

        verify(autoScaling, never()).createLaunchConfiguration(anyString(), anyString(), any(), any(),
                any(), any(), anyList(), any(), any(), any(), any(), anyList(), any(), any());
        assertEquals("my-lc", r.getPhysicalId());
    }

    @Test
    void deleteRoutesEachTypeToItsOwnCall() {
        provisioner.delete(LAUNCH_CONFIGURATION, "my-lc", REGION);
        verify(autoScaling).deleteLaunchConfiguration(REGION, "my-lc");

        provisioner.delete(GROUP, "my-asg", REGION);
        verify(autoScaling).deleteAutoScalingGroup(REGION, "my-asg", true);
    }

    @Test
    void anUnsupportedTypeIsRejectedRatherThanSilentlyIgnored() {
        StackResource r = resource("AWS::AutoScaling::ScalingPolicy", "Policy", null);
        ProvisionContext ctx = ctx();
        ObjectNode props = mapper.createObjectNode();

        assertThrows(IllegalStateException.class, () -> provisioner.provision(r, props, ctx));
        assertThrows(IllegalStateException.class,
                () -> provisioner.delete("AWS::AutoScaling::ScalingPolicy", "p", REGION));
        verify(autoScaling, never()).deleteAutoScalingGroup(anyString(), anyString(), anyBoolean());
    }

    @Test
    void rollbackUpdateRestoresSnapshotWhenPresent() {
        AutoScalingGroup existing = group("my-asg");
        existing.setLaunchTemplateId("lt-123");
        existing.setLaunchTemplateVersion("1");
        existing.setMinSize(1);
        existing.setMaxSize(5);
        existing.setDesiredCapacity(2);
        existing.setAvailabilityZones(List.of("us-east-1a"));

        when(autoScaling.describeAutoScalingGroups(eq(REGION), eq(List.of("my-asg"))))
                .thenReturn(List.of(existing));

        StackResource r = resource(GROUP, "Asg", "my-asg");

        ObjectNode props = mapper.createObjectNode();
        props.put("AutoScalingGroupName", "my-asg");
        ObjectNode lt = props.putObject("LaunchTemplate");
        lt.put("LaunchTemplateId", "lt-123");
        lt.put("Version", "2");
        props.put("MinSize", 3);
        props.put("MaxSize", 8);
        props.put("DesiredCapacity", 4);
        props.putArray("AvailabilityZones").add("us-east-1a");

        provisioner.provision(r, props, ctx("my-asg"));

        String snapshot = r.getAttributes().get(CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR);
        assertTrue(snapshot != null && !snapshot.isBlank());

        clearInvocations(autoScaling);

        boolean rolledBack = provisioner.rollbackUpdate(r);
        assertTrue(rolledBack);

        ArgumentCaptor<Integer> minSizeCaptor = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<Integer> maxSizeCaptor = ArgumentCaptor.forClass(Integer.class);
        ArgumentCaptor<String> versionCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<AsgOptionalFields> optionalFieldsCaptor = ArgumentCaptor.forClass(AsgOptionalFields.class);

        verify(autoScaling).updateAutoScalingGroup(
                eq(REGION),
                eq("my-asg"),
                isNull(),
                eq("lt-123"),
                isNull(),
                versionCaptor.capture(),
                isNull(),
                minSizeCaptor.capture(),
                maxSizeCaptor.capture(),
                anyInt(),
                anyInt(),
                any(),
                any(),
                any(),
                anyInt(),
                any(),
                optionalFieldsCaptor.capture()
        );

        assertEquals("1", versionCaptor.getValue());
        assertEquals(1, minSizeCaptor.getValue());
        assertEquals(5, maxSizeCaptor.getValue());

        AsgOptionalFields optionalFields = optionalFieldsCaptor.getValue();
        assertEquals("units", optionalFields.desiredCapacityType());
        assertEquals(Boolean.FALSE, optionalFields.capacityRebalance());
        assertEquals(0, optionalFields.maxInstanceLifetime());
        assertEquals(AsgOptionalFields.DEFAULT_INSTANCE_WARMUP_REMOVAL_SENTINEL,
                optionalFields.defaultInstanceWarmup());
        // The group had no maintenance policy before the update, so rollback clears whatever the
        // update set, and restores the empty set of enabled metrics.
        assertEquals(InstanceMaintenancePolicy.REMOVAL_SENTINEL,
                optionalFields.instanceMaintenancePolicy().getMinHealthyPercentage());
        assertEquals(InstanceMaintenancePolicy.REMOVAL_SENTINEL,
                optionalFields.instanceMaintenancePolicy().getMaxHealthyPercentage());
        verify(autoScaling).disableMetricsCollection(REGION, "my-asg", List.of());

        // Subsequent rollback should return false since snapshot is spent
        assertFalse(provisioner.rollbackUpdate(r));
    }

    @Test
    void aRollbackLeavesTheSettingsUnsetThatTheGroupDidNotHave() {
        AutoScalingGroup stored = group("my-asg");
        when(autoScaling.describeAutoScalingGroups(eq(REGION), eq(List.of("my-asg")))).thenReturn(List.of(stored));
        StackResource r = resource(GROUP, "Asg", "my-asg");
        provisioner.provision(r, mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("MinSize", 1)
                .put("DesiredCapacityType", "vcpu")
                .put("CapacityRebalance", true)
                .put("MaxInstanceLifetime", 86400), ctx("my-asg"));
        stored.setDesiredCapacityType("vcpu");
        stored.setCapacityRebalance(true);
        stored.setMaxInstanceLifetime(86400);

        assertTrue(provisioner.rollbackUpdate(r));

        assertNull(stored.getDesiredCapacityType());
        assertNull(stored.getCapacityRebalance());
        assertNull(stored.getMaxInstanceLifetime());
        verify(autoScaling).saveAutoScalingGroupIfPresent(stored);
    }

    @Test
    void aRollbackPutsBackSizesThatNoUpdateMaySet() {
        AutoScalingGroup stored = group("my-asg");
        stored.setMinSize(3);
        stored.setMaxSize(1);
        stored.setDesiredCapacity(2);
        when(autoScaling.describeAutoScalingGroups(eq(REGION), eq(List.of("my-asg")))).thenReturn(List.of(stored));
        StackResource r = resource(GROUP, "Asg", "my-asg");
        provisioner.provision(r, mapper.createObjectNode().put("AutoScalingGroupName", "my-asg")
                .put("MinSize", 1).put("MaxSize", 4), ctx("my-asg"));
        clearInvocations(autoScaling);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(autoScaling).restoreSizes(REGION, "my-asg", 3, 1, 2);
        verify(autoScaling).updateAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                isNull(), isNull(), isNull(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void aRollbackThatFailsSaysWhyAndCanBeTriedAgain() {
        when(autoScaling.describeAutoScalingGroups(eq(REGION), eq(List.of("my-asg"))))
                .thenReturn(List.of(group("my-asg")));
        StackResource r = resource(GROUP, "Asg", "my-asg");
        provisioner.provision(r, mapper.createObjectNode().put("AutoScalingGroupName", "my-asg").put("MinSize", 3),
                ctx("my-asg"));
        doThrow(new AwsException("InternalFailure", "Not now", 500)).doNothing().when(autoScaling)
                .disableMetricsCollection(REGION, "my-asg", List.of());

        assertEquals("Not now", assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r)).getMessage());

        assertTrue(provisioner.rollbackUpdate(r));
        assertFalse(provisioner.rollbackUpdate(r));
    }

    @Test
    void rollbackUpdateClearsMembersTheGroupDidNotHaveBeforeTheUpdate() {
        // UpdateAutoScalingGroup has no clearing value for these three, so passing the snapshot's
        // null through it would leave what the failed update added.
        AutoScalingGroup existing = group("my-asg");
        existing.setMinSize(1);
        existing.setMaxSize(5);
        when(autoScaling.describeAutoScalingGroups(eq(REGION), eq(List.of("my-asg"))))
                .thenReturn(List.of(existing));
        StackResource r = resource(GROUP, "Asg", "my-asg");
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("ServiceLinkedRoleARN", "role-arn");
        props.putObject("AvailabilityZoneDistribution").put("CapacityDistributionStrategy", "balanced-only");
        props.putObject("CapacityReservationSpecification").put("CapacityReservationPreference", "none");
        provisioner.provision(r, props, ctx("my-asg"));
        existing.setServiceLinkedRoleArn("role-arn");
        existing.setAvailabilityZoneDistribution(new AvailabilityZoneDistribution("balanced-only"));
        CapacityReservationSpecification reservation = new CapacityReservationSpecification();
        reservation.setCapacityReservationPreference("none");
        existing.setCapacityReservationSpecification(reservation);

        assertTrue(provisioner.rollbackUpdate(r));

        assertNull(existing.getServiceLinkedRoleArn());
        assertNull(existing.getAvailabilityZoneDistribution());
        assertNull(existing.getCapacityReservationSpecification());
        verify(autoScaling).saveAutoScalingGroupIfPresent(existing);
    }

    @Test
    void groupCreatePassesBlankRoleAndWeightToTheServiceForValidation() {
        // The service rejects an empty ServiceLinkedRoleARN or WeightedCapacity. Turning either
        // into null here would read as "not set" and let the stack through.
        when(autoScaling.createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any()))
                .thenReturn(group("my-asg"));
        StackResource r = resource(GROUP, "Asg", null);
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("ServiceLinkedRoleARN", "");
        ObjectNode launchTemplate = props.putObject("MixedInstancesPolicy").putObject("LaunchTemplate");
        launchTemplate.putObject("LaunchTemplateSpecification").put("LaunchTemplateId", "lt-123");
        launchTemplate.putArray("Overrides").addObject()
                .put("InstanceType", "t3.micro")
                .put("WeightedCapacity", "");

        provisioner.provision(r, props, ctx());

        ArgumentCaptor<MixedInstancesPolicy> policyCaptor = ArgumentCaptor.forClass(MixedInstancesPolicy.class);
        ArgumentCaptor<AsgOptionalFields> captor = ArgumentCaptor.forClass(AsgOptionalFields.class);
        verify(autoScaling).createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                policyCaptor.capture(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(),
                anyList(), any(), anyInt(), anyList(), anyMap(), anyMap(), captor.capture());
        assertEquals("", captor.getValue().serviceLinkedRoleArn());
        assertEquals("", policyCaptor.getValue().getLaunchTemplate().getOverrides().getFirst().getWeightedCapacity());
    }

    private void stubGroupCreate() {
        when(autoScaling.createAutoScalingGroup(eq(REGION), eq("my-asg"), any(), any(), any(), any(), any(),
                any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any()))
                .thenReturn(group("my-asg"));
    }

    private static ObjectNode addHook(ObjectNode props, String name, String transition) {
        ArrayNode hooks = props.has("LifecycleHookSpecificationList")
                ? (ArrayNode) props.get("LifecycleHookSpecificationList")
                : props.putArray("LifecycleHookSpecificationList");
        return hooks.addObject().put("LifecycleHookName", name).put("LifecycleTransition", transition);
    }

    private static void addTrafficSource(ObjectNode props, String identifier) {
        ArrayNode sources = props.has("TrafficSources")
                ? (ArrayNode) props.get("TrafficSources") : props.putArray("TrafficSources");
        sources.addObject().put("Identifier", identifier).put("Type", "elbv2");
    }

    @Test
    void groupCreatePassesTheInstanceIdToTheService() {
        stubGroupCreate();
        ObjectNode props = mapper.createObjectNode()
                .put("AutoScalingGroupName", "my-asg")
                .put("InstanceId", "i-123");

        provisioner.provision(resource(GROUP, "Asg", null), props, ctx());

        verify(autoScaling).createAutoScalingGroup(eq(REGION), eq("my-asg"), isNull(), eq("i-123"), any(), any(),
                any(), any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(), anyList(),
                any(), anyInt(), anyList(), anyMap(), anyMap(), any());
        verify(autoScaling, never()).attachTrafficSources(anyString(), anyString(), anyList());
        verify(autoScaling, never()).putLifecycleHook(anyString(), anyString(), anyString(), anyString(), any(),
                any(), any(), any(), any());
    }

    @Test
    void groupCreateAttachesTrafficSourcesAndPutsLifecycleHooks() {
        stubGroupCreate();
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        addTrafficSource(props, "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/web/1");
        addHook(props, "drain", "autoscaling:EC2_INSTANCE_TERMINATING")
                .put("HeartbeatTimeout", 120)
                .put("DefaultResult", "CONTINUE")
                .put("NotificationMetadata", "meta")
                .put("NotificationTargetARN", "arn:aws:sqs:us-east-1:000000000000:hooks")
                .put("RoleARN", "arn:aws:iam::000000000000:role/hooks");
        addHook(props, "warm", "autoscaling:EC2_INSTANCE_LAUNCHING");

        provisioner.provision(resource(GROUP, "Asg", null), props, ctx());

        verify(autoScaling).attachTrafficSources(REGION, "my-asg", List.of(new TrafficSourceIdentifier(
                "arn:aws:elasticloadbalancing:us-east-1:000000000000:targetgroup/web/1", "elbv2")));
        verify(autoScaling).putLifecycleHook(REGION, "my-asg", "drain", "autoscaling:EC2_INSTANCE_TERMINATING",
                "arn:aws:sqs:us-east-1:000000000000:hooks", "arn:aws:iam::000000000000:role/hooks", "meta", 120,
                "CONTINUE");
        verify(autoScaling).putLifecycleHook(REGION, "my-asg", "warm", "autoscaling:EC2_INSTANCE_LAUNCHING",
                null, null, null, null, null);
    }

    @Test
    void groupCreateRejectsATrafficSourceWithoutIdentifierOrTypeBeforeCreating() {
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        props.putArray("TrafficSources").addObject().put("Identifier", "tg-a");
        StackResource r = resource(GROUP, "Asg", null);
        ProvisionContext context = ctx();

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props, context));

        assertEquals("ValidationError", error.getErrorCode());
        verify(autoScaling, never()).createAutoScalingGroup(anyString(), anyString(), any(), any(), any(), any(),
                any(), any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(),
                anyList(), any(), anyInt(), anyList(), anyMap(), anyMap(), any());
    }

    @Test
    void groupCreateRejectsALifecycleHookWithoutNameOrTransitionBeforeCreating() {
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        props.putArray("LifecycleHookSpecificationList").addObject().put("LifecycleHookName", "drain");
        StackResource r = resource(GROUP, "Asg", null);
        ProvisionContext context = ctx();

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props, context));

        assertEquals("ValidationError", error.getErrorCode());
        verify(autoScaling, never()).createAutoScalingGroup(anyString(), anyString(), any(), any(), any(), any(),
                any(), any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(),
                anyList(), any(), anyInt(), anyList(), anyMap(), anyMap(), any());
    }

    @Test
    void groupCreateDeletesTheGroupWhenALifecycleHookIsRefused() {
        // A failed create leaves the stack no physical id, so nothing else could delete the group.
        stubGroupCreate();
        doThrow(new AwsException("ValidationError", "Unable to publish the test notification", 400))
                .when(autoScaling).putLifecycleHook(anyString(), anyString(), anyString(), anyString(), any(),
                        any(), any(), any(), any());
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        addHook(props, "drain", "autoscaling:EC2_INSTANCE_TERMINATING");
        StackResource r = resource(GROUP, "Asg", null);
        ProvisionContext context = ctx();

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props, context));

        assertEquals("ValidationError", error.getErrorCode());
        verify(autoScaling).deleteAutoScalingGroup(REGION, "my-asg", true);
    }

    @Test
    void groupUpdateDetachesDroppedTrafficSourcesAndResetsDroppedHookSettings() throws Exception {
        AutoScalingGroup existing = group("my-asg");
        when(autoScaling.describeAutoScalingGroups(REGION, List.of("my-asg"))).thenReturn(List.of(existing));
        String before = """
                {"AutoScalingGroupName": "my-asg",
                 "TrafficSources": [{"Identifier": "tg-a", "Type": "elbv2"}, {"Identifier": "tg-b", "Type": "elbv2"}],
                 "LifecycleHookSpecificationList": [
                   {"LifecycleHookName": "keep", "LifecycleTransition": "autoscaling:EC2_INSTANCE_LAUNCHING",
                    "HeartbeatTimeout": 120, "DefaultResult": "CONTINUE"},
                   {"LifecycleHookName": "gone", "LifecycleTransition": "autoscaling:EC2_INSTANCE_TERMINATING"}]}
                """;
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        addTrafficSource(props, "tg-a");
        addHook(props, "keep", "autoscaling:EC2_INSTANCE_LAUNCHING");

        provisioner.provision(resource(GROUP, "Asg", "my-asg"), props,
                ProvisionContexts.update(REGION, "000000000000", "my-stack", "my-asg", before));

        verify(autoScaling).detachTrafficSources(REGION, "my-asg",
                List.of(new TrafficSourceIdentifier("tg-b", "elbv2")));
        verify(autoScaling).attachTrafficSources(REGION, "my-asg",
                List.of(new TrafficSourceIdentifier("tg-a", "elbv2")));
        verify(autoScaling).deleteLifecycleHook(REGION, "my-asg", "gone");
        verify(autoScaling).putLifecycleHook(REGION, "my-asg", "keep", "autoscaling:EC2_INSTANCE_LAUNCHING",
                null, null, null, 3600, "ABANDON");
    }

    @Test
    void groupUpdateAddsAHookWithoutInventingSettingsOrRemovingAnything() throws Exception {
        AutoScalingGroup existing = group("my-asg");
        when(autoScaling.describeAutoScalingGroups(REGION, List.of("my-asg"))).thenReturn(List.of(existing));
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        addHook(props, "drain", "autoscaling:EC2_INSTANCE_TERMINATING");

        provisioner.provision(resource(GROUP, "Asg", "my-asg"), props,
                ProvisionContexts.update(REGION, "000000000000", "my-stack", "my-asg",
                        "{\"AutoScalingGroupName\": \"my-asg\"}"));

        verify(autoScaling).putLifecycleHook(REGION, "my-asg", "drain", "autoscaling:EC2_INSTANCE_TERMINATING",
                null, null, null, null, null);
        verify(autoScaling, never()).deleteLifecycleHook(anyString(), anyString(), anyString());
        verify(autoScaling, never()).detachTrafficSources(anyString(), anyString(), anyList());
    }

    @Test
    void rollbackUpdateRestoresTrafficSourcesAndLifecycleHooks() throws Exception {
        AutoScalingGroup existing = group("my-asg");
        existing.setTrafficSourceTypeByIdentifier(new ConcurrentHashMap<>(Map.of("tg-a", "elbv2")));
        when(autoScaling.describeAutoScalingGroups(REGION, List.of("my-asg"))).thenReturn(List.of(existing));
        LifecycleHook stored = new LifecycleHook();
        stored.setLifecycleHookName("keep");
        stored.setLifecycleTransition("autoscaling:EC2_INSTANCE_LAUNCHING");
        stored.setHeartbeatTimeout(600);
        stored.setDefaultResult("CONTINUE");
        when(autoScaling.describeLifecycleHooks(REGION, "my-asg", List.of("keep", "added")))
                .thenReturn(List.of(stored));
        String before = """
                {"AutoScalingGroupName": "my-asg",
                 "TrafficSources": [{"Identifier": "tg-a", "Type": "elbv2"}],
                 "LifecycleHookSpecificationList": [
                   {"LifecycleHookName": "keep", "LifecycleTransition": "autoscaling:EC2_INSTANCE_LAUNCHING",
                    "HeartbeatTimeout": 600, "DefaultResult": "CONTINUE"}]}
                """;
        ObjectNode props = mapper.createObjectNode().put("AutoScalingGroupName", "my-asg");
        addTrafficSource(props, "tg-a");
        addTrafficSource(props, "tg-c");
        addHook(props, "keep", "autoscaling:EC2_INSTANCE_LAUNCHING");
        addHook(props, "added", "autoscaling:EC2_INSTANCE_TERMINATING");
        StackResource r = resource(GROUP, "Asg", "my-asg");
        provisioner.provision(r, props, ProvisionContexts.update(REGION, "000000000000", "my-stack", "my-asg", before));
        existing.setTrafficSourceTypeByIdentifier(new ConcurrentHashMap<>(Map.of("tg-a", "elbv2", "tg-c", "elbv2")));
        clearInvocations(autoScaling);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(autoScaling).detachTrafficSources(REGION, "my-asg",
                List.of(new TrafficSourceIdentifier("tg-c", "elbv2")));
        verify(autoScaling).attachTrafficSources(REGION, "my-asg",
                List.of(new TrafficSourceIdentifier("tg-a", "elbv2")));
        verify(autoScaling).deleteLifecycleHook(REGION, "my-asg", "added");
        verify(autoScaling).putLifecycleHook(REGION, "my-asg", "keep", "autoscaling:EC2_INSTANCE_LAUNCHING",
                "", null, null, 600, "CONTINUE");
        verify(autoScaling, never()).deleteLifecycleHook(REGION, "my-asg", "keep");
    }

    private ObjectNode groupProps(String healthCheckType) {
        return mapper.createObjectNode().put("AutoScalingGroupName", "my-asg").put("HealthCheckType", healthCheckType);
    }

    private static void notify(ObjectNode props, String topicArn, String... types) {
        ArrayNode entries = props.has("NotificationConfigurations")
                ? (ArrayNode) props.get("NotificationConfigurations") : props.putArray("NotificationConfigurations");
        ArrayNode declared = entries.addObject().put("TopicARN", topicArn).putArray("NotificationTypes");
        for (String type : types) {
            declared.add(type);
        }
    }

    private static NotificationConfiguration sends(String topicArn, String type) {
        NotificationConfiguration configuration = new NotificationConfiguration();
        configuration.setAutoScalingGroupName("my-asg");
        configuration.setTopicArn(topicArn);
        configuration.setNotificationType(type);
        return configuration;
    }

    /** The update from {@code before} to {@code after} of the group the service holds. */
    private StackResource updateGroup(ObjectNode before, ObjectNode after) throws Exception {
        when(autoScaling.describeAutoScalingGroups(REGION, List.of("my-asg"))).thenReturn(List.of(group("my-asg")));
        StackResource r = resource(GROUP, "Asg", "my-asg");
        provisioner.provision(r, after,
                ProvisionContexts.update(REGION, "000000000000", "my-stack", "my-asg", before.toString()));
        return r;
    }

    // Catches: NotificationConfigurations that the template sets and the group never sends, or topics put without
    // the event types the template gives them.
    @Test
    void groupCreatePutsEachNotificationTopicWithItsEventTypes() {
        stubGroupCreate();
        ObjectNode props = groupProps("EC2");
        notify(props, TOPIC_A, LAUNCH, TERMINATE, LAUNCH);
        notify(props, TOPIC_B, LAUNCH);

        provisioner.provision(resource(GROUP, "Asg", null), props, ctx());

        verify(autoScaling).putNotificationConfiguration(REGION, "my-asg", TOPIC_A, List.of(LAUNCH, TERMINATE));
        verify(autoScaling).putNotificationConfiguration(REGION, "my-asg", TOPIC_B, List.of(LAUNCH));
        verify(autoScaling, never()).deleteNotificationConfiguration(anyString(), anyString(), anyString());
    }

    // Catches: a group without NotificationConfigurations that is made to send somewhere.
    @Test
    void groupCreateWithoutNotificationConfigurationsPutsNone() {
        stubGroupCreate();

        provisioner.provision(resource(GROUP, "Asg", null), groupProps("EC2"), ctx());

        verify(autoScaling, never()).putNotificationConfiguration(anyString(), anyString(), anyString(), anyList());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "[{\"NotificationTypes\": [\"autoscaling:EC2_INSTANCE_LAUNCH\"]}]",
            "[{\"TopicARN\": \"arn:aws:sns:us-east-1:000000000000:topic-a\"}]",
            "[{\"TopicARN\": \"arn:aws:sns:us-east-1:000000000000:topic-a\", \"NotificationTypes\": []}]"})
    void groupCreateRejectsANotificationEntryWithoutTopicOrEventTypesBeforeCreating(String entries) {
        ObjectNode props = groupProps("EC2");
        props.set("NotificationConfigurations", mapper.readTree(entries));
        StackResource r = resource(GROUP, "Asg", null);
        ProvisionContext context = ctx();

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props, context));

        assertEquals("ValidationError", error.getErrorCode());
        verify(autoScaling, never()).createAutoScalingGroup(anyString(), anyString(), any(), any(), any(), any(),
                any(), any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(),
                anyList(), any(), anyInt(), anyList(), anyMap(), anyMap(), any());
    }

    // Catches: a group left behind, with no physical id for the stack to delete it by, when a topic is refused.
    @Test
    void groupCreateDeletesTheGroupWhenANotificationConfigurationIsRefused() {
        stubGroupCreate();
        doThrow(new AwsException("LimitExceeded", "You have already reached a limit", 400))
                .when(autoScaling).putNotificationConfiguration(anyString(), anyString(), anyString(), anyList());
        ObjectNode props = groupProps("EC2");
        notify(props, TOPIC_A, LAUNCH);
        StackResource r = resource(GROUP, "Asg", null);
        ProvisionContext context = ctx();

        AwsException error = assertThrows(AwsException.class, () -> provisioner.provision(r, props, context));

        assertEquals("LimitExceeded", error.getErrorCode());
        verify(autoScaling).deleteAutoScalingGroup(REGION, "my-asg", true);
    }

    // Catches: an update that changes the NotificationConfigurations and leaves the group sending as it did, or
    // that rewrites a topic whose event types did not change.
    @Test
    void groupUpdatePutsChangedAndAddedTopicsAndStopsDroppedOnes() throws Exception {
        when(autoScaling.notificationsOf(REGION, "my-asg")).thenReturn(List.of(
                sends(TOPIC_A, LAUNCH), sends(TOPIC_A, TERMINATE), sends(TOPIC_B, LAUNCH)));
        ObjectNode before = groupProps("EC2");
        notify(before, TOPIC_A, LAUNCH, TERMINATE);
        notify(before, TOPIC_B, LAUNCH);
        ObjectNode after = groupProps("EC2");
        notify(after, TOPIC_A, LAUNCH);
        notify(after, TOPIC_C, TERMINATE);

        updateGroup(before, after);

        verify(autoScaling).putNotificationConfiguration(REGION, "my-asg", TOPIC_A, List.of(LAUNCH));
        verify(autoScaling).putNotificationConfiguration(REGION, "my-asg", TOPIC_C, List.of(TERMINATE));
        verify(autoScaling).deleteNotificationConfiguration(REGION, "my-asg", TOPIC_B);
        verify(autoScaling, never()).deleteNotificationConfiguration(REGION, "my-asg", TOPIC_A);
    }

    // Catches: a topic put again, over what was changed outside the stack, though its event types are as they were.
    @Test
    void groupUpdateLeavesATopicWhoseEventTypesAreAsTheyWere() throws Exception {
        ObjectNode before = groupProps("EC2");
        notify(before, TOPIC_A, LAUNCH);
        notify(before, TOPIC_B, LAUNCH);
        ObjectNode after = groupProps("EC2");
        notify(after, TOPIC_A, LAUNCH);
        notify(after, TOPIC_B, LAUNCH, TERMINATE);

        updateGroup(before, after);

        verify(autoScaling).putNotificationConfiguration(REGION, "my-asg", TOPIC_B, List.of(LAUNCH, TERMINATE));
        verify(autoScaling, never()).putNotificationConfiguration(eq(REGION), eq("my-asg"), eq(TOPIC_A), anyList());
        verify(autoScaling, never()).deleteNotificationConfiguration(anyString(), anyString(), anyString());
    }

    // Catches: an update of something else that sends the topics again, over what was changed outside the stack.
    @Test
    void groupUpdateThatLeavesTheNotificationConfigurationsAsTheyAreDoesNotTouchThem() throws Exception {
        ObjectNode before = groupProps("EC2");
        notify(before, TOPIC_A, LAUNCH);
        ObjectNode after = groupProps("ELB");
        notify(after, TOPIC_A, LAUNCH);

        updateGroup(before, after);

        verify(autoScaling).updateAutoScalingGroup(anyString(), anyString(), any(), any(), any(), any(), any(),
                any(), any(), any(), any(), anyList(), anyList(), eq("ELB"), any(), anyList(), any());
        verify(autoScaling, never()).putNotificationConfiguration(anyString(), anyString(), anyString(), anyList());
        verify(autoScaling, never()).deleteNotificationConfiguration(anyString(), anyString(), anyString());
    }

    // Catches: an update that fails for a dropped topic whose configuration was deleted outside the stack.
    @Test
    void groupUpdatePassesOverADroppedTopicTheGroupNoLongerSendsTo() throws Exception {
        when(autoScaling.notificationsOf(REGION, "my-asg")).thenReturn(List.of(sends(TOPIC_B, LAUNCH)));
        ObjectNode before = groupProps("EC2");
        notify(before, TOPIC_A, LAUNCH);
        notify(before, TOPIC_B, LAUNCH);

        updateGroup(before, groupProps("EC2"));

        verify(autoScaling).deleteNotificationConfiguration(REGION, "my-asg", TOPIC_B);
        verify(autoScaling, never()).deleteNotificationConfiguration(REGION, "my-asg", TOPIC_A);
    }

    // Catches: a template that drops the property and leaves the group sending to every topic it named.
    @Test
    void groupUpdateThatDropsNotificationConfigurationsStopsSendingToEachTopic() throws Exception {
        when(autoScaling.notificationsOf(REGION, "my-asg")).thenReturn(List.of(
                sends(TOPIC_A, LAUNCH), sends(TOPIC_B, TERMINATE)));
        ObjectNode before = groupProps("EC2");
        notify(before, TOPIC_A, LAUNCH);
        notify(before, TOPIC_B, TERMINATE);

        updateGroup(before, groupProps("EC2"));

        verify(autoScaling).deleteNotificationConfiguration(REGION, "my-asg", TOPIC_A);
        verify(autoScaling).deleteNotificationConfiguration(REGION, "my-asg", TOPIC_B);
        verify(autoScaling, never()).putNotificationConfiguration(anyString(), anyString(), anyString(), anyList());
    }

    // Catches: a rollback that leaves the topics the failed update changed, instead of what the group sent before, or
    // that asks for each topic again, which fails for one that is gone or was never added.
    @Test
    void rollbackUpdatePutsBackWhatTheGroupSentBeforeTheUpdate() throws Exception {
        when(autoScaling.notificationsOf(REGION, "my-asg")).thenReturn(List.of(
                sends(TOPIC_A, LAUNCH), sends(TOPIC_A, TERMINATE), sends(TOPIC_B, LAUNCH)));
        ObjectNode before = groupProps("EC2");
        notify(before, TOPIC_A, LAUNCH, TERMINATE);
        notify(before, TOPIC_B, LAUNCH);
        ObjectNode after = groupProps("EC2");
        notify(after, TOPIC_A, LAUNCH);
        notify(after, TOPIC_C, TERMINATE);
        StackResource r = updateGroup(before, after);
        clearInvocations(autoScaling);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(autoScaling).putBackNotificationConfigurations(REGION, "my-asg",
                Map.of(TOPIC_A, List.of(LAUNCH, TERMINATE), TOPIC_B, List.of(LAUNCH), TOPIC_C, List.of()));
        verify(autoScaling, never()).putNotificationConfiguration(anyString(), anyString(), anyString(), anyList());
        verify(autoScaling, never()).deleteNotificationConfiguration(anyString(), anyString(), anyString());
    }

    // Catches: a rollback of an update that did not touch the notifications, which writes them from the snapshot.
    @Test
    void rollbackUpdateLeavesNotificationConfigurationsTheUpdateDidNotChange() throws Exception {
        ObjectNode before = groupProps("EC2");
        notify(before, TOPIC_A, LAUNCH);
        ObjectNode after = groupProps("ELB");
        notify(after, TOPIC_A, LAUNCH);
        StackResource r = updateGroup(before, after);
        clearInvocations(autoScaling);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(autoScaling, never()).putBackNotificationConfigurations(anyString(), anyString(), anyMap());
    }

    // Catches: a rollback that puts the size, the metrics or the tags back too, which others may have changed since.
    @Test
    void rollbackUpdateWritesOnlyWhatTheUpdateWrote() throws Exception {
        when(autoScaling.notificationsOf(REGION, "my-asg")).thenReturn(List.of(sends(TOPIC_A, LAUNCH)));
        ObjectNode before = groupProps("EC2");
        notify(before, TOPIC_A, LAUNCH);
        ObjectNode after = groupProps("EC2");
        notify(after, TOPIC_A, TERMINATE);
        StackResource r = updateGroup(before, after);
        clearInvocations(autoScaling);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(autoScaling).putBackNotificationConfigurations(REGION, "my-asg", Map.of(TOPIC_A, List.of(LAUNCH)));
        assertEquals(Set.of("putBackNotificationConfigurations"), mockingDetails(autoScaling).getInvocations().stream()
                .map(invocation -> invocation.getMethod().getName())
                .filter(name -> !name.startsWith("describe") && !name.equals("notificationsOf"))
                .collect(Collectors.toSet()));
    }

    private static String policyDenying(String action) {
        return """
                {"Statement": [{"Effect": "Allow", "Action": "*", "Resource": "*"},
                 {"Effect": "Deny", "Action": ["%s"], "Resource": "*"}]}""".formatted(action);
    }

    /** The create (no {@code physicalId}) or update of the group as the caller's access lets it. */
    private StackResource dispatchGroup(CfnResourceAccess caller, String physicalId, ObjectNode before,
                                        ObjectNode after) {
        stubGroupCreate();
        when(autoScaling.describeAutoScalingGroups(REGION, List.of("my-asg"))).thenReturn(List.of(group("my-asg")));
        return new CfnResourceDispatcher(mapper, new CloudFormationResourceRegistry(List.of(provisioner)),
                mock(CfnDynamicReferences.class), null, caller).provision("Asg", GROUP, after,
                CloudFormationTemplateEngine.standalone("000000000000", REGION, "my-stack", mapper, value -> value),
                REGION, "000000000000", "my-stack", physicalId, Map.of(), event -> { }, before, null, null, null,
                null, null, null);
    }

    // Catches: a group created for a caller who may not put its notification configurations, which leaves a group
    // the stack cannot finish.
    @Test
    void notificationConfigurationsOfANewGroupAreAskedAsPutNotificationConfigurationBeforeTheGroupIsMade() {
        ObjectNode props = groupProps("EC2");
        notify(props, TOPIC_A, LAUNCH);

        StackResource refused = dispatchGroup(
                CfnResourceAccesses.enforcing(policyDenying("autoscaling:PutNotificationConfiguration")),
                null, null, props);

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getStatusReason().contains("autoscaling:PutNotificationConfiguration"),
                refused.getStatusReason());
        verify(autoScaling, never()).createAutoScalingGroup(anyString(), anyString(), any(), any(), any(), any(),
                any(), any(), anyInt(), anyInt(), anyInt(), anyInt(), anyList(), anyList(), anyList(),
                anyList(), any(), anyInt(), anyList(), anyMap(), anyMap(), any());
        verify(autoScaling, never()).putNotificationConfiguration(anyString(), anyString(), anyString(), anyList());

        StackResource allowed = dispatchGroup(CfnResourceAccesses.unchecked(), null, null, props);

        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed.getStatusReason());
        verify(autoScaling).putNotificationConfiguration(REGION, "my-asg", TOPIC_A, List.of(LAUNCH));
    }

    // Catches: a dropped NotificationConfigurations that stops the group sending for a caller who may not delete
    // them, or that changes something else of the group first.
    @Test
    void droppedNotificationConfigurationsAreAskedAsDeleteNotificationConfigurationBeforeAnythingChanges() {
        when(autoScaling.notificationsOf(REGION, "my-asg")).thenReturn(List.of(sends(TOPIC_A, LAUNCH)));
        ObjectNode before = groupProps("EC2");
        notify(before, TOPIC_A, LAUNCH);

        StackResource refused = dispatchGroup(
                CfnResourceAccesses.enforcing(policyDenying("autoscaling:DeleteNotificationConfiguration")),
                "my-asg", before, groupProps("ELB"));

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertEquals("AccessDenied", refused.getErrorCode());
        assertTrue(refused.getStatusReason().contains("autoscaling:DeleteNotificationConfiguration"),
                refused.getStatusReason());
        verify(autoScaling, never()).updateAutoScalingGroup(anyString(), anyString(), any(), any(), any(), any(),
                any(), any(), any(), any(), any(), anyList(), anyList(), any(), any(), anyList(), any());
        verify(autoScaling, never()).deleteNotificationConfiguration(anyString(), anyString(), anyString());

        StackResource allowed = dispatchGroup(CfnResourceAccesses.unchecked(), "my-asg", before, groupProps("ELB"));

        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed.getStatusReason());
        verify(autoScaling).deleteNotificationConfiguration(REGION, "my-asg", TOPIC_A);
    }

    // Catches: an update that leaves the NotificationConfigurations as they are, asked for their actions again.
    @Test
    void unchangedNotificationConfigurationsNeedNeitherNotificationAction() {
        ObjectNode before = groupProps("EC2");
        notify(before, TOPIC_A, LAUNCH);
        ObjectNode after = groupProps("ELB");
        notify(after, TOPIC_A, LAUNCH);
        String policy = """
                {"Statement": [{"Effect": "Allow", "Action": "*", "Resource": "*"},
                 {"Effect": "Deny", "Action": ["autoscaling:PutNotificationConfiguration",
                  "autoscaling:DeleteNotificationConfiguration"], "Resource": "*"}]}""";

        StackResource updated = dispatchGroup(CfnResourceAccesses.enforcing(policy), "my-asg", before, after);

        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        verify(autoScaling, never()).putNotificationConfiguration(anyString(), anyString(), anyString(), anyList());
    }

    // Catches: a source that the group lost outside the stack attached again against a statement that names it.
    @Test
    void aTrafficSourceTheGroupLostIsAskedForByItsIdentifier() {
        ObjectNode before = groupProps("EC2");
        addTrafficSource(before, "lost");
        addTrafficSource(before, "dropped");
        ObjectNode after = groupProps("EC2");
        addTrafficSource(after, "lost");
        String policy = """
                {"Statement": [{"Effect": "Allow", "%s": "%s", "Resource": "*"},
                 {"Effect": "%s", "Action": "autoscaling:AttachTrafficSources", "Resource": "*", "Condition":
                   {"ForAnyValue:StringEquals": {"autoscaling:TrafficSourceIdentifiers": "lost"}}}]}""";

        StackResource refused = dispatchGroup(CfnResourceAccesses.enforcing(policy.formatted("Action", "*", "Deny")),
                "my-asg", before, after);

        assertEquals("AccessDenied", refused.getErrorCode(), refused.getStatusReason());
        verify(autoScaling, never()).attachTrafficSources(anyString(), anyString(), anyList());

        StackResource allowed = dispatchGroup(CfnResourceAccesses.enforcing(
                policy.formatted("NotAction", "autoscaling:AttachTrafficSources", "Allow")), "my-asg", before, after);

        assertEquals("CREATE_COMPLETE", allowed.getStatus(), allowed.getStatusReason());
        verify(autoScaling).attachTrafficSources(eq(REGION), eq("my-asg"), anyList());
    }

    // Catches: a hook changed outside the stack written back without a question, and one asked for of which only
    // something was changed that the template does not name and the update leaves.
    @ParameterizedTest
    @ValueSource(strings = {"heartbeat", "result", "metadata", "unnamed", ""})
    void aHookIsAskedForWhereTheGroupHasAnotherOneThanTheTemplateNames(String changed) {
        ObjectNode before = groupProps("EC2");
        ObjectNode kept = addHook(before, "keep", "autoscaling:EC2_INSTANCE_LAUNCHING").put("HeartbeatTimeout", 300)
                .put("DefaultResult", "CONTINUE").put("NotificationMetadata", "ours");
        addHook(before, "gone", "autoscaling:EC2_INSTANCE_LAUNCHING");
        ObjectNode after = groupProps("EC2");
        after.putArray("LifecycleHookSpecificationList").add(kept.deepCopy());
        LifecycleHook held = new LifecycleHook();
        held.setLifecycleHookName("keep");
        held.setLifecycleTransition("autoscaling:EC2_INSTANCE_LAUNCHING");
        held.setHeartbeatTimeout("heartbeat".equals(changed) ? 600 : 300);
        held.setDefaultResult("result".equals(changed) ? "ABANDON" : "CONTINUE");
        held.setNotificationMetadata("metadata".equals(changed) ? "theirs" : "ours");
        held.setRoleArn("unnamed".equals(changed) ? "arn:aws:iam::000000000000:role/theirs" : null);
        when(autoScaling.describeLifecycleHooks(REGION, "my-asg", List.of())).thenReturn(List.of(held));

        StackResource updated = dispatchGroup(
                CfnResourceAccesses.enforcing(policyDenying("autoscaling:PutLifecycleHook")), "my-asg", before, after);

        boolean asked = !changed.isEmpty() && !"unnamed".equals(changed);
        assertEquals(asked ? "AccessDenied" : null, updated.getErrorCode(), updated.getStatusReason());
        assertEquals(asked ? "CREATE_FAILED" : "CREATE_COMPLETE", updated.getStatus());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void launchConfigurationCreateCarriesInstanceMonitoring(boolean monitored) {
        LaunchConfiguration lc = new LaunchConfiguration();
        lc.setLaunchConfigurationName("my-lc");
        lc.setLaunchConfigurationArn("arn:aws:autoscaling:us-east-1:000000000000:launchConfiguration:my-lc");
        when(autoScaling.createLaunchConfiguration(eq(REGION), eq("my-lc"), any(), eq("ami-1"),
                eq("t3.micro"), any(), anyList(), any(), any(), any(), eq(monitored), anyList(), any(), any()))
                .thenReturn(lc);
        ObjectNode props = mapper.createObjectNode()
                .put("LaunchConfigurationName", "my-lc")
                .put("ImageId", "ami-1")
                .put("InstanceType", "t3.micro")
                .put("InstanceMonitoring", monitored);

        provisioner.provision(resource(LAUNCH_CONFIGURATION, "Lc", null), props, ctx());

        verify(autoScaling).createLaunchConfiguration(eq(REGION), eq("my-lc"), any(), eq("ami-1"),
                eq("t3.micro"), any(), anyList(), any(), any(), any(), eq(monitored), anyList(), any(), any());
    }

    @Test
    void launchConfigurationCreateLeavesInstanceMonitoringToTheServiceDefaultWhenOmitted() {
        LaunchConfiguration lc = new LaunchConfiguration();
        lc.setLaunchConfigurationName("my-lc");
        when(autoScaling.createLaunchConfiguration(eq(REGION), eq("my-lc"), any(), eq("ami-1"),
                eq("t3.micro"), any(), anyList(), any(), any(), any(), isNull(), anyList(), any(), any()))
                .thenReturn(lc);
        ObjectNode props = mapper.createObjectNode()
                .put("LaunchConfigurationName", "my-lc")
                .put("ImageId", "ami-1")
                .put("InstanceType", "t3.micro");

        provisioner.provision(resource(LAUNCH_CONFIGURATION, "Lc", null), props, ctx());

        verify(autoScaling).createLaunchConfiguration(eq(REGION), eq("my-lc"), any(), eq("ami-1"),
                eq("t3.micro"), any(), anyList(), any(), any(), any(), isNull(), anyList(), any(), any());
    }

    @Test
    void launchConfigurationInstanceMonitoringChangeIsNotTreatedAsUnchanged() {
        // The configuration already on file has detailed monitoring on, as every one does by default.
        LaunchConfiguration lc = new LaunchConfiguration();
        lc.setLaunchConfigurationName("my-lc");
        lc.setImageId("ami-2");
        lc.setInstanceMonitoringEnabled(true);
        when(autoScaling.describeLaunchConfigurations(REGION, List.of("my-lc"))).thenReturn(List.of(lc));
        StackResource r = resource(LAUNCH_CONFIGURATION, "Lc", "my-lc");
        ObjectNode props = mapper.createObjectNode()
                .put("LaunchConfigurationName", "my-lc")
                .put("ImageId", "ami-2")
                .put("InstanceMonitoring", false);
        ProvisionContext context = ctx("my-lc");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props, context));

        assertTrue(failure.getMessage().contains("Rename my-lc"));
        verify(autoScaling, never()).createLaunchConfiguration(anyString(), anyString(), any(), any(),
                any(), any(), anyList(), any(), any(), any(), any(), anyList(), any());
    }

    @Test
    void clearUpdateRemovesSnapshotAttribute() {
        StackResource r = resource(GROUP, "Asg", "my-asg");
        r.getAttributes().put(CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR, "{\"name\":\"my-asg\"}");

        provisioner.clearUpdate(r);
        assertNull(r.getAttributes().get(CfnRollback.ASG_UPDATE_SNAPSHOT_ATTR));
    }


@Test
    void legacyInstanceConfigurationReusesUnchangedLiteralTemplateAndStoresInputs() {
        ObjectNode props = legacyInstanceProperties();
        StackResource resource = provisionLegacyInstance(props, props.deepCopy(), false);
        assertEquals("my-lc", resource.getPhysicalId());
        assertEquals(props.toString(), resource.getAttributes().get(
                CfnRollback.USES_ATTR_PREFIX + "LaunchConfigurationProperties"));
    }

@Test
    void legacyInstanceConfigurationRejectsChangedInstanceBeforeMutation() {
        ObjectNode previous = legacyInstanceProperties();
        provisionLegacyInstance(previous.deepCopy().put("InstanceId", "i-changed"), previous, true);
    }

@Test
    void legacyInstanceConfigurationRejectsOtherChangedInputsBeforeMutation() {
        ObjectNode previous = legacyInstanceProperties();
        provisionLegacyInstance(previous.deepCopy().put("InstanceType", "t3.small"), previous, true);
    }

@Test
    void legacyInstanceConfigurationCannotInferMissingPriorInputs() {
        provisionLegacyInstance(legacyInstanceProperties(), null, true);
    }

@Test
    void legacyInstanceConfigurationDoesNotResolveOldReferenceWithCurrentParameters() {
        ObjectNode previous = legacyInstanceProperties();
        previous.putObject("InstanceId").put("Ref", "SourceInstance");
        provisionLegacyInstance(legacyInstanceProperties(), previous, true);
    }

private ObjectNode legacyInstanceProperties() {
        return mapper.createObjectNode().put("LaunchConfigurationName", "my-lc")
                .put("InstanceId", "i-original").put("InstanceType", "t3.micro");
    }

private StackResource provisionLegacyInstance(ObjectNode current, JsonNode previous, boolean rejected) {
        LaunchConfiguration lc = new LaunchConfiguration();
        lc.setLaunchConfigurationName("my-lc");
        when(autoScaling.describeLaunchConfigurations(REGION, List.of("my-lc"))).thenReturn(List.of(lc));
        StackResource resource = resource(LAUNCH_CONFIGURATION, "Lc", "my-lc");
        ProvisionContext original = ctx("my-lc");
        ProvisionContext context = new ProvisionContext(original.engine(), REGION, "000000000000",
                "my-stack", "my-lc", event -> {}, previous);
        if (rejected) {
            AwsException failure = assertThrows(AwsException.class,
                    () -> provisioner.provision(resource, current, context));
            assertTrue(failure.getMessage().contains("Rename my-lc"));
            assertTrue(resource.getAttributes().isEmpty());
        } else {
            provisioner.provision(resource, current, context);
        }
        verify(autoScaling, never()).createLaunchConfiguration(anyString(), anyString(), any(), any(),
                any(), any(), anyList(), any(), any(), any(), any(), anyList(), any(), any());
        verify(autoScaling, never()).deleteLaunchConfiguration(anyString(), anyString());
        return resource;
    }
}
