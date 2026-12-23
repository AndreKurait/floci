package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationService;
import io.floci.aws.services.cloudformation.StackSetService;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackSet;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.floci.aws.services.cloudformation.model.StackSetOperationPreferences;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** {@code AWS::CloudFormation::StackSet} in isolation, with only the StackSets and CloudFormation services mocked. */
class StackSetCfnProvisionerTest {

    private static final String TEMPLATE = "{\"Resources\":{}}";
    private static final String ADMINISTRATOR = "arn:aws:iam::000000000000:role/Administrator";
    private static final String SET_ID = "set:11111111-2222-3333-4444-555555555555";

    private final StackSetService stackSets = mock(StackSetService.class);
    private final CloudFormationService cfn = mock(CloudFormationService.class);
    private final StackSetCfnProvisioner provisioner = new StackSetCfnProvisioner(instance(stackSets), instance(cfn));

    @SuppressWarnings("unchecked")
    private static <T> Instance<T> instance(T value) {
        Instance<T> instance = mock(Instance.class);
        when(instance.get()).thenReturn(value);
        return instance;
    }

    private ProvisionContext ctx(String priorPhysicalId) {
        return new ProvisionContext(ProvisionContexts.passthroughEngine(), "us-east-1", "000000000000", "my-stack",
                priorPhysicalId, event -> { }, null);
    }

    private static ObjectNode properties() {
        return JacksonConfig.jsonMapper().createObjectNode().put("StackSetName", "set")
                .put("PermissionModel", "SELF_MANAGED").put("TemplateBody", TEMPLATE);
    }

    private static StackSet stackSet() {
        StackSet stackSet = new StackSet();
        stackSet.setStackSetId(SET_ID);
        stackSet.setStackSetName("set");
        stackSet.setTemplateBody(TEMPLATE);
        return stackSet;
    }

