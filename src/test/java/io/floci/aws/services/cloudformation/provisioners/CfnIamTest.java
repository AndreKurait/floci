package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.InlinePolicyChange;
import io.floci.aws.services.iam.IamService.StoredInlinePolicyChange;
import io.floci.aws.services.iam.model.ContextProvider;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.OpenIDConnectProvider;
import io.floci.aws.services.iam.model.PolicyVersion;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.invocation.Invocation;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockingDetails;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** What {@link CfnIam} asks for, and that nothing it refuses reaches IAM. */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class CfnIamTest {

    private static final String ROLE_ID = "AROAEXAMPLE";
    private static final String POLICY_ARN = "arn:aws:iam::123456789012:policy/team";
    private static final String DOCUMENT = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
    private static final String OTHER_DOCUMENT = "{\"Version\":\"2012-10-17\",\"Statement\":[{}]}";
    private static final List<String> READS =
            List.of("get", "list", "find", "canonical", "render", "requireNot", "with");

    private IamService iam;
    private CfnResourceAccess access;
    private CfnIam checked;
    private IamRole role;

    @BeforeEach
    void enforce() {
        iam = mock(IamService.class);
        access = mock(CfnResourceAccess.class);
        when(access.enforces()).thenReturn(true);
        checked = new CfnIam(iam, access);
        role = new IamRole();
        role.setRoleId(ROLE_ID);
        role.setRoleName("app");
    }

    /** Every method of the facade that writes, so one added later is tried too. */
    private Stream<Method> writes() {
        return Arrays.stream(CfnIam.class.getDeclaredMethods())
                .filter(method -> !Modifier.isPrivate(method.getModifiers()) && !Modifier.isStatic(method.getModifiers())
                        && !method.isSynthetic())
                .filter(method -> READS.stream().noneMatch(method.getName()::startsWith));
    }

    @ParameterizedTest
    @MethodSource("writes")
    void aRefusedWriteNeverReachesIam(Method write) throws ReflectiveOperationException {
        AwsException refusal = new AwsException("AccessDenied", "no", 403);
        doThrow(refusal).when(access).requireIam(anyString(), anyMap());
        IamRole linked = new IamRole();
        linked.setRoleId(ROLE_ID);
        linked.setServiceLinkedRole(true);
        when(iam.getRole(anyString())).thenReturn(write.getName().contains("ServiceLinked") ? linked : role);
        when(iam.getPolicy(anyString())).thenReturn(new IamPolicy());
        heldForRemoval();

        InvocationTargetException thrown =
                assertThrows(InvocationTargetException.class, () -> write.invoke(checked, arguments(write)));

        assertSame(refusal, thrown.getCause(), write.toString());
        List<String> written = mockingDetails(iam).getInvocations().stream().map(Invocation::getMethod)
                .map(Method::getName).filter(name -> READS.stream().noneMatch(name::startsWith)).toList();
        assertEquals(List.of(), written, write.toString());
    }

    /** What an untag or a prune takes away has to be there, or there is nothing to ask for. */
    private void heldForRemoval() {
        role.setTags(Map.of("team", "a"));
        IamUser user = new IamUser();
        user.setTags(Map.of("team", "a"));
        when(iam.getUser(anyString())).thenReturn(user);
        OpenIDConnectProvider provider = new OpenIDConnectProvider();
        provider.setTags(Map.of("team", "a"));
        when(iam.getOpenIDConnectProvider(anyString())).thenReturn(provider);
        PolicyVersion version = new PolicyVersion();
        version.setVersionId("v1");
        when(iam.listPolicyVersions(anyString())).thenReturn(List.of(version));
    }

    private static Object[] arguments(Method write) {
        Object[] arguments = new Object[write.getParameterCount()];
        Class<?>[] types = write.getParameterTypes();
        for (int i = 0; i < types.length; i++) {
            arguments[i] = types[i] == boolean.class ? false : types[i] == Boolean.class ? Boolean.TRUE
                    : types[i] == int.class || types[i] == Integer.class ? 7200 : types[i] == Map.class ? Map.of("team", "b")
                    : types[i] == List.class || types[i] == Collection.class ? List.of("team")
                    : types[i] == ContextProvider.class ? new ContextProvider()
                    : types[i] == StoredInlinePolicyChange.class
                            ? new StoredInlinePolicyChange(DOCUMENT, OTHER_DOCUMENT, 0, false) : ROLE_ID;
        }
        if ("createPolicy".equals(write.getName())) {
            // The ARN of a policy the stack has under the name already, which is then not created.
            arguments[0] = null;
        } else if ("undoInlinePolicyChange".equals(write.getName())) {
            arguments[0] = "Role";
        }
        return arguments;
    }

    /** {@code withRole} writes nothing itself, and what runs in it reaches IAM through the checks alone. */
    @Test
    void aRefusedWriteInsideWithRoleNeverReachesIam() {
        when(iam.getRole("app")).thenReturn(role);
        when(iam.withRole(eq("app"), any())).thenAnswer(
                call -> call.<Function<IamRole, Object>>getArgument(1).apply(role));
        AwsException refusal = new AwsException("AccessDenied", "no", 403);
        doThrow(refusal).when(access).requireIam(anyString(), anyMap());

        assertSame(refusal, assertThrows(AwsException.class, () -> checked.withRole("app", held -> {
            checked.restoreAssumeRolePolicy("app", OTHER_DOCUMENT);
            return null;
        })));

        verify(iam, never()).restoreAssumeRolePolicy(any(), any());
    }

    /** {@code withUser} as well. */
    @Test
    void aRefusedWriteInsideWithUserNeverReachesIam() {
        IamUser user = new IamUser();
        user.setTags(Map.of("team", "a"));
        when(iam.getUser("app")).thenReturn(user);
        when(iam.withUser(eq("app"), any())).thenAnswer(
                call -> call.<Function<IamUser, Object>>getArgument(1).apply(user));
        AwsException refusal = new AwsException("AccessDenied", "no", 403);
        doThrow(refusal).when(access).requireIam(anyString(), anyMap());

        assertSame(refusal, assertThrows(AwsException.class,
                () -> checked.withUser("app", held -> {
                    checked.untagUser("app", List.of("team"));
                    return null;
                })));

        verify(iam, never()).untagUser(any(), any());
    }

    @Test
    void aWriteThatChangesNothingIsNotMadeAndAsksForNothing() {
        role.setDescription("app role");
        role.setMaxSessionDuration(3600);
        role.setAssumeRolePolicyDocument(DOCUMENT);
        role.setTags(Map.of("team", "a"));
        role.getAttachedPolicyArns().add(POLICY_ARN);
        role.getInlinePolicies().put("inline", DOCUMENT);
        when(iam.getRole("app")).thenReturn(role);
        when(iam.renderAssumeRolePolicy(DOCUMENT)).thenReturn(DOCUMENT);

        assertSame(role, checked.updateRole("app", "app role", 3600));
        checked.updateAssumeRolePolicy("app", DOCUMENT, false);
        checked.restoreAssumeRolePolicy("app", DOCUMENT);
        checked.tagRole("app", Map.of("team", "a"));
        checked.untagRole("app", List.of("gone"));
        checked.attachRolePolicy("app", POLICY_ARN);
        checked.putRolePolicy("app", "inline", DOCUMENT);
        checked.restoreRolePolicy("app", "inline", DOCUMENT);
        checked.putRolePolicyWithRollback("app", "inline", DOCUMENT).rollback().run();

        verify(access, never()).requireIam(anyString(), anyMap());
        assertTrue(mockingDetails(iam).getInvocations().stream().map(call -> call.getMethod().getName())
                .allMatch(name -> READS.stream().anyMatch(name::startsWith)));
    }

    @Test
    void aSigninLimitWriteIsAskedForWithTheLimitAndSkippedOnlyWhereTheRoleHasIt() {
        role.setDescription("app role");
        role.setMaxSessionDuration(3600);
        role.setMaxSigninSessionDuration(7200);
        when(iam.getRole("app")).thenReturn(role);

        assertSame(role, checked.updateRole("app", null, 0, 7200, false));
        verify(access, never()).requireIam(anyString(), anyMap());
        verify(iam, never()).updateRole(anyString(), any(), anyInt(), any(), anyBoolean());

        checked.updateRole("app", null, 0, 10800, false);
        checked.updateRole("app", null, 0, null, true);

        verify(access).requireIam("iam:UpdateRole",
                Map.of("RoleName", "app", "MaxSigninSessionDuration", "10800"));
        verify(access).requireIam("iam:UpdateRole",
                Map.of("RoleName", "app", "ResetMaxSigninSessionDuration", "true"));
        verify(iam).updateRole("app", null, 0, 10800, false);
        verify(iam).updateRole("app", null, 0, null, true);
    }

    @Test
    void aRoleCreatedWithASigninLimitIsAskedForWithItAndRefusedBeforeAnythingIsMade() {
        doThrow(new AwsException("AccessDenied", "no", 403)).when(access).requireIam(eq("iam:CreateRole"), anyMap());

        assertThrows(AwsException.class,
                () -> checked.createRole(false, "app", "/", DOCUMENT, null, 3600, 5400, Map.of(), null));

        verify(access).requireIam("iam:CreateRole", Map.of("RoleName", "app", "Path", "/",
                "AssumeRolePolicyDocument", DOCUMENT, "MaxSigninSessionDuration", "5400"));
        verifyNoInteractions(iam);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anOwnedNameIsAnsweredWithoutTheCreatePermissionOnlyWhileItIsThere(boolean enforced) {
        when(access.enforces()).thenReturn(enforced);
        when(iam.getRole("app")).thenReturn(role);

        AwsException taken = assertThrows(AwsException.class,
                () -> checked.createRole(true, "app", "/", DOCUMENT, null, 3600, null, Map.of(), null));
        assertEquals("EntityAlreadyExists", taken.getErrorCode());
        verify(access, never()).requireIam(anyString(), anyMap());
        verify(iam, never()).createRole(any(), any(), any(), any(), anyInt(), any(), any(), any());

        when(iam.getRole("app")).thenThrow(new AwsException("NoSuchEntity", "gone", 404));
        checked.createRole(true, "app", "/", DOCUMENT, null, 3600, null, Map.of(), null);
        verify(access).requireIam(eq("iam:CreateRole"), anyMap());
    }

    /** Someone else's role of the name is not told apart from none by an unauthorized create. */
    @Test
    void aNameTheStackDoesNotOwnIsAskedForFirst() {
        when(iam.getRole("app")).thenReturn(role);
        doThrow(new AwsException("AccessDenied", "no", 403)).when(access).requireIam(eq("iam:CreateRole"), anyMap());

        AwsException refused = assertThrows(AwsException.class,
                () -> checked.createRole(false, "app", "/", DOCUMENT, null, 3600, null, Map.of(), null));

        assertEquals("AccessDenied", refused.getErrorCode());
    }

    @Test
    void anUndoAsksForTheRequestItStandsFor() {
        when(iam.getRole("app")).thenReturn(role);
        Runnable undone = mock(Runnable.class);
        when(iam.putRolePolicyWithRollback("app", "inline", DOCUMENT))
                .thenReturn(new InlinePolicyChange(OTHER_DOCUMENT, 0, undone));
        when(iam.putRolePolicyWithRollback("app", "added", DOCUMENT))
                .thenReturn(new InlinePolicyChange(null, 0, undone));
        InlinePolicyChange changed = checked.putRolePolicyWithRollback("app", "inline", DOCUMENT);
        InlinePolicyChange added = checked.putRolePolicyWithRollback("app", "added", DOCUMENT);

        doThrow(new AwsException("AccessDenied", "no", 403)).when(access).requireIam(eq("iam:PutRolePolicy"),
                eq(Map.of("RoleName", "app", "PolicyName", "inline", "PolicyDocument", OTHER_DOCUMENT)));
        assertThrows(AwsException.class, changed.rollback()::run);
        verify(undone, never()).run();

        added.rollback().run();
        verify(access).requireIam("iam:DeleteRolePolicy", Map.of("RoleName", "app", "PolicyName", "added"));
        verify(undone).run();
    }

    /** The undo after the stack's update asks for the put or delete it makes, and for nothing where none is owed. */
    @Test
    void aStoredUndoAsksForTheRequestItStandsForUnlessThePolicyIsBackAlready() {
        when(iam.getRole("app")).thenReturn(role);
        when(iam.getRolePolicy("app", "changed")).thenReturn(DOCUMENT);
        when(iam.getRolePolicy("app", "added")).thenReturn(DOCUMENT);
        when(iam.getRolePolicy("app", "back")).thenReturn(OTHER_DOCUMENT);
        when(iam.getRolePolicy("app", "off")).thenThrow(new AwsException("NoSuchEntity", "gone", 404));
        StoredInlinePolicyChange changed = new StoredInlinePolicyChange(OTHER_DOCUMENT, DOCUMENT, 0, false);
        StoredInlinePolicyChange added = new StoredInlinePolicyChange(null, DOCUMENT, 0, false);
        StoredInlinePolicyChange same = new StoredInlinePolicyChange(DOCUMENT, DOCUMENT, 0, false);

        checked.undoInlinePolicyChange("Role", "app", "back", changed);
        checked.undoInlinePolicyChange("Role", "app", "off", added);
        checked.undoInlinePolicyChange("Role", "app", "changed", same);
        verify(access, never()).requireIam(anyString(), anyMap());
        checked.undoInlinePolicyChange("Role", "app", "changed", changed);
        verify(access).requireIam("iam:PutRolePolicy",
                Map.of("RoleName", "app", "PolicyName", "changed", "PolicyDocument", OTHER_DOCUMENT));

        doThrow(new AwsException("AccessDenied", "no", 403)).when(access).requireIam("iam:DeleteRolePolicy",
                Map.of("RoleName", "app", "PolicyName", "added"));
        assertThrows(AwsException.class, () -> checked.undoInlinePolicyChange("Role", "app", "added", added));

        // Catches: an undo that is refused and still made.
        verify(iam, never()).undoInlinePolicyChange("Role", "app", "added", added);
        verify(iam).undoInlinePolicyChange("Role", "app", "changed", changed);
    }

    /** A principal that is gone is reported as gone, which a delete takes for done, whatever the caller may do. */
    @Test
    void aGonePrincipalNeedsNoPermissionToTakeSomethingFrom() {
        when(iam.getRole("app")).thenThrow(new AwsException("NoSuchEntity", "gone", 404));

        for (Runnable removal : List.<Runnable>of(() -> checked.detachRolePolicy("app", POLICY_ARN),
                () -> checked.deleteRolePolicy("app", "inline"))) {
            assertEquals("NoSuchEntity", assertThrows(AwsException.class, removal::run).getErrorCode());
        }

        verify(access, never()).requireIam(anyString(), anyMap());
    }

    /** One the stack goes back to is written as a former one, and one the role has already is not written at all. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aTrustPolicyIsWrittenWhereItIsAnotherOne(boolean enforced) {
        when(access.enforces()).thenReturn(enforced);
        role.setAssumeRolePolicyDocument(DOCUMENT);
        when(iam.getRole("app")).thenReturn(role);
        when(iam.renderAssumeRolePolicy(DOCUMENT)).thenReturn(DOCUMENT);

        assertEquals(DOCUMENT, checked.updateAssumeRolePolicy("app", DOCUMENT, false));
        verify(access, never()).requireIam(anyString(), anyMap());
        checked.updateAssumeRolePolicy("app", "{}", false);
        verify(iam).updateAssumeRolePolicy("app", "{}");
        checked.updateAssumeRolePolicy("app", "[]", true);
        verify(iam).updateFormerAssumeRolePolicy("app", "[]");
        verify(access).requireIam("iam:UpdateAssumeRolePolicy", Map.of("RoleName", "app", "PolicyDocument", "[]"));
        verify(iam, never()).updateAssumeRolePolicy("app", DOCUMENT);
    }

    @Test
    void withEnforcementOffEveryWriteGoesToIamAsItIs() {
        when(access.enforces()).thenReturn(false);
        role.getInlinePolicies().put("inline", DOCUMENT);

        checked.putRolePolicy("app", "inline", DOCUMENT);
        checked.tagRole("app", Map.of());
        checked.createRole(false, "app", "/", DOCUMENT, null, 3600, null, Map.of(), null);

        verify(iam).putRolePolicy("app", "inline", DOCUMENT);
        verify(iam).tagRole("app", Map.of());
        verify(iam).createRole("app", "/", DOCUMENT, null, 3600, null, Map.of(), null);
        verify(iam, never()).getRole(any());
    }

    /** The check is made for the user, with the password kept out of what is decided on. */
    @Test
    void aLoginProfileWriteAsksForItsActionOnTheUserWithoutThePassword() {
        checked.createLoginProfile("ann", "Sup3r$ecret!", true);
        checked.updateLoginProfile("ann", "N3w$ecret!", null);
        when(iam.getLoginProfile("ann")).thenReturn(null);
        checked.deleteLoginProfile("ann");

        verify(access).requireIam("iam:CreateLoginProfile", Map.of("UserName", "ann"));
        verify(access).requireIam("iam:UpdateLoginProfile", Map.of("UserName", "ann"));
        verify(access).requireIam("iam:DeleteLoginProfile", Map.of("UserName", "ann"));
        verify(iam).createLoginProfile("ann", "Sup3r$ecret!", true);
        verify(iam).updateLoginProfile("ann", "N3w$ecret!", null);
        verify(iam).deleteLoginProfile("ann");
    }

    @Test
    void aLoginProfileWriteAsksWithTheLimitOfTheSigninSessionItSetsOrTakesOff() {
        checked.createLoginProfile("ann", "Sup3r$ecret!", true, 7200);
        checked.updateLoginProfile("ann", null, null, 3600, false);
        checked.updateLoginProfile("ann", null, null, null, true);
        checked.updateLoginProfile("ann", null, false, null, false);

        verify(access).requireIam("iam:CreateLoginProfile",
                Map.of("UserName", "ann", "MaxSigninSessionDuration", "7200"));
        verify(access).requireIam("iam:UpdateLoginProfile",
                Map.of("UserName", "ann", "MaxSigninSessionDuration", "3600"));
        verify(access).requireIam("iam:UpdateLoginProfile",
                Map.of("UserName", "ann", "ResetMaxSigninSessionDuration", "true"));
        verify(access).requireIam("iam:UpdateLoginProfile", Map.of("UserName", "ann"));
        verify(iam).createLoginProfile("ann", "Sup3r$ecret!", true, 7200);
        verify(iam).updateLoginProfile("ann", null, null, 3600, false);
        verify(iam).updateLoginProfile("ann", null, null, null, true);
        verify(iam).updateLoginProfile("ann", null, false);
    }

    /** A provisioner that holds IAM itself writes unasked. */
    @Test
    void noOtherProvisionerHoldsIam() throws IOException {
        Path provisioners = Path.of("src/main/java/io/floci/aws/services/cloudformation/provisioners");
        try (Stream<Path> sources = Files.list(provisioners)) {
            List<String> holders = sources.filter(source -> !source.endsWith("CfnIam.java"))
                    .filter(source -> read(source).matches("(?s).*\\bIamService\\s+\\w+\\s*[;,)=].*"))
                    .map(source -> source.getFileName().toString()).toList();
            assertEquals(List.of(), holders);
        }
    }

    private static String read(Path source) {
        try {
            return Files.readString(source);
        } catch (IOException e) {
            throw new AssertionError(source.toString(), e);
        }
    }
}
