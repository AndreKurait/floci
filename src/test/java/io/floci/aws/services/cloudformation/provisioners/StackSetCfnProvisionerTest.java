package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnHandlerAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationService;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.InstanceOverrides;
import io.floci.aws.services.cloudformation.StackSetService;
import io.floci.aws.services.cloudformation.StackSetService.InstanceTargets;
import io.floci.aws.services.cloudformation.model.StackInstance;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.model.StackSet;
import io.floci.aws.services.cloudformation.model.StackSetAutoDeploymentTarget;
import io.floci.aws.services.cloudformation.model.StackSetOperation;
import io.floci.aws.services.cloudformation.model.StackSetOperationPreferences;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** {@code AWS::CloudFormation::StackSet} in isolation, with only the StackSets and CloudFormation services mocked. */
class StackSetCfnProvisionerTest {

    private static final String TEMPLATE = "{\"Resources\":{}}";
    private static final String ADMINISTRATOR = "arn:aws:iam::000000000000:role/Administrator";
    private static final String SET_ID = "set:11111111-2222-3333-4444-555555555555";
    private static final String UNIT = "ou-root-unit0001";
    private static final String BELOW = "ou-root-unit0002";
    private static final String FILTER_LEFT_OUT =
            "AccountFilterType should be specified when both OrganizationalUnitIds and Accounts are provided";

    private final StackSetService stackSets = mock(StackSetService.class);
    private final CloudFormationService cfn = mock(CloudFormationService.class);
    private final StackSetCfnProvisioner provisioner = new StackSetCfnProvisioner(instance(stackSets), instance(cfn),
            CfnResourceAccesses.unchecked());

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

    /** The action that makes or changes a stack set is not the one that makes its instances or deletes them. */
    @Test
    void theInstancesOfAStackSetAreAskedForBesideIt() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        when(stackSets.createStackSet(anyString(), anyString(), any(), any(), any(), any(), anyString(), anyBoolean(),
                anyBoolean(), anyBoolean(), any(), any())).thenReturn(stackSet());
        StackInstance instance = new StackInstance();
        instance.setAccount("111111111111");
        instance.setRegion("us-east-1");
        when(stackSets.listStackInstances("set", null, null)).thenReturn(List.of(instance));
        operationsSucceed();

