package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testutil.IamInlinePolicyMock;
import io.floci.aws.testutil.IamServiceTestHelper;
import io.floci.aws.testutil.RecreatedIamRole;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullAndEmptySource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * The IAM role CFN provisioner in isolation, with the inline {@code Policies} behavior of #1952.
 * Rollback and role-adoption paths are covered end to end through the public provision entry point
 * in {@code CloudFormationIamAttachmentProvisionerTest}.
 */
class IamRoleCfnProvisionerTest {

    private static final String ACCOUNT_ID = "000000000000";
    private static final String EMPTY_TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String MISSING_ARN = "arn:aws:iam::" + ACCOUNT_ID + ":policy/missing";
    private static final String MANAGED_POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";

    private final IamService iam = mock(IamService.class);
    private final IamRoleCfnProvisioner provisioner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam));
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @BeforeEach
    void configureManagedPolicyLookup() {
        IamInlinePolicyMock.configure(iam);
        IamInlinePolicyMock.runVerifiedRoleChanges(iam);
        when(iam.canonicalPolicyArn(anyString())).thenAnswer(returnsFirstArg());
    }

    private ProvisionContext ctx() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);

        when(engine.resolve(any())).thenAnswer(inv -> {
                JsonNode node = inv.getArgument(0);
                return node == null ? null : JsonNodes.asText(node);
        });

        when(engine.resolveNode(any())).thenAnswer(inv -> inv.getArgument(0));
        when(engine.resolvePropertyShape(any())).thenAnswer(inv -> inv.getArgument(0));

        // resolveStringList delegates to the real engine method; for the literal arrays these
        // tests use it just walks the array and calls resolve(...) per element, stubbed above.
        when(engine.resolveStringList(any())).thenCallRealMethod();

        when(engine.resolveJsonAttribute(any())).thenAnswer(inv -> resolvedDocument(inv.getArgument(0)));
        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(inv -> resolvedDocument(inv.getArgument(0)));

        return new ProvisionContext(engine, "us-east-1", ACCOUNT_ID, "test-stack");
        }

    private static String resolvedDocument(JsonNode node) {
        if (node == null) {
            return null;
        }
        return node.isString() ? node.asString() : node.toString();
    }

    private StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("AppRole");
        r.setResourceType("AWS::IAM::Role");
        r.setAttributes(new HashMap<>());
        return r;
    }

    private JsonNode props(String json) {
        try {
            return mapper.readTree(json);
        } catch (Exception e) {
            throw new RuntimeException(e);
        }
    }

    private IamRole stubCreate(String roleName) {
        IamRole role = new IamRole("AROA" + roleName, roleName, "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/" + roleName, EMPTY_TRUST);
        when(iam.createRole(eq(roleName), eq("/"), anyString(), any(), eq(3600), isNull(), eq(Map.of()), any()))
                .thenReturn(role);
        when(iam.getRole(roleName)).thenReturn(role);
        return role;
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "3599", "43201", "7200.5", "\"\"", "\"invalid\""})
    void invalidSessionDurationIsRejectedBeforeTouchingIam(String duration) {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":" + duration + "}"), ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verifyNoInteractions(iam);
    }

    @ParameterizedTest
    @ValueSource(ints = {3599, 43201})
    void durationRangeUsesTheIamQueryValidationMessage(int duration) {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":" + duration + "}"), ctx()));

        String bound = duration < 3600 ? "greater than or equal to 3600" : "less than or equal to 43200";
        assertEquals("1 validation error detected: Value at 'maxSessionDuration' failed to satisfy constraint: "
                + "Member must have value " + bound, failure.getMessage());
        verifyNoInteractions(iam);
    }

    @Test
    void durationUpdateCannotChangeAnotherRoleThatTookTheSameName() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRole original = realIam.createRole("app-role", "/", EMPTY_TRUST, null, 7200, Map.of());
        realIam.deleteRole("app-role");
        IamRole replacement = realIam.createRole("app-role", "/", EMPTY_TRUST, "new owner", 21600, Map.of());

        AwsException failure = assertThrows(AwsException.class,
                () -> realIam.updateRole("app-role", "old owner", 43200, original.getRoleId()));

        assertEquals("EntityAlreadyExists", failure.getErrorCode());
        assertNotEquals(original.getRoleId(), replacement.getRoleId());
        assertEquals(21600, realIam.getRole("app-role").getMaxSessionDuration());
        assertEquals("new owner", realIam.getRole("app-role").getDescription());
    }

    @Test
    void rollbackDoesNotChangeAReplacementRoleWithTheSameName() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy(
                "test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner realProvisioner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        realProvisioner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":7200}"), ctx());
        String originalId = realIam.getRole("app-role").getRoleId();
        String policyArn = realIam.createPolicy("disappearing", "/", null, MANAGED_POLICY, Map.of()).getArn();
        doAnswer(invocation -> {
            realIam.deletePolicy(policyArn);
            realIam.deleteRole("app-role");
            realIam.createRole("app-role", "/", EMPTY_TRUST, "new owner", 21600, Map.of());
            return invocation.callRealMethod();
        }).when(realIam).attachRolePolicy("app-role", policyArn);

        AwsException failure = assertThrows(AwsException.class, () -> realProvisioner.provision(r,
                props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":14400,"
                        + "\"ManagedPolicyArns\":[\"" + policyArn + "\"]}"), ctx()));

        assertEquals("NoSuchEntity", failure.getErrorCode());
        assertTrue(failure.getSuppressed().length > 0, "Refused rollback must remain visible");
        assertNotEquals(originalId, realIam.getRole("app-role").getRoleId());
        assertEquals(21600, realIam.getRole("app-role").getMaxSessionDuration());
        assertEquals("new owner", realIam.getRole("app-role").getDescription());
    }

    @ParameterizedTest
    @ValueSource(strings = {"AROASTALE", "arn:aws:iam::000000000000:role/deleted"})
    void failedAdoptionRestoresHistoricalTrustWithoutRebinding(String principal) {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":7200}"), ctx());
        String roleId = realIam.getRole("app-role").getRoleId();
        String historical = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"sts:AssumeRole\",\"Principal\":{\"AWS\":\"" + principal + "\"}}]}";
        realIam.restoreAssumeRolePolicy("app-role", historical, roleId);
        String policyArn = "arn:aws:iam::" + ACCOUNT_ID + ":policy/missing";

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r,
                props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":14400,"
                        + "\"AssumeRolePolicyDocument\":" + EMPTY_TRUST + ","
                        + "\"ManagedPolicyArns\":[\"" + policyArn + "\"]}"), ctx()));

        assertEquals("NoSuchEntity", failure.getErrorCode());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals(roleId, realIam.getRole("app-role").getRoleId());
        assertEquals(historical, realIam.getRole("app-role").getAssumeRolePolicyDocument());
        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());
        assertTrue(realIam.getRole("app-role").getAttachedPolicyArns().isEmpty());
    }

    @Test
    void stackRollbackRestoresDurationFromSerializedResource() throws Exception {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":7200}"), ctx());
        Map<String, String> originalAttributes = new HashMap<>(r.getAttributes());
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":14400}"), ctx());
        assertEquals(14400, realIam.getRole("app-role").getMaxSessionDuration());
        ObjectMapper storageMapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        StackResource restored = storageMapper.readValue(storageMapper.writeValueAsString(r), StackResource.class);
        assertTrue(owner.rollbackUpdate(restored));
        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());
        assertEquals(originalAttributes, restored.getAttributes());
        assertFalse(owner.retainsFailedUpdateState(restored));
        assertFalse(owner.rollbackUpdate(restored));
    }

    /** A context of an update whose previous template declared {@code prior}. */
    private ProvisionContext update(String prior) {
        return new ProvisionContext(ctx().engine(), "us-east-1", ACCOUNT_ID, "test-stack", "app-role", event -> {},
                props(prior));
    }

    @Test
    void aNewRoleThatCannotBeTakenAwayAgainIsOwedADelete() {
        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAold");
        IamRole created = stubCreate("new-role");
        when(iam.getRole("new-role")).thenReturn(created);
        doThrow(new AwsException("NoSuchEntity", "no such policy", 404)).when(iam)
                .attachRolePolicy("new-role", "arn:aws:iam::aws:policy/None");
        doThrow(new AwsException("ServiceFailure", "try again", 500)).when(iam)
                .deleteRole("new-role", "AROAnew-role");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"RoleName": "new-role", "ManagedPolicyArns": ["arn:aws:iam::aws:policy/None"]}
                """), update("{\"RoleName\":\"app-role\"}")));

        assertEquals("app-role", r.getPhysicalId());
        assertEquals("AROAold", r.getAttributes().get("RoleId"));
        assertEquals(Set.of("new-role"), ReplacementCleanup.owedPhysicalIds(r));
    }

    @Test
    void updateChangesTheDescriptionAndEmptiesOneTheTemplateDropped() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String first = "{\"RoleName\":\"app-role\",\"Description\":\"first\"}";
        String second = "{\"RoleName\":\"app-role\",\"Description\":\"second\"}";
        owner.provision(r, props(first), ctx());
        String roleId = realIam.getRole("app-role").getRoleId();

        owner.provision(r, props(second), update(first));
        assertEquals("second", realIam.getRole("app-role").getDescription());

        owner.provision(r, props("{\"RoleName\":\"app-role\"}"), update(second));
        assertEquals("", realIam.getRole("app-role").getDescription());
        assertEquals(roleId, realIam.getRole("app-role").getRoleId());
        assertEquals(3600, realIam.getRole("app-role").getMaxSessionDuration());
    }

    @Test
    void updateLeavesADescriptionTheStackNeverDeclared() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String undescribed = "{\"RoleName\":\"app-role\"}";
        owner.provision(r, props(undescribed), ctx());

        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":7200}"), update(undescribed));
        assertNull(realIam.getRole("app-role").getDescription());
        assertTrue(owner.rollbackUpdate(r));
        assertNull(realIam.getRole("app-role").getDescription(), "a role without one is not given an empty one");

        realIam.updateRoleDescription("app-role", "set by hand");
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":7200}"), update(undescribed));
        assertEquals("set by hand", realIam.getRole("app-role").getDescription());
        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());
    }

    @Test
    void failedUpdateRestoresThePriorDescription() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String first = "{\"RoleName\":\"app-role\",\"Description\":\"first\"}";
        owner.provision(r, props(first), ctx());

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r,
                props("{\"RoleName\":\"app-role\",\"Description\":\"second\","
                        + "\"ManagedPolicyArns\":[\"arn:aws:iam::" + ACCOUNT_ID + ":policy/missing\"]}"), update(first)));

        assertEquals("NoSuchEntity", failure.getErrorCode());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals("first", realIam.getRole("app-role").getDescription());
    }

    @Test
    void createStoresTheSigninLimitAndALaterUpdateChangesAndTakesItOff() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String first = "{\"RoleName\":\"app-role\",\"MaxSigninSessionDuration\":7200}";
        String second = "{\"RoleName\":\"app-role\",\"MaxSigninSessionDuration\":14400}";
        owner.provision(r, props(first), ctx());
        String roleId = realIam.getRole("app-role").getRoleId();
        assertEquals(7200, realIam.getRole("app-role").getMaxSigninSessionDuration());
        assertEquals(3600, realIam.getRole("app-role").getMaxSessionDuration());

        owner.provision(r, props(second), update(first));
        assertEquals(14400, realIam.getRole("app-role").getMaxSigninSessionDuration());

        owner.provision(r, props("{\"RoleName\":\"app-role\"}"), update(second));
        assertNull(realIam.getRole("app-role").getMaxSigninSessionDuration());
        assertEquals(roleId, realIam.getRole("app-role").getRoleId());
    }

    @Test
    void updateLeavesASigninLimitTheStackNeverDeclared() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String undeclared = "{\"RoleName\":\"app-role\"}";
        owner.provision(r, props(undeclared), ctx());
        realIam.updateRole("app-role", null, 0, 5400, false, null);

        owner.provision(r, props(undeclared), update(undeclared));

        assertEquals(5400, realIam.getRole("app-role").getMaxSigninSessionDuration());
    }

    private IamRoleCfnProvisioner provisionerRefusing(IamService realIam, String action) {
        CfnResourceAccess access = mock(CfnResourceAccess.class);
        when(access.enforces()).thenReturn(true);
        doThrow(new AwsException("AccessDenied", "The caller may not " + action + ".", 403))
                .when(access).requireIam(eq(action), anyMap());
        return new IamRoleCfnProvisioner(new CfnIam(realIam, access));
    }

    @Test
    void aCallerRefusedCreateRoleCreatesNoRoleWithTheSigninLimit() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner refusing = provisionerRefusing(realIam, "iam:CreateRole");

        AwsException refused = assertThrows(AwsException.class, () -> refusing.provision(resource(),
                props("{\"RoleName\":\"app-role\",\"MaxSigninSessionDuration\":7200}"), ctx()));

        assertEquals("AccessDenied", refused.getErrorCode());
        assertEquals("NoSuchEntity", assertThrows(AwsException.class, () -> realIam.getRole("app-role"))
                .getErrorCode());
    }

    @Test
    void aCallerRefusedUpdateRoleLeavesTheSigninLimitAsItWas() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String first = "{\"RoleName\":\"app-role\",\"MaxSigninSessionDuration\":7200}";
        owner.provision(r, props(first), ctx());
        IamRoleCfnProvisioner refusing = provisionerRefusing(realIam, "iam:UpdateRole");

        AwsException raised = assertThrows(AwsException.class, () -> refusing.provision(r,
                props("{\"RoleName\":\"app-role\",\"MaxSigninSessionDuration\":14400}"), update(first)));
        AwsException removed = assertThrows(AwsException.class,
                () -> refusing.provision(r, props("{\"RoleName\":\"app-role\"}"), update(first)));

        assertEquals("AccessDenied", raised.getErrorCode());
        assertEquals("AccessDenied", removed.getErrorCode());
        assertEquals(7200, realIam.getRole("app-role").getMaxSigninSessionDuration());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "3599", "7776001", "7200.5", "\"invalid\""})
    void signinLimitOutsideTheIamRangeIsRejectedBeforeTouchingIam(String limit) {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                props("{\"RoleName\":\"app-role\",\"MaxSigninSessionDuration\":" + limit + "}"), ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verifyNoInteractions(iam);
    }

    @Test
    void failedUpdateRestoresThePriorSigninLimit() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String first = "{\"RoleName\":\"app-role\",\"MaxSigninSessionDuration\":7200}";
        String missing = "\"ManagedPolicyArns\":[\"arn:aws:iam::" + ACCOUNT_ID + ":policy/missing\"]";
        owner.provision(r, props(first), ctx());

        assertThrows(AwsException.class, () -> owner.provision(r, props("{\"RoleName\":\"app-role\","
                + "\"MaxSigninSessionDuration\":14400," + missing + "}"), update(first)));
        assertEquals(7200, realIam.getRole("app-role").getMaxSigninSessionDuration());

        assertThrows(AwsException.class, () -> owner.provision(r,
                props("{\"RoleName\":\"app-role\"," + missing + "}"), update(first)));
        assertEquals(7200, realIam.getRole("app-role").getMaxSigninSessionDuration());
    }

    @Test
    void failedUpdateThatAddedASigninLimitLeavesTheRoleWithoutOne() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String undeclared = "{\"RoleName\":\"app-role\"}";
        owner.provision(r, props(undeclared), ctx());

        assertThrows(AwsException.class, () -> owner.provision(r, props("{\"RoleName\":\"app-role\","
                + "\"MaxSigninSessionDuration\":10800,\"ManagedPolicyArns\":[\"arn:aws:iam::" + ACCOUNT_ID
                + ":policy/missing\"]}"), update(undeclared)));

        assertNull(realIam.getRole("app-role").getMaxSigninSessionDuration());
    }

    @Test
    void stackRollbackRestoresTheSigninLimitTheRoleHad() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String first = "{\"RoleName\":\"app-role\",\"MaxSigninSessionDuration\":7200}";
        owner.provision(r, props(first), ctx());

        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSigninSessionDuration\":14400}"), update(first));
        assertTrue(owner.rollbackUpdate(r));
        assertEquals(7200, realIam.getRole("app-role").getMaxSigninSessionDuration());

        owner.provision(r, props("{\"RoleName\":\"app-role\"}"), update(first));
        assertNull(realIam.getRole("app-role").getMaxSigninSessionDuration());
        assertTrue(owner.rollbackUpdate(r));
        assertEquals(7200, realIam.getRole("app-role").getMaxSigninSessionDuration());
    }

    @Test
    void stackRollbackTakesOffASigninLimitTheUpdateGaveARoleWithoutOne() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String undeclared = "{\"RoleName\":\"app-role\"}";
        owner.provision(r, props(undeclared), ctx());

        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSigninSessionDuration\":10800}"),
                update(undeclared));
        assertEquals(10800, realIam.getRole("app-role").getMaxSigninSessionDuration());
        assertTrue(owner.rollbackUpdate(r));
        assertNull(realIam.getRole("app-role").getMaxSigninSessionDuration());
    }

    @Test
    void stackRollbackRestoresTheDescriptionUnlessTheSnapshotHasNone() throws Exception {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String first = "{\"RoleName\":\"app-role\",\"Description\":\"first\"}";
        owner.provision(r, props(first), ctx());
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"Description\":\"second\"}"), update(first));
        assertTrue(owner.rollbackUpdate(r));
        assertEquals("first", realIam.getRole("app-role").getDescription());

        owner.provision(r, props("{\"RoleName\":\"app-role\",\"Description\":\"third\"}"), update(first));
        String attribute = "__FlociRoleDurationSnapshot";
        ObjectNode older = (ObjectNode) mapper.readTree(r.getAttributes().get(attribute));
        older.remove("description");
        r.getAttributes().put(attribute, older.toString());
        assertTrue(owner.rollbackUpdate(r));
        assertEquals("third", realIam.getRole("app-role").getDescription());
    }

    @Test
    void stackRollbackRejectsReplacementAndKeepsRecoverySnapshot() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String policyArn = realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":7200,"
                + "\"ManagedPolicyArns\":[\"" + policyArn + "\"]}"), ctx());
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":14400}"), ctx());
        realIam.deleteRole("app-role");
        realIam.createRole("app-role", "/", EMPTY_TRUST, null, 21600, Map.of());
        AwsException refused = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));
        assertTrue(refused.getMessage().contains("was replaced by a different role of the same name"));
        assertEquals(21600, realIam.getRole("app-role").getMaxSessionDuration());
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
        assertTrue(owner.retainsFailedUpdateState(r));
    }

    @Test
    void successfulCommitDiscardsOnlyTheCompletedDurationSnapshot() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":7200}"), ctx());
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":14400}"), ctx());
        owner.completeUpdate(r);
        assertFalse(owner.retainsFailedUpdateState(r));
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":21600}"), ctx());
        assertTrue(owner.rollbackUpdate(r));
        assertEquals(14400, realIam.getRole("app-role").getMaxSessionDuration());
    }

    /** A snapshot stored before the update's changes were recorded cannot tell them from a later edit. */
    @Test
    void durationRestoreFromAnOlderSnapshotDoesNotClaimOtherPolicyChangesWereRolledBack() throws Exception {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":7200}"), ctx());
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"MaxSessionDuration\":14400}"), ctx());
        ObjectNode snapshot = (ObjectNode) mapper.readTree(r.getAttributes().get("__FlociRoleDurationSnapshot"));
        snapshot.remove("changes");
        r.getAttributes().put("__FlociRoleDurationSnapshot", snapshot.toString());
        realIam.putRolePolicy("app-role", "later", EMPTY_TRUST);
        assertFalse(owner.rollbackUpdate(r));
        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());
        assertTrue(owner.retainsFailedUpdateState(r));
        realIam.deleteRolePolicy("app-role", "later");
        assertTrue(owner.rollbackUpdate(r));
    }

    /** One step of the rollback fails, and ContinueUpdateRollback runs it again. */
    @Test
    void retriedRollbackFinishesRestoringTheManagedPolicies() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String before = realIam.createPolicy("before", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String after = realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(before), ctx());
        Map<String, String> originalAttributes = new HashMap<>(r.getAttributes());
        owner.provision(r, managedPolicies(after), ctx());
        assertEquals(List.of(after), realIam.getRole("app-role").getAttachedPolicyArns());
        doThrow(new AwsException("ServiceFailure", "attach failed", 500))
                .doCallRealMethod().when(realIam).attachRolePolicy("app-role", before);

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));
        assertEquals("attach failed", failure.getMessage());
        assertTrue(owner.retainsFailedUpdateState(r));

        assertTrue(owner.rollbackUpdate(r));
        assertEquals(List.of(before), realIam.getRole("app-role").getAttachedPolicyArns());
        assertEquals(originalAttributes, r.getAttributes());
    }

    /** The update of the role itself fails, and its own undo leaves policies behind for the rollback. */
    @Test
    void rollbackRemovesThePoliciesAFailedUpdateCouldNotUndo() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String added = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        Map<String, String> originalAttributes = new HashMap<>(r.getAttributes());
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .doCallRealMethod().when(realIam).detachRolePolicy("app-role", added);
        doThrow(new AwsException("ServiceFailure", "delete failed", 500))
                .doCallRealMethod().when(realIam).deleteRolePolicy("app-role", "first");

        assertThrows(AwsException.class, () -> owner.provision(r, props("""
                {"RoleName": "app-role", "ManagedPolicyArns": ["%s"], "Policies": [
                  {"PolicyName": "first", "PolicyDocument": %s},
                  {"PolicyName": "second", "PolicyDocument": {"Statement": "invalid"}}]}
                """.formatted(added, MANAGED_POLICY)), ctx()));
        assertEquals(List.of(added), realIam.getRole("app-role").getAttachedPolicyArns());
        assertEquals(List.of("first"), realIam.listRolePolicies("app-role"));

        assertTrue(owner.rollbackUpdate(r));
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
        assertEquals(List.of(), realIam.listRolePolicies("app-role"));
        assertEquals(originalAttributes, r.getAttributes());
    }

    /** Putting the large document back while the other one is still large would exceed the role's quota. */
    @Test
    void rollbackRestoresInlinePoliciesWithinTheQuota() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String large = MANAGED_POLICY.replace("\"Effect\"", "\"Sid\":\"" + "x".repeat(8_000) + "\",\"Effect\"");
        String template = "{\"RoleName\":\"app-role\",\"Policies\":["
                + "{\"PolicyName\":\"a\",\"PolicyDocument\":%s},{\"PolicyName\":\"b\",\"PolicyDocument\":%s}]}";
        StackResource r = resource();
        owner.provision(r, props(template.formatted(large, MANAGED_POLICY)), ctx());
        owner.provision(r, props(template.formatted(MANAGED_POLICY, large)), ctx());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(Map.of("a", large, "b", MANAGED_POLICY), realIam.getRole("app-role").getInlinePolicies());
    }

    /**
     * The failed update removes what it changed first, so a refused restore leaves the role without the
     * policy. One it wrote as it was before is not taken off at all.
     */
    @ParameterizedTest
    @CsvSource({"s3:PutObject, false", "s3:GetObject, true"})
    void rollbackRestoresAnInlinePolicyTheFailedUpdateCouldNotPutBack(String action, boolean stays) {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String template = """
                {"RoleName": "app-role", "Policies": [{"PolicyName": "app", "PolicyDocument": %s}%s]}
                """;
        StackResource r = resource();
        owner.provision(r, props(template.formatted(MANAGED_POLICY, "")), ctx());
        String original = realIam.getRolePolicy("app-role", "app");
        doThrow(new AwsException("LimitExceeded", "update refused", 409))
                .when(realIam).putRolePolicy(eq("app-role"), eq("second"), any());
        doThrow(new AwsException("LimitExceeded", "restore refused", 409)).doCallRealMethod()
                .when(realIam).restoreRolePolicy("app-role", "app", original);
        assertThrows(AwsException.class, () -> owner.provision(r, props(template.formatted(
                MANAGED_POLICY.replace("s3:GetObject", action),
                ", {\"PolicyName\": \"second\", \"PolicyDocument\": " + MANAGED_POLICY + "}")), ctx()));
        assertEquals(stays ? List.of("app") : List.of(), realIam.listRolePolicies("app-role"));

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(original, realIam.getRolePolicy("app-role", "app"));
    }

    /** The policy the update detached is deleted, and another one takes its ARN before the rollback. */
    @Test
    void rollbackDoesNotAttachAPolicyRecreatedUnderTheSameArn() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String arn = realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(arn), ctx());
        owner.provision(r, managedPolicies(), ctx());
        realIam.deletePolicy(arn);
        realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY.replace("s3:GetObject", "*"), Map.of());

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("Policy " + arn + " was replaced by a different policy of the same ARN; "
                + "refusing to restore it on role app-role.", failure.getMessage());
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
        assertTrue(owner.retainsFailedUpdateState(r));
    }

    /** Someone deletes the role while its creation fails, and in one case creates another one of that name. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedCreateDoesNotDeleteARoleThatReplacedItsOwn(boolean recreated) {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        StackResource r = resource();
        doAnswer(call -> {
            realIam.deleteRole("app-role");
            if (recreated) {
                realIam.createRole("app-role", "/", EMPTY_TRUST, "another", 3600, Map.of(), null);
            }
            throw new AwsException("ServiceFailure", "attach failed", 500);
        }).when(realIam).attachRolePolicy("app-role", MISSING_ARN);

        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));

        AwsException failure = assertThrows(AwsException.class,
                () -> owner.provision(r, managedPolicies(MISSING_ARN), ctx()));

        assertEquals("attach failed", failure.getMessage());
        String refusal = recreated ? "EntityAlreadyExists" : "NoSuchEntity";
        assertEquals(List.of(refusal, refusal), Arrays.stream(failure.getSuppressed())
                .map(suppressed -> ((AwsException) suppressed).getErrorCode()).toList());
        assertEquals("true", r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
        // The resource stays owned, so the stack rollback deletes it next.
        owner.delete(r, "us-east-1");
        if (recreated) {
            assertEquals("another", realIam.getRole("app-role").getDescription());
        }
    }

    /** Someone attached another policy of the same ARN after the update, which is not the update's to detach. */
    @Test
    void rollbackKeepsAPolicyRecreatedAndAttachedAfterTheUpdate() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String arn = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, described("before", 7200), ctx());
        owner.provision(r, described("after", 14400, arn), ctx());
        reattachRecreated(realIam, "added", arn);

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("EntityAlreadyExists", failure.getErrorCode());
        assertEquals("Policy " + arn + " was replaced by a different policy of the same ARN; "
                + "refusing to detach it from role app-role.", failure.getMessage());
        IamRole role = realIam.getRole("app-role");
        assertEquals(List.of(arn), role.getAttachedPolicyArns());
        assertEquals("before", role.getDescription());
        assertEquals(7200, role.getMaxSessionDuration());
        assertTrue(owner.retainsFailedUpdateState(r));
    }

    /** Someone attaches the policy while the update runs, so the update finds it there and adds nothing. */
    @Test
    void rollbackKeepsAPolicyAttachedByAnotherCallerWhileTheUpdateRan() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String arn = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, described("same", 7200), ctx());
        doAnswer(call -> {
            realIam.attachRolePolicy("app-role", arn);
            return call.callRealMethod();
        }).doCallRealMethod().when(realIam)
                .updateRole(eq("app-role"), isNull(), eq(14400), isNull(), eq(false), any());
        owner.provision(r, described("same", 14400, arn), ctx());

        assertTrue(owner.rollbackUpdate(r));

        IamRole role = realIam.getRole("app-role");
        assertEquals(List.of(arn), role.getAttachedPolicyArns());
        assertEquals(7200, role.getMaxSessionDuration());
    }

    private static void reattachRecreated(IamService iam, String name, String arn) {
        iam.detachRolePolicy("app-role", arn);
        iam.deletePolicy(arn);
        iam.createPolicy(name, "/", null, MANAGED_POLICY, Map.of());
        iam.attachRolePolicy("app-role", arn);
    }

    /** A snapshot an older version stored has no ID to check, so the attached policy is detached as before. */
    @Test
    void rollbackFromASnapshotWithoutAttachedPolicyIdsDetachesThePolicy() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String arn = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        owner.provision(r, managedPolicies(arn), ctx());
        ObjectNode snapshot = (ObjectNode) mapper.readTree(r.getAttributes().get("__FlociRoleDurationSnapshot"));
        assertEquals(realIam.getPolicy(arn).getPolicyId(),
                JsonNodes.asText(snapshot.path("attachedPolicyIds").path(arn)));
        snapshot.remove("attachedPolicyIds");
        r.getAttributes().put("__FlociRoleDurationSnapshot", snapshot.toString());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    /** Without the boundary the update set, the recreated policy would grant more than when it was attached. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollbackKeepsTheBoundaryOfTheUpdateWhileARecreatedPolicyIsAttached(boolean hadBoundary) {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String removed = realIam.createPolicy("removed", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String added = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String before = hadBoundary
                ? realIam.createPolicy("before", "/", null, MANAGED_POLICY, Map.of()).getArn() : null;
        String after = realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, limitedRole(removed, before, "old"), ctx());
        owner.provision(r, limitedRole(added, after, "new"), ctx());
        reattachRecreated(realIam, "added", added);

        assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        IamRole role = realIam.getRole("app-role");
        assertEquals(after, role.getPermissionsBoundaryArn());
        // Nothing the role had returns before all the update added is off, also without a boundary to wait for.
        assertEquals(List.of(added), role.getAttachedPolicyArns());
        assertEquals(List.of(), realIam.listRolePolicies("app-role"));

        realIam.detachRolePolicy("app-role", added);
        assertTrue(owner.rollbackUpdate(r));
        assertRestored(realIam, before, removed);
    }

    /** The policies the boundary limited would grant more under another boundary, or under none. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollbackHoldsRemovedPoliciesBackUntilTheirBoundaryIsRestored(boolean replacedBoundary) {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String removed = realIam.createPolicy("removed", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String added = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String before = realIam.createPolicy("before", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String after = replacedBoundary
                ? realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn() : null;
        StackResource r = resource();
        owner.provision(r, limitedRole(removed, before, "old"), ctx());
        owner.provision(r, limitedRole(added, after, "new"), ctx());
        doThrow(new AwsException("ServiceFailure", "boundary refused", 500)).doCallRealMethod()
                .when(realIam).restoreRolePermissionsBoundary(eq("app-role"), eq(before), any());

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("boundary refused", failure.getMessage());
        IamRole role = realIam.getRole("app-role");
        assertEquals(after, role.getPermissionsBoundaryArn());
        assertEquals(List.of(), role.getAttachedPolicyArns());
        assertEquals(List.of(), realIam.listRolePolicies("app-role"));

        assertTrue(owner.rollbackUpdate(r));
        assertRestored(realIam, before, removed);
    }

    /** The template's boundary, or nothing for a role without one, as an empty one is refused. */
    private static String boundaryProperty(String boundary) {
        return boundary == null ? "" : "\"PermissionsBoundary\": \"" + boundary + "\",";
    }

    private JsonNode limitedRole(String managedArn, String boundary, String inlineName) {
        return props("""
                {"RoleName": "app-role", "ManagedPolicyArns": ["%s"], %s "Policies": [
                  {"PolicyName": "%s", "PolicyDocument": %s}]}
                """.formatted(managedArn, boundaryProperty(boundary), inlineName, MANAGED_POLICY));
    }

    private static void assertRestored(IamService iam, String boundary, String managedArn) {
        IamRole role = iam.getRole("app-role");
        assertEquals(boundary, role.getPermissionsBoundaryArn());
        assertEquals(List.of(managedArn), role.getAttachedPolicyArns());
        assertEquals(List.of("old"), iam.listRolePolicies("app-role"));
    }

    private JsonNode inlinePolicies(String name, String document) {
        return props("""
                {"RoleName": "app-role", "Policies": [{"PolicyName": "%s", "PolicyDocument": %s}]}
                """.formatted(name, document));
    }

    private JsonNode boundedRole(String boundary, String managedArn) {
        return props("""
                {"RoleName": "app-role", "PermissionsBoundary": "%s", "ManagedPolicyArns": [%s]}
                """.formatted(boundary, managedArn.isEmpty() ? "" : "\"" + managedArn + "\""));
    }

    /** Someone replaces the role and attaches the same policy to the new one, just before a write of the update. */
    @Test
    void failedUpdateLeavesARoleRecreatedUnderTheSameNameAlone() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String arn = realIam.createPolicy("shared", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        String roleId = realIam.getRole("app-role").getRoleId();
        // The first two writes, of the tags and the attachment, still find the original role.
        doCallRealMethod().doCallRealMethod().doAnswer(call -> {
            realIam.detachRolePolicy("app-role", arn);
            realIam.deleteRole("app-role");
            realIam.createRole("app-role", "/", EMPTY_TRUST, null, 3600, Map.of(), null);
            realIam.attachRolePolicy("app-role", arn);
            return call.callRealMethod();
        }).doCallRealMethod().when(realIam).withVerifiedRole(eq("app-role"), eq(roleId), any());

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r, props("""
                {"RoleName": "app-role", "ManagedPolicyArns": ["%s"], "Policies": [
                  {"PolicyName": "app", "PolicyDocument": %s}]}
                """.formatted(arn, MANAGED_POLICY)), ctx()));

        assertEquals("EntityAlreadyExists", failure.getErrorCode());
        IamRole recreated = realIam.getRole("app-role");
        assertNotEquals(roleId, recreated.getRoleId());
        assertEquals(List.of(arn), recreated.getAttachedPolicyArns());
        assertEquals(Map.of(), recreated.getInlinePolicies());
        assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));
        assertEquals(List.of(arn), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    @Test
    void failedUpdateKeepsAPolicyRecreatedAndAttachedWhileItRan() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String arn = realIam.createPolicy("shared", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, described("before", 7200), ctx());
        doAnswer(call -> {
            reattachRecreated(realIam, "shared", arn);
            throw new AwsException("ServiceFailure", "attach failed", 500);
        }).when(realIam).attachRolePolicy("app-role", MISSING_ARN);

        AwsException failure = assertThrows(AwsException.class,
                () -> owner.provision(r, described("after", 14400, arn, MISSING_ARN), ctx()));

        assertEquals("attach failed", failure.getMessage());
        IamRole role = realIam.getRole("app-role");
        assertEquals(List.of(arn), role.getAttachedPolicyArns());
        assertEquals("Policy " + arn + " was replaced by a different policy of the same ARN; "
                + "refusing to detach it from role app-role.", failure.getSuppressed()[0].getMessage());
        assertEquals("before", role.getDescription());
        assertEquals(7200, role.getMaxSessionDuration());

        realIam.detachRolePolicy("app-role", arn);
        assertTrue(owner.rollbackUpdate(r));
    }

    /** The failed update already undid itself, so a policy attached afterwards is not its own. */
    @Test
    void rollbackKeepsAPolicyAttachedAfterTheFailedUpdateUndidItself() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String arn = realIam.createPolicy("shared", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        assertThrows(AwsException.class, () -> owner.provision(r, managedPolicies(arn, MISSING_ARN), ctx()));
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
        realIam.attachRolePolicy("app-role", arn);

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(List.of(arn), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    /**
     * The document the update wrote would grant more without the boundary the update set, so it is off the role
     * before that boundary goes, and stays off when the old document cannot be put back.
     */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollbackLeavesNoDocumentOfTheUpdateUnderAnotherBoundaryWhenAnInlinePolicyCannotBePutBack(
            boolean hadBoundary) {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String before = hadBoundary
                ? realIam.createPolicy("before", "/", null, MANAGED_POLICY, Map.of()).getArn() : null;
        String after = realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String removed = realIam.createPolicy("removed", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String template = """
                {"RoleName": "app-role", %s "ManagedPolicyArns": [%s], "Policies": [
                  {"PolicyName": "a", "PolicyDocument": %s}, {"PolicyName": "b", "PolicyDocument": %s}]}
                """;
        String updated = MANAGED_POLICY.replace("s3:GetObject", "s3:PutObject");
        StackResource r = resource();
        owner.provision(r, props(template.formatted(boundaryProperty(before), "\"" + removed + "\"",
                MANAGED_POLICY, MANAGED_POLICY)), ctx());
        Map<String, String> original = Map.copyOf(realIam.getRole("app-role").getInlinePolicies());
        owner.provision(r, props(template.formatted(boundaryProperty(after), "", updated, updated)), ctx());
        assertEquals(after, realIam.getRole("app-role").getPermissionsBoundaryArn());
        doThrow(new AwsException("LimitExceeded", "restore refused", 409)).doCallRealMethod()
                .when(realIam).restoreRolePolicy("app-role", "b", original.get("b"));
        clearInvocations(realIam);

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("restore refused", failure.getMessage());
        InOrder order = inOrder(realIam);
        order.verify(realIam).deleteRolePolicy("app-role", "b");
        if (hadBoundary) {
            order.verify(realIam).restoreRolePermissionsBoundary(eq("app-role"), eq(before), anyString());
        } else {
            order.verify(realIam).deleteRolePermissionsBoundary(eq("app-role"), anyString());
        }
        order.verify(realIam).restoreRolePolicy("app-role", "a", original.get("a"));
        IamRole role = realIam.getRole("app-role");
        assertEquals(before, role.getPermissionsBoundaryArn());
        assertEquals(Map.of("a", original.get("a")), role.getInlinePolicies());
        assertEquals(List.of(removed), role.getAttachedPolicyArns());
        assertTrue(owner.retainsFailedUpdateState(r));

        assertTrue(owner.rollbackUpdate(r));
        role = realIam.getRole("app-role");
        assertEquals(before, role.getPermissionsBoundaryArn());
        assertEquals(original, role.getInlinePolicies());
        assertEquals(List.of(removed), role.getAttachedPolicyArns());
    }

    /** As for the stack rollback, when the update fails on the role itself. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void failedUpdateLeavesNoDocumentOfItsOwnUnderAnotherBoundaryWhenAnInlinePolicyCannotBePutBack(
            boolean hadBoundary) {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String before = hadBoundary
                ? realIam.createPolicy("before", "/", null, MANAGED_POLICY, Map.of()).getArn() : null;
        String after = realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String template = """
                {"RoleName": "app-role", %s "Policies": [
                  {"PolicyName": "app", "PolicyDocument": %s}%s]}
                """;
        StackResource r = resource();
        owner.provision(r, props(template.formatted(boundaryProperty(before), MANAGED_POLICY, "")), ctx());
        String original = realIam.getRolePolicy("app-role", "app");
        doThrow(new AwsException("LimitExceeded", "update refused", 409))
                .when(realIam).putRolePolicy(eq("app-role"), eq("second"), any());
        doThrow(new AwsException("LimitExceeded", "restore refused", 409)).doCallRealMethod()
                .when(realIam).restoreRolePolicy("app-role", "app", original);

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r, props(template.formatted(
                boundaryProperty(after), MANAGED_POLICY.replace("s3:GetObject", "s3:PutObject"),
                ", {\"PolicyName\": \"second\", \"PolicyDocument\": " + MANAGED_POLICY + "}")), ctx()));

        assertEquals("update refused", failure.getMessage());
        assertEquals("restore refused", failure.getSuppressed()[0].getMessage());
        verify(realIam).putRolePermissionsBoundary(eq("app-role"), eq(after), anyString());
        assertEquals(before, realIam.getRole("app-role").getPermissionsBoundaryArn());
        assertEquals(Map.of(), realIam.getRole("app-role").getInlinePolicies());

        assertTrue(owner.rollbackUpdate(r));
        assertEquals(before, realIam.getRole("app-role").getPermissionsBoundaryArn());
        assertEquals(original, realIam.getRolePolicy("app-role", "app"));
    }

    /** A tag key only the last update adds goes, and the value of the one whose rollback was skipped stays. */
    @Test
    void failedUpdateAfterASkippedRollbackRemovesTheTagsItAdded() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String template = """
                {"RoleName": "app-role", "Tags": [%s], "ManagedPolicyArns": [%s]}
                """;
        StackResource r = resource();
        owner.provision(r, props(template.formatted("{\"Key\": \"team\", \"Value\": \"first\"}", "")), ctx());
        owner.provision(r, props(template.formatted("{\"Key\": \"team\", \"Value\": \"skipped\"}", "")), ctx());

        assertThrows(AwsException.class, () -> owner.provision(r, props(template.formatted(
                "{\"Key\": \"env\", \"Value\": \"prod\"}", "\"" + MISSING_ARN + "\"")), ctx()));

        assertEquals(Map.of("team", "skipped"), realIam.listRoleTags("app-role"));
        assertTrue(owner.rollbackUpdate(r));
        assertEquals(Map.of("team", "skipped"), realIam.listRoleTags("app-role"));
    }

    /** The update removes the boundary, and attaches the same policy once another caller recreated it. */
    @Test
    void rollbackDoesNotUseABoundaryRecreatedBeforeTheUpdateAttachedIt() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String arn = realIam.createPolicy("shared", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"PermissionsBoundary\":\"" + arn + "\"}"), ctx());
        doAnswer(call -> {
            call.callRealMethod();
            realIam.deletePolicy(arn);
            return realIam.createPolicy("shared", "/", null, MANAGED_POLICY, Map.of());
        }).when(realIam).deleteRolePermissionsBoundary(eq("app-role"), any());
        owner.provision(r, managedPolicies(arn), ctx());

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("Policy " + arn + " was replaced by a different policy of the same ARN; "
                + "refusing to restore it on role app-role.", failure.getMessage());
        IamRole role = realIam.getRole("app-role");
        assertEquals(List.of(), role.getAttachedPolicyArns());
        assertNull(role.getPermissionsBoundaryArn());
    }

    @Test
    void rollbackDoesNotUseABoundaryRecreatedUnderTheSameArn() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String arn = realIam.createPolicy("boundary", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String other = realIam.createPolicy("other", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String template = "{\"RoleName\":\"app-role\",\"PermissionsBoundary\":\"%s\"}";
        StackResource r = resource();
        owner.provision(r, props(template.formatted(arn)), ctx());
        owner.provision(r, props(template.formatted(other)), ctx());
        realIam.deletePolicy(arn);
        realIam.createPolicy("boundary", "/", null, MANAGED_POLICY.replace("s3:GetObject", "*"), Map.of());

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("EntityAlreadyExists", failure.getErrorCode());
        assertEquals("Policy " + arn + " was replaced by a different policy of the same ARN; "
                + "refusing to restore it on role app-role.", failure.getMessage());
        assertEquals(other, realIam.getRole("app-role").getPermissionsBoundaryArn());
    }

    /** A policy that cannot be put back must not leave the role without its boundary. */
    @Test
    void rollbackRestoresTheBoundaryWhenAPolicyIsRefused() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String arn = realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String boundary = realIam.createPolicy("boundary", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, props("""
                {"RoleName": "app-role", "ManagedPolicyArns": ["%s"], "PermissionsBoundary": "%s"}
                """.formatted(arn, boundary)), ctx());
        owner.provision(r, managedPolicies(), ctx());
        assertNull(realIam.getRole("app-role").getPermissionsBoundaryArn());
        realIam.deletePolicy(arn);
        realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY, Map.of());

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("EntityAlreadyExists", failure.getErrorCode());
        assertEquals(boundary, realIam.getRole("app-role").getPermissionsBoundaryArn());
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    @Test
    void rollbackKeepsChangesMadeAfterTheUpdateAndUndoesTheRest() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String added = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String template = """
                {"RoleName": "app-role", "ManagedPolicyArns": [%s], "Policies": [
                  {"PolicyName": "app", "PolicyDocument": %s}]}
                """;
        String later = MANAGED_POLICY.replace("s3:GetObject", "s3:ListBucket");
        StackResource r = resource();
        owner.provision(r, props(template.formatted("", MANAGED_POLICY)), ctx());
        owner.provision(r, props(template.formatted("\"" + added + "\"",
                MANAGED_POLICY.replace("s3:GetObject", "s3:PutObject"))), ctx());
        realIam.putRolePolicy("app-role", "app", later);

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("ConcurrentModification", failure.getErrorCode());
        assertEquals("Cannot restore the inline policy app of role app-role because it was changed after the update.",
                failure.getMessage());
        assertEquals(later, realIam.getRolePolicy("app-role", "app"));
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    /** The update changed only the duration, so the policies someone edits meanwhile are not its to restore. */
    @Test
    void rollbackLeavesPoliciesTheUpdateDidNotChangeAlone() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String arn = realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String template = """
                {"RoleName": "app-role", "MaxSessionDuration": %d, "ManagedPolicyArns": ["%s"], "Policies": [
                  {"PolicyName": "app", "PolicyDocument": %s}]}
                """;
        String later = MANAGED_POLICY.replace("s3:GetObject", "s3:ListBucket");
        StackResource r = resource();
        owner.provision(r, props(template.formatted(7200, arn, MANAGED_POLICY)), ctx());
        owner.provision(r, props(template.formatted(14400, arn, MANAGED_POLICY)), ctx());
        realIam.putRolePolicy("app-role", "app", later);
        realIam.detachRolePolicy("app-role", arn);

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());
        assertEquals(later, realIam.getRolePolicy("app-role", "app"));
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    /** Other tags took the room of the one the update removed, so IAM refuses to put it back. */
    @Test
    void rollbackDetachesThePolicyWhenATagCannotBeRestored() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String arn = realIam.createPolicy("app-policy", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, props("""
                {"RoleName": "app-role", "MaxSessionDuration": 7200, "Tags": [{"Key": "team", "Value": "prior"}]}
                """), ctx());
        owner.provision(r, managedPolicies(arn), ctx());
        Map<String, String> others = new HashMap<>();
        for (int i = 0; i < 50; i++) {
            others.put("other-" + i, "value");
        }
        realIam.tagRole("app-role", others);

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("LimitExceeded", failure.getErrorCode());
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());

        realIam.untagRole("app-role", List.of("other-0"));
        assertTrue(owner.rollbackUpdate(r));
        assertEquals("prior", realIam.listRoleTags("app-role").get("team"));
    }

    @Test
    void rollbackKeepsADescriptionChangedAfterTheUpdateAndUndoesTheRest() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String added = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, described("before", 7200), ctx());
        owner.provision(r, described("after", 14400, added), ctx());
        realIam.updateRoleDescription("app-role", "later");

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("ConcurrentModification", failure.getErrorCode());
        assertEquals("Cannot restore the description of role app-role because it was changed after the update.",
                failure.getMessage());
        IamRole role = realIam.getRole("app-role");
        assertEquals("later", role.getDescription());
        assertEquals(7200, role.getMaxSessionDuration());
        assertEquals(List.of(), role.getAttachedPolicyArns());
        assertTrue(owner.retainsFailedUpdateState(r));
    }

    @Test
    void rollbackLeavesADescriptionTheUpdateDidNotChangeAlone() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, described("same", 7200), ctx());
        owner.provision(r, described("same", 14400), ctx());
        realIam.updateRoleDescription("app-role", "later");

        assertTrue(owner.rollbackUpdate(r));

        assertEquals("later", realIam.getRole("app-role").getDescription());
        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());
    }

    @Test
    void retriedRollbackAcceptsThatTheFirstOneTookTheAddedDescriptionAway() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String added = realIam.createPolicy("added", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, described(null, 7200), ctx());
        owner.provision(r, described("added", 7200, added), ctx());
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .doCallRealMethod().when(realIam).detachRolePolicy("app-role", added);

        assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));
        assertNull(realIam.getRole("app-role").getDescription());

        assertTrue(owner.rollbackUpdate(r));
        assertNull(realIam.getRole("app-role").getDescription());
        assertEquals(List.of(), realIam.getRole("app-role").getAttachedPolicyArns());
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"", "before"})
    void failedUpdateOfTheRoleItselfRestoresTheDescription(String before) {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, described(before, 7200), ctx());

        assertThrows(AwsException.class, () -> owner.provision(r, described("after", 14400,
                "arn:aws:iam::" + ACCOUNT_ID + ":policy/missing"), ctx()));

        assertEquals(before, realIam.getRole("app-role").getDescription());
        assertEquals(7200, realIam.getRole("app-role").getMaxSessionDuration());
        assertTrue(owner.rollbackUpdate(r));
        assertEquals(before, realIam.getRole("app-role").getDescription());
    }

    /** The failed update could not put the description back, so the stack rollback does. */
    @Test
    void rollbackRestoresTheDescriptionAFailedUpdateCouldNotPutBack() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, described("before", 7200), ctx());
        String roleId = realIam.getRole("app-role").getRoleId();
        doThrow(new AwsException("ServiceFailure", "restore failed", 500))
                .doCallRealMethod().when(realIam).restoreRoleDescription("app-role", "before", roleId);

        assertThrows(AwsException.class, () -> owner.provision(r, described("after", 7200,
                "arn:aws:iam::" + ACCOUNT_ID + ":policy/missing"), ctx()));
        assertEquals("after", realIam.getRole("app-role").getDescription());

        assertTrue(owner.rollbackUpdate(r));
        assertEquals("before", realIam.getRole("app-role").getDescription());
    }

    /** CloudFormation counts a skipped resource as updated: the next update goes back to what it found. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollbackAfterASkippedOneRestoresWhatTheUpdateFound(boolean failed) {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, described("first", 7200), ctx());
        owner.provision(r, described("skipped", 10800), ctx());
        if (failed) {
            assertThrows(AwsException.class, () -> owner.provision(r, described("next", 7200,
                    "arn:aws:iam::" + ACCOUNT_ID + ":policy/missing"), ctx()));
            assertEquals("skipped", realIam.getRole("app-role").getDescription());
        } else {
            owner.provision(r, described("next", 7200), ctx());
        }

        assertTrue(owner.rollbackUpdate(r));

        assertEquals("skipped", realIam.getRole("app-role").getDescription());
        assertEquals(10800, realIam.getRole("app-role").getMaxSessionDuration());
        assertFalse(owner.retainsFailedUpdateState(r));
    }

    /** An update refused at its first write changed nothing, so the undo of the skipped one is owed as before. */
    @Test
    void updateRefusedAtItsFirstWriteKeepsWhatASkippedRollbackOwes() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, described("first", 7200), ctx());
        owner.provision(r, described("skipped", 7200), ctx());
        String owed = r.getAttributes().get("__FlociRoleDurationSnapshot");
        doThrow(new AwsException("MalformedPolicyDocument", "trust refused", 400))
                .when(realIam).updateAssumeRolePolicy(eq("app-role"), any(), any());

        assertThrows(AwsException.class, () -> owner.provision(r, described("next", 7200), ctx()));

        // The same string, as that is how the dispatcher tells that the update recorded nothing.
        assertSame(owed, r.getAttributes().get("__FlociRoleDurationSnapshot"));
        assertEquals("skipped", realIam.getRole("app-role").getDescription());
        assertTrue(owner.rollbackUpdate(r));
        assertEquals("first", realIam.getRole("app-role").getDescription());
    }

    @Test
    void updateThatCreatesTheRoleAgainOwesNoUndoOfASkippedOne() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, described("first", 7200), ctx());
        owner.provision(r, described("skipped", 7200), ctx());
        realIam.deleteRole("app-role");

        owner.provision(r, described("next", 7200), ctx());

        assertFalse(owner.retainsFailedUpdateState(r));
        assertEquals("next", realIam.getRole("app-role").getDescription());
    }

    @Test
    void updateToAnEmptyDescriptionSetsItOnARoleWithoutOne() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, described(null, 7200), ctx());

        owner.provision(r, described("", 7200), ctx());

        assertEquals("", realIam.getRole("app-role").getDescription());
        assertTrue(owner.rollbackUpdate(r));
    }

    /** A snapshot of an older version holds the prior description, but not the one the update wrote. */
    @Test
    void rollbackOfAnOlderSnapshotRestoresTheDescriptionItHolds() throws Exception {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, described("before", 7200), ctx());
        owner.provision(r, described("after", 7200), ctx());
        String attribute = "__FlociRoleDurationSnapshot";
        ObjectNode older = (ObjectNode) mapper.readTree(r.getAttributes().get(attribute));
        older.withObject("/changes").remove("description");
        r.getAttributes().put(attribute, older.toString());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals("before", realIam.getRole("app-role").getDescription());
    }

    private JsonNode described(String description, int duration, String... managedPolicyArns) {
        ObjectNode properties = mapper.createObjectNode().put("RoleName", "app-role")
                .put("MaxSessionDuration", duration);
        if (description != null) {
            properties.put("Description", description);
        }
        properties.set("ManagedPolicyArns", mapper.valueToTree(managedPolicyArns));
        return properties;
    }

    private JsonNode managedPolicies(String... arns) {
        return mapper.valueToTree(Map.of("RoleName", "app-role", "ManagedPolicyArns", List.of(arns)));
    }

    @Test
    void inlinePoliciesArePutOnTheRoleWithResolvedDocuments() {
        stubCreate("app-role");
        StackResource r = resource();

        provisioner.provision(r, props("""
                {
                  "RoleName": "app-role",
                  "Policies": [
                    {"PolicyName": "bucket-read",
                     "PolicyDocument": {"Version": "2012-10-17", "Statement": []}},
                    {"PolicyName": "log-write",
                     "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                  ]
                }
                """), ctx());

        assertEquals("app-role", r.getPhysicalId());
        InOrder order = inOrder(iam);
        order.verify(iam).putRolePolicy("app-role", "bucket-read", EMPTY_TRUST);
        order.verify(iam).putRolePolicy("app-role", "log-write", EMPTY_TRUST);
    }

    @Test
    void inlinePolicyPassesThroughAlreadySerializedPolicyDocumentString() {
        // Same failure mode as #2317: CDK can emit an inline PolicyDocument as an
        // already-serialized JSON string (e.g. via Fn::Join). resolveNode collapses that to a
        // TextNode whose toString() re-quotes/escapes the JSON; the policy must be stored verbatim.
        stubCreate("app-role");
        StackResource r = resource();
        String serialized = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";
        JsonNode props = props(String.format("""
                {
                  "RoleName": "app-role",
                  "Policies": [
                    {"PolicyName": "serialized-doc",
                     "PolicyDocument": "%s"}
                  ]
                }
                """, serialized.replace("\"", "\\\"")));

        provisioner.provision(r, props, ctx());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<String> docCaptor = ArgumentCaptor.forClass(String.class);
        verify(iam).putRolePolicy(eq("app-role"), eq("serialized-doc"), docCaptor.capture());
        assertEquals(serialized, docCaptor.getValue());
    }

    @Test
    void inlinePolicyWithoutANameFailsTheResource() {
        // PolicyName is required on AWS::IAM::Role Policies. Generating one gave the same policy a
        // fresh name on every execution, so an update accumulated copies instead of replacing it.
        stubCreate("app-role");
        StackResource r = resource();

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {
                  "RoleName": "app-role",
                  "Policies": [{"PolicyDocument": {"Version": "2012-10-17", "Statement": []}}]
                }
                """), ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(iam, never()).putRolePolicy(anyString(), anyString(), anyString());
        verify(iam).deleteRole("app-role", "AROAapp-role");
        assertNull(r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    @Test
    void inlinePolicyWithoutADocumentFailsTheResource() {
        // Skipping it reached CREATE_COMPLETE without the declared policy — the same class of
        // bug as the silent drop this PR is about.
        stubCreate("app-role");
        StackResource r = resource();

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"RoleName": "app-role", "Policies": [{"PolicyName": "no-document"}]}
                """), ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(iam, never()).putRolePolicy(anyString(), anyString(), anyString());
        // The role this attempt created is cleaned up rather than left behind.
        verify(iam).deleteRole("app-role", "AROAapp-role");
        assertNull(r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    @Test
    void inlinePolicyFailureRemovesTheRoleAndTheEarlierInlineWrites() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();

        assertThrows(AwsException.class, () -> owner.provision(r, props("""
                {"RoleName": "app-role", "Policies": [
                  {"PolicyName": "first", "PolicyDocument": %s},
                  {"PolicyName": "second", "PolicyDocument": {"Statement": "invalid"}}]}
                """.formatted(MANAGED_POLICY)), ctx()));

        // "first" was written by this attempt and had no prior value, so it is removed, and the
        // role goes with it. Previously both survived a CREATE_FAILED.
        verify(realIam).deleteRolePolicy("app-role", "first");
        assertThrows(AwsException.class, () -> realIam.getRole("app-role"));
        assertNull(r.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
    }

    @Test
    void updateRemovesTheInlinePoliciesAndAttachmentsTheTemplateDropped() {
        // A policy the previous execution wrote and the new template no longer declares used to
        // stay on the role while the stack still reported UPDATE_COMPLETE.
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.getInlinePolicies().put("keep,policy", EMPTY_TRUST);
        existing.getInlinePolicies().put("drop,policy", EMPTY_TRUST);
        existing.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/Keep");
        existing.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/Drop");
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), isNull(), eq(Map.of()), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");
        r.getAttributes().put("__FlociInlinePolicyNames", "keep,policy\ndrop,policy");
        r.getAttributes().put("__FlociManagedPolicyArns",
                "arn:aws:iam::aws:policy/Keep\narn:aws:iam::aws:policy/Drop");

        provisioner.provision(r, props("""
                {
                  "RoleName": "app-role",
                  "ManagedPolicyArns": ["arn:aws:iam::aws:policy/Keep"],
                  "Policies": [
                    {"PolicyName": "keep,policy", "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                  ]
                }
                """), ctx());

        verify(iam).deleteRolePolicy("app-role", "drop,policy");
        verify(iam).detachRolePolicy("app-role", "arn:aws:iam::aws:policy/Drop");
        verify(iam, never()).deleteRolePolicy("app-role", "keep,policy");
        verify(iam, never()).detachRolePolicy("app-role", "arn:aws:iam::aws:policy/Keep");
        assertEquals("keep,policy", r.getAttributes().get("__FlociInlinePolicyNames"));
    }

    @Test
    void updateToleratesATrackedPolicyThatIsAlreadyGone() {
        // Removed out of band between executions. deleteRolePolicy and detachRolePolicy both raise
        // NoSuchEntity on an absent target, which would fail an update whose desired end state,
        // the policy not being on the role, already holds.
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), isNull(), eq(Map.of()), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");
        r.getAttributes().put("__FlociInlinePolicyNames", "gone");
        r.getAttributes().put("__FlociManagedPolicyArns", "arn:aws:iam::aws:policy/Gone");

        provisioner.provision(r, props("""
                {"RoleName": "app-role", "Policies": []}
                """), ctx());

        verify(iam, never()).deleteRolePolicy(anyString(), anyString());
        verify(iam, never()).detachRolePolicy(anyString(), anyString());
        assertNull(r.getAttributes().get("__FlociInlinePolicyNames"));
    }

    @Test
    void updateLeavesInlinePoliciesTheStackNeverWroteAlone() {
        // Only names a previous execution recorded are removed, so a policy added out of band
        // survives an update that does not declare it.
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.getInlinePolicies().put("added-out-of-band", EMPTY_TRUST);
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), isNull(), eq(Map.of()), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");

        provisioner.provision(r, props("""
                {"RoleName": "app-role", "Policies": []}
                """), ctx());

        verify(iam, never()).deleteRolePolicy(anyString(), anyString());
    }

    @Test
    void failedPolicyRenameRestoresOriginalPoliciesWithinQuota() throws Exception {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner realProvisioner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String policy = "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\","
                + "\"Resource\":\"*\",\"Sid\":\"" + "x".repeat(6_000) + "\"}]}";
        JsonNode original = mapper.readTree("{\"RoleName\":\"app-role\",\"Policies\":["
                + "{\"PolicyName\":\"old\",\"PolicyDocument\":" + policy + "}]}");
        realProvisioner.provision(r, original, ctx());
        JsonNode replacement = mapper.readTree("{\"RoleName\":\"app-role\",\"Policies\":["
                + "{\"PolicyName\":\"new\",\"PolicyDocument\":" + policy + "},"
                + "{\"PolicyName\":\"overflow\",\"PolicyDocument\":" + policy + "}]}");

        AwsException failure = assertThrows(AwsException.class,
                () -> realProvisioner.provision(r, replacement, ctx()));

        assertEquals("LimitExceeded", failure.getErrorCode());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals(Map.of("old", policy), realIam.getRole("app-role").getInlinePolicies());
    }

    @Test
    void failedUpdateRestoresTheInlinePolicyItAlreadyOverwrote() {
        // An update that adopts an existing role must not keep the permissions a half-applied
        // attempt granted, and must not delete a role it did not create.
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, inlinePolicies("first", MANAGED_POLICY), ctx());
        String prior = realIam.getRolePolicy("app-role", "first");

        assertThrows(AwsException.class, () -> owner.provision(r, props("""
                {"RoleName": "app-role", "Policies": [
                  {"PolicyName": "first", "PolicyDocument": %s},
                  {"PolicyName": "second", "PolicyDocument": {"Statement": "invalid"}}]}
                """.formatted(MANAGED_POLICY.replace("s3:GetObject", "s3:PutObject"))), ctx()));

        // The restore goes through the seam that does not re-read the document: putting back
        // what the store already held is not a new write.
        verify(realIam).restoreRolePolicy("app-role", "first", prior);
        assertEquals(Map.of("first", prior), realIam.getRole("app-role").getInlinePolicies());
        verify(realIam, never()).deleteRole(anyString(), any());
    }

    private static final String BOUNDARY_OLD = "arn:aws:iam::" + ACCOUNT_ID + ":policy/boundary-old";
    private static final String BOUNDARY_NEW = "arn:aws:iam::" + ACCOUNT_ID + ":policy/boundary-new";

    /** A role this stack already owns, so provision() takes the adoption (update) path. */
    private StackResource adoptExistingRole(String currentBoundary) {
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.setPermissionsBoundaryArn(currentBoundary);
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), isNull(), eq(Map.of()), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);
        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");
        return r;
    }

    @Test
    void createPassesThePermissionsBoundaryToTheRole() {
        StackResource r = resource();
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), isNull(), eq(Map.of()),
                eq(BOUNDARY_NEW))).thenReturn(new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST));

        provisioner.provision(r, props("""
                {"RoleName": "app-role", "PermissionsBoundary": "%s"}
                """.formatted(BOUNDARY_NEW)), ctx());

        assertEquals("arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", r.getAttributes().get("Arn"));
    }

    @Test
    void createPassesTheTemplateTagsToTheRole() {
        StackResource r = resource();
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), isNull(),
                eq(Map.of("team", "payments")), any())).thenReturn(new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST));

        provisioner.provision(r, props("""
                {"RoleName": "app-role", "Tags": [{"Key": "team", "Value": "payments"}]}
                """), ctx());

        assertEquals("arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", r.getAttributes().get("Arn"));
        assertEquals("[\"team\"]", r.getAttributes().get("__FlociRoleTagKeys"));
    }

    @Test
    void aTagTheTagRoleShapeRefusesFailsTheResourceBeforeTheRoleExists() {
        // CreateRole fails the whole request when one tag is invalid, so the check runs before
        // anything is created rather than after the role exists.
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                props("""
                {"RoleName": "app-role",
                 "Tags": [{"Key": "team", "Value": "payments"}, {"Key": "bad!key", "Value": "v"}]}
                """), ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verifyNoInteractions(iam);
    }

    @Test
    void moreTagsThanTheTagRoleShapeAllowsFailTheResourceBeforeTheRoleExists() {
        StringBuilder tags = new StringBuilder("[");
        for (int i = 0; i < 51; i++) {
            if (i > 0) {
                tags.append(',');
            }
            tags.append("{\"Key\":\"key-").append(i).append("\",\"Value\":\"v\"}");
        }
        tags.append(']');

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                props("{\"RoleName\": \"app-role\", \"Tags\":" + tags + "}"), ctx()));

        assertEquals("ValidationError", failure.getErrorCode());
        verifyNoInteractions(iam);
    }

    @Test
    void updateDrivesTheTagsToWhatTheTemplateDeclares() {
        // Tags is a no-interruption update: the template's set is applied, a key the template
        // dropped is taken off the role, and a tag added out of band stays.
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.getTags().put("team", "old-value");
        existing.getTags().put("drop", "goes");
        existing.getTags().put("extra", "mine");
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), isNull(),
                eq(Map.of("team", "payments", "keep", "stays")), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");
        r.getAttributes().put("__FlociRoleTagKeys", "[\"team\",\"drop\"]");

        provisioner.provision(r, props("""
                {"RoleName": "app-role",
                 "Tags": [{"Key": "team", "Value": "payments"}, {"Key": "keep", "Value": "stays"}]}
                """), ctx());

        verify(iam).untagRole("app-role", List.of("drop"));
        verify(iam, never()).untagRole("app-role", List.of("extra"));
        verify(iam).tagRole("app-role", Map.of("team", "payments", "keep", "stays"));
        assertEquals("[\"team\",\"keep\"]", r.getAttributes().get("__FlociRoleTagKeys"));
    }

    @Test
    void updateLeavesTagsTheStackNeverWroteAlone() {
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.getTags().put("extra", "mine");
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), isNull(), eq(Map.of()), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");

        provisioner.provision(r, props("""
                {"RoleName": "app-role"}
                """), ctx());

        verify(iam, never()).untagRole(anyString(), anyList());
        verify(iam, never()).tagRole(anyString(), anyMap());
    }

    @Test
    void failedUpdateRestoresThePriorTags() {
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.getTags().put("team", "prior");
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), isNull(), eq(Map.of("team", "new")), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);
        doThrow(new AwsException("NoSuchEntity", "missing policy", 404))
                .when(iam).attachRolePolicy("app-role", "arn:aws:iam::aws:policy/Missing");

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"RoleName": "app-role", "Tags": [{"Key": "team", "Value": "new"}],
                 "ManagedPolicyArns": ["arn:aws:iam::aws:policy/Missing"]}
                """), ctx()));

        InOrder order = inOrder(iam);
        order.verify(iam).tagRole("app-role", Map.of("team", "new"));
        order.verify(iam).tagRole("app-role", Map.of("team", "prior"));
        verify(iam, never()).untagRole(anyString(), anyList());
        verify(iam, never()).deleteRole(anyString(), any());
    }

    @Test
    void failedUpdateReconcilesOffTheKeysThisUpdateAdded() {
        IamRole existing = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        existing.getTags().put("team", "prior");
        existing.getTags().put("out-of-band", "theirs");
        when(iam.createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), isNull(),
                eq(Map.of("team", "new", "env", "prod")), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getRole("app-role")).thenReturn(existing);
        doThrow(new AwsException("NoSuchEntity", "missing policy", 404))
                .when(iam).attachRolePolicy("app-role", "arn:aws:iam::aws:policy/Missing");

        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", "AROAapp-role");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"RoleName": "app-role", "Tags": [{"Key": "team", "Value": "new"},
                 {"Key": "env", "Value": "prod"}],
                 "ManagedPolicyArns": ["arn:aws:iam::aws:policy/Missing"]}
                """), ctx()));

        verify(iam).untagRole("app-role", List.of("env"));
        verify(iam).tagRole("app-role", Map.of("team", "prior"));
        verify(iam, never()).untagRole("app-role", List.of("out-of-band"));
    }

    @Test
    void stackRollbackRestoresThePriorTags() throws Exception {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, props(
                "{\"RoleName\":\"app-role\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"prior\"}]}"), ctx());
        Map<String, String> originalAttributes = new HashMap<>(r.getAttributes());
        owner.provision(r, props("{\"RoleName\":\"app-role\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"new\"},"
                + "{\"Key\":\"env\",\"Value\":\"prod\"}]}"), ctx());
        assertEquals(Map.of("team", "new", "env", "prod"), realIam.listRoleTags("app-role"));

        ObjectMapper storageMapper = JacksonConfig.jsonMapperBuilder()
                .findAndAddModules()
                .build();
        StackResource restored = storageMapper.readValue(storageMapper.writeValueAsString(r), StackResource.class);
        assertTrue(owner.rollbackUpdate(restored));
        assertEquals(Map.of("team", "prior"), realIam.listRoleTags("app-role"));
        assertEquals(originalAttributes, restored.getAttributes());
        assertFalse(owner.rollbackUpdate(restored));
    }

    /** A role tagged team=prior by its first deployment, and an update that retags it and attaches a policy. */
    private record TaggedRole(StackResource resource, String first, String added) {

        String update() {
            return taggedRoleProps("{\"Key\":\"team\",\"Value\":\"new\"},{\"Key\":\"env\",\"Value\":\"prod\"}",
                    inlinePolicy("fresh", MANAGED_POLICY), quoted(added));
        }
    }

    private static String taggedRoleProps(String tags, String inline, String managed) {
        return "{\"RoleName\":\"app-role\",\"AssumeRolePolicyDocument\":" + trustFor("lambda.amazonaws.com")
                + ",\"Tags\":[" + tags + "],\"Policies\":[" + inline + "],\"ManagedPolicyArns\":[" + managed + "]}";
    }

    private TaggedRole roleThatWasTagged(IamService realIam, IamRoleCfnProvisioner owner) {
        String added = policyArn(realIam, "added");
        StackResource r = resource();
        String first = taggedRoleProps("{\"Key\":\"team\",\"Value\":\"prior\"}", "", "");
        owner.provision(r, props(first), ctx());
        return new TaggedRole(r, first, added);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFailedUpdatePutsThePriorTagsBackOnlyOnceThePolicyItAttachedIsOff(boolean detachWorks) {
        // Catches: a failed update that puts the tag values the role had back while the policy it attached is
        // still on the role, which under ABAC lets that policy act on the old tags, and one that leaves a tag
        // it added on the role.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        TaggedRole tagged = roleThatWasTagged(realIam, owner);
        if (!detachWorks) {
            failDetach(realIam, tagged.added());
        }
        doThrow(new AwsException("MalformedPolicyDocument", "policy refused", 400))
                .when(realIam).putRolePolicy(eq("app-role"), eq("fresh"), anyString());

        assertThrows(AwsException.class, () -> owner.provision(tagged.resource(), props(tagged.update()),
                update(tagged.first())));

        verify(realIam).untagRole("app-role", List.of("env"));
        if (detachWorks) {
            InOrder order = inOrder(realIam);
            order.verify(realIam).detachRolePolicy("app-role", tagged.added());
            order.verify(realIam).tagRole("app-role", Map.of("team", "prior"));
            assertEquals(Map.of("team", "prior"), realIam.listRoleTags("app-role"));
        } else {
            verify(realIam, never()).tagRole("app-role", Map.of("team", "prior"));
            assertEquals(Map.of("team", "new"), realIam.listRoleTags("app-role"));
        }
    }

    @Test
    void aRollbackPutsThePriorTagsBackOnlyOnceThePolicyTheUpdateAttachedIsOff() {
        // Catches: a stack rollback that puts the tag values the role had back before, or without, taking off
        // the policy the update attached, and a retry that no longer knows which tags to put back.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        TaggedRole tagged = roleThatWasTagged(realIam, owner);
        owner.provision(tagged.resource(), props(tagged.update()), update(tagged.first()));
        failDetach(realIam, tagged.added());

        assertThrows(AwsException.class, () -> owner.rollbackUpdate(tagged.resource()));

        verify(realIam).untagRole("app-role", List.of("env"));
        verify(realIam, never()).tagRole("app-role", Map.of("team", "prior"));
        assertEquals(Map.of("team", "new"), realIam.listRoleTags("app-role"));
        assertTrue(owner.retainsFailedUpdateState(tagged.resource()));
        clearInvocations(realIam);

        assertTrue(owner.rollbackUpdate(tagged.resource()));

        InOrder order = inOrder(realIam);
        order.verify(realIam).detachRolePolicy("app-role", tagged.added());
        order.verify(realIam).tagRole("app-role", Map.of("team", "prior"));
        assertEquals(Map.of("team", "prior"), realIam.listRoleTags("app-role"));
        assertFalse(owner.retainsFailedUpdateState(tagged.resource()));
    }

    @Test
    void updateAppliesAChangedPermissionsBoundary() {
        StackResource r = adoptExistingRole(BOUNDARY_OLD);

        provisioner.provision(r, props("""
                {"RoleName": "app-role", "PermissionsBoundary": "%s"}
                """.formatted(BOUNDARY_NEW)), ctx());

        verify(iam).putRolePermissionsBoundary("app-role", BOUNDARY_NEW, "AROAapp-role");
        verify(iam, never()).deleteRolePermissionsBoundary(anyString(), any());
    }

    @Test
    void updateRemovesAPermissionsBoundaryTheTemplateDropped() {
        StackResource r = adoptExistingRole(BOUNDARY_OLD);

        provisioner.provision(r, props("""
                {"RoleName": "app-role"}
                """), ctx());

        verify(iam).deleteRolePermissionsBoundary("app-role", "AROAapp-role");
    }

    @Test
    void updateLeavesAnUnchangedOrAbsentPermissionsBoundaryAlone() {
        // deleteRolePermissionsBoundary raises NoSuchEntity on a role without one.
        StackResource r = adoptExistingRole(null);

        provisioner.provision(r, props("""
                {"RoleName": "app-role"}
                """), ctx());

        verify(iam, never()).deleteRolePermissionsBoundary(anyString(), any());
        verify(iam, never()).putRolePermissionsBoundary(anyString(), anyString(), any());
    }

    @Test
    void aBoundaryTheTemplateLeavesStaysButForTheOneOfADelegatedStack() {
        StackResource r = adoptExistingRole(BOUNDARY_OLD);
        JsonNode props = props("{\"RoleName\": \"app-role\"}");
        ProvisionContext ctx = ProvisionContexts.changing("AWS::IAM::Role", "app-role", props, props);

        provisioner.provision(r, props, ctx);

        verify(iam, never()).deleteRolePermissionsBoundary(anyString(), any());

        provisioner.provision(r, props, new ProvisionContext(ctx.engine(), ctx.region(), ctx.accountId(),
                ctx.stackName(), ctx.priorPhysicalId(), ctx.progress(), ctx.priorProperties(), ctx.changes(),
                BOUNDARY_NEW));

        verify(iam).putRolePermissionsBoundary("app-role", BOUNDARY_NEW, "AROAapp-role");
    }

    // {"Fn::If": [cond, arn, {"Ref": "AWS::NoValue"}]}, as in CDK bootstrap's CloudFormationExecutionRole.
    @Test
    void createWithoutAValueForThePermissionsBoundarySetsNone() {
        stubCreate("app-role");

        provisioner.provision(resource(), props("""
                {"RoleName": "app-role", "PermissionsBoundary": {"Ref": "AWS::NoValue"}}
                """), ProvisionContexts.standalone(null, null));

        verify(iam).createRole(eq("app-role"), eq("/"), anyString(), any(), eq(3600), isNull(), eq(Map.of()), isNull());
    }

    @Test
    void updateWithoutAValueForThePermissionsBoundaryRemovesIt() {
        StackResource r = adoptExistingRole(BOUNDARY_OLD);

        provisioner.provision(r, props("""
                {"RoleName": "app-role", "PermissionsBoundary": {"Ref": "AWS::NoValue"}}
                """), ProvisionContexts.standalone(null, null));

        verify(iam).deleteRolePermissionsBoundary("app-role", "AROAapp-role");
        verify(iam, never()).putRolePermissionsBoundary(anyString(), anyString(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\" \"", "null"})
    void anEmptyPermissionsBoundaryIsRefusedBeforeTouchingIam(String boundary) {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                props("{\"RoleName\":\"app-role\",\"PermissionsBoundary\":" + boundary + "}"),
                ProvisionContexts.standalone(null, null)));

        assertEquals("AWS::IAM::Role PermissionsBoundary must not be empty.", failure.getMessage());
        verifyNoInteractions(iam);
    }

    @Test
    void failedUpdateRestoresThePriorPermissionsBoundary() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String before = realIam.createPolicy("before", "/", null, MANAGED_POLICY, Map.of()).getArn();
        String after = realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, boundedRole(before, ""), ctx());
        String roleId = realIam.getRole("app-role").getRoleId();

        assertThrows(AwsException.class, () -> owner.provision(r, boundedRole(after, MISSING_ARN), ctx()));

        InOrder order = inOrder(realIam);
        order.verify(realIam).putRolePermissionsBoundary("app-role", after, roleId);
        order.verify(realIam).restoreRolePermissionsBoundary("app-role", before, roleId);
        assertEquals(before, realIam.getRole("app-role").getPermissionsBoundaryArn());
        verify(realIam, never()).deleteRole(anyString(), any());
    }

    @Test
    void failedUpdateRemovesTheBoundaryItAddedOnlyFromTheAdoptedRole() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String after = realIam.createPolicy("after", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        String roleId = realIam.getRole("app-role").getRoleId();

        assertThrows(AwsException.class, () -> owner.provision(r, boundedRole(after, MISSING_ARN), ctx()));

        // The ID makes IamService refuse the delete if the name now belongs to a replacement role.
        verify(realIam).deleteRolePermissionsBoundary("app-role", roleId);
        assertNull(realIam.getRole("app-role").getPermissionsBoundaryArn());
    }

    @Test
    void inlinePolicyFailureFailsTheResourceInsteadOfDroppingThePolicy() {
        stubCreate("app-role");
        doThrow(new AwsException("MalformedPolicyDocument", "bad policy", 400))
                .when(iam).putRolePolicy(eq("app-role"), eq("broken"), anyString());

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {
                  "RoleName": "app-role",
                  "Policies": [{"PolicyName": "broken",
                                "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}]
                }
                """), ctx()));

        assertEquals("MalformedPolicyDocument", failure.getErrorCode());
    }

    @Test
    void deleteRemovesAttachedAndInlinePoliciesBeforeTheRole() {
        IamRole role = new IamRole("AROAapp-role", "app-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/app-role", EMPTY_TRUST);
        role.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/ReadOnlyAccess");
        role.getInlinePolicies().put("bucket-read", EMPTY_TRUST);
        when(iam.getRole("app-role")).thenReturn(role);

        provisioner.delete("AWS::IAM::Role", "app-role", "us-east-1");

        InOrder order = inOrder(iam);
        order.verify(iam).detachRolePolicy("app-role", "arn:aws:iam::aws:policy/ReadOnlyAccess");
        order.verify(iam).deleteRolePolicy("app-role", "bucket-read");
        order.verify(iam).deleteRole("app-role", null);
    }

    /**
     * A role an instance profile still holds refuses the delete, and that refusal reaches the
     * stack rather than being swallowed: AWS answers the same way, and taking a role out of a
     * profile this stack may not own is not the provisioner's to do. It is asked before anything
     * is cleared, so the role that stays keeps the policies it had rather than being emptied by a
     * delete that could not finish.
     */
    @Test
    void deleteLetsAnInstanceProfileConflictReachTheStackWithNothingCleared() {
        IamRole role = new IamRole("AROAheld-role", "held-role", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":role/held-role", EMPTY_TRUST);
        role.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/ReadOnlyAccess");
        role.getInlinePolicies().put("bucket-read", EMPTY_TRUST);
        when(iam.getRole("held-role")).thenReturn(role);
        doThrow(new AwsException("DeleteConflict",
                "Cannot delete entity, must remove roles from instance profile first.", 409))
                .when(iam).requireNotHeldByAnInstanceProfile("held-role");

        AwsException refused = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::IAM::Role", "held-role", "us-east-1"));

        assertEquals("DeleteConflict", refused.getErrorCode());
        verify(iam, never()).detachRolePolicy(anyString(), anyString());
        verify(iam, never()).deleteRolePolicy(anyString(), anyString());
        verify(iam, never()).deleteRole(anyString(), any());
    }

    @Test
    void deleteTreatsAnAlreadyMissingRoleAsDeleted() {
        when(iam.getRole("gone-role")).thenThrow(new AwsException("NoSuchEntity", "gone", 404));

        provisioner.delete("AWS::IAM::Role", "gone-role", "us-east-1");

        verify(iam, never()).deleteRole(eq("gone-role"), any());
    }

    @Test
    void deleteRemovesTheRoleWithTheRecordedIdAndItsPolicies() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String arn = realIam.createPolicy("shared", "/", null, MANAGED_POLICY, Map.of()).getArn();
        StackResource r = resource();
        owner.provision(r, managedPolicies(arn), ctx());
        realIam.putRolePolicy("app-role", "inline", MANAGED_POLICY);

        owner.delete(r, "us-east-1");

        assertThrows(AwsException.class, () -> realIam.getRole("app-role"));
        assertEquals(0, realIam.getPolicy(arn).getAttachmentCount());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void deleteLeavesARoleRecreatedUnderTheSameNameAlone(boolean heldByAnInstanceProfile) {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        RecreatedIamRole recreated = RecreatedIamRole.replace(realIam, "app-role");
        if (heldByAnInstanceProfile) {
            realIam.createInstanceProfile("theirs", "/");
            realIam.addRoleToInstanceProfile("theirs", "app-role");
        }

        owner.delete(r, "us-east-1");

        recreated.assertUntouched();
    }

    /** Someone replaces the role between the look at whether it is there and the delete. */
    @Test
    void deleteLeavesARoleRecreatedWhileItRunsAlone() {
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        AtomicReference<RecreatedIamRole> recreated = new AtomicReference<>();
        doAnswer(call -> {
            Object found = call.callRealMethod();
            doCallRealMethod().when(realIam).getRole("app-role");
            recreated.set(RecreatedIamRole.replace(realIam, "app-role"));
            return found;
        }).when(realIam).getRole("app-role");

        owner.delete(r, "us-east-1");

        recreated.get().assertUntouched();
    }

    /** A stored resource without a role ID has nothing to compare, so its delete goes by name. */
    @ParameterizedTest
    @NullAndEmptySource
    void deleteWithoutARecordedRoleIdGoesByName(String recordedId) {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        realIam.createRole("app-role", "/", EMPTY_TRUST, null, 3600, Map.of(), null);
        realIam.putRolePolicy("app-role", "inline", MANAGED_POLICY);
        StackResource r = resource();
        r.setPhysicalId("app-role");
        r.getAttributes().put("RoleId", recordedId);

        new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam)).delete(r, "us-east-1");

        assertThrows(AwsException.class, () -> realIam.getRole("app-role"));
    }

    /** Cloud Control deletes have no logical ID. DeleteResource must not succeed with the named role still there. */
    @Test
    void cloudControlDeletesTheRoleItsCallerNames() {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        owner.provision(r, managedPolicies(), ctx());
        RecreatedIamRole.replace(realIam, "app-role");
        r.setLogicalId(null);

        owner.delete(r, "us-east-1");

        assertThrows(AwsException.class, () -> realIam.getRole("app-role"));
    }

    @Test
    void deletePropagatesUnexpectedLookupFailures() {
        when(iam.getRole("denied-role")).thenThrow(new AwsException("AccessDenied", "denied", 403));

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::IAM::Role", "denied-role", "us-east-1"));

        assertEquals("AccessDenied", failure.getErrorCode());
        verify(iam, never()).deleteRole(eq("denied-role"), any());
    }