    private static StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("Set");
        r.setResourceType("AWS::CloudFormation::StackSet");
        r.setAttributes(new HashMap<>());
        return r;
    }

    /** A provisioned stack set, whose create-only inputs match what {@link #properties} declares. */
    private StackResource provisioned() {
        StackResource r = resource();
        r.setPhysicalId(SET_ID);
        r.getAttributes().put("StackSetId", SET_ID);
        r.getAttributes().put("__FlociStackSetInputs", "{\"name\":\"set\",\"permissionModel\":\"SELF_MANAGED\"}");
        when(stackSets.mutateStackSetResource(eq(SET_ID), any())).thenAnswer(invocation -> {
            Consumer<StackSet> update = invocation.getArgument(1);
            update.accept(stackSet());
            return true;
        });
        when(stackSets.updateStackSetResource(anyString(), anyString(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any())).thenReturn(new StackSetOperation("op", "set", "UPDATE"));
        return r;
    }

    @Test
    void createsTheStackSetWithTheRolesItDeclares() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        when(stackSets.createStackSet(anyString(), anyString(), any(), any(), any(), any(), anyString(), anyBoolean(),
                anyBoolean(), anyBoolean(), any(), any())).thenReturn(stackSet());
        ObjectNode props = properties().put("AdministrationRoleARN", ADMINISTRATOR).put("ExecutionRoleName", "Executor");
        StackResource r = resource();

        provisioner.provision(r, props, ctx(null));

        verify(stackSets).createStackSet(eq("set"), eq(TEMPLATE), any(), any(), any(), any(), eq("SELF_MANAGED"),
                eq(false), eq(false), eq(false), eq(ADMINISTRATOR), eq("Executor"));
        assertEquals(SET_ID, r.getPhysicalId());
        assertEquals(SET_ID, r.getAttributes().get("StackSetId"));
    }

    @Test
    void createsTheStackSetWithNoRoleWhenNoneIsDeclared() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        when(stackSets.createStackSet(anyString(), anyString(), any(), any(), any(), any(), anyString(), anyBoolean(),
                anyBoolean(), anyBoolean(), any(), any())).thenReturn(stackSet());

        provisioner.provision(resource(), properties(), ctx(null));

        verify(stackSets).createStackSet(eq("set"), eq(TEMPLATE), any(), any(), any(), any(), eq("SELF_MANAGED"),
                eq(false), eq(false), eq(false), isNull(), isNull());
    }

    @Test
    void anUpdatePassesTheRolesItDeclaresAndNoneForARoleItLeavesOut() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        StackResource declaring = provisioned();

        provisioner.provision(declaring, properties().put("AdministrationRoleARN", ADMINISTRATOR)
                .put("ExecutionRoleName", "Executor"), ctx(SET_ID));

        verify(stackSets).updateStackSetResource(eq("set"), eq(TEMPLATE), any(), any(), any(), any(), any(), any(),
                any(), eq(ADMINISTRATOR), eq("Executor"), isNull());

        StackResource leavingOut = provisioned();
        provisioner.provision(leavingOut, properties().put("ExecutionRoleName", "Other"), ctx(SET_ID));

        verify(stackSets).updateStackSetResource(eq("set"), eq(TEMPLATE), any(), any(), any(), any(), any(), any(),
                any(), isNull(), eq("Other"), isNull());
    }

    @Test
    void aBlankRoleWrittenIntoTheTemplateIsPassedOnForTheServiceToRefuse() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        when(stackSets.createStackSet(anyString(), anyString(), any(), any(), any(), any(), anyString(), anyBoolean(),
                anyBoolean(), anyBoolean(), any(), eq(""))).thenThrow(
                        new AwsException("ValidationError", "ExecutionRoleName must be between 1 and 64 characters", 400));

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), properties().put("ExecutionRoleName", ""), ctx(null)));

        assertEquals("ValidationError", refused.getErrorCode());
    }

    @Test
    void anUpdatePassesTheOperationPreferencesItDeclares() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        StackResource declaring = provisioned();
        ObjectNode props = properties();
        props.putObject("OperationPreferences").put("RegionConcurrencyType", "PARALLEL")
                .put("FailureTolerancePercentage", 20).put("MaxConcurrentCount", 3)
                .put("ConcurrencyMode", "SOFT_FAILURE_TOLERANCE");

        provisioner.provision(declaring, props, ctx(SET_ID));

        ArgumentCaptor<StackSetOperationPreferences> passed = ArgumentCaptor.forClass(StackSetOperationPreferences.class);
        verify(stackSets).updateStackSetResource(eq("set"), eq(TEMPLATE), any(), any(), any(), any(), any(), any(),
                any(), isNull(), isNull(), passed.capture());
        StackSetOperationPreferences preferences = passed.getValue();
        assertNotNull(preferences);
        assertEquals("PARALLEL", preferences.getRegionConcurrencyType());
        assertEquals(20, preferences.getFailureTolerancePercentage());
        assertEquals(3, preferences.getMaxConcurrentCount());
        assertEquals("SOFT_FAILURE_TOLERANCE", preferences.getConcurrencyMode());
        assertNull(preferences.getFailureToleranceCount());
        assertNull(preferences.getMaxConcurrentPercentage());
    }

    @Test
    void emptyOperationPreferencesAreLeftOutOfTheOperation() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        ObjectNode props = properties();
        props.putObject("OperationPreferences");

        provisioner.provision(provisioned(), props, ctx(SET_ID));

        verify(stackSets).updateStackSetResource(eq("set"), eq(TEMPLATE), any(), any(), any(), any(), any(), any(),
                any(), isNull(), isNull(), isNull());
    }

    @Test
    void aFailureToleranceThatIsNotAnIntegerIsRefused() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        ObjectNode props = properties();
        props.putObject("OperationPreferences").put("FailureToleranceCount", "many");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.provision(provisioned(), props, ctx(SET_ID)));

        assertEquals("ValidationError", refused.getErrorCode());
    }
}