        assertEquals(List.of(), asked(resource(), properties(), null));
        assertEquals(List.of("cloudformation:CreateStackInstances"), asked(resource(), inRegions("us-east-1"), null));
        assertEquals(List.of(), asked(provisioned(), inRegions("us-east-1"), SET_ID));
        assertEquals(List.of("cloudformation:CreateStackInstances"),
                asked(provisioned(), inRegions("us-east-1", "eu-west-1"), SET_ID));
        assertEquals(List.of("cloudformation:CreateStackInstances", "cloudformation:DeleteStackInstances"),
                asked(provisioned(), inRegions("eu-west-1"), SET_ID));
        assertEquals(List.of("cloudformation:DeleteStackInstances"), asked(provisioned(), properties(), SET_ID));
        assertEquals(List.of("cloudformation:UpdateStackInstances"),
                asked(provisioned(), overriding("teal", "us-east-1"), SET_ID));
        assertEquals(List.of("cloudformation:CreateStackInstances", "cloudformation:UpdateStackInstances"),
                asked(provisioned(), overriding("teal", "us-east-1", "eu-west-1"), SET_ID));
    }

    @Test
    void theInstancesInPlaceAreUpdatedWhereTheTemplateChangesTheirOverrides() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        StackInstance instance = new StackInstance();
        instance.setAccount("111111111111");
        instance.setRegion("us-east-1");
        when(stackSets.listStackInstances("set", null, null)).thenReturn(List.of(instance));
        operationsSucceed();
        ObjectNode teal = overriding("teal", "us-east-1");

        provisioner.provision(provisioned(), teal, changing(teal, teal));
        verify(stackSets, never()).updateStackInstances(anyString(), any(), any(), any());

        for (String shade : List.of("coral", "")) {
            ObjectNode after = shade.isEmpty() ? inRegions("us-east-1", "eu-west-1")
                    : overriding(shade, "us-east-1", "eu-west-1");
            provisioner.provision(provisioned(), after, changing(teal, after));
            ArgumentCaptor<InstanceOverrides> overrides = ArgumentCaptor.forClass(InstanceOverrides.class);
            verify(stackSets).updateStackInstances(eq("set"), eq(ofTheAccount("us-east-1")), isNull(),
                    overrides.capture());
            assertEquals(shade.isEmpty() ? Map.of() : Map.of("Shade", shade), overrides.getValue().of("111111111111",
                    "us-east-1", Map.of("Shade", "teal")));
            clearInvocations(stackSets);
        }
    }

    @Test
    void anUpdateOfTheInstancesAloneLeavesTheStackSetAndSoDoesItsRollback() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        operationsSucceed();
        when(stackSets.currentInstances("set")).thenReturn(Set.of("111111111111:us-east-1"));
        StackResource resource = provisioned();

        provisioner.provision(resource, inRegions("us-east-1", "eu-west-1"), changing(inRegions("us-east-1"),
                inRegions("us-east-1", "eu-west-1")));
        verify(stackSets).createStackInstances(eq("set"), eq(ofTheAccount("us-east-1", "eu-west-1")), isNull(), any());
        assertTrue(provisioner.rollbackUpdate(resource));

        verify(stackSets).restoreParameterOverrides("set", Map.of(), Set.of("111111111111:us-east-1"), true);
        verify(stackSets, never()).updateStackSetResource(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any());
        verify(stackSets, never()).updateStackSetResource(any(), any(), any(), any(), any(), any(), any(), any(),
                any());
        verify(stackSets, never()).restoreRoles(any(), any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "STOPPED"})
    void anOperationThatDidNotSucceedFailsTheUpdate(String status) {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        StackSetOperation ended = new StackSetOperation("op", "set", "CREATE");
        ended.setStatus(status);
        when(stackSets.createStackInstances(anyString(), any(InstanceTargets.class), any(), any())).thenReturn(ended);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(provisioned(),
                inRegions("us-east-1", "eu-west-1"), changing(inRegions("us-east-1"),
                        inRegions("us-east-1", "eu-west-1"))));

        assertEquals("Stack set operation op was unexpectedly stopped or failed", failure.getMessage());
    }

    /**
     * What an update deletes where it takes other accounts of a unit than the template before, and what its rollback
     * does: "only" those named, or "all" of the unit "but" these. An account that had an instance before keeps it.
     */
    @ParameterizedTest
    @CsvSource({
            "all,         A B C, only A,      all but A,   ''",
            "all,         A B C, all but A,   only A,      ''",
            "only A B,    A B,   all,         '',          all but A B",
            "only A B,    A B C, all,         '',          all but A B C",
            "only A B,    A B,   only B C,    only A,      only C",
            "only A B,    A B C, only B C,    only A,      ''",
            "only A B,    A B,   all but B,   only B,      all but B A",
            "all but A,   B C,   all,         '',          only A",
            "all but A,   A B C, all,         '',          ''",
            "all but A,   B C,   only A B,    all but A B, only A",
            "all but A B, C D,   all but B C, only C,      only A"})
    void anUpdateDeletesTheAccountsOfAUnitItNoLongerTakes(String before, String instances, String after,
                                                          String deleted, String deletedByRollback) {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        operationsSucceed();
        StackResource resource = serviceManaged();
        when(stackSets.listStackInstances("set", null, null)).thenReturn(Arrays.stream(instances.split(" "))
                .map(letter -> instance(letter, UNIT)).toList());

        provisioner.provision(resource, ofUnit(before), changing(ofUnit(before), ofUnit(after)));

        verifyNoneDeleted();
        clearInvocations(stackSets);
        provisioner.provision(resource, ofUnit(after), changing(ofUnit(before), ofUnit(after)));

        verify(stackSets).createStackInstances(eq("set"), eq(unit(after)), isNull(), any());
        verifyDeleted(deleted);
        clearInvocations(stackSets);
        assertTrue(provisioner.rollbackUpdate(resource));
        verifyDeleted(deletedByRollback);
        verify(stackSets).createStackInstances(eq("set"), eq(unit(before)), isNull(), any());
    }

    /** The update moves an instance to a unit below the one it was made for: only the unit goes from it again. */
    @Test
    void aRollbackLeavesAnInstanceTheUpdateGaveAnotherUnit() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        operationsSucceed();
        StackResource resource = serviceManaged();
        when(stackSets.listStackInstances("set", null, null)).thenReturn(List.of(instance("A", UNIT)));
        ObjectNode moved = ofUnit("all but A");
        moved.withArray("StackInstancesGroup").add(ofUnit("only A").path("StackInstancesGroup").get(0));
        moved.path("StackInstancesGroup").get(1).path("DeploymentTargets").asObject()
                .putArray("OrganizationalUnitIds").add(BELOW);

        provisioner.provision(resource, moved, changing(ofUnit("all"), moved));

        verifyDeleted("only A");
        clearInvocations(stackSets);
        when(stackSets.listStackSetAutoDeploymentTargets("set")).thenReturn(List.of(
                new StackSetAutoDeploymentTarget("set", UNIT, List.of("us-east-1")),
                new StackSetAutoDeploymentTarget("set", BELOW, List.of("us-east-1"))));
        when(stackSets.listStackInstances("set", null, null))
                .thenReturn(List.of(instance("A", BELOW)), List.of(instance("A", BELOW, UNIT)));

        assertTrue(provisioner.rollbackUpdate(resource));

        InOrder order = inOrder(stackSets);
        order.verify(stackSets).createStackInstances(eq("set"), eq(unit("all")), isNull(), any());
        order.verify(stackSets).deleteStackInstances("set", new InstanceTargets(null, List.of(BELOW),
                List.of("us-east-1"), List.of(accountOf("A")), "INTERSECTION"), null);
        verify(stackSets).deleteStackInstances(anyString(), any(), any());
    }

    /** Two groups that take accounts of one unit take what either of them does. */
    @Test
    void theAccountsTwoGroupsTakeOfAUnitAddUp() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        operationsSucceed();
        ObjectNode both = ofUnit("only A");
        both.withArray("StackInstancesGroup").add(ofUnit("all but A B").path("StackInstancesGroup").get(0));

        provisioner.provision(serviceManaged(), both, changing(ofUnit("all"), both));

        verifyDeleted("only B");
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "INTERSECTION |   |   | Accounts should be specified when Account-level Targeting is enabled",
            "             | A |   | " + FILTER_LEFT_OUT,
            "NONE         | A |   | " + FILTER_LEFT_OUT,
            "UNION        | A |   | UNION is not a valid AccountFilterType",
            "             |   | s | DeploymentTargets.AccountsUrl is not supported. Give the accounts as Accounts."})
    void aGroupThatDoesNotTellTheAccountsItTakesOfAUnitIsRefused(String filter, String account, String url,
                                                                 String message) {
        ObjectNode properties = ofUnit("all");
        ObjectNode targets = properties.path("StackInstancesGroup").get(0).path("DeploymentTargets").asObject();
        if (filter != null) {
            targets.put("AccountFilterType", filter);
        }
        if (account != null) {
            targets.putArray("Accounts").add(accountOf(account));
        }
        if (url != null) {
            targets.put("AccountsUrl", "s3://bucket/accounts.csv");
        }

        assertRefused(properties, message);
    }

    @Test
    void anInstanceIsNamedByOneGroupAlone() {
        ObjectNode twice = inRegions("us-east-1");
        twice.withArray("StackInstancesGroup").add(
                overriding("teal", "eu-west-1", "us-east-1").path("StackInstancesGroup").get(0));
        assertRefused(twice, "Stack instance [111111111111,us-east-1] is duplicated");

        ObjectNode filtered = ofUnit("only A");
        ObjectNode other = ofUnit("only B").path("StackInstancesGroup").get(0).asObject();
        other.putArray("ParameterOverrides").addObject().put("ParameterKey", "Shade").put("ParameterValue", "teal");
        filtered.withArray("StackInstancesGroup").add(other);
        assertRefused(filtered, "An OrganizationalUnitIds cannot be associated with more than one Parameters set");
    }

    /** Where the rollback may not undo it and is skipped, the next update does. */
    @Test
    void anUpdateThatFailsHalfWayIsStillToBeUndone() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        when(stackSets.createStackInstances(anyString(), any(InstanceTargets.class), any(), any()))
                .thenThrow(new AwsException("OperationInProgressException", "busy", 409));

        StackResource failed = ProvisionContexts.provisionUpdate(provisioner, provisioned(),
                inRegions("us-east-1", "eu-west-1"), changing(inRegions("us-east-1"),
                        inRegions("us-east-1", "eu-west-1")));

        assertEquals("busy", failed.getStatusReason());
        assertTrue(CfnHandlerWork.owesUndo(failed));
    }

    /** The template a URL names may be another one by then, so the stack set is updated with every update. */
    @Test
    void aStackSetWithATemplateUrlIsUpdatedWithItsInstances() {
        when(cfn.resolveTemplateBody(any(), eq("https://s3/one"), any())).thenReturn(TEMPLATE);
        operationsSucceed();
        ObjectNode one = inRegions("us-east-1").put("TemplateURL", "https://s3/one");
        ObjectNode two = inRegions("us-east-1", "eu-west-1").put("TemplateURL", "https://s3/one");
        one.remove("TemplateBody");
        two.remove("TemplateBody");

        provisioner.provision(provisioned(), two, changing(one, two));

        verify(stackSets).updateStackSetResource(eq("set"), eq(TEMPLATE), any(), any(), any(), any(), any(), any(),
                any(), isNull(), isNull(), isNull());
    }

    @Test
    void anUpdateOfTheTagsAloneIsRefusedWithoutTheRightToUpdateTheStackSet() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        ObjectNode tagged = properties();
        tagged.putArray("Tags").addObject().put("Key", "team").put("Value", "red");
        String update = "cloudformation:UpdateStackSet";
        CfnResourceAccess access = mock(CfnResourceAccess.class);
        doThrow(new AwsException("AccessDenied", "no", 403)).when(access).requireAction(eq(update), eq(update), any(),
                eq("us-east-1"));
        StackSetCfnProvisioner checked = new StackSetCfnProvisioner(instance(stackSets), instance(cfn), access);
        StackResource resource = provisioned();
        Map<String, String> before = Map.copyOf(resource.getAttributes());

        assertThrows(AwsException.class,
                () -> checked.provision(resource, tagged, changing(properties(), tagged)));

        assertEquals(before, resource.getAttributes());
        verify(stackSets, never()).updateStackSetResource(any(), any(), any(), any(), any(), any(), any(), any(),
                any(), any(), any(), any());
    }

    private static ProvisionContext changing(ObjectNode before, ObjectNode after) {
        return ProvisionContexts.changing("AWS::CloudFormation::StackSet", SET_ID, before, after);
    }

    /** What provisioning {@code r} asks for beside what its handler always needs. */
    private List<String> asked(StackResource r, ObjectNode properties, String priorPhysicalId) {
        List<String> asked = new ArrayList<>();
        CfnResourceAccess access = mock(CfnResourceAccess.class);
        when(access.enforces()).thenReturn(true);
        doAnswer(invocation -> asked.add(invocation.getArgument(0))).when(access).require(anyString(), any(), any());
        CfnHandlerAccess handlers = new CfnHandlerAccess(CfnResourceAccesses.unchecked());
        CloudFormationTemplateEngine engine = CloudFormationTemplateEngine.standalone("000000000000", "us-east-1",
                "my-stack", JacksonConfig.jsonMapper(), null);
        provisioner.provision(r, properties, new ProvisionContext(engine, "us-east-1",
                "000000000000", "my-stack", priorPhysicalId, event -> { }, null, null, null, null, null, null,
                new CfnPassedRoles(null, false), new CfnHandlerWork(access, handlers, provisioner, false)));
        return asked;
    }

    private void assertRefused(ObjectNode properties, String message) {
        AwsException refusal = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), properties, changing(properties(), properties)));

        assertEquals("InvalidRequest: " + message, refusal.getErrorCode() + ": " + refusal.getMessage());
        verifyNoInteractions(stackSets);
    }

    private void operationsSucceed() {
        StackSetOperation done = new StackSetOperation("op", "set", "UPDATE");
        when(stackSets.createStackInstances(anyString(), any(InstanceTargets.class), any(), any())).thenReturn(done);
        when(stackSets.updateStackInstances(anyString(), any(), any(), any())).thenReturn(done);
        when(stackSets.deleteStackInstances(anyString(), any(), any())).thenReturn(done);
    }

    private void verifyDeleted(String accounts) {
        if (accounts.isEmpty()) {
            verifyNoneDeleted();
        } else {
            verify(stackSets).deleteStackInstances("set", unit(accounts), null);
        }
    }

    private void verifyNoneDeleted() {
        verify(stackSets, never()).deleteStackInstances(anyString(), any(), any());
    }

    /** A stack set of a service-managed resource that has the unit as its target. */
    private StackResource serviceManaged() {
        StackResource resource = provisioned();
        resource.getAttributes().put("__FlociStackSetInputs",
                "{\"name\":\"set\",\"permissionModel\":\"SERVICE_MANAGED\"}");
        StackSet held = stackSet();
        held.setPermissionModel("SERVICE_MANAGED");
        when(stackSets.mutateStackSetResource(eq(SET_ID), any())).thenAnswer(invocation -> {
            Consumer<StackSet> update = invocation.getArgument(1);
            update.accept(held);
            return true;
        });
        when(stackSets.listStackSetAutoDeploymentTargets("set")).thenReturn(List.of(
                new StackSetAutoDeploymentTarget("set", UNIT, List.of("us-east-1"))));
        return resource;
    }

    private static ObjectNode ofUnit(String accounts) {
        InstanceTargets unit = unit(accounts);
        ObjectNode properties = properties().put("PermissionModel", "SERVICE_MANAGED");
        ObjectNode group = properties.putArray("StackInstancesGroup").addObject();
        ObjectNode targets = group.putObject("DeploymentTargets");
        targets.putArray("OrganizationalUnitIds").add(UNIT);
        if (unit.accountFilterType() != null) {
            unit.unitAccounts().forEach(targets.put("AccountFilterType", unit.accountFilterType())
                    .putArray("Accounts")::add);
        }
        group.putArray("Regions").add("us-east-1");
        return properties;
    }

    /** The unit's instances in accounts as "all", "only A B" or "all but A". */
    private static InstanceTargets unit(String accounts) {
        String filter = accounts.startsWith("only ") ? "INTERSECTION" : accounts.equals("all") ? null : "DIFFERENCE";
        List<String> named = filter == null ? List.of()
                : Arrays.stream(accounts.substring(accounts.startsWith("only ") ? 5 : 8).split(" "))
                        .map(StackSetCfnProvisionerTest::accountOf).toList();
        return new InstanceTargets(null, List.of(UNIT), List.of("us-east-1"), named, filter);
    }

    private static StackInstance instance(String letter, String... units) {
        StackInstance instance = new StackInstance();
        instance.setAccount(accountOf(letter));
        instance.setRegion("us-east-1");
        instance.setDeploymentTargetIds(List.of(units));
        return instance;
    }

    private static String accountOf(String letter) {
        return String.valueOf(letter.charAt(0) - 'A' + 1).repeat(12);
    }

    private static InstanceTargets ofTheAccount(String... regions) {
        return new InstanceTargets(List.of("111111111111"), null, List.of(regions), null, null);
    }

    private static ObjectNode inRegions(String... regions) {
        ObjectNode properties = properties();
        ObjectNode group = properties.putArray("StackInstancesGroup").addObject();
        group.putObject("DeploymentTargets").putArray("Accounts").add("111111111111");
        Arrays.stream(regions).forEach(group.putArray("Regions")::add);
        return properties;
    }

    private static ObjectNode overriding(String shade, String... regions) {
        ObjectNode properties = inRegions(regions);
        properties.withArray("StackInstancesGroup").get(0).asObject().putArray("ParameterOverrides").addObject()
                .put("ParameterKey", "Shade").put("ParameterValue", shade);
        return properties;
    }

    /** Deleting the stack set deletes the stacks of its instances. */
    @Test
    void aStackSetWithInstancesIsDeletedOnlyByWhoMayDeleteThem() {
        provisioned();
        CfnResourceAccess access = mock(CfnResourceAccess.class);
        doThrow(new AwsException("AccessDenied", "no", 403)).when(access)
                .require(eq("cloudformation:DeleteStackInstances"), any(), eq("us-east-1"));
        StackSetCfnProvisioner checked = new StackSetCfnProvisioner(instance(stackSets), instance(cfn), access);

        checked.delete("AWS::CloudFormation::StackSet", SET_ID, "us-east-1");
        verify(stackSets).deleteStackSetWithInstances("set");

        StackInstance instance = new StackInstance();
        instance.setAccount("111111111111");
        instance.setRegion("us-east-1");
        when(stackSets.listStackInstances("set", null, null)).thenReturn(List.of(instance));
        assertThrows(AwsException.class, () -> checked.delete("AWS::CloudFormation::StackSet", SET_ID, "us-east-1"));
        verify(stackSets).deleteStackSetWithInstances("set");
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
    void aPendingRollbackIsFinishedOnlyByWhoMay() {
        StackResource resource = provisioned();
        resource.getAttributes().put(CfnRollback.STACK_SET_UPDATE_SNAPSHOT_ATTR, "{}");
        clearInvocations(stackSets);

        ProvisionContexts.assertEarlierUndoIsAskedFor(provisioner, resource, properties(),
                ctx(resource.getPhysicalId()));

        verifyNoInteractions(stackSets);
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

    /** What the way back deploys again, it deploys as the roles the stack set had. */
    @Test
    void aRollbackRestoresTheRolesBeforeItDeploysAgain() {
        when(cfn.resolveTemplateBody(any(), any(), any())).thenReturn(TEMPLATE);
        when(stackSets.updateStackSetResource(anyString(), anyString(), any(), any(), any(), any(), any(), any(),
                any())).thenReturn(new StackSetOperation("op", "set", "UPDATE"));
        StackResource resource = provisioned();
        provisioner.provision(resource, properties().put("ExecutionRoleName", "Other"), ctx(SET_ID));

        assertTrue(provisioner.rollbackUpdate(resource));

        InOrder order = inOrder(stackSets);
        order.verify(stackSets).restoreRoles("set", null, null);
        order.verify(stackSets).restoreParameterOverrides(eq("set"), any(), any(), eq(false));
        order.verify(stackSets).updateStackSetResource(eq("set"), eq(TEMPLATE), any(), any(), any(), any(), any(),
                any(), any());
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