@Test
void assumeRolePolicyIntrinsicsAreResolved() {
    stubCreate("app-role");
    StackResource r = resource();

    CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);

    when(engine.resolve(any())).thenAnswer(inv -> {
        JsonNode node = inv.getArgument(0);
        return node == null ? null : JsonNodes.asText(node);
    });

    JsonNode assumeRolePolicy = props("""
        {
          "Version": "2012-10-17",
          "Statement": [{
            "Effect": "Allow",
            "Principal": {
              "AWS": {
                "Fn::Sub": "arn:aws:iam::${AWS::AccountId}:root"
              }
            },
            "Action": "sts:AssumeRole"
          }]
        }
        """);

    when(engine.resolveJsonAttributeStrict(any())).thenReturn(
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"AWS\":\"arn:aws:iam::" + ACCOUNT_ID + ":root\"},"
            + "\"Action\":\"sts:AssumeRole\"}]}"
    );

    ProvisionContext ctx = new ProvisionContext(
            engine,
            "us-east-1",
            ACCOUNT_ID,
            "test-stack"
    );

    JsonNode roleProps = props("""
        {
          "RoleName": "app-role",
          "AssumeRolePolicyDocument": {
            "Version": "2012-10-17",
            "Statement": [{
              "Effect": "Allow",
              "Principal": {
                "AWS": {
                  "Fn::Sub": "arn:aws:iam::${AWS::AccountId}:root"
                }
              },
              "Action": "sts:AssumeRole"
            }]
          }
        }
        """);

    provisioner.provision(r, roleProps, ctx);

    ArgumentCaptor<String> docCaptor = ArgumentCaptor.forClass(String.class);

    verify(iam).createRole(
            eq("app-role"),
            eq("/"),
            docCaptor.capture(),
            any(),
            eq(3600),
            isNull(),
            eq(Map.of()),
            any()
    );

    String storedDoc = docCaptor.getValue();

    assertFalse(storedDoc.contains("Fn::Sub"));
    assertFalse(storedDoc.contains("\"Ref\""));
    assertTrue(storedDoc.contains(
            "arn:aws:iam::" + ACCOUNT_ID + ":root"
    ));
}

    private static String trustFor(String service) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"" + service + "\"},\"Action\":\"sts:AssumeRole\"}]}";
    }

    private static String inlinePolicy(String name, String document) {
        return "{\"PolicyName\":\"" + name + "\",\"PolicyDocument\":" + document + "}";
    }

    private static String quoted(String... values) {
        return values.length == 0 ? "" : "\"" + String.join("\",\"", values) + "\"";
    }

    private static String roleProps(String trust, String boundary, String inline, String managed) {
        String declaredBoundary = boundary == null ? "" : ",\"PermissionsBoundary\":\"" + boundary + "\"";
        return "{\"RoleName\":\"app-role\",\"AssumeRolePolicyDocument\":" + trust + declaredBoundary
                + ",\"Policies\":[" + inline + "],\"ManagedPolicyArns\":[" + managed + "]}";
    }

    private static String policyArn(IamService realIam, String name) {
        return realIam.createPolicy(name, "/", null, MANAGED_POLICY, Map.of()).getArn();
    }

    @Test
    void rollbackPutsBackTheTrustPolicyAndBoundaryTheUpdateChanged() {
        // Catches: a failed stack update leaving a role trusted by the principal the update named,
        // and capped by the boundary the update chose, while the rollback reports no restore
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String boundaryBefore = policyArn(realIam, "bound-before");
        String boundaryAfter = policyArn(realIam, "bound-after");
        StackResource r = resource();
        String first = roleProps(trustFor("lambda.amazonaws.com"), boundaryBefore, "", "");
        owner.provision(r, props(first), ctx());
        String trustBefore = realIam.getRole("app-role").getAssumeRolePolicyDocument();

        owner.provision(r, props(roleProps(trustFor("events.amazonaws.com"), boundaryAfter, "", "")), update(first));
        assertNotEquals(trustBefore, realIam.getRole("app-role").getAssumeRolePolicyDocument());
        assertEquals(boundaryAfter, realIam.getRole("app-role").getPermissionsBoundaryArn());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(trustBefore, realIam.getRole("app-role").getAssumeRolePolicyDocument());
        assertEquals(boundaryBefore, realIam.getRole("app-role").getPermissionsBoundaryArn());
        assertFalse(owner.retainsFailedUpdateState(r));
    }

    @Test
    void rollbackTakesOffTheBoundaryTheUpdateAdded() {
        // Catches: a boundary the failed update put on a role that had none staying on it
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String boundary = policyArn(realIam, "bound");
        StackResource r = resource();
        String first = roleProps(trustFor("lambda.amazonaws.com"), null, "", "");
        owner.provision(r, props(first), ctx());

        owner.provision(r, props(roleProps(trustFor("lambda.amazonaws.com"), boundary, "", "")), update(first));
        assertEquals(boundary, realIam.getRole("app-role").getPermissionsBoundaryArn());

        assertTrue(owner.rollbackUpdate(r));

        assertNull(realIam.getRole("app-role").getPermissionsBoundaryArn());
    }

    @Test
    void rollbackPutsBackTheInlinePoliciesTheUpdateChanged() {
        // Catches: a failed stack update leaving the policy text it rewrote, the one it added, and
        // without the one it dropped, while the rollback reports no restore
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String trust = trustFor("lambda.amazonaws.com");
        String writeDocument = MANAGED_POLICY.replace("s3:GetObject", "s3:PutObject");
        StackResource r = resource();
        String first = roleProps(trust, null, inlinePolicy("keep", MANAGED_POLICY) + ","
                + inlinePolicy("drop", MANAGED_POLICY), "");
        owner.provision(r, props(first), ctx());
        Map<String, String> before = new HashMap<>(realIam.getRole("app-role").getInlinePolicies());

        owner.provision(r, props(roleProps(trust, null, inlinePolicy("keep", writeDocument) + ","
                + inlinePolicy("fresh", MANAGED_POLICY), "")), update(first));
        assertEquals(Set.of("keep", "fresh"), realIam.getRole("app-role").getInlinePolicies().keySet());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(before, realIam.getRole("app-role").getInlinePolicies());
        assertFalse(owner.retainsFailedUpdateState(r));
    }

    @Test
    void rollbackReattachesWhatTheUpdateDroppedAndDetachesWhatItAdded() {
        // Catches: a failed stack update leaving a managed policy attached the template never had
        // and without the one it dropped, while the rollback reports no restore
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String trust = trustFor("lambda.amazonaws.com");
        String kept = policyArn(realIam, "kept");
        String dropped = policyArn(realIam, "dropped");
        String added = policyArn(realIam, "added");
        StackResource r = resource();
        String first = roleProps(trust, null, "", quoted(kept, dropped));
        owner.provision(r, props(first), ctx());

        owner.provision(r, props(roleProps(trust, null, "", quoted(kept, added))), update(first));
        assertEquals(Set.of(kept, added), new HashSet<>(realIam.getRole("app-role").getAttachedPolicyArns()));

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(Set.of(kept, dropped), new HashSet<>(realIam.getRole("app-role").getAttachedPolicyArns()));
        assertFalse(owner.retainsFailedUpdateState(r));
    }

    @Test
    void rollbackRestoresTheTrustPolicyAndKeepsAPolicyAddedOutsideTheStack() {
        // Catches: the trust policy staying changed, or the rollback failing, because something the
        // update did not write differs, or the rollback taking off a policy added by hand
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String first = roleProps(trustFor("lambda.amazonaws.com"), null, "", "");
        owner.provision(r, props(first), ctx());
        String trustBefore = realIam.getRole("app-role").getAssumeRolePolicyDocument();
        owner.provision(r, props(roleProps(trustFor("events.amazonaws.com"), null, "", "")), update(first));
        realIam.putRolePolicy("app-role", "by-hand", MANAGED_POLICY);

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(trustBefore, realIam.getRole("app-role").getAssumeRolePolicyDocument());
        assertTrue(realIam.getRole("app-role").getInlinePolicies().containsKey("by-hand"));
        assertFalse(owner.retainsFailedUpdateState(r));
    }

    @Test
    void aStepThatFailsDoesNotStopTheOthersAndARetryRepeatsOnlyWhatIsLeft() {
        // Catches: one failed restore step leaving the trust policy changed, or a retry that cannot
        // finish because the snapshot was spent
        IamService realIam = spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String writeDocument = MANAGED_POLICY.replace("s3:GetObject", "s3:PutObject");
        StackResource r = resource();
        String first = roleProps(trustFor("lambda.amazonaws.com"), null, inlinePolicy("keep", MANAGED_POLICY), "");
        owner.provision(r, props(first), ctx());
        String trustBefore = realIam.getRole("app-role").getAssumeRolePolicyDocument();
        Map<String, String> inlineBefore = new HashMap<>(realIam.getRole("app-role").getInlinePolicies());
        owner.provision(r, props(roleProps(trustFor("events.amazonaws.com"), null,
                inlinePolicy("keep", writeDocument), "")), update(first));
        doThrow(new AwsException("ServiceFailure", "try again", 500)).doCallRealMethod()
                .when(realIam).restoreRolePolicy(eq("app-role"), eq("keep"), anyString());

        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals("ServiceFailure", failure.getErrorCode());
        assertEquals(trustBefore, realIam.getRole("app-role").getAssumeRolePolicyDocument());
        assertNotEquals(inlineBefore, realIam.getRole("app-role").getInlinePolicies());
        assertTrue(owner.retainsFailedUpdateState(r));

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(inlineBefore, realIam.getRole("app-role").getInlinePolicies());
        assertFalse(owner.retainsFailedUpdateState(r));
    }

    /** A role as its first deployment left it, with the boundary, trust policy and policies an update replaces. */
    private record HeldBoundary(StackResource resource, String first, String trustBefore, String boundaryBefore,
                                String boundaryAfter, String dropped, String added) {

        String update(String inline) {
            return roleProps(trustFor("events.amazonaws.com"), boundaryAfter, inline, quoted(added));
        }
    }

    private HeldBoundary roleThatHeldABoundary(IamService realIam, IamRoleCfnProvisioner owner) {
        String boundaryBefore = policyArn(realIam, "bound-before");
        String boundaryAfter = policyArn(realIam, "bound-after");
        String dropped = policyArn(realIam, "dropped");
        String added = policyArn(realIam, "added");
        StackResource r = resource();
        String first = roleProps(trustFor("lambda.amazonaws.com"), boundaryBefore,
                inlinePolicy("old", MANAGED_POLICY), quoted(dropped));
        owner.provision(r, props(first), ctx());
        return new HeldBoundary(r, first, realIam.getRole("app-role").getAssumeRolePolicyDocument(),
                boundaryBefore, boundaryAfter, dropped, added);
    }

    /** A role without a boundary that an update gave one, a policy to attach and an inline policy. */
    private record GotBoundary(StackResource resource, String first, String boundary, String added) {

        String update() {
            return updateWithTrustFor("lambda.amazonaws.com");
        }

        String updateWithTrustFor(String service) {
            return roleProps(trustFor(service), boundary, inlinePolicy("fresh", MANAGED_POLICY), quoted(added));
        }
    }

    private GotBoundary roleThatGotABoundary(IamService realIam, IamRoleCfnProvisioner owner) {
        String boundary = policyArn(realIam, "bound");
        String added = policyArn(realIam, "added");
        StackResource r = resource();
        String first = roleProps(trustFor("lambda.amazonaws.com"), null, "", "");
        owner.provision(r, props(first), ctx());
        return new GotBoundary(r, first, boundary, added);
    }

    private static IamService spiedIam() {
        return spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST));
    }

    private static void failBoundaryWrite(IamService realIam, String boundary) {
        doThrow(new AwsException("ServiceFailure", "boundary write failed", 500)).doCallRealMethod()
                .when(realIam).restoreRolePermissionsBoundary(eq("app-role"), eq(boundary), anyString());
    }

    private static void failDetach(IamService realIam, String policy) {
        doThrow(new AwsException("ServiceFailure", "detach failed", 500)).doCallRealMethod()
                .when(realIam).detachRolePolicy("app-role", policy);
    }

    @Test
    void rollbackAddsNothingWhileTheBoundaryTheRoleHadIsNotBack() {
        // Catches: a rollback that puts the inline policy and the managed policy the update took off back on a
        // role whose permissions boundary it could not restore, that puts the trust policy the role had back
        // under the boundary the update set, or that stops detaching what the update added because that step
        // failed.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        HeldBoundary held = roleThatHeldABoundary(realIam, owner);
        owner.provision(held.resource(), props(held.update(inlinePolicy("fresh", MANAGED_POLICY))),
                update(held.first()));
        failBoundaryWrite(realIam, held.boundaryBefore());

        AwsException failed = assertThrows(AwsException.class, () -> owner.rollbackUpdate(held.resource()));

        assertEquals("ServiceFailure", failed.getErrorCode());
        verify(realIam, never()).restoreAssumeRolePolicy(anyString(), anyString(), anyString());
        IamRole role = realIam.getRole("app-role");
        assertNotEquals(held.trustBefore(), role.getAssumeRolePolicyDocument());
        assertEquals(held.boundaryAfter(), role.getPermissionsBoundaryArn());
        assertEquals(Set.of(), role.getInlinePolicies().keySet());
        assertEquals(Set.of(), new HashSet<>(role.getAttachedPolicyArns()));
        assertTrue(owner.retainsFailedUpdateState(held.resource()));
    }

    @Test
    void rollbackPutsTheBoundaryTheRoleHadBackBeforeAddingAnythingAndALaterRetryDoes() {
        // Catches: a rollback that puts the policies or the trust policy back before the boundary, or one that
        // forgets what it held back while the boundary was missing.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        HeldBoundary held = roleThatHeldABoundary(realIam, owner);
        owner.provision(held.resource(), props(held.update(inlinePolicy("fresh", MANAGED_POLICY))),
                update(held.first()));
        failBoundaryWrite(realIam, held.boundaryBefore());
        assertThrows(AwsException.class, () -> owner.rollbackUpdate(held.resource()));
        clearInvocations(realIam);

        assertTrue(owner.rollbackUpdate(held.resource()));

        assertTheRoleHadItsConfigurationPutBackInOrder(realIam, owner, inOrder(realIam), held);
    }

    /** The boundary the role held, then its trust policy, then the policies the update took away, and nothing left. */
    private void assertTheRoleHadItsConfigurationPutBackInOrder(IamService realIam, IamRoleCfnProvisioner owner,
                                                               InOrder order, HeldBoundary held) {
        order.verify(realIam).restoreRolePermissionsBoundary(eq("app-role"), eq(held.boundaryBefore()), anyString());
        order.verify(realIam).restoreAssumeRolePolicy(eq("app-role"), eq(held.trustBefore()), anyString());
        order.verify(realIam).restoreRolePolicy(eq("app-role"), eq("old"), anyString());
        order.verify(realIam).attachRolePolicy("app-role", held.dropped());
        IamRole role = realIam.getRole("app-role");
        assertEquals(held.trustBefore(), role.getAssumeRolePolicyDocument());
        assertEquals(held.boundaryBefore(), role.getPermissionsBoundaryArn());
        assertEquals(Set.of("old"), role.getInlinePolicies().keySet());
        assertEquals(Set.of(held.dropped()), new HashSet<>(role.getAttachedPolicyArns()));
        assertFalse(owner.retainsFailedUpdateState(held.resource()));
    }

    @Test
    void rollbackKeepsTheBoundaryTheUpdateAddedWhileAnyDetachFailed() {
        // Catches: a rollback that takes the boundary the update added off first, or after a removal failed,
        // leaving the policy the update attached with nothing capping the role.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        GotBoundary got = roleThatGotABoundary(realIam, owner);
        owner.provision(got.resource(), props(got.update()), update(got.first()));
        failDetach(realIam, got.added());

        AwsException failed = assertThrows(AwsException.class, () -> owner.rollbackUpdate(got.resource()));

        assertEquals("ServiceFailure", failed.getErrorCode());
        verify(realIam, never()).deleteRolePermissionsBoundary(anyString(), anyString());
        IamRole role = realIam.getRole("app-role");
        assertEquals(got.boundary(), role.getPermissionsBoundaryArn());
        assertEquals(Set.of(got.added()), new HashSet<>(role.getAttachedPolicyArns()));
        assertTrue(owner.retainsFailedUpdateState(got.resource()));
    }

    @Test
    void rollbackTakesTheBoundaryTheUpdateAddedOffLastOnceEveryDetachWorked() {
        // Catches: a rollback that leaves the boundary the update added on the role, or takes it off before the
        // policy the update attached, and a retry that no longer knows the update added a boundary.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        GotBoundary got = roleThatGotABoundary(realIam, owner);
        owner.provision(got.resource(), props(got.update()), update(got.first()));
        failDetach(realIam, got.added());
        assertThrows(AwsException.class, () -> owner.rollbackUpdate(got.resource()));
        clearInvocations(realIam);

        assertTrue(owner.rollbackUpdate(got.resource()));

        InOrder order = inOrder(realIam);
        order.verify(realIam).detachRolePolicy("app-role", got.added());
        order.verify(realIam).deleteRolePermissionsBoundary(eq("app-role"), anyString());
        assertNull(realIam.getRole("app-role").getPermissionsBoundaryArn());
        assertFalse(owner.retainsFailedUpdateState(got.resource()));
    }

    @Test
    void rollbackLeavesAPolicyTakenOffOutsideTheStackDuringTheUpdateOff() {
        // Catches: a rollback that re-attaches and re-adds every policy the role had before the update, putting
        // back the managed policy and inline policy somebody took off on purpose while it ran.
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String trust = trustFor("lambda.amazonaws.com");
        String kept = policyArn(realIam, "kept");
        String outside = policyArn(realIam, "outside");
        StackResource r = resource();
        String first = roleProps(trust, null, inlinePolicy("keep", MANAGED_POLICY), quoted(kept));
        owner.provision(r, props(first), ctx());
        realIam.attachRolePolicy("app-role", outside);
        realIam.putRolePolicy("app-role", "by-hand", MANAGED_POLICY);
        owner.provision(r, props(roleProps(trust, null, "", "")), update(first));
        realIam.detachRolePolicy("app-role", outside);
        realIam.deleteRolePolicy("app-role", "by-hand");

        assertTrue(owner.rollbackUpdate(r));

        IamRole role = realIam.getRole("app-role");
        assertEquals(Set.of(kept), new HashSet<>(role.getAttachedPolicyArns()));
        assertEquals(Set.of("keep"), role.getInlinePolicies().keySet());
    }

    /** Runs the update of a role that held a boundary, whose second inline policy is refused after the rest. */
    private void failUpdateOfARoleThatHeldABoundary(IamService realIam, IamRoleCfnProvisioner owner,
                                                   HeldBoundary held) {
        doThrow(new AwsException("MalformedPolicyDocument", "policy refused", 400))
                .when(realIam).putRolePolicy(eq("app-role"), eq("second"), anyString());
        assertThrows(AwsException.class, () -> owner.provision(held.resource(), props(held.update(
                inlinePolicy("fresh", MANAGED_POLICY) + "," + inlinePolicy("second", MANAGED_POLICY))),
                update(held.first())));
    }

    @Test
    void aFailedUpdateAddsNothingWhileTheBoundaryTheRoleHadIsNotBack() {
        // Catches: a failed update that puts the inline policy it deleted back on a role whose permissions
        // boundary it could not restore, or the trust policy the role had under the boundary the update set.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        HeldBoundary held = roleThatHeldABoundary(realIam, owner);
        failBoundaryWrite(realIam, held.boundaryBefore());

        failUpdateOfARoleThatHeldABoundary(realIam, owner, held);

        verify(realIam, never()).restoreAssumeRolePolicy(anyString(), anyString(), anyString());
        IamRole role = realIam.getRole("app-role");
        assertNotEquals(held.trustBefore(), role.getAssumeRolePolicyDocument());
        assertEquals(held.boundaryAfter(), role.getPermissionsBoundaryArn());
        assertEquals(Set.of(), role.getInlinePolicies().keySet());
        assertEquals(Set.of(held.dropped()), new HashSet<>(role.getAttachedPolicyArns()));
    }

    @Test
    void aFailedUpdatePutsTheBoundaryTheRoleHadBackBeforeAddingAnything() {
        // Catches: a failed update that puts the inline policy it deleted, or the trust policy, back before
        // the boundary.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        HeldBoundary held = roleThatHeldABoundary(realIam, owner);

        failUpdateOfARoleThatHeldABoundary(realIam, owner, held);

        InOrder order = inOrder(realIam);
        order.verify(realIam).putRolePermissionsBoundary(eq("app-role"), eq(held.boundaryAfter()), anyString());
        order.verify(realIam).restoreRolePermissionsBoundary(eq("app-role"), eq(held.boundaryBefore()), anyString());
        order.verify(realIam).restoreAssumeRolePolicy(eq("app-role"), eq(held.trustBefore()), anyString());
        order.verify(realIam).restoreRolePolicy(eq("app-role"), eq("old"), anyString());
        assertEquals(Set.of("old"), realIam.getRole("app-role").getInlinePolicies().keySet());
    }

    /** Runs the update of a role without a boundary that adds one and attaches a policy, then fails. */
    private void failUpdateOfARoleThatGotABoundary(IamService realIam, IamRoleCfnProvisioner owner,
                                                  GotBoundary got) {
        failUpdateOfARoleThatGotABoundary(realIam, owner, got, got.update());
    }

    private void failUpdateOfARoleThatGotABoundary(IamService realIam, IamRoleCfnProvisioner owner,
                                                  GotBoundary got, String update) {
        doThrow(new AwsException("MalformedPolicyDocument", "policy refused", 400))
                .when(realIam).putRolePolicy(eq("app-role"), eq("fresh"), anyString());
        assertThrows(AwsException.class, () -> owner.provision(got.resource(), props(update),
                update(got.first())));
    }

    @Test
    void aFailedUpdateKeepsTheBoundaryItAddedWhileAnyDetachFailed() {
        // Catches: a failed update that takes the boundary it added off after a detach failed, leaving the
        // policy it attached with nothing capping the role.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        GotBoundary got = roleThatGotABoundary(realIam, owner);
        failDetach(realIam, got.added());

        failUpdateOfARoleThatGotABoundary(realIam, owner, got);

        verify(realIam, never()).deleteRolePermissionsBoundary(anyString(), anyString());
        assertEquals(got.boundary(), realIam.getRole("app-role").getPermissionsBoundaryArn());
    }

    @Test
    void aFailedUpdateTakesTheBoundaryItAddedOffLast() {
        // Catches: a failed update that takes the boundary it added off before the policy it attached, or
        // leaves it on the role.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        GotBoundary got = roleThatGotABoundary(realIam, owner);

        failUpdateOfARoleThatGotABoundary(realIam, owner, got);

        InOrder order = inOrder(realIam);
        order.verify(realIam).detachRolePolicy("app-role", got.added());
        order.verify(realIam).deleteRolePermissionsBoundary(eq("app-role"), anyString());
        assertNull(realIam.getRole("app-role").getPermissionsBoundaryArn());
    }

    private void assertTheOldConfigurationStaysOff(IamService realIam, HeldBoundary held) {
        verify(realIam, never()).restoreAssumeRolePolicy(anyString(), anyString(), anyString());
        verify(realIam, never()).restoreRolePermissionsBoundary(eq("app-role"), eq(held.boundaryBefore()), anyString());
        verify(realIam, never()).restoreRolePolicy(anyString(), anyString(), anyString());
        verify(realIam, never()).attachRolePolicy("app-role", held.dropped());
        IamRole role = realIam.getRole("app-role");
        assertNotEquals(held.trustBefore(), role.getAssumeRolePolicyDocument());
        assertEquals(held.boundaryAfter(), role.getPermissionsBoundaryArn());
    }

    private void assertNothingWentBackWhileTheUpdateStaysOn(IamService realIam, HeldBoundary held) {
        assertTheOldConfigurationStaysOff(realIam, held);
        IamRole role = realIam.getRole("app-role");
        assertEquals(Set.of(), role.getInlinePolicies().keySet());
        assertTrue(role.getAttachedPolicyArns().contains(held.added()));
    }

    /** The policy the update added, inline or managed, that every attempt to take off fails to remove. */
    private static void keepTheUpdatesPolicyOn(IamService realIam, HeldBoundary held, boolean inline) {
        AwsException refused = new AwsException("ServiceFailure", "the policy stays on", 500);
        if (inline) {
            doThrow(refused).when(realIam).deleteRolePolicy("app-role", "fresh");
        } else {
            doThrow(refused).when(realIam).detachRolePolicy("app-role", held.added());
        }
    }

    private static void letTheUpdatesPolicyGo(IamService realIam, HeldBoundary held, boolean inline) {
        if (inline) {
            doCallRealMethod().when(realIam).deleteRolePolicy("app-role", "fresh");
        } else {
            doCallRealMethod().when(realIam).detachRolePolicy("app-role", held.added());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aRollbackAfterAFailedUpdateTakesOffWhatTheUpdateCouldNotAndPutsNothingBackUntilThen(boolean inline) {
        // Catches: a stack rollback that does not know the policy a failed update added and could not take off,
        // counts the removals as done and puts the trust policy, boundary and policies the role had back while
        // the policy is still on the role.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        HeldBoundary held = roleThatHeldABoundary(realIam, owner);
        keepTheUpdatesPolicyOn(realIam, held, inline);
        failUpdateOfARoleThatHeldABoundary(realIam, owner, held);
        clearInvocations(realIam);

        assertThrows(AwsException.class, () -> owner.rollbackUpdate(held.resource()));

        assertTheOldConfigurationStaysOff(realIam, held);
        assertTrue(owner.retainsFailedUpdateState(held.resource()));
        letTheUpdatesPolicyGo(realIam, held, inline);

        assertTrue(owner.rollbackUpdate(held.resource()));

        IamRole role = realIam.getRole("app-role");
        assertEquals(held.trustBefore(), role.getAssumeRolePolicyDocument());
        assertEquals(held.boundaryBefore(), role.getPermissionsBoundaryArn());
        assertEquals(Set.of("old"), role.getInlinePolicies().keySet());
        assertEquals(Set.of(held.dropped()), new HashSet<>(role.getAttachedPolicyArns()));
        assertFalse(owner.retainsFailedUpdateState(held.resource()));
    }

    private static void failTrustWrite(IamService realIam) {
        doThrow(new AwsException("ServiceFailure", "trust write failed", 500)).doCallRealMethod()
                .when(realIam).restoreAssumeRolePolicy(eq("app-role"), anyString(), anyString());
    }

    @Test
    void rollbackKeepsTheBoundaryTheUpdateAddedWhileTheTrustPolicyIsNotBack() {
        // Catches: a rollback that takes the boundary the update added off after it could not put the old trust
        // policy back, leaving the trust policy the update set with nothing capping the role.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        GotBoundary got = roleThatGotABoundary(realIam, owner);
        owner.provision(got.resource(), props(got.updateWithTrustFor("events.amazonaws.com")),
                update(got.first()));
        failTrustWrite(realIam);

        assertThrows(AwsException.class, () -> owner.rollbackUpdate(got.resource()));

        verify(realIam, never()).deleteRolePermissionsBoundary(anyString(), anyString());
        assertEquals(got.boundary(), realIam.getRole("app-role").getPermissionsBoundaryArn());
        assertTrue(owner.retainsFailedUpdateState(got.resource()));
        clearInvocations(realIam);

        assertTrue(owner.rollbackUpdate(got.resource()));

        InOrder order = inOrder(realIam);
        order.verify(realIam).restoreAssumeRolePolicy(eq("app-role"), anyString(), anyString());
        order.verify(realIam).deleteRolePermissionsBoundary(eq("app-role"), anyString());
        assertNull(realIam.getRole("app-role").getPermissionsBoundaryArn());
        assertFalse(owner.retainsFailedUpdateState(got.resource()));
    }

    @Test
    void aFailedUpdateKeepsTheBoundaryItAddedWhileTheTrustPolicyIsNotBack() {
        // Catches: a failed update that takes the boundary it added off after it could not put the old trust
        // policy back, leaving the trust policy it set with nothing capping the role.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        GotBoundary got = roleThatGotABoundary(realIam, owner);
        failTrustWrite(realIam);

        failUpdateOfARoleThatGotABoundary(realIam, owner, got, got.updateWithTrustFor("events.amazonaws.com"));

        verify(realIam, never()).deleteRolePermissionsBoundary(anyString(), anyString());
        assertEquals(got.boundary(), realIam.getRole("app-role").getPermissionsBoundaryArn());
    }

    @Test
    void rollbackLeavesTheTrustPolicyAndBoundaryTheUpdateSetAndPutsNothingBackWhileADetachFailed() {
        // Catches: a rollback that puts the trust policy and boundary the role had back, or the old policies,
        // while the managed policy the update attached is still on the role.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        HeldBoundary held = roleThatHeldABoundary(realIam, owner);
        owner.provision(held.resource(), props(held.update(inlinePolicy("fresh", MANAGED_POLICY))),
                update(held.first()));
        failDetach(realIam, held.added());
        clearInvocations(realIam);

        AwsException failed = assertThrows(AwsException.class, () -> owner.rollbackUpdate(held.resource()));

        assertEquals("ServiceFailure", failed.getErrorCode());
        assertNothingWentBackWhileTheUpdateStaysOn(realIam, held);
        assertTrue(owner.retainsFailedUpdateState(held.resource()));
    }

    @Test
    void aRetryTakesWhatTheUpdateAddedOffBeforeItPutsAnythingBack() {
        // Catches: a retry that puts the trust policy, the boundary or the old policies back before the update's
        // managed policy is detached.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        HeldBoundary held = roleThatHeldABoundary(realIam, owner);
        owner.provision(held.resource(), props(held.update(inlinePolicy("fresh", MANAGED_POLICY))),
                update(held.first()));
        failDetach(realIam, held.added());
        assertThrows(AwsException.class, () -> owner.rollbackUpdate(held.resource()));
        clearInvocations(realIam);

        assertTrue(owner.rollbackUpdate(held.resource()));

        InOrder order = inOrder(realIam);
        order.verify(realIam).detachRolePolicy("app-role", held.added());
        assertTheRoleHadItsConfigurationPutBackInOrder(realIam, owner, order, held);
    }

    @Test
    void aFailedUpdateLeavesTheTrustPolicyAndBoundaryItSetAndPutsNothingBackWhileADetachFailed() {
        // Catches: a failed update that puts the trust policy and boundary the role had back, or the old
        // policies, while the managed policy it attached is still on the role.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        HeldBoundary held = roleThatHeldABoundary(realIam, owner);
        failDetach(realIam, held.added());
        clearInvocations(realIam);

        failUpdateOfARoleThatHeldABoundary(realIam, owner, held);

        assertNothingWentBackWhileTheUpdateStaysOn(realIam, held);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollbackLeavesARewrittenPolicyOffWhenPuttingItBackFailsAndARetryPutsItBack(boolean declaredBefore) {
        // Catches: a rollback that leaves the version of a policy the update wrote on the role when the document
        // the role had could not be put back, for a policy the stack declared and one put on the role by hand.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String trust = trustFor("lambda.amazonaws.com");
        String rewritten = MANAGED_POLICY.replace("Allow", "Deny");
        StackResource r = resource();
        String first = roleProps(trust, null, declaredBefore ? inlinePolicy("old", MANAGED_POLICY) : "", "");
        owner.provision(r, props(first), ctx());
        if (!declaredBefore) {
            realIam.putRolePolicy("app-role", "old", MANAGED_POLICY);
        }
        Map<String, String> inlineBefore = new HashMap<>(realIam.getRole("app-role").getInlinePolicies());
        owner.provision(r, props(roleProps(trust, null, inlinePolicy("old", rewritten), "")), update(first));
        assertNotEquals(inlineBefore.get("old"), realIam.getRole("app-role").getInlinePolicies().get("old"));
        doThrow(new AwsException("ServiceFailure", "try again", 500)).doCallRealMethod()
                .when(realIam).restoreRolePolicy(eq("app-role"), eq("old"), anyString());

        assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertEquals(Set.of(), realIam.getRole("app-role").getInlinePolicies().keySet());
        assertTrue(owner.retainsFailedUpdateState(r));

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(inlineBefore, realIam.getRole("app-role").getInlinePolicies());
        assertFalse(owner.retainsFailedUpdateState(r));
    }

    @Test
    void aFailedUpdateLeavesARewrittenPolicyOffWhenPuttingItBackFails() {
        // Catches: a failed update that leaves the version of a policy it rewrote on the role when the document
        // the role had could not be put back.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String trust = trustFor("lambda.amazonaws.com");
        String rewritten = MANAGED_POLICY.replace("Allow", "Deny");
        StackResource r = resource();
        String first = roleProps(trust, null, inlinePolicy("old", MANAGED_POLICY), "");
        owner.provision(r, props(first), ctx());
        doThrow(new AwsException("MalformedPolicyDocument", "policy refused", 400))
                .when(realIam).putRolePolicy(eq("app-role"), eq("second"), anyString());
        doThrow(new AwsException("ServiceFailure", "put failed", 500))
                .when(realIam).restoreRolePolicy(eq("app-role"), eq("old"), anyString());

        AwsException failed = assertThrows(AwsException.class, () -> owner.provision(r,
                props(roleProps(trust, null, inlinePolicy("old", rewritten) + ","
                        + inlinePolicy("second", MANAGED_POLICY), "")), update(first)));

        assertEquals("MalformedPolicyDocument", failed.getErrorCode());
        assertEquals(Set.of(), realIam.getRole("app-role").getInlinePolicies().keySet());
    }

    @Test
    void rollbackTouchesNothingOnARoleThatWasReplacedOutsideTheStack() {
        // Catches: a rollback that puts the old trust policy and policies on a role that is another one,
        // created under the name after the update, and reports a restore.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String first = roleProps(trustFor("lambda.amazonaws.com"), null, "", "");
        owner.provision(r, props(first), ctx());
        owner.provision(r, props(roleProps(trustFor("events.amazonaws.com"), null, "", "")), update(first));
        realIam.deleteRole("app-role");
        String replacementTrust = realIam.createRole("app-role", "/", EMPTY_TRUST, null, 3600, Map.of())
                .getAssumeRolePolicyDocument();
        clearInvocations(realIam);

        AwsException refused = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));

        assertTrue(refused.getMessage().contains("was replaced by a different role of the same name"));
        verify(realIam, never()).restoreAssumeRolePolicy(anyString(), anyString(), anyString());
        verify(realIam, never()).updateRole(anyString(), any(), anyInt(), any(), anyBoolean(), anyString());
        assertEquals(replacementTrust, realIam.getRole("app-role").getAssumeRolePolicyDocument());
        assertTrue(owner.retainsFailedUpdateState(r));
    }

    private static String trustForPrincipal(String arn) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"" + arn + "\"},\"Action\":\"sts:AssumeRole\"}]}";
    }

    @Test
    void rollbackPutsTheTrustPolicyBackWhenTheUpdateNamedARoleAsItsPrincipal() {
        // Catches: a rollback that takes the trust policy it finds for a later edit, because the role holds the
        // ID of the principal the update named instead of its ARN.
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "user", EMPTY_TRUST);
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        String caller = realIam.createRole("caller", "/", trustFor("lambda.amazonaws.com"), null, 3600, Map.of())
                .getArn();
        StackResource r = resource();
        String first = roleProps(trustFor("lambda.amazonaws.com"), null, "", "");
        owner.provision(r, props(first), ctx());
        String trustBefore = realIam.getRole("app-role").getAssumeRolePolicyDocument();
        owner.provision(r, props(roleProps(trustForPrincipal(caller), null, "", "")), update(first));
        assertFalse(realIam.getRole("app-role").getAssumeRolePolicyDocument().contains(caller));

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(trustBefore, realIam.getRole("app-role").getAssumeRolePolicyDocument());
    }

    @ParameterizedTest
    @ValueSource(strings = {"trust policy", "permissions boundary"})
    void rollbackKeepsALaterTrustPolicyOrBoundaryAndPutsNoPolicyBackUnderIt(String edited) {
        // Catches: a rollback that overwrites the trust policy or boundary somebody set after the update, or
        // that puts the policies the role had back under it.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        HeldBoundary held = roleThatHeldABoundary(realIam, owner);
        owner.provision(held.resource(), props(held.update("")), update(held.first()));
        String later = policyArn(realIam, "bound-later");
        if (edited.startsWith("trust")) {
            realIam.updateAssumeRolePolicy("app-role", trustFor("ec2.amazonaws.com"));
        } else {
            realIam.putRolePermissionsBoundary("app-role", later);
        }

        AwsException failed = assertThrows(AwsException.class, () -> owner.rollbackUpdate(held.resource()));

        assertEquals("ConcurrentModification", failed.getErrorCode());
        assertEquals("Cannot restore the " + edited + " of role app-role because it was changed after the update.",
                failed.getMessage());
        IamRole role = realIam.getRole("app-role");
        assertEquals(edited.startsWith("trust") ? held.boundaryBefore() : later, role.getPermissionsBoundaryArn());
        assertNotEquals(held.trustBefore(), role.getAssumeRolePolicyDocument());
        assertEquals(Set.of(), role.getInlinePolicies().keySet());
        assertEquals(List.of(), role.getAttachedPolicyArns());
        assertTrue(owner.retainsFailedUpdateState(held.resource()));
    }

    @Test
    void aRolledBackUpdateAfterASkippedRollbackKeepsWhatTheSkippedOneWrote() {
        // Catches: an update that goes back past the one whose rollback was skipped, or that takes the trust
        // policy, boundary and inline policy of that one for a later edit.
        IamService realIam = spiedIam();
        IamRoleCfnProvisioner owner = new IamRoleCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        HeldBoundary held = roleThatHeldABoundary(realIam, owner);
        String second = held.update(inlinePolicy("old", MANAGED_POLICY.replace("Allow", "Deny")));
        owner.provision(held.resource(), props(second), update(held.first()));
        IamRole skipped = realIam.getRole("app-role");
        String trustOfTheSecond = skipped.getAssumeRolePolicyDocument();
        Map<String, String> inlineOfTheSecond = Map.copyOf(skipped.getInlinePolicies());
        doThrow(new AwsException("MalformedPolicyDocument", "policy refused", 400))
                .when(realIam).putRolePolicy(eq("app-role"), eq("second"), anyString());
        String third = roleProps(trustFor("ec2.amazonaws.com"), policyArn(realIam, "bound-third"),
                inlinePolicy("old", MANAGED_POLICY.replace("s3:GetObject", "s3:PutObject")) + ","
                        + inlinePolicy("second", MANAGED_POLICY), "");
        assertThrows(AwsException.class, () -> owner.provision(held.resource(), props(third), update(second)));

        assertTrue(owner.rollbackUpdate(held.resource()));

        IamRole role = realIam.getRole("app-role");
        assertEquals(trustOfTheSecond, role.getAssumeRolePolicyDocument());
        assertEquals(held.boundaryAfter(), role.getPermissionsBoundaryArn());
        assertEquals(inlineOfTheSecond, role.getInlinePolicies());
        assertEquals(List.of(held.added()), role.getAttachedPolicyArns());
    }
}
