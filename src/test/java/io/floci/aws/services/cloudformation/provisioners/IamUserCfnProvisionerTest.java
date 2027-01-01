package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.CfnResourceAccesses;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.LoginProfile;
import io.floci.aws.testutil.IamInlinePolicyMock;
import io.floci.aws.testutil.IamServiceTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.invocation.InvocationOnMock;
import org.mockito.stubbing.Answer;
import org.mockito.stubbing.Stubber;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.props;
import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.returnsFirstArg;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class IamUserCfnProvisionerTest {

    private static final String ACCOUNT_ID = "000000000000";

    private final IamService iam = mock(IamService.class);
    private final IamUserCfnProvisioner provisioner = new IamUserCfnProvisioner(CfnResourceAccesses.uncheckedIam(iam));
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @BeforeEach
    void configureInlinePolicyChanges() {
        IamInlinePolicyMock.configure(iam);
        when(iam.canonicalPolicyArn(anyString())).thenAnswer(returnsFirstArg());
        when(iam.getGroup(anyString())).thenAnswer(call -> group(call.getArgument(0)));
        when(iam.listGroupsForUser(anyString())).thenAnswer(call ->
                iam.getUser(call.getArgument(0)).getGroupNames().stream().map(name -> group(name)).toList());
        when(iam.withUser(any(), any())).thenAnswer(call ->
                call.<Function<IamUser, Object>>getArgument(1).apply(iam.getUser(call.getArgument(0))));
        carryOutWrites();
    }

    private static IamGroup group(String name) {
        return new IamGroup("AGPA" + name, name, "/", "arn");
    }

    /** Has the mocked IAM keep what it is told to write, as an undo compares it with what the update wrote. */
    private void carryOutWrites() {
        doAnswer(change(call -> user(call).setPath(call.getArgument(2))))
                .when(iam).updateUser(any(), isNull(), any());
        doAnswer(change(call -> user(call).setPermissionsBoundaryArn(call.getArgument(1))))
                .when(iam).putUserPermissionsBoundary(any(), any());
        doAnswer(change(call -> user(call).setPermissionsBoundaryArn(call.getArgument(1))))
                .when(iam).restoreUserPermissionsBoundary(any(), any());
        doAnswer(change(call -> user(call).setPermissionsBoundaryArn(null)))
                .when(iam).deleteUserPermissionsBoundary(any());
        doAnswer(change(call -> user(call).getAttachedPolicyArns().add(call.getArgument(1))))
                .when(iam).attachUserPolicy(any(), any());
        doAnswer(change(call -> user(call).getAttachedPolicyArns().remove(call.<String>getArgument(1))))
                .when(iam).detachUserPolicy(any(), any());
        Answer<Void> join = change(call -> iam.getUser(call.getArgument(1)).getGroupNames().add(call.getArgument(0)));
        doAnswer(join).when(iam).addUserToGroup(any(), any(), any());
        doAnswer(join).when(iam).restoreUserInGroup(any(), any());
        doAnswer(change(call -> iam.getUser(call.getArgument(1)).getGroupNames().remove(call.<String>getArgument(0))))
                .when(iam).removeUserFromGroup(any(), any());
        Answer<Void> write = change(call -> user(call).getInlinePolicies()
                .put(call.getArgument(1), call.getArgument(2)));
        doAnswer(write).when(iam).putUserPolicy(any(), any(), any());
        doAnswer(write).when(iam).restoreUserPolicy(any(), any(), any());
        doAnswer(change(call -> user(call).getInlinePolicies().remove(call.<String>getArgument(1))))
                .when(iam).deleteUserPolicy(any(), any());
        doAnswer(change(call -> user(call).getTags().putAll(call.getArgument(1))))
                .when(iam).tagUser(any(), any());
        doAnswer(change(call -> user(call).getTags().keySet().removeAll(call.<List<String>>getArgument(1))))
                .when(iam).untagUser(any(), any());
    }

    private IamUser user(InvocationOnMock call) {
        return iam.getUser(call.getArgument(0));
    }

    private static Answer<Void> change(Consumer<InvocationOnMock> write) {
        return call -> {
            write.accept(call);
            return null;
        };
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

        when(engine.resolveJsonAttributeStrict(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node != null && node.isString() ? node.asString() : node.toString();
        });

        return new ProvisionContext(engine, "us-east-1", ACCOUNT_ID, "test-stack");
    }

    private ProvisionContext updateCtx(String priorPhysicalId) {
        ProvisionContext base = ctx();
        return new ProvisionContext(base.engine(), base.region(), base.accountId(), base.stackName(), priorPhysicalId);
    }

    private StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("AppUser");
        r.setResourceType("AWS::IAM::User");
        r.setAttributes(new HashMap<>());
        return r;
    }

    private IamUser stubCreate(String userName, String path) {
        IamUser user = new IamUser("AIDA" + userName, userName, path,
                "arn:aws:iam::" + ACCOUNT_ID + ":user" + path + userName);
        when(iam.createUser(eq(userName), eq(path), any())).thenReturn(user);
        when(iam.getUser(userName)).thenReturn(user);
        return user;
    }

    @Test
    void declaresIamUserResourceType() {
        assertEquals(Set.of("AWS::IAM::User"), provisioner.resourceTypes());
    }

    @Test
    void provisionCreatesUserWithExplicitUserNameAndDefaultPath() {
        stubCreate("custom-user", "/");
        StackResource r = resource();

        provisioner.provision(r, props("""
                {
                  "UserName": "custom-user"
                }
                """), ctx());

        assertEquals("custom-user", r.getPhysicalId());
        assertEquals("arn:aws:iam::" + ACCOUNT_ID + ":user/custom-user", r.getAttributes().get("Arn"));
        verify(iam).createUser("custom-user", "/", null);
    }

    @Test
    void provisionCreatesUserWithCustomPath() {
        stubCreate("custom-user", "/engineering/");
        StackResource r = resource();

        provisioner.provision(r, props("""
                {
                  "UserName": "custom-user",
                  "Path": "/engineering/"
                }
                """), ctx());

        assertEquals("custom-user", r.getPhysicalId());
        assertEquals("arn:aws:iam::" + ACCOUNT_ID + ":user/engineering/custom-user", r.getAttributes().get("Arn"));
        verify(iam).createUser("custom-user", "/engineering/", null);
    }

    @Test
    void provisionGeneratesPhysicalNameWhenUserNameIsOmitted() {
        when(iam.createUser(any(), eq("/"), any())).thenAnswer(inv -> {
            String name = inv.getArgument(0);
            return new IamUser("AIDA" + name, name, "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/" + name);
        });
        StackResource r = resource();

        provisioner.provision(r, mapper.createObjectNode(), ctx());

        assertNotNull(r.getPhysicalId());
        assertTrue(r.getPhysicalId().contains("test-stack"));
        assertEquals("arn:aws:iam::" + ACCOUNT_ID + ":user/" + r.getPhysicalId(), r.getAttributes().get("Arn"));
    }

    @Test
    void provisionAttachesManagedPoliciesAndInlinePoliciesAndGroups() {
        IamUser user = stubCreate("app-user", "/");
        StackResource r = resource();

        provisioner.provision(r, props("""
                {
                  "UserName": "app-user",
                  "Groups": ["developers", "qa"],
                  "Tags": [
                    {"Key": "Environment", "Value": "test"},
                    {"Key": "Owner", "Value": "platform"}
                  ],
                  "ManagedPolicyArns": [
                    "arn:aws:iam::aws:policy/ReadOnlyAccess",
                    "arn:aws:iam::aws:policy/PowerUserAccess"
                  ],
                  "Policies": [
                    {
                      "PolicyName": "s3-access",
                      "PolicyDocument": {"Version": "2012-10-17", "Statement": []}
                    }
                  ]
                }
                """), ctx());

        verify(iam).addUserToGroup("developers", "app-user", List.of());
        verify(iam).addUserToGroup("qa", "app-user", List.of());
        verify(iam).attachUserPolicy("app-user", "arn:aws:iam::aws:policy/ReadOnlyAccess");
        verify(iam).attachUserPolicy("app-user", "arn:aws:iam::aws:policy/PowerUserAccess");
        verify(iam).putUserPolicy(eq("app-user"), eq("s3-access"), any());
        verify(iam).tagUser("app-user", Map.of("Environment", "test", "Owner", "platform"));
    }

    @Test
    void anInlinePolicyThatIsNoValueIsLeftOut() {
        stubCreate("app-user", "/");

        provisioner.provision(resource(), props("""
                {
                  "UserName": "app-user",
                  "Policies": [
                    {"Ref": "AWS::NoValue"},
                    {"PolicyName": "s3-access", "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                  ]
                }
                """), ProvisionContexts.standalone(null, null));

        verify(iam).putUserPolicy(eq("app-user"), eq("s3-access"), any());
    }

    @Test
    void anotherUserNameMakesANewUserAndLeavesTheOldOne() {
        StackResource r = resource();
        r.setPhysicalId("old-user");
        r.getAttributes().putAll(Map.of("__FlociUserId", "AIDAold", "__FlociGroups", "old-group"));
        when(iam.createUser("new-user", "/", null)).thenReturn(new IamUser("AIDAnew", "new-user", "/",
                "arn:aws:iam::" + ACCOUNT_ID + ":user/new-user"));

        provisioner.provision(r, props("""
                {
                  "UserName": "new-user"
                }
                """), updateCtx("old-user"));

        assertEquals("new-user", r.getPhysicalId());
        assertEquals("AIDAnew", r.getAttributes().get("__FlociUserId"));
        assertNull(r.getAttributes().get("__FlociGroups"));
        assertNull(r.getAttributes().get(CfnRollback.IAM_USER_UPDATE_SNAPSHOT_ATTR));
        verify(iam, never()).deleteUser(any());
        verify(iam, never()).removeUserFromGroup(any(), any());
    }

    @Test
    void deleteDetachesPoliciesRemovesGroupsAndDeletesUser() {
        IamUser user = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        user.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/ReadOnlyAccess");
        user.getInlinePolicies().put("inline-1", "{}");
        user.getGroupNames().add("dev-group");
        when(iam.getUser("my-user")).thenReturn(user);

        AccessKey key = new AccessKey("AKIA123", "secret", "my-user");
        when(iam.listAccessKeys("my-user")).thenReturn(List.of(key));

        provisioner.delete("AWS::IAM::User", "my-user", "us-east-1");

        verify(iam).detachUserPolicy("my-user", "arn:aws:iam::aws:policy/ReadOnlyAccess");
        verify(iam).deleteUserPolicy("my-user", "inline-1");
        verify(iam).removeUserFromGroup("dev-group", "my-user");
        verify(iam).deleteAccessKey("my-user", "AKIA123");
        verify(iam).deleteUser("my-user");
    }

    @Test
    void deleteRemovesLoginProfileBeforeDeletingUser() {
        IamUser user = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        when(iam.getUser("my-user")).thenReturn(user);

        provisioner.delete("AWS::IAM::User", "my-user", "us-east-1");

        InOrder order = inOrder(iam);
        order.verify(iam).deleteLoginProfile("my-user");
        order.verify(iam).deleteUser("my-user");
    }

    @Test
    void deleteToleratesUserWithoutLoginProfile() {
        IamUser user = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        when(iam.getUser("my-user")).thenReturn(user);
        doThrow(new AwsException("NoSuchEntity", "Login Profile for User my-user cannot be found.", 404))
                .when(iam).deleteLoginProfile("my-user");

        provisioner.delete("AWS::IAM::User", "my-user", "us-east-1");

        verify(iam).deleteUser("my-user");
    }

    @Test
    void deleteToleratesAlreadyDeletedUser() {
        when(iam.getUser("already-gone"))
                .thenThrow(new AwsException("NoSuchEntity", "User does not exist", 404));

        provisioner.delete("AWS::IAM::User", "already-gone", "us-east-1");

        verify(iam, never()).deleteUser(any());
    }

    @Test
    void updateReconcilesRemovedGroupsManagedPoliciesAndInlinePolicies() {
        IamUser existing = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        existing.getGroupNames().add("keep-group");
        existing.getGroupNames().add("drop-group");
        existing.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/Keep");
        existing.getAttachedPolicyArns().add("arn:aws:iam::aws:policy/Drop");
        existing.getInlinePolicies().put("keep-inline", "{}");
        existing.getInlinePolicies().put("drop-inline", "{}");
        existing.getTags().put("keep-tag", "same");
        existing.getTags().put("update-tag", "old");
        existing.getTags().put("drop-tag", "remove-me");

        when(iam.createUser(eq("my-user"), eq("/"), any())).thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("my-user");
        r.getAttributes().put("__FlociGroups", "keep-group\ndrop-group");
        r.getAttributes().put("__FlociManagedPolicyArns", "arn:aws:iam::aws:policy/Keep\narn:aws:iam::aws:policy/Drop");
        r.getAttributes().put("__FlociInlinePolicyNames", "keep-inline\ndrop-inline");

        TagFixtures.gave(r, "drop-tag");
        provisioner.provision(r, props("""
                {
                  "UserName": "my-user",
                  "Groups": ["keep-group"],
                  "ManagedPolicyArns": ["arn:aws:iam::aws:policy/Keep"],
                  "Tags": [
                    {"Key": "keep-tag", "Value": "same"},
                    {"Key": "update-tag", "Value": "new"},
                    {"Key": "add-tag", "Value": "added"}
                  ],
                  "Policies": [
                    {
                      "PolicyName": "keep-inline",
                      "PolicyDocument": {"Version": "2012-10-17", "Statement": []}
                    }
                  ]
                }
                """), updateCtx("my-user"));

        verify(iam).removeUserFromGroup("drop-group", "my-user");
        verify(iam).detachUserPolicy("my-user", "arn:aws:iam::aws:policy/Drop");
        verify(iam).deleteUserPolicy("my-user", "drop-inline");
        verify(iam, never()).removeUserFromGroup("keep-group", "my-user");
        verify(iam, never()).detachUserPolicy("my-user", "arn:aws:iam::aws:policy/Keep");
        InOrder policyOrder = inOrder(iam);
        policyOrder.verify(iam).deleteUserPolicy("my-user", "keep-inline");
        policyOrder.verify(iam).putUserPolicy(eq("my-user"), eq("keep-inline"), any());
        verify(iam).tagUser("my-user", Map.of("update-tag", "new", "add-tag", "added"));
        verify(iam).untagUser("my-user", List.of("drop-tag"));
    }

    @Test
    void failedTagReconciliationRestoresPriorTags() {
        StackResource r = resource();
        owner.provision(r, appUser("""
                "Tags": [{"Key": "keep-tag", "Value": "old"}, {"Key": "drop-tag", "Value": "restore-me"}]"""), ctx());
        doThrow(new AwsException("ServiceFailure", "tag removal failed", 500))
                .when(realIam).untagUser("app-user", List.of("drop-tag"));

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r, appUser("""
                "Tags": [{"Key": "keep-tag", "Value": "new"}, {"Key": "add-tag", "Value": "added"}]"""),
                updateCtx("app-user")));

        assertEquals("tag removal failed", failure.getMessage());
        assertEquals(0, failure.getSuppressed().length);
        assertFalse(r.getAttributes().containsKey(SNAPSHOT));
        assertFalse(r.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        verify(realIam).tagUser("app-user", Map.of("keep-tag", "new", "add-tag", "added"));
        verify(realIam).untagUser("app-user", List.of("drop-tag"));
        verify(realIam).untagUser("app-user", List.of("add-tag"));
        verify(realIam).tagUser("app-user", Map.of("keep-tag", "old"));
        assertEquals(Map.of("keep-tag", "old", "drop-tag", "restore-me"), realIam.getUser("app-user").getTags());
    }

    /** The update writes the tag under its old key, and fails after that. */
    @Test
    void failedUpdateRestoresATagWhoseKeyChangedCase() {
        StackResource r = resource();
        owner.provision(r, appUser(TEAM.formatted("before")), ctx());
        TagFixtures.gave(r, "team");
        failOnce().when(realIam).createLoginProfile(eq("app-user"), anyString(), anyBoolean());

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r,
                appUser("\"Tags\": [{\"Key\": \"TEAM\", \"Value\": \"after\"}], " + NEW_PASSWORD),
                updateCtx("app-user")));

        assertEquals(0, failure.getSuppressed().length);
        assertEquals(Map.of("team", "before"), realIam.getUser("app-user").getTags());
    }

    /** Someone changes the boundary while the update runs, so the undo leaves it and reports that. */
    @Test
    void failedUpdateKeepsABoundaryChangedMeanwhile() {
        String before = createPolicy("before");
        String after = createPolicy("after");
        String other = createPolicy("other");
        StackResource r = resource();
        owner.provision(r, appUser(boundary(before) + "\"Path\": \"/before/\""), ctx());
        doAnswer(call -> {
            realIam.putUserPermissionsBoundary("app-user", other);
            throw new AwsException("ServiceFailure", "tag failed", 500);
        }).when(realIam).tagUser(any(), any());

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r,
                appUser(boundary(after) + "\"Path\": \"/after/\", " + TEAM.formatted("after")),
                updateCtx("app-user")));

        assertEquals("tag failed", failure.getMessage());
        assertEquals(List.of("Cannot restore the permissions boundary of user app-user because it was changed after "
                + "the update."), Stream.of(failure.getSuppressed()).map(Throwable::getMessage).toList());
        assertEquals("Could not restore user after failed update: tag failed",
                r.getAttributes().get(CfnRollback.UPDATE_ROLLBACK_FAILURE_ATTR));
        assertEquals(other, realIam.getUser("app-user").getPermissionsBoundaryArn());
        assertEquals("/before/", realIam.getUser("app-user").getPath());
    }

    @Test
    void failedCreateDeletesTheUserAndItsGrants() {
        String arn = createPolicy("added");
        realIam.createGroup("developers", "/");
        doThrow(new AwsException("ServiceFailure", "tag failed", 500)).when(realIam).tagUser(any(), any());
        StackResource r = resource();

        AwsException failure = assertThrows(AwsException.class, () -> owner.provision(r,
                appUser(boundary(arn) + managed(arn) + ", \"Groups\": [\"developers\"], "
                        + inline("app", DOCUMENT) + ", " + TEAM.formatted("after")), ctx()));

        assertEquals("tag failed", failure.getMessage());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals("NoSuchEntity",
                assertThrows(AwsException.class, () -> realIam.getUser("app-user")).getErrorCode());
        assertFalse(r.getAttributes().containsKey(CfnRollback.ROLLBACK_OWNED_ATTR));
        assertFalse(r.getAttributes().containsKey(SNAPSHOT));
    }

    @Test
    void updateReconcilesPathChange() {
        IamUser existing = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        when(iam.createUser(eq("my-user"), eq("/new-path/"), any())).thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("my-user");

        provisioner.provision(r, props("""
                {
                  "UserName": "my-user",
                  "Path": "/new-path/"
                }
                """), updateCtx("my-user"));

        verify(iam).updateUser("my-user", null, "/new-path/");
    }

    /** A stack goes by the UserName, the schema's primaryIdentifier, which gives a user no ID at all. */
    @Test
    void updateActsOnTheUserItsNameNames() {
        IamUser replacement = new IamUser("AIDAnew-user", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        when(iam.createUser(eq("my-user"), eq("/"), any())).thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(replacement);

        StackResource r = resource();
        r.setPhysicalId("my-user");

        provisioner.provision(r, props("""
                {
                  "UserName": "my-user",
                  "ManagedPolicyArns": ["arn:aws:iam::aws:policy/Keep"]
                }
                """), updateCtx("my-user"));

        verify(iam).attachUserPolicy("my-user", "arn:aws:iam::aws:policy/Keep");
    }

    @Test
    void policyRenameAndFailedReplacementPreserveQuotaAndUntrackedPolicies() throws Exception {
        IamService realIam = IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "seed", "{}");
        IamUserCfnProvisioner realProvisioner = new IamUserCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));
        StackResource r = resource();
        String policy = "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\","
                + "\"Resource\":\"*\",\"Sid\":\"" + "x".repeat(1_200) + "\"}]}";
        JsonNode original = mapper.readTree("{\"UserName\":\"app-user\",\"Policies\":["
                + "{\"PolicyName\":\"old\",\"PolicyDocument\":" + policy + "}]}");
        realProvisioner.provision(r, original, ctx());
        realIam.putUserPolicy("app-user", "untracked", EMPTY_POLICY_DOCUMENT);
        JsonNode renamed = mapper.readTree("{\"UserName\":\"app-user\",\"Policies\":["
                + "{\"PolicyName\":\"new\",\"PolicyDocument\":" + policy + "}]}");
        realProvisioner.provision(r, renamed, updateCtx("app-user"));
        assertEquals(Map.of("new", policy, "untracked", EMPTY_POLICY_DOCUMENT),
                realIam.getUser("app-user").getInlinePolicies());

        JsonNode overflow = mapper.readTree("{\"UserName\":\"app-user\",\"Policies\":["
                + "{\"PolicyName\":\"replacement\",\"PolicyDocument\":" + policy + "},"
                + "{\"PolicyName\":\"overflow\",\"PolicyDocument\":" + policy + "}]}");
        AwsException failure = assertThrows(AwsException.class,
                () -> realProvisioner.provision(r, overflow, updateCtx("app-user")));
        assertEquals("LimitExceeded", failure.getErrorCode());
        assertEquals(0, failure.getSuppressed().length);
        assertEquals(Map.of("new", policy, "untracked", EMPTY_POLICY_DOCUMENT),
                realIam.getUser("app-user").getInlinePolicies());
    }

    @Test
    void failedUpdateRestoresPriorInlinePolicyAndDetachesNewManagedPolicy() {
        IamUser existing = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        String priorDocument = "{\"Version\":\"2012-10-17\",\"Statement\":[\"prior\"]}";
        existing.getInlinePolicies().put("first", priorDocument);
        when(iam.createUser(eq("my-user"), eq("/"), any())).thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(existing);
        doThrow(new AwsException("MalformedPolicyDocument", "bad policy", 400))
                .when(iam).putUserPolicy(eq("my-user"), eq("second"), any());

        StackResource r = resource();
        r.setPhysicalId("my-user");
        r.getAttributes().put("__FlociUserId", "AIDAuser");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {
                  "UserName": "my-user",
                  "ManagedPolicyArns": ["arn:aws:iam::aws:policy/NewPolicy"],
                  "Policies": [
                    {"PolicyName": "first", "PolicyDocument": {"Version": "2012-10-17", "Statement": []}},
                    {"PolicyName": "second", "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                  ]
                }
                """), updateCtx("my-user")));

        verify(iam).attachUserPolicy("my-user", "arn:aws:iam::aws:policy/NewPolicy");
        verify(iam).detachUserPolicy("my-user", "arn:aws:iam::aws:policy/NewPolicy");
        InOrder order = inOrder(iam);
        order.verify(iam).deleteUserPolicy("my-user", "first");
        order.verify(iam).restoreUserPolicy("my-user", "first", priorDocument);
        verify(iam, never()).deleteUser("my-user");
    }
    private static final String BOUNDARY_OLD = "arn:aws:iam::" + ACCOUNT_ID + ":policy/boundary-old";
    private static final String BOUNDARY_NEW = "arn:aws:iam::" + ACCOUNT_ID + ":policy/boundary-new";

    /** A user this stack already owns, so provision() takes the adoption (update) path. */
    private StackResource adoptExistingUser(String currentBoundary) {
        IamUser existing = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        existing.setPermissionsBoundaryArn(currentBoundary);
        when(iam.createUser(eq("my-user"), eq("/"), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(existing);
        StackResource r = resource();
        r.setPhysicalId("my-user");
        return r;
    }

    @Test
    void createPassesThePermissionsBoundaryToTheUser() {
        stubCreate("custom-user", "/");

        provisioner.provision(resource(), props("""
                {"UserName": "custom-user", "PermissionsBoundary": "%s"}
                """.formatted(BOUNDARY_NEW)), ctx());

        verify(iam).createUser("custom-user", "/", BOUNDARY_NEW);
    }

    @Test
    void updateAppliesAChangedPermissionsBoundary() {
        StackResource r = adoptExistingUser(BOUNDARY_OLD);

        provisioner.provision(r, props("""
                {"UserName": "my-user", "PermissionsBoundary": "%s"}
                """.formatted(BOUNDARY_NEW)), updateCtx("my-user"));

        verify(iam).putUserPermissionsBoundary("my-user", BOUNDARY_NEW);
        verify(iam, never()).deleteUserPermissionsBoundary(any());
    }

    @Test
    void updateRemovesAPermissionsBoundaryTheTemplateDropped() {
        StackResource r = adoptExistingUser(BOUNDARY_OLD);

        provisioner.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtx("my-user"));

        verify(iam).deleteUserPermissionsBoundary("my-user");
    }

    @Test
    void updateLeavesAnUnchangedOrAbsentPermissionsBoundaryAlone() {
        // deleteUserPermissionsBoundary raises NoSuchEntity on a user without one.
        StackResource r = adoptExistingUser(null);

        provisioner.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtx("my-user"));

        verify(iam, never()).deleteUserPermissionsBoundary(any());
        verify(iam, never()).putUserPermissionsBoundary(any(), any());
    }

    @Test
    void createWithoutAValueForThePermissionsBoundarySetsNone() {
        stubCreate("custom-user", "/");

        provisioner.provision(resource(), props("""
                {"UserName": "custom-user", "PermissionsBoundary": {"Ref": "AWS::NoValue"}}
                """), ProvisionContexts.standalone(null, null));

        verify(iam).createUser(eq("custom-user"), eq("/"), isNull());
    }

    @Test
    void updateWithoutAValueForThePermissionsBoundaryRemovesIt() {
        StackResource r = adoptExistingUser(BOUNDARY_OLD);

        provisioner.provision(r, props("""
                {"UserName": "my-user", "PermissionsBoundary": {"Ref": "AWS::NoValue"}}
                """), ProvisionContexts.standalone("my-user", null));

        verify(iam).deleteUserPermissionsBoundary("my-user");
        verify(iam, never()).putUserPermissionsBoundary(any(), any());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"\"", "\" \"", "null"})
    void anEmptyPermissionsBoundaryIsRefusedBeforeTouchingIam(String boundary) {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource(),
                props("{\"UserName\":\"custom-user\",\"PermissionsBoundary\":" + boundary + "}"),
                ProvisionContexts.standalone(null, null)));

        assertEquals("AWS::IAM::User PermissionsBoundary must not be empty.", failure.getMessage());
        verifyNoInteractions(iam);
    }

    @Test
    void failedUpdateRestoresThePriorPermissionsBoundary() {
        String before = createPolicy("before");
        String after = createPolicy("after");
        StackResource r = resource();
        owner.provision(r, appUser("\"PermissionsBoundary\": \"" + before + "\""), ctx());

        assertThrows(AwsException.class, () -> owner.provision(r,
                appUser(boundary(after) + managed("arn:aws:iam::aws:policy/Missing")), updateCtx("app-user")));

        InOrder order = inOrder(realIam);
        order.verify(realIam).putUserPermissionsBoundary("app-user", after);
        order.verify(realIam).restoreUserPermissionsBoundary("app-user", before);
        assertEquals(before, realIam.getUser("app-user").getPermissionsBoundaryArn());
        verify(realIam, never()).deleteUser(any());
    }

    @Test
    void failedUpdateRemovesTheBoundaryItAddedOnlyFromTheAdoptedUser() {
        String after = createPolicy("after");
        StackResource r = resource();
        owner.provision(r, appUser(""), ctx());

        assertThrows(AwsException.class, () -> owner.provision(r,
                appUser(boundary(after) + managed("arn:aws:iam::aws:policy/Missing")), updateCtx("app-user")));

        verify(realIam).deleteUserPermissionsBoundary("app-user");
        assertNull(realIam.getUser("app-user").getPermissionsBoundaryArn());
    }

    private void withoutLoginProfile(String userName) {
        when(iam.getLoginProfile(userName))
                .thenThrow(new AwsException("NoSuchEntity", "Login Profile cannot be found.", 404));
    }

    @Test
    void createSetsTheConsolePasswordOfTheLoginProfile() {
        stubCreate("custom-user", "/");
        withoutLoginProfile("custom-user");

        provisioner.provision(resource(), props("""
                {"UserName": "custom-user",
                 "LoginProfile": {"Password": "Sup3r$ecret!", "PasswordResetRequired": true}}
                """), ctx());

        verify(iam).createLoginProfile("custom-user", "Sup3r$ecret!", true);
    }

    @Test
    void createDoesNotRequirePasswordResetUnlessTheTemplateAsks() {
        stubCreate("custom-user", "/");
        withoutLoginProfile("custom-user");

        provisioner.provision(resource(), props("""
                {"UserName": "custom-user", "LoginProfile": {"Password": "Sup3r$ecret!"}}
                """), ctx());

        verify(iam).createLoginProfile("custom-user", "Sup3r$ecret!", false);
    }

    @Test
    void createWithoutAPasswordIsRefusedBeforeAnythingIsCreated() {
        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {"UserName": "custom-user", "LoginProfile": {"PasswordResetRequired": true}}
                """), ctx()));

        assertEquals("ValidationError", refused.getErrorCode());
        verify(iam, never()).createUser(any(), any(), any());
        verify(iam, never()).createLoginProfile(any(), any(), anyBoolean());
    }

    @Test
    void createWithoutLoginProfileLeavesTheUserWithoutAConsolePassword() {
        stubCreate("custom-user", "/");

        provisioner.provision(resource(), props("""
                {"UserName": "custom-user"}
                """), ctx());

        verify(iam, never()).createLoginProfile(any(), any(), anyBoolean());
        verify(iam, never()).deleteLoginProfile(any());
    }

    @Test
    void refusedPasswordRollsBackTheUserItCreated() {
        stubCreate("custom-user", "/");
        withoutLoginProfile("custom-user");
        when(iam.createLoginProfile("custom-user", "short", false))
                .thenThrow(new AwsException("PasswordPolicyViolation", "too short", 400));

        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {"UserName": "custom-user", "LoginProfile": {"Password": "short"}}
                """), ctx()));

        assertEquals("PasswordPolicyViolation", refused.getErrorCode());
        verify(iam).deleteUser("custom-user");
    }

    @Test
    void updateChangesTheConsolePasswordTheTemplateChanged() {
        StackResource r = adoptExistingUser(null);
        when(iam.getLoginProfile("my-user"))
                .thenReturn(new LoginProfile("my-user", "0ld$ecret!", false, Instant.EPOCH));

        provisioner.provision(r, props("""
                {"UserName": "my-user", "LoginProfile": {"Password": "N3w$ecret!", "PasswordResetRequired": false}}
                """), updateCtx("my-user"));

        verify(iam).updateLoginProfile("my-user", "N3w$ecret!", null);
        verify(iam, never()).createLoginProfile(any(), any(), anyBoolean());
    }

    @Test
    void updateChangesOnlyTheResetFlagWhenThePasswordIsTheStoredOne() {
        StackResource r = adoptExistingUser(null);
        when(iam.getLoginProfile("my-user"))
                .thenReturn(new LoginProfile("my-user", "Sup3r$ecret!", false, Instant.EPOCH));

        provisioner.provision(r, props("""
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!", "PasswordResetRequired": true}}
                """), updateCtx("my-user"));

        verify(iam).updateLoginProfile("my-user", null, true);
    }

    @Test
    void anUpdateSetsTheLimitOfTheSigninSessionAndItsRollbackTakesItOff() {
        StackResource r = adoptExistingUser(null);
        LoginProfile profile = new LoginProfile("my-user", "Sup3r$ecret!", false, Instant.EPOCH);
        when(iam.getLoginProfile("my-user")).thenReturn(profile);
        provisioner.provision(r, props("""
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!", "MaxSigninSessionDuration": 7200}}
                """), updateCtx("my-user"));
        verify(iam).updateLoginProfile("my-user", null, null, 7200, false);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam).updateLoginProfile("my-user", null, null, null, true);
    }

    @Test
    void anUpdateWithoutTheLimitTakesItOffAndItsRollbackPutsItBack() {
        StackResource r = adoptExistingUser(null);
        LoginProfile profile = new LoginProfile("my-user", "Sup3r$ecret!", false, Instant.EPOCH);
        profile.setMaxSigninSessionDuration(7200);
        when(iam.getLoginProfile("my-user")).thenReturn(profile);
        provisioner.provision(r, props("""
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!"}}
                """), updateCtx("my-user"));
        verify(iam).updateLoginProfile("my-user", null, null, null, true);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam).updateLoginProfile("my-user", null, null, 7200, false);
    }

    @Test
    void aLimitOutsideItsRangeIsRefusedBeforeTheUserIsMade() {
        AwsException refused = assertThrows(AwsException.class, () -> provisioner.provision(resource(), props("""
                {"UserName": "new-user", "LoginProfile": {"Password": "Sup3r$ecret!", "MaxSigninSessionDuration": 60}}
                """), ctx()));

        assertEquals("ValidationError", refused.getErrorCode());
        verify(iam, never()).createUser(any(), any(), any());
    }

    @Test
    void updateLeavesAnUnchangedLoginProfileAlone() {
        StackResource r = adoptExistingUser(null);
        when(iam.getLoginProfile("my-user"))
                .thenReturn(new LoginProfile("my-user", "Sup3r$ecret!", true, Instant.EPOCH));

        provisioner.provision(r, props("""
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!", "PasswordResetRequired": true}}
                """), updateCtx("my-user"));

        verify(iam, never()).updateLoginProfile(any(), any(), any());
        verify(iam, never()).createLoginProfile(any(), any(), anyBoolean());
    }

    @Test
    void updateCreatesTheLoginProfileTheUserDoesNotHaveYet() {
        StackResource r = adoptExistingUser(null);
        withoutLoginProfile("my-user");

        provisioner.provision(r, props("""
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!"}}
                """), updateCtx("my-user"));

        verify(iam).createLoginProfile("my-user", "Sup3r$ecret!", false);
    }

    private ProvisionContext updateCtxFrom(String priorPhysicalId, String priorProperties) {
        ProvisionContext base = ctx();
        return new ProvisionContext(base.engine(), base.region(), base.accountId(), base.stackName(),
                priorPhysicalId, event -> {}, props(priorProperties));
    }

    @Test
    void updateDeletesTheLoginProfileTheTemplateDropped() {
        StackResource r = adoptExistingUser(null);

        provisioner.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtxFrom("my-user", """
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!"}}
                """));

        verify(iam).deleteLoginProfile("my-user");
    }

    @Test
    void updateKeepsALoginProfileTheStackNeverDeclared() {
        StackResource r = adoptExistingUser(null);

        provisioner.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtxFrom("my-user", """
                {"UserName": "my-user"}
                """));

        verify(iam, never()).deleteLoginProfile(any());
    }

    @Test
    void updateToleratesADroppedLoginProfileThatIsAlreadyGone() {
        StackResource r = adoptExistingUser(null);
        doThrow(new AwsException("NoSuchEntity", "Login Profile cannot be found.", 404))
                .when(iam).deleteLoginProfile("my-user");

        provisioner.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtxFrom("my-user", """
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!"}}
                """));

        verify(iam).deleteLoginProfile("my-user");
    }

    @Test
    void failedPasswordOnAnUpdateRestoresTheEarlierChangesOfThatUpdate() {
        StackResource r = adoptExistingUser(null);
        when(iam.getLoginProfile("my-user"))
                .thenReturn(new LoginProfile("my-user", "0ld$ecret!", false, Instant.EPOCH));
        doThrow(new AwsException("PasswordPolicyViolation", "reused", 400))
                .when(iam).updateLoginProfile("my-user", "N3w$ecret!", null);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserName": "my-user", "Groups": ["ops"],
                 "LoginProfile": {"Password": "N3w$ecret!"}}
                """), updateCtx("my-user")));

        InOrder order = inOrder(iam);
        order.verify(iam).addUserToGroup("ops", "my-user", List.of());
        order.verify(iam).updateLoginProfile("my-user", "N3w$ecret!", null);
        order.verify(iam).removeUserFromGroup("ops", "my-user");
        verify(iam, never()).deleteUser(any());
    }

    private IamUserCfnProvisioner provisionerRefusing(String action) {
        return provisionerRefusing(iam, action);
    }

    private static IamUserCfnProvisioner provisionerRefusing(IamService iam, String action) {
        CfnResourceAccess access = mock(CfnResourceAccess.class);
        doThrow(new AwsException("AccessDenied", "The caller may not " + action + ".", 403))
                .when(access).requireIam(eq(action), anyMap());
        return new IamUserCfnProvisioner(new CfnIam(iam, access));
    }

    @Test
    void aCallerRefusedCreateLoginProfileGetsNoPasswordAndLosesTheUserItCreated() {
        IamUserCfnProvisioner refusing = provisionerRefusing("iam:CreateLoginProfile");
        stubCreate("custom-user", "/");
        withoutLoginProfile("custom-user");

        AwsException refused = assertThrows(AwsException.class, () -> refusing.provision(resource(), props("""
                {"UserName": "custom-user", "LoginProfile": {"Password": "Sup3r$ecret!"}}
                """), ctx()));

        assertEquals("AccessDenied", refused.getErrorCode());
        verify(iam, never()).createLoginProfile(any(), any(), anyBoolean());
        verify(iam).deleteUser("custom-user");
    }

    @Test
    void aCallerRefusedUpdateLoginProfileLeavesThePasswordAsItWas() {
        IamUserCfnProvisioner refusing = provisionerRefusing("iam:UpdateLoginProfile");
        StackResource r = adoptExistingUser(null);
        when(iam.getLoginProfile("my-user"))
                .thenReturn(new LoginProfile("my-user", "0ld$ecret!", false, Instant.EPOCH));

        AwsException refused = assertThrows(AwsException.class, () -> refusing.provision(r, props("""
                {"UserName": "my-user", "LoginProfile": {"Password": "N3w$ecret!"}}
                """), updateCtx("my-user")));

        assertEquals("AccessDenied", refused.getErrorCode());
        verify(iam, never()).updateLoginProfile(any(), any(), any());
        verify(iam, never()).deleteUser(any());
    }

    @Test
    void aCallerRefusedDeleteLoginProfileKeepsTheProfileTheTemplateDropped() {
        IamUserCfnProvisioner refusing = provisionerRefusing("iam:DeleteLoginProfile");
        StackResource r = adoptExistingUser(null);

        AwsException refused = assertThrows(AwsException.class, () -> refusing.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtxFrom("my-user", """
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!"}}
                """)));

        assertEquals("AccessDenied", refused.getErrorCode());
        verify(iam, never()).deleteLoginProfile(any());
    }

    private static final String SNAPSHOT = "__FlociIamUserUpdateSnapshot";
    private static final String KEEP_POLICY = "arn:aws:iam::aws:policy/Keep";
    private static final String DROP_POLICY = "arn:aws:iam::aws:policy/Drop";
    private static final String NEW_POLICY = "arn:aws:iam::aws:policy/New";
    private static final String OUTSIDE_POLICY = "arn:aws:iam::aws:policy/Outside";

    /** Sets the lists and maps a user holds, as an update the mocked IAM did not carry out would have left them. */
    private static void leave(IamUser user, List<String> groups, List<String> policies, Map<String, String> inline,
                              Map<String, String> tags) {
        user.getGroupNames().clear();
        user.getGroupNames().addAll(groups);
        user.getAttachedPolicyArns().clear();
        user.getAttachedPolicyArns().addAll(policies);
        user.getInlinePolicies().clear();
        user.getInlinePolicies().putAll(inline);
        user.getTags().clear();
        user.getTags().putAll(tags);
    }

    @Test
    void rollbackPutsTheUserBackAsTheUpdateFoundIt() {
        // Catches: a failed stack update leaving the user's new path, permissions boundary, groups, attached and
        // inline policies and tags in place, while the rollback reports the old ones live.
        IamUser existing = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        existing.setPermissionsBoundaryArn(BOUNDARY_OLD);
        leave(existing, List.of("keep-group", "drop-group", "outside-group"),
                List.of(KEEP_POLICY, DROP_POLICY, OUTSIDE_POLICY),
                Map.of("keep-inline", "{}", "drop-inline", "{\"old\":true}", "outside-inline", "{}"),
                Map.of("keep-tag", "old", "drop-tag", "restore-me"));
        when(iam.createUser(eq("my-user"), eq("/new/"), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(existing);
        StackResource r = resource();
        r.setPhysicalId("my-user");
        r.getAttributes().put("__FlociUserId", "AIDAuser");
        r.getAttributes().put("__FlociGroups", "keep-group\ndrop-group");
        r.getAttributes().put("__FlociManagedPolicyArns", KEEP_POLICY + "\n" + DROP_POLICY);
        r.getAttributes().put("__FlociInlinePolicyNames", "keep-inline\ndrop-inline");
        TagFixtures.gave(r, "keep-tag", "drop-tag");

        provisioner.provision(r, props("""
                {
                  "UserName": "my-user",
                  "Path": "/new/",
                  "PermissionsBoundary": "%s",
                  "Groups": ["keep-group", "new-group"],
                  "ManagedPolicyArns": ["%s", "%s"],
                  "Policies": [
                    {"PolicyName": "keep-inline", "PolicyDocument": {"Version": "2012-10-17", "Statement": []}},
                    {"PolicyName": "new-inline", "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}
                  ],
                  "Tags": [{"Key": "keep-tag", "Value": "new"}, {"Key": "add-tag", "Value": "added"}]
                }
                """.formatted(BOUNDARY_NEW, KEEP_POLICY, NEW_POLICY)), updateCtx("my-user"));
        String written = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";
        existing.setPath("/new/");
        existing.setPermissionsBoundaryArn(BOUNDARY_NEW);
        leave(existing, List.of("keep-group", "new-group", "outside-group"),
                List.of(KEEP_POLICY, NEW_POLICY, OUTSIDE_POLICY),
                Map.of("keep-inline", written, "new-inline", written, "outside-inline", "{}"),
                Map.of("keep-tag", "new", "add-tag", "added"));
        assertNotNull(r.getAttributes().get(SNAPSHOT));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam).restoreUserPermissionsBoundary("my-user", BOUNDARY_OLD);
        verify(iam).updateUser("my-user", null, "/");
        verify(iam).restoreUserInGroup("drop-group", "my-user");
        verify(iam).removeUserFromGroup("new-group", "my-user");
        verify(iam).attachUserPolicy("my-user", DROP_POLICY);
        verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        verify(iam).restoreUserPolicy("my-user", "keep-inline", "{}");
        verify(iam).restoreUserPolicy("my-user", "drop-inline", "{\"old\":true}");
        verify(iam).deleteUserPolicy("my-user", "new-inline");
        verify(iam).untagUser("my-user", List.of("add-tag"));
        verify(iam).tagUser("my-user", Map.of("keep-tag", "old", "drop-tag", "restore-me"));
        assertNull(r.getAttributes().get(SNAPSHOT));
        assertEquals(Set.of("keep-group", "drop-group"), CfnTrackedSets.read(r, "__FlociGroups"));
        assertEquals(Set.of(KEEP_POLICY, DROP_POLICY), CfnTrackedSets.read(r, "__FlociManagedPolicyArns"));
        assertEquals(Set.of("keep-inline", "drop-inline"), CfnTrackedSets.read(r, "__FlociInlinePolicyNames"));
    }

    @Test
    void rollbackLeavesWhatTheStackNeverManagedAlone() {
        // Catches: a rollback that detaches or removes everything not in the snapshot, taking a group, policy or
        // inline policy someone attached outside the stack off the user.
        StackResource r = adoptExistingUser(null);
        IamUser existing = iam.getUser("my-user");
        leave(existing, List.of("outside-group"), List.of(OUTSIDE_POLICY), Map.of("outside-inline", "{}"), Map.of());

        provisioner.provision(r, props("""
                {"UserName": "my-user", "Groups": ["ops"], "ManagedPolicyArns": ["%s"]}
                """.formatted(NEW_POLICY)), updateCtx("my-user"));
        existing.getGroupNames().add("ops");
        existing.getAttachedPolicyArns().add(NEW_POLICY);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam).removeUserFromGroup("ops", "my-user");
        verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        verify(iam, never()).removeUserFromGroup("outside-group", "my-user");
        verify(iam, never()).detachUserPolicy("my-user", OUTSIDE_POLICY);
        verify(iam, never()).deleteUserPolicy(any(), any());
        verify(iam, never()).restoreUserInGroup("outside-group", "my-user");
    }

    @Test
    void rollbackWithoutASnapshotRestoresNothing() {
        // Catches: a rollback that claims success for a user whose update left no snapshot.
        assertFalse(provisioner.rollbackUpdate(resource()));
    }

    @Test
    void aCreateTakesNoSnapshotAndTheCommittedUpdateDropsIt() {
        // Catches: a snapshot that outlives the update it belongs to, or a create that leaves one behind.
        stubCreate("custom-user", "/");
        StackResource created = resource();
        provisioner.provision(created, props("""
                {"UserName": "custom-user"}
                """), ctx());
        assertNull(created.getAttributes().get(SNAPSHOT));

        StackResource r = adoptExistingUser(null);
        provisioner.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtx("my-user"));
        assertNotNull(r.getAttributes().get(SNAPSHOT));
        provisioner.completeUpdate(r);
        assertNull(r.getAttributes().get(SNAPSHOT));

        provisioner.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtx("my-user"));
        provisioner.clearUpdate(r);
        assertNull(r.getAttributes().get(SNAPSHOT));
    }

    @Test
    void rollbackDeletesTheUserAnUpdateCreatedBecauseTheKnownOneWasGone() {
        // Catches: a rollback of an update that recreated a missing user leaving the recreated user, with its
        // policies and groups, behind.
        IamUser recreated = stubCreate("my-user", "/");
        when(iam.getUser("my-user")).thenReturn(recreated);
        StackResource r = resource();

        provisioner.provision(r, props("""
                {"UserName": "my-user", "Groups": ["ops"]}
                """), updateCtx("my-user"));

        assertTrue(provisioner.rollbackUpdate(r));
        verify(iam).deleteUser("my-user");
        assertNull(r.getAttributes().get(SNAPSHOT));
        assertNull(r.getAttributes().get("__FlociGroups"));
    }

    @Test
    void aStepThatFailsKeepsTheSnapshotAndALaterRetryRepeatsOnlyWhatIsLeft() {
        // Catches: a rollback that drops its snapshot when one step fails, so a ContinueUpdateRollback finds
        // nothing to undo, or one that stops at the first failing step and leaves the others unrestored.
        StackResource r = adoptExistingUser(null);
        IamUser existing = iam.getUser("my-user");
        provisioner.provision(r, props("""
                {"UserName": "my-user", "Groups": ["ops"], "ManagedPolicyArns": ["%s"]}
                """.formatted(NEW_POLICY)), updateCtx("my-user"));
        existing.getGroupNames().add("ops");
        existing.getAttachedPolicyArns().add(NEW_POLICY);
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .when(iam).detachUserPolicy("my-user", NEW_POLICY);

        AwsException failed = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("ServiceFailure", failed.getErrorCode());
        verify(iam).removeUserFromGroup("ops", "my-user");
        assertNotNull(r.getAttributes().get(SNAPSHOT));
        assertEquals(Set.of("ops"), CfnTrackedSets.read(r, "__FlociGroups"));

        doNothing().when(iam).detachUserPolicy("my-user", NEW_POLICY);
        existing.getGroupNames().remove("ops");
        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam, times(1)).removeUserFromGroup("ops", "my-user");
        verify(iam, times(2)).detachUserPolicy("my-user", NEW_POLICY);
        assertNull(r.getAttributes().get(SNAPSHOT));
        assertEquals(Set.of(), CfnTrackedSets.read(r, "__FlociGroups"));
    }

    /**
     * An adopted user that held {@code BOUNDARY_OLD}, the group {@code drop-group} and the policy
     * {@code DROP_POLICY}, all tracked, which an update replaced with {@code BOUNDARY_NEW}, {@code new-group} and
     * {@code NEW_POLICY}. The mocked IAM carries nothing out, so the user is left as the update would have left it.
     */
    private StackResource updatedUserThatHeldABoundary() {
        StackResource r = adoptExistingUser(BOUNDARY_OLD);
        IamUser existing = iam.getUser("my-user");
        leave(existing, List.of("drop-group"), List.of(DROP_POLICY), Map.of(), Map.of());
        r.getAttributes().put("__FlociGroups", "drop-group");
        r.getAttributes().put("__FlociManagedPolicyArns", DROP_POLICY);
        provisioner.provision(r, props("""
                {"UserName": "my-user", "PermissionsBoundary": "%s", "Groups": ["new-group"],
                 "ManagedPolicyArns": ["%s"]}
                """.formatted(BOUNDARY_NEW, NEW_POLICY)), updateCtx("my-user"));
        existing.setPermissionsBoundaryArn(BOUNDARY_NEW);
        leave(existing, List.of("new-group"), List.of(NEW_POLICY), Map.of(), Map.of());
        return r;
    }

    /** An adopted user without a boundary that an update gave {@code BOUNDARY_NEW}, the group ops and NEW_POLICY. */
    private StackResource updatedUserThatGotABoundary() {
        StackResource r = adoptExistingUser(null);
        IamUser existing = iam.getUser("my-user");
        provisioner.provision(r, props("""
                {"UserName": "my-user", "PermissionsBoundary": "%s", "Groups": ["ops"],
                 "ManagedPolicyArns": ["%s"]}
                """.formatted(BOUNDARY_NEW, NEW_POLICY)), updateCtx("my-user"));
        existing.setPermissionsBoundaryArn(BOUNDARY_NEW);
        leave(existing, List.of("ops"), List.of(NEW_POLICY), Map.of(), Map.of());
        return r;
    }

    @Test
    void rollbackAddsNothingWhileTheBoundaryTheUserHadIsNotBack() {
        // Catches: a rollback that attaches the policy and adds the group the user held while the boundary that
        // capped them is still missing, or that stops taking off what the update added because that step failed.
        StackResource r = updatedUserThatHeldABoundary();
        doThrow(new AwsException("ServiceFailure", "boundary write failed", 500))
                .when(iam).restoreUserPermissionsBoundary("my-user", BOUNDARY_OLD);

        AwsException failed = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("ServiceFailure", failed.getErrorCode());
        verify(iam).removeUserFromGroup("new-group", "my-user");
        verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        verify(iam, never()).restoreUserInGroup("drop-group", "my-user");
        verify(iam, never()).attachUserPolicy("my-user", DROP_POLICY);
        assertNotNull(r.getAttributes().get(SNAPSHOT));
    }

    @Test
    void rollbackPutsTheBoundaryTheUserHadBackBeforeAddingAnything() {
        // Catches: a rollback that puts the groups and policies back before the permissions boundary.
        StackResource r = updatedUserThatHeldABoundary();

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(iam);
        order.verify(iam).restoreUserPermissionsBoundary("my-user", BOUNDARY_OLD);
        order.verify(iam).restoreUserInGroup("drop-group", "my-user");
        order.verify(iam).attachUserPolicy("my-user", DROP_POLICY);
        assertNull(r.getAttributes().get(SNAPSHOT));
    }

    @Test
    void aLaterRetryAddsWhatWasHeldBackOnceTheBoundaryIsBack() {
        // Catches: a rollback that forgets what it held back while the boundary was missing.
        StackResource r = updatedUserThatHeldABoundary();
        IamUser existing = iam.getUser("my-user");
        doThrow(new AwsException("ServiceFailure", "boundary write failed", 500))
                .when(iam).restoreUserPermissionsBoundary("my-user", BOUNDARY_OLD);
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        clearInvocations(iam);
        doNothing().when(iam).restoreUserPermissionsBoundary("my-user", BOUNDARY_OLD);
        leave(existing, List.of(), List.of(), Map.of(), Map.of());

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(iam);
        order.verify(iam).restoreUserPermissionsBoundary("my-user", BOUNDARY_OLD);
        order.verify(iam).restoreUserInGroup("drop-group", "my-user");
        order.verify(iam).attachUserPolicy("my-user", DROP_POLICY);
        assertEquals(Set.of("drop-group"), CfnTrackedSets.read(r, "__FlociGroups"));
    }

    @Test
    void rollbackKeepsTheBoundaryTheUpdateAddedWhileAnyRemovalFailed() {
        // Catches: a rollback that takes the boundary the update added off first, or after a removal failed,
        // leaving the group and policy the update gave the user with nothing capping them.
        StackResource r = updatedUserThatGotABoundary();
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .when(iam).detachUserPolicy("my-user", NEW_POLICY);

        AwsException failed = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("ServiceFailure", failed.getErrorCode());
        verify(iam).removeUserFromGroup("ops", "my-user");
        verify(iam, never()).deleteUserPermissionsBoundary(any());
        assertNotNull(r.getAttributes().get(SNAPSHOT));
    }

    @Test
    void rollbackTakesTheBoundaryTheUpdateAddedOffLastOnceEveryRemovalWorked() {
        // Catches: a rollback that leaves the boundary the update added on the user, or removes it first.
        StackResource r = updatedUserThatGotABoundary();

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(iam);
        order.verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        order.verify(iam).removeUserFromGroup("ops", "my-user");
        order.verify(iam).deleteUserPermissionsBoundary("my-user");
        assertNull(r.getAttributes().get(SNAPSHOT));
    }

    @Test
    void aLaterRetryTakesTheBoundaryTheUpdateAddedOffOnceTheRemovalWorks() {
        // Catches: a retry that no longer knows the update added a boundary once the first attempt failed.
        StackResource r = updatedUserThatGotABoundary();
        failTheDetachOfTheNewPolicyOnceThenLetItWork(r);

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(iam);
        order.verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        order.verify(iam).deleteUserPermissionsBoundary("my-user");
    }

    /**
     * Rolls the user back once with the detach of {@code NEW_POLICY} failing, then forgets those calls, leaves the
     * user with only that policy still attached and lets the detach work, ready for the retry.
     */
    private void failTheDetachOfTheNewPolicyOnceThenLetItWork(StackResource r) {
        IamUser existing = iam.getUser("my-user");
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .when(iam).detachUserPolicy("my-user", NEW_POLICY);
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        clearInvocations(iam);
        doNothing().when(iam).detachUserPolicy("my-user", NEW_POLICY);
        leave(existing, List.of(), List.of(NEW_POLICY), Map.of(), Map.of());
    }

    /** An adopted user at {@code /} whose mocked path and ARN follow the path the update writes. */
    private IamUser userWhoseArnFollowsItsPath() {
        IamUser existing = new IamUser("AIDAuser", "my-user", "/", arnAt("/"));
        when(iam.createUser(eq("my-user"), eq("/new/"), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(existing);
        doAnswer(call -> {
            String path = call.getArgument(2);
            existing.setPath(path);
            existing.setArn(arnAt(path));
            return null;
        }).when(iam).updateUser(eq("my-user"), isNull(), anyString());
        return existing;
    }

    private static String arnAt(String path) {
        return "arn:aws:iam::" + ACCOUNT_ID + ":user" + path + "my-user";
    }

    @Test
    void rollbackSetsTheArnAttributeAgainWithThePathTheUserHad() {
        // Catches: a rollback that puts the path back and leaves GetAtt Arn naming the user at the path of the
        // update that failed.
        userWhoseArnFollowsItsPath();
        StackResource r = resource();
        r.setPhysicalId("my-user");
        r.getAttributes().put("__FlociUserId", "AIDAuser");
        provisioner.provision(r, props("""
                {"UserName": "my-user", "Path": "/new/"}
                """), updateCtx("my-user"));
        assertEquals(arnAt("/new/"), r.getAttributes().get("Arn"));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam).updateUser("my-user", null, "/");
        assertEquals(arnAt("/"), r.getAttributes().get("Arn"));
    }

    @Test
    void aFailedUpdateSetsTheArnAttributeAgainWithThePathTheUserHad() {
        // Catches: a failed update that puts the path back and leaves GetAtt Arn naming the user at the new path.
        userWhoseArnFollowsItsPath();
        StackResource r = resource();
        r.setPhysicalId("my-user");
        r.getAttributes().put("__FlociUserId", "AIDAuser");
        doThrow(new AwsException("NoSuchEntity", "missing policy", 404))
                .when(iam).attachUserPolicy("my-user", NEW_POLICY);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserName": "my-user", "Path": "/new/", "ManagedPolicyArns": ["%s"]}
                """.formatted(NEW_POLICY)), updateCtx("my-user")));

        verify(iam).updateUser("my-user", null, "/");
        assertEquals(arnAt("/"), r.getAttributes().get("Arn"));
    }

    /**
     * Runs an update of the adopted user of {@link #updatedUserThatHeldABoundary()} that fails at its last step,
     * after the boundary, the group and the policy were changed.
     */
    private void failUpdateOfAUserThatHeldABoundary() {
        StackResource r = adoptExistingUser(BOUNDARY_OLD);
        IamUser existing = iam.getUser("my-user");
        leave(existing, List.of("drop-group"), List.of(DROP_POLICY), Map.of(), Map.of());
        r.getAttributes().put("__FlociGroups", "drop-group");
        r.getAttributes().put("__FlociManagedPolicyArns", DROP_POLICY);
        when(iam.getLoginProfile("my-user"))
                .thenReturn(new LoginProfile("my-user", "0ld$ecret!", false, Instant.EPOCH));
        doThrow(new AwsException("PasswordPolicyViolation", "reused", 400))
                .when(iam).updateLoginProfile("my-user", "N3w$ecret!", null);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserName": "my-user", "PermissionsBoundary": "%s", "Groups": ["new-group"],
                 "ManagedPolicyArns": ["%s"], "LoginProfile": {"Password": "N3w$ecret!"}}
                """.formatted(BOUNDARY_NEW, NEW_POLICY)), updateCtx("my-user")));
    }

    @Test
    void aFailedUpdateAddsNothingWhileTheBoundaryTheUserHadIsNotBack() {
        // Catches: a failed update that puts the group and policy it removed back on a user whose boundary it
        // could not restore.
        doThrow(new AwsException("ServiceFailure", "boundary write failed", 500))
                .when(iam).restoreUserPermissionsBoundary("my-user", BOUNDARY_OLD);

        failUpdateOfAUserThatHeldABoundary();

        verify(iam).removeUserFromGroup("new-group", "my-user");
        verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        verify(iam, never()).restoreUserInGroup("drop-group", "my-user");
        verify(iam, never()).attachUserPolicy("my-user", DROP_POLICY);
    }

    @Test
    void aFailedUpdatePutsTheBoundaryTheUserHadBackBeforeAddingAnything() {
        // Catches: a failed update that puts the group and policy it removed back before the boundary.
        failUpdateOfAUserThatHeldABoundary();

        InOrder order = inOrder(iam);
        order.verify(iam).putUserPermissionsBoundary("my-user", BOUNDARY_NEW);
        order.verify(iam).restoreUserPermissionsBoundary("my-user", BOUNDARY_OLD);
        order.verify(iam).restoreUserInGroup("drop-group", "my-user");
        order.verify(iam).attachUserPolicy("my-user", DROP_POLICY);
    }

    /**
     * Runs an update of an adopted user tagged keep-tag=old and drop-tag=restore-me that retags it, adds add-tag,
     * moves it to new-group with NEW_POLICY and fails at its last step.
     */
    private void failUpdateOfATaggedUser() {
        StackResource r = adoptExistingUser(null);
        IamUser existing = iam.getUser("my-user");
        leave(existing, List.of("drop-group"), List.of(DROP_POLICY), Map.of(),
                Map.of("keep-tag", "old", "drop-tag", "restore-me"));
        r.getAttributes().put("__FlociGroups", "drop-group");
        r.getAttributes().put("__FlociManagedPolicyArns", DROP_POLICY);
        TagFixtures.gave(r, "keep-tag", "drop-tag");
        when(iam.getLoginProfile("my-user"))
                .thenReturn(new LoginProfile("my-user", "0ld$ecret!", false, Instant.EPOCH));
        doThrow(new AwsException("PasswordPolicyViolation", "reused", 400))
                .when(iam).updateLoginProfile("my-user", "N3w$ecret!", null);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserName": "my-user", "Groups": ["new-group"], "ManagedPolicyArns": ["%s"],
                 "Tags": [{"Key": "keep-tag", "Value": "new"}, {"Key": "add-tag", "Value": "added"}],
                 "LoginProfile": {"Password": "N3w$ecret!"}}
                """.formatted(NEW_POLICY)), updateCtx("my-user")));
    }

    @Test
    void aFailedUpdatePutsTheOldTagsBackOnlyWhenWhatItAddedIsOff() {
        // Catches: a failed update that puts the old tag values back, and the group and policy the user had,
        // while a policy it attached is still on the user, which under ABAC lets that policy act on the old tags.
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .when(iam).detachUserPolicy("my-user", NEW_POLICY);

        failUpdateOfATaggedUser();

        verify(iam).untagUser("my-user", List.of("add-tag"));
        verify(iam, never()).tagUser("my-user", Map.of("keep-tag", "old", "drop-tag", "restore-me"));
        verify(iam, never()).restoreUserInGroup("drop-group", "my-user");
        verify(iam, never()).attachUserPolicy("my-user", DROP_POLICY);
    }

    @Test
    void aFailedUpdatePutsTheOldTagsBackAfterTakingOffWhatItAddedAndBeforeAddingAnything() {
        // Catches: a failed update that retags the user before taking off the group, policy and tag it added,
        // or that adds the group and policy the user had before the tags are back.
        failUpdateOfATaggedUser();

        InOrder order = inOrder(iam);
        order.verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        order.verify(iam).removeUserFromGroup("new-group", "my-user");
        order.verify(iam).untagUser("my-user", List.of("add-tag"));
        order.verify(iam).tagUser("my-user", Map.of("keep-tag", "old", "drop-tag", "restore-me"));
        order.verify(iam).restoreUserInGroup("drop-group", "my-user");
        order.verify(iam).attachUserPolicy("my-user", DROP_POLICY);
    }

    /** An adopted tagged user that an update moved to new-group and NEW_POLICY, retagged and gave add-tag. */
    private StackResource updatedTaggedUser() {
        StackResource r = adoptExistingUser(null);
        IamUser existing = iam.getUser("my-user");
        leave(existing, List.of("drop-group"), List.of(DROP_POLICY), Map.of(),
                Map.of("keep-tag", "old", "drop-tag", "restore-me"));
        r.getAttributes().put("__FlociGroups", "drop-group");
        r.getAttributes().put("__FlociManagedPolicyArns", DROP_POLICY);
        TagFixtures.gave(r, "keep-tag", "drop-tag");
        provisioner.provision(r, props("""
                {"UserName": "my-user", "Groups": ["new-group"], "ManagedPolicyArns": ["%s"],
                 "Tags": [{"Key": "keep-tag", "Value": "new"}, {"Key": "add-tag", "Value": "added"}]}
                """.formatted(NEW_POLICY)), updateCtx("my-user"));
        leave(existing, List.of("new-group"), List.of(NEW_POLICY), Map.of(),
                Map.of("keep-tag", "new", "add-tag", "added"));
        return r;
    }

    @Test
    void aRollbackPutsTheOldTagsBackOnlyOnceWhatTheUpdateAddedIsOff() {
        // Catches: a rollback that retags the user while the policy the update attached is still on it, and a
        // retry that no longer knows which tags to put back or take off.
        StackResource r = updatedTaggedUser();
        IamUser existing = iam.getUser("my-user");
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .when(iam).detachUserPolicy("my-user", NEW_POLICY);

        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        verify(iam).untagUser("my-user", List.of("add-tag"));
        verify(iam, never()).tagUser("my-user", Map.of("keep-tag", "old", "drop-tag", "restore-me"));
        assertNotNull(r.getAttributes().get(SNAPSHOT));
        clearInvocations(iam);
        doNothing().when(iam).detachUserPolicy("my-user", NEW_POLICY);
        leave(existing, List.of(), List.of(NEW_POLICY), Map.of(), Map.of("keep-tag", "new"));

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(iam);
        order.verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        order.verify(iam).tagUser("my-user", Map.of("keep-tag", "old", "drop-tag", "restore-me"));
        order.verify(iam).restoreUserInGroup("drop-group", "my-user");
        assertNull(r.getAttributes().get(SNAPSHOT));
    }

    /** Runs an update that gives an adopted user without a boundary one, a group and a policy, then fails. */
    private void failUpdateOfAUserThatGotABoundary() {
        StackResource r = adoptExistingUser(null);
        when(iam.getLoginProfile("my-user"))
                .thenReturn(new LoginProfile("my-user", "0ld$ecret!", false, Instant.EPOCH));
        doThrow(new AwsException("PasswordPolicyViolation", "reused", 400))
                .when(iam).updateLoginProfile("my-user", "N3w$ecret!", null);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserName": "my-user", "PermissionsBoundary": "%s", "Groups": ["ops"],
                 "ManagedPolicyArns": ["%s"], "LoginProfile": {"Password": "N3w$ecret!"}}
                """.formatted(BOUNDARY_NEW, NEW_POLICY)), updateCtx("my-user")));
    }

    @Test
    void aFailedUpdateKeepsTheBoundaryItAddedWhileAnyRemovalFailed() {
        // Catches: a failed update that takes the boundary it added off after a removal failed, leaving the
        // policy it attached with nothing capping the user.
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .when(iam).detachUserPolicy("my-user", NEW_POLICY);

        failUpdateOfAUserThatGotABoundary();

        verify(iam).removeUserFromGroup("ops", "my-user");
        verify(iam, never()).deleteUserPermissionsBoundary(any());
    }

    @Test
    void aFailedUpdateTakesTheBoundaryItAddedOffLast() {
        // Catches: a failed update that takes the boundary it added off before what it attached and added.
        failUpdateOfAUserThatGotABoundary();

        InOrder order = inOrder(iam);
        order.verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        order.verify(iam).removeUserFromGroup("ops", "my-user");
        order.verify(iam).deleteUserPermissionsBoundary("my-user");
    }

    /** Checks that the boundary, group and policy the user held went back to it in none of the three stages. */
    private void assertNothingWentBackWhileTheUpdateStaysOn() {
        verify(iam, never()).restoreUserPermissionsBoundary("my-user", BOUNDARY_OLD);
        verify(iam, never()).restoreUserInGroup("drop-group", "my-user");
        verify(iam, never()).attachUserPolicy("my-user", DROP_POLICY);
    }

    @Test
    void rollbackLeavesTheBoundaryTheUpdateSetAndPutsNothingBackWhileADetachFailed() {
        // Catches: a rollback that puts the old boundary and the groups and policies the user held back while a
        // policy the update attached is still on the user, so the user holds it under the old wider boundary.
        StackResource r = updatedUserThatHeldABoundary();
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .when(iam).detachUserPolicy("my-user", NEW_POLICY);

        AwsException failed = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("ServiceFailure", failed.getErrorCode());
        verify(iam).removeUserFromGroup("new-group", "my-user");
        assertNothingWentBackWhileTheUpdateStaysOn();
        assertEquals(BOUNDARY_NEW, iam.getUser("my-user").getPermissionsBoundaryArn());
        assertNotNull(r.getAttributes().get(SNAPSHOT));
    }

    @Test
    void aLaterRetryTakesWhatTheUpdateAddedOffBeforeItPutsAnythingBack() {
        // Catches: a retry that puts the boundary or the old groups and policies back before the policy the
        // update attached is off, or that repeats a removal that already worked.
        StackResource r = updatedUserThatHeldABoundary();
        failTheDetachOfTheNewPolicyOnceThenLetItWork(r);

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(iam);
        order.verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        order.verify(iam).restoreUserPermissionsBoundary("my-user", BOUNDARY_OLD);
        order.verify(iam).restoreUserInGroup("drop-group", "my-user");
        order.verify(iam).attachUserPolicy("my-user", DROP_POLICY);
        verify(iam, never()).removeUserFromGroup(any(), any());
        assertNull(r.getAttributes().get(SNAPSHOT));
    }

    @Test
    void aFailedUpdateLeavesTheBoundaryItSetAndPutsNothingBackWhileADetachFailed() {
        // Catches: a failed update that puts the old boundary and the groups and policies the user held back while
        // a policy it attached is still on the user.
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .when(iam).detachUserPolicy("my-user", NEW_POLICY);

        failUpdateOfAUserThatHeldABoundary();

        verify(iam).removeUserFromGroup("new-group", "my-user");
        assertNothingWentBackWhileTheUpdateStaysOn();
    }

    private static final String REWRITTEN_INLINE = "rewritten-inline";
    private static final String INLINE_BEFORE = "{\"Version\":\"2012-10-17\",\"Statement\":[],\"Id\":\"before\"}";
    private static final String INLINE_AFTER = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    /**
     * Makes the mocked IAM carry out writes and deletes of inline policies on the user, and refuse to write the
     * document the user held until {@code putBackWorks} is set.
     */
    private void carryOutInlinePolicyChanges(IamUser user, AtomicBoolean putBackWorks) {
        Answer<Void> write = call -> {
            String document = call.getArgument(2);
            if (!putBackWorks.get() && INLINE_BEFORE.equals(document)) {
                throw new AwsException("ServiceFailure", "put failed", 500);
            }
            user.getInlinePolicies().put(call.getArgument(1), document);
            return null;
        };
        doAnswer(write).when(iam).putUserPolicy(eq("my-user"), anyString(), anyString());
        doAnswer(write).when(iam).restoreUserPolicy(eq("my-user"), anyString(), anyString());
        doAnswer(call -> {
            user.getInlinePolicies().remove(call.getArgument(1));
            return null;
        }).when(iam).deleteUserPolicy(eq("my-user"), anyString());
    }

    /** An adopted user holding {@code REWRITTEN_INLINE}, as written before the update, with or without tracking it. */
    private StackResource adoptedUserWithAnInlinePolicy(boolean tracked, AtomicBoolean putBackWorks) {
        StackResource r = adoptExistingUser(null);
        IamUser existing = iam.getUser("my-user");
        carryOutInlinePolicyChanges(existing, putBackWorks);
        existing.getInlinePolicies().put(REWRITTEN_INLINE, INLINE_BEFORE);
        if (tracked) {
            r.getAttributes().put("__FlociInlinePolicyNames", REWRITTEN_INLINE);
        }
        return r;
    }

    private static final String REWRITING_PROPS = """
            {"UserName": "my-user", "Policies": [
              {"PolicyName": "%s", "PolicyDocument": {"Version": "2012-10-17", "Statement": []}}]%s}
            """;

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollbackLeavesARewrittenInlinePolicyOffWhenPuttingItBackFailsAndARetryPutsItBack(boolean tracked) {
        // Catches: a rollback whose restore of a rewritten inline policy fails and leaves the update's version on
        // the user, under the boundary and trust the update had set, or a retry that no longer puts the old one back.
        AtomicBoolean putBackWorks = new AtomicBoolean(false);
        StackResource r = adoptedUserWithAnInlinePolicy(tracked, putBackWorks);
        IamUser existing = iam.getUser("my-user");
        provisioner.provision(r, props(REWRITING_PROPS.formatted(REWRITTEN_INLINE, "")), updateCtx("my-user"));
        assertEquals(INLINE_AFTER, existing.getInlinePolicies().get(REWRITTEN_INLINE));

        AwsException failed = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("ServiceFailure", failed.getErrorCode());
        assertFalse(existing.getInlinePolicies().containsKey(REWRITTEN_INLINE));
        assertNotNull(r.getAttributes().get(SNAPSHOT));
        putBackWorks.set(true);

        assertTrue(provisioner.rollbackUpdate(r));

        assertEquals(INLINE_BEFORE, existing.getInlinePolicies().get(REWRITTEN_INLINE));
        assertNull(r.getAttributes().get(SNAPSHOT));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aFailedUpdateLeavesARewrittenInlinePolicyOffWhenPuttingItBackFails(boolean tracked) {
        // Catches: a failed update whose restore of a rewritten inline policy fails and leaves the update's version
        // on the user.
        StackResource r = adoptedUserWithAnInlinePolicy(tracked, new AtomicBoolean(false));
        IamUser existing = iam.getUser("my-user");
        when(iam.getLoginProfile("my-user"))
                .thenReturn(new LoginProfile("my-user", "0ld$ecret!", false, Instant.EPOCH));
        doThrow(new AwsException("PasswordPolicyViolation", "reused", 400))
                .when(iam).updateLoginProfile("my-user", "N3w$ecret!", null);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props(REWRITING_PROPS.formatted(
                REWRITTEN_INLINE, ", \"LoginProfile\": {\"Password\": \"N3w$ecret!\"}")), updateCtx("my-user")));

        assertFalse(existing.getInlinePolicies().containsKey(REWRITTEN_INLINE));
    }

    @Test
    void rollbackDeletesTheLoginProfileTheUpdateCreated() {
        // Catches: a failed update leaving a console password on a user that had none before it.
        StackResource r = adoptExistingUser(null);
        withoutLoginProfile("my-user");
        provisioner.provision(r, props("""
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!"}}
                """), updateCtx("my-user"));
        assertFalse(provisioner.undoTakesPreviousProperties(r));

        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam).deleteLoginProfile("my-user");
    }

    @Test
    void rollbackPutsBackTheResetFlagTheUpdateChanged() {
        // Catches: a failed update leaving the user free of the forced password change it had before it.
        StackResource r = adoptExistingUser(null);
        when(iam.getLoginProfile("my-user"))
                .thenReturn(new LoginProfile("my-user", "Sup3r$ecret!", false, Instant.EPOCH));
        provisioner.provision(r, props("""
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!", "PasswordResetRequired": true}}
                """), updateCtx("my-user"));
        verify(iam).updateLoginProfile("my-user", null, true);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam).updateLoginProfile("my-user", null, false);
    }

    @Test
    void rollbackSucceedsWhenTheLoginProfileTheTemplateDroppedWasAlreadyGone() {
        // Catches: a rollback that fails for a password that was never there to lose.
        StackResource r = adoptExistingUser(null);
        withoutLoginProfile("my-user");
        provisioner.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtxFrom("my-user", """
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!"}}
                """));

        assertTrue(provisioner.rollbackUpdate(r));
    }

    /** The update puts app-user into the group ops and gives it another password, or takes the one it had. */
    @ParameterizedTest
    @ValueSource(strings = {NEW_PASSWORD, ""})
    void rollbackSendsThePasswordOfThePreviousTemplate(String after) {
        // Catches: a rollback that reports success while the user has the update's password or none, and a record
        // of the stack with a password in it.
        StackResource r = updatedPassword(after);
        String snapshot = r.getAttributes().get(SNAPSHOT);
        assertFalse(snapshot.contains("0ld$ecret!") || snapshot.contains("N3w$ecret!"), snapshot);
        assertTrue(owner.undoTakesPreviousProperties(r));

        assertTrue(owner.rollbackUpdate(r, appUser(OLD_PASSWORD), ctx()));

        LoginProfile profile = realIam.getLoginProfile("app-user");
        assertEquals("0ld$ecret!", profile.getPassword());
        assertTrue(profile.isPasswordResetRequired());
        assertEquals(List.of(), realIam.getUser("app-user").getGroupNames());
    }

    @Test
    void thePasswordWaitsUntilWhatTheUpdateAddedIsOff() {
        // Catches: a rollback after which someone can sign in to a user that still has what the update added.
        StackResource r = updatedPassword("");
        failOnce().when(realIam).removeUserFromGroup("ops", "app-user");

        assertThrows(AwsException.class, () -> owner.rollbackUpdate(r, appUser(OLD_PASSWORD), ctx()));
        assertThrows(AwsException.class, () -> realIam.getLoginProfile("app-user"));

        assertTrue(owner.rollbackUpdate(r, appUser(OLD_PASSWORD), ctx()));
        assertEquals("0ld$ecret!", realIam.getLoginProfile("app-user").getPassword());
    }

    @Test
    void aRetryAcceptsThePasswordItHasRestoredAlready() {
        // Catches: a retry that takes the password of the first try for a change by someone else.
        StackResource r = updatedPassword(NEW_PASSWORD + ", \"Path\": \"/after/\"");
        failOnce().when(realIam).updateUser(eq("app-user"), isNull(), eq("/"));

        assertThrows(AwsException.class, () -> owner.rollbackUpdate(r, appUser(OLD_PASSWORD), ctx()));
        assertEquals("0ld$ecret!", realIam.getLoginProfile("app-user").getPassword());

        assertTrue(owner.rollbackUpdate(r, appUser(OLD_PASSWORD), ctx()));
        assertEquals("/", realIam.getUser("app-user").getPath());
    }

    @Test
    void aPasswordChangedSinceTheUpdateStays() {
        StackResource r = updatedPassword(NEW_PASSWORD);
        realIam.changePassword("app-user", "N3w$ecret!", "Th1rd$ecret!");

        AwsException failed = assertThrows(AwsException.class,
                () -> owner.rollbackUpdate(r, appUser(OLD_PASSWORD), ctx()));

        assertEquals("ConcurrentModification", failed.getErrorCode());
        assertPasswordStaysAndTheRestIsBack("Th1rd$ecret!", r);
    }

    /** The user had chosen its own, which no template has. */
    @Test
    void aPasswordThatNoTemplateHasIsReported() {
        StackResource r = userWithItsOwnPassword();
        realIam.createGroup("ops", "/");
        owner.provision(r, appUser("\"Groups\": [\"ops\"], " + OLD_PASSWORD), updateCtx("app-user"));

        assertThrows(IllegalStateException.class, () -> owner.rollbackUpdate(r, appUser(OLD_PASSWORD), ctx()));

        assertPasswordStaysAndTheRestIsBack("0ld$ecret!", r);
    }

    @Test
    void withoutThePreviousTemplateThePasswordIsReported() {
        // Catches: a rollback that reports success although nothing says which password the user had.
        StackResource r = updatedPassword(NEW_PASSWORD);

        assertThrows(IllegalStateException.class, () -> owner.rollbackUpdate(r));

        assertPasswordStaysAndTheRestIsBack("N3w$ecret!", r);
    }

    /** As for a dynamic reference whose secret is gone. */
    @Test
    void aPreviousPasswordThatDoesNotResolveHoldsBackNothingElse() {
        StackResource r = updatedPassword(NEW_PASSWORD);

        AwsException failed = assertThrows(AwsException.class,
                () -> owner.rollbackUpdate(r, appUser("\"LoginProfile\": {}"), ctx()));

        assertEquals("ValidationError", failed.getErrorCode());
        assertPasswordStaysAndTheRestIsBack("N3w$ecret!", r);
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"Path\": \"/after/\"", "\"Tags\": [{\"Key\": \"team\", \"Value\": \"after\"}]"})
    void anUpdateThatLeavesTheLoginProfileLeavesThePasswordTheUserHasChosen(String change) {
        // Catches: an update of a path or tag that signs the user out of its own password and lets the template's in,
        // or that asks for the right to do so.
        StackResource r = userWithItsOwnPassword();
        IamUserCfnProvisioner refusing = provisionerRefusing(realIam, "iam:UpdateLoginProfile");

        refusing.provision(r, appUser(change + ", " + OLD_PASSWORD),
                updateCtxFrom("app-user", appUser(OLD_PASSWORD).toString()));

        LoginProfile profile = realIam.getLoginProfile("app-user");
        assertEquals("0wn$ecret!", profile.getPassword());
        assertFalse(profile.isPasswordResetRequired());
        assertTrue(owner.rollbackUpdate(r));
        assertEquals("0wn$ecret!", realIam.getLoginProfile("app-user").getPassword());
    }

    @Test
    void anUpdateThatChangesThePasswordWritesItOverTheOneTheUserHasChosen() {
        StackResource r = userWithItsOwnPassword();

        owner.provision(r, appUser(NEW_PASSWORD), updateCtxFrom("app-user", appUser(OLD_PASSWORD).toString()));

        assertEquals("N3w$ecret!", realIam.getLoginProfile("app-user").getPassword());
    }

    @Test
    void anUpdateThatLeavesTheLoginProfileDoesNotMakeADeletedOneAgain() {
        // Catches: an update of a path that gives console access back to a user it was taken from.
        StackResource r = userWithItsOwnPassword();
        realIam.deleteLoginProfile("app-user");

        owner.provision(r, appUser("\"Path\": \"/after/\", " + OLD_PASSWORD),
                updateCtxFrom("app-user", appUser(OLD_PASSWORD).toString()));

        assertThrows(AwsException.class, () -> realIam.getLoginProfile("app-user"));
    }

    @Test
    void aUserMadeAgainGetsTheLoginProfileTheUpdateLeaves() {
        StackResource r = userWithItsOwnPassword();
        realIam.deleteLoginProfile("app-user");
        realIam.deleteUser("app-user");

        owner.provision(r, appUser("\"Path\": \"/after/\", " + OLD_PASSWORD),
                updateCtxFrom("app-user", appUser(OLD_PASSWORD).toString()));

        assertEquals("0ld$ecret!", realIam.getLoginProfile("app-user").getPassword());
    }

    private StackResource userWithItsOwnPassword() {
        StackResource r = resource();
        owner.provision(r, appUser(OLD_PASSWORD), ctx());
        realIam.changePassword("app-user", "0ld$ecret!", "0wn$ecret!");
        return r;
    }

    private void assertPasswordStaysAndTheRestIsBack(String password, StackResource r) {
        assertEquals(password, realIam.getLoginProfile("app-user").getPassword());
        assertEquals(List.of(), realIam.getUser("app-user").getGroupNames());
        assertNotNull(r.getAttributes().get(SNAPSHOT));
    }

    private StackResource updatedPassword(String after) {
        StackResource r = resource();
        realIam.createGroup("ops", "/");
        owner.provision(r, appUser(OLD_PASSWORD), ctx());
        owner.provision(r, appUser("\"Groups\": [\"ops\"]" + (after.isEmpty() ? "" : ", " + after)),
                updateCtxFrom("app-user", appUser(OLD_PASSWORD).toString()));
        return r;
    }

    private static final String OLD_PASSWORD =
            "\"LoginProfile\": {\"Password\": \"0ld$ecret!\", \"PasswordResetRequired\": true}";
    private static final String NEW_PASSWORD = "\"LoginProfile\": {\"Password\": \"N3w$ecret!\"}";

    private static final String DOCUMENT = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";

    private final IamService realIam =
            spy(IamServiceTestHelper.iamServiceWithUserPolicy("test", "secret", "seed", DOCUMENT));
    private final IamUserCfnProvisioner owner = new IamUserCfnProvisioner(CfnResourceAccesses.uncheckedIam(realIam));

    /** A stack's app-user, created from {@code before} and then updated to {@code after}. */
    private StackResource updated(String before, String after) {
        StackResource r = resource();
        owner.provision(r, appUser(before), ctx());
        owner.provision(r, appUser(after), updateCtx("app-user"));
        return r;
    }

    private JsonNode appUser(String properties) {
        return props("{\"UserName\": \"app-user\"" + (properties.isEmpty() ? "" : ", " + properties) + "}");
    }

    private String createPolicy(String name) {
        return realIam.createPolicy(name, "/", null, DOCUMENT, Map.of()).getArn();
    }

    private static final String TEAM = "\"Tags\": [{\"Key\": \"team\", \"Value\": \"%s\"}]";

    private static Stubber failOnce() {
        return doThrow(new AwsException("ServiceFailure", "failed once", 500)).doCallRealMethod();
    }

    private static String boundary(String arn) {
        return "\"PermissionsBoundary\": \"" + arn + "\", ";
    }

    private static String managed(String arn) {
        return "\"ManagedPolicyArns\": [\"" + arn + "\"]";
    }

    private static String inline(String... namesAndDocuments) {
        List<String> policies = new ArrayList<>();
        for (int i = 0; i < namesAndDocuments.length; i += 2) {
            policies.add("{\"PolicyName\": \"" + namesAndDocuments[i] + "\", \"PolicyDocument\": "
                    + namesAndDocuments[i + 1] + "}");
        }
        return "\"Policies\": [" + String.join(", ", policies) + "]";
    }

    private static String document(int size) {
        String sid = "x".repeat(size - DOCUMENT.length() - 9);
        return DOCUMENT.replace("\"Effect\"", "\"Sid\":\"" + sid + "\",\"Effect\"");
    }

    private AwsException refusedRollback(StackResource r) {
        AwsException failure = assertThrows(AwsException.class, () -> owner.rollbackUpdate(r));
        assertTrue(r.getAttributes().containsKey(SNAPSHOT));
        return failure;
    }

    /** One step of the rollback fails, and ContinueUpdateRollback runs it again. */
    @Test
    void retriedRollbackFinishesRestoringTheUser() {
        String before = createPolicy("before");
        String after = createPolicy("after");
        StackResource r = resource();
        owner.provision(r, appUser(managed(before)), ctx());
        Map<String, String> originalAttributes = new HashMap<>(r.getAttributes());
        owner.provision(r, appUser(managed(after)), updateCtx("app-user"));
        doThrow(new AwsException("ServiceFailure", "attach failed", 500))
                .doCallRealMethod().when(realIam).attachUserPolicy("app-user", before);

        assertEquals("attach failed", refusedRollback(r).getMessage());

        assertTrue(owner.rollbackUpdate(r));
        assertEquals(List.of(before), realIam.getUser("app-user").getAttachedPolicyArns());
        assertEquals(originalAttributes, r.getAttributes());
    }

    /**
     * What the update gave the user goes even where someone changed something else since. Its own boundary, tags
     * and policies return only once the later changes are settled, as they decide what the user may do together.
     */
    @Test
    void rollbackKeepsChangesMadeAfterTheUpdateAndTakesOffWhatTheUpdateAdded() {
        String added = createPolicy("added");
        String other = createPolicy("other");
        StackResource r = updated("""
                "Path": "/before/", "Tags": [{"Key": "team", "Value": "before"}, {"Key": "cost", "Value": "before"}],
                """ + inline("app", DOCUMENT), """
                "Path": "/after/", "Tags": [{"Key": "team", "Value": "after"}, {"Key": "cost", "Value": "after"}],
                "PermissionsBoundary": "%s", %s, %s""".formatted(added, managed(added), inline("app", document(200))));
        realIam.putUserPolicy("app-user", "app", document(300));
        realIam.tagUser("app-user", Map.of("team", "later"));
        realIam.updateUser("app-user", null, "/later/");
        realIam.putUserPermissionsBoundary("app-user", other);

        AwsException failure = refusedRollback(r);

        assertEquals("ConcurrentModification", failure.getErrorCode());
        assertEquals("Cannot restore the inline policy app of user app-user because it was changed after the update.",
                failure.getMessage());
        assertEquals(List.of("Cannot restore the path of user app-user because it was changed after the update."),
                Stream.of(failure.getSuppressed()).map(Throwable::getMessage).toList());
        IamUser user = realIam.getUser("app-user");
        assertEquals(Map.of("app", document(300)), user.getInlinePolicies());
        assertEquals("/later/", user.getPath());
        assertEquals(other, user.getPermissionsBoundaryArn());
        assertEquals(Map.of("team", "later", "cost", "after"), user.getTags());
        assertEquals(List.of(), user.getAttachedPolicyArns());

        realIam.putUserPolicy("app-user", "app", document(200));
        assertEquals("Cannot restore the permissions boundary of user app-user because it was changed after the "
                + "update.", refusedRollback(r).getMessage());
        realIam.putUserPermissionsBoundary("app-user", added);
        assertEquals("Cannot restore the tag team of user app-user because it was changed after the update.",
                refusedRollback(r).getMessage());
        assertEquals(Map.of("team", "later", "cost", "before"), realIam.getUser("app-user").getTags());
        assertEquals(Map.of(), realIam.getUser("app-user").getInlinePolicies());
    }

    /** IAM ignores the case of a tag key, so putting {@code team} back would write over {@code TEAM}. */
    @Test
    void rollbackKeepsATagAddedUnderAnotherCaseAfterTheUpdate() {
        StackResource r = updated("\"Tags\": [{\"Key\": \"team\", \"Value\": \"before\"}]", "");
        realIam.tagUser("app-user", Map.of("TEAM", "later"));

        AwsException failure = refusedRollback(r);

        assertEquals("ConcurrentModification", failure.getErrorCode());
        assertEquals("Cannot restore the tag team of user app-user because it was changed after the update.",
                failure.getMessage());
        assertEquals(Map.of("TEAM", "later"), realIam.getUser("app-user").getTags());
    }

    /** The second rollback finds the tag as it was before the update, and does not take it for a later change. */
    @Test
    void retriedRollbackRestoresATagWhoseKeyChangedCase() {
        String before = createPolicy("before");
        String after = createPolicy("after");
        StackResource r = updated("\"Tags\": [{\"Key\": \"team\", \"Value\": \"before\"}], " + managed(before),
                "\"Tags\": [{\"Key\": \"TEAM\", \"Value\": \"after\"}], " + managed(after));
        doThrow(new AwsException("ServiceFailure", "attach failed", 500))
                .doCallRealMethod().when(realIam).attachUserPolicy("app-user", before);

        assertEquals("attach failed", refusedRollback(r).getMessage());
        assertEquals(Map.of("team", "before"), realIam.getUser("app-user").getTags());

        assertTrue(owner.rollbackUpdate(r));
        assertEquals(Map.of("team", "before"), realIam.getUser("app-user").getTags());
    }

    /** The update changed only a tag, so what someone edits meanwhile is not its to restore. */
    @Test
    void rollbackLeavesWhatTheUpdateDidNotChangeAlone() {
        String arn = createPolicy("app-policy");
        realIam.createGroup("developers", "/");
        String same = ", \"Groups\": [\"developers\"], " + managed(arn) + ", " + inline("app", DOCUMENT);
        StackResource r = updated("\"Tags\": [{\"Key\": \"team\", \"Value\": \"before\"}]" + same,
                "\"Tags\": [{\"Key\": \"team\", \"Value\": \"after\"}]" + same);
        realIam.putUserPolicy("app-user", "app", document(200));
        realIam.detachUserPolicy("app-user", arn);
        realIam.removeUserFromGroup("developers", "app-user");
        realIam.updateUser("app-user", null, "/later/");
        realIam.tagUser("app-user", Map.of("other", "later"));

        assertTrue(owner.rollbackUpdate(r));

        IamUser user = realIam.getUser("app-user");
        assertEquals(Map.of("team", "before", "other", "later"), user.getTags());
        assertEquals(Map.of("app", document(200)), user.getInlinePolicies());
        assertEquals(List.of(), user.getAttachedPolicyArns());
        assertEquals(List.of(), user.getGroupNames());
        assertEquals("/later/", user.getPath());
    }

    /** The rollback goes to the user the name names, as AWS's handlers are given the UserName only. */
    @Test
    void rollbackGoesToTheUserTheNameNamesNow() {
        String before = createPolicy("before");
        StackResource r = updated(managed(before) + ", " + inline("app", DOCUMENT), "");
        realIam.deleteUser("app-user");
        realIam.createUser("app-user", "/");

        assertTrue(owner.rollbackUpdate(r));

        IamUser recreated = realIam.getUser("app-user");
        assertEquals(List.of(before), recreated.getAttachedPolicyArns());
        assertEquals(Set.of("app"), recreated.getInlinePolicies().keySet());
    }

    /** A snapshot stored before the rollback went by the user's name holds the user's ID in each inline change. */
    @Test
    void rollbackReadsASnapshotStoredWithTheUsersId() {
        StackResource r = updated(inline("app", DOCUMENT), "");
        ObjectNode snapshot = (ObjectNode) JacksonConfig.jsonMapper()
                .readTree(r.getAttributes().get(CfnRollback.IAM_USER_UPDATE_SNAPSHOT_ATTR));
        snapshot.withObject("/changes/inline").properties()
                .forEach(change -> ((ObjectNode) change.getValue()).put("principalId", "AIDAOLDUSERID"));
        r.getAttributes().put(CfnRollback.IAM_USER_UPDATE_SNAPSHOT_ATTR, snapshot.toString());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(Set.of("app"), realIam.getUser("app-user").getInlinePolicies().keySet());
    }

    /** A policy that cannot be put back must not leave the user without its boundary or its groups. */
    @Test
    void rollbackRestoresTheBoundaryAndGroupsWhenAPolicyIsRefused() {
        String arn = createPolicy("app-policy");
        String boundary = createPolicy("boundary");
        realIam.createGroup("developers", "/");
        StackResource r = updated("\"Groups\": [\"developers\"], \"PermissionsBoundary\": \"" + boundary + "\", "
                + managed(arn), "");
        realIam.deletePolicy(arn);
        InOrder order = inOrder(realIam);

        AwsException failure = refusedRollback(r);

        assertEquals("NoSuchEntity", failure.getErrorCode());
        assertEquals(List.of(), realIam.getUser("app-user").getAttachedPolicyArns());
        order.verify(realIam).restoreUserPermissionsBoundary(eq("app-user"), eq(boundary));
        order.verify(realIam).restoreUserInGroup("developers", "app-user");
    }

    /** A user is in ten groups at most: one that leaves a group as it joins another stays within them. */
    @Test
    void aUserOfTenGroupsChangesOneAndGoesBack() {
        List<String> names = IntStream.rangeClosed(0, 10).mapToObj(number -> "g" + number).toList();
        names.forEach(name -> realIam.createGroup(name, "/"));

        StackResource r = updated(groups(names.subList(0, 10)), groups(names.subList(1, 11)));

        assertEquals(names.subList(1, 11), realIam.getUser("app-user").getGroupNames());
        assertTrue(owner.rollbackUpdate(r));
        assertEquals(Set.copyOf(names.subList(0, 10)), Set.copyOf(realIam.getUser("app-user").getGroupNames()));
        AwsException eleventh = assertThrows(AwsException.class,
                () -> owner.provision(r, appUser(groups(names)), updateCtx("app-user")));
        assertEquals("LimitExceeded", eleventh.getErrorCode());
    }

    /** A user may be in more groups than ten already, and what it had comes back. */
    @Test
    void aRollbackPutsAUserBackIntoAGroupPastTheQuota() {
        List<String> names = IntStream.rangeClosed(0, 11).mapToObj(number -> "g" + number).toList();
        names.forEach(name -> realIam.createGroup(name, "/"));
        StackResource r = resource();
        owner.provision(r, appUser(groups(names.subList(0, 1))), ctx());
        names.subList(1, 12).forEach(name -> realIam.restoreUserInGroup(name, "app-user"));
        owner.provision(r, appUser(""), updateCtx("app-user"));
        assertEquals(names.subList(1, 12), realIam.getUser("app-user").getGroupNames());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(Set.copyOf(names), Set.copyOf(realIam.getUser("app-user").getGroupNames()));
    }

    private static String groups(List<String> names) {
        return "\"Groups\": [\"" + String.join("\", \"", names) + "\"]";
    }

    /** Groups go by name, as the type's {@code Groups} names them: the group recreated under it gets the user back. */
    @Test
    void rollbackAddsTheUserToTheGroupTheNameNamesNow() {
        realIam.createGroup("developers", "/");
        StackResource r = updated("\"Groups\": [\"developers\"]", "");
        realIam.deleteGroup("developers");
        realIam.createGroup("developers", "/");

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(List.of("developers"), realIam.getUser("app-user").getGroupNames());
    }

    /** A group renamed since the update is not found under the name the template gave it. */
    @Test
    void rollbackGoesToTheGroupsByTheirNames() {
        realIam.createGroup("removed", "/");
        realIam.createGroup("added", "/");
        StackResource r = updated("\"Groups\": [\"removed\"]", "\"Groups\": [\"added\"]");
        realIam.updateGroup("removed", "removed-renamed", null);
        realIam.updateGroup("added", "added-renamed", null);

        assertEquals("The group with name removed cannot be found.", refusedRollback(r).getMessage());

        assertEquals(List.of("added-renamed"), realIam.getUser("app-user").getGroupNames());
    }

    /** A snapshot stored before holds each group by its ID, with the name it had: the rollback goes by that name. */
    @Test
    void rollbackReadsASnapshotStoredWithGroupIds() {
        realIam.createGroup("removed", "/");
        realIam.createGroup("added", "/");
        StackResource r = updated("\"Groups\": [\"removed\"]", "\"Groups\": [\"added\"]");
        String removedId = realIam.getGroup("removed").getGroupId();
        String addedId = realIam.getGroup("added").getGroupId();
        ObjectNode snapshot = (ObjectNode) JacksonConfig.jsonMapper()
                .readTree(r.getAttributes().get(CfnRollback.IAM_USER_UPDATE_SNAPSHOT_ATTR));
        snapshot.withObject("/prior").putArray("groups").add(removedId);
        snapshot.withObject("/changes").putArray("groups").add(addedId).add(removedId);
        snapshot.putObject("groupNames").put(addedId, "added").put(removedId, "removed");
        r.getAttributes().put(CfnRollback.IAM_USER_UPDATE_SNAPSHOT_ATTR, snapshot.toString());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(List.of("removed"), realIam.getUser("app-user").getGroupNames());
    }

    /** Someone attached another policy of the same ARN after the update: the ARN the update added is detached. */
    @Test
    void rollbackDetachesThePolicyTheArnNamesNow() {
        String arn = createPolicy("added");
        StackResource r = updated("", managed(arn));
        realIam.detachUserPolicy("app-user", arn);
        realIam.deletePolicy(arn);
        createPolicy("added");
        realIam.attachUserPolicy("app-user", arn);

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(List.of(), realIam.getUser("app-user").getAttachedPolicyArns());
    }

    /** The update removes the boundary, and attaches the same ARN once another caller recreated the policy. */
    @Test
    void rollbackPutsBackABoundaryRecreatedBeforeTheUpdateAttachedIt() {
        String arn = createPolicy("shared");
        StackResource r = resource();
        owner.provision(r, appUser("\"PermissionsBoundary\": \"" + arn + "\""), ctx());
        doAnswer(call -> {
            call.callRealMethod();
            realIam.deletePolicy(arn);
            return createPolicy("shared");
        }).when(realIam).deleteUserPermissionsBoundary("app-user");
        owner.provision(r, appUser(managed(arn)), updateCtx("app-user"));

        assertTrue(owner.rollbackUpdate(r));

        IamUser user = realIam.getUser("app-user");
        assertEquals(List.of(), user.getAttachedPolicyArns());
        assertEquals(arn, user.getPermissionsBoundaryArn());
    }

    /** Another caller creates the group and changes the path while the update runs. */
    @Test
    void rollbackTellsTheUpdateFromChangesMadeWhileItRan() {
        StackResource r = resource();
        owner.provision(r, appUser(""), ctx());
        String boundary = createPolicy("boundary");
        doAnswer(call -> {
            realIam.createGroup("developers", "/");
            realIam.updateUser("app-user", null, "/outside/");
            return call.callRealMethod();
        }).when(realIam).putUserPermissionsBoundary(eq("app-user"), eq(boundary));
        owner.provision(r, appUser("\"Groups\": [\"developers\"], \"PermissionsBoundary\": \"" + boundary + "\""),
                updateCtx("app-user"));
        assertEquals(List.of("developers"), realIam.getUser("app-user").getGroupNames());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(List.of(), realIam.getUser("app-user").getGroupNames());
        assertEquals("/outside/", realIam.getUser("app-user").getPath());
    }

    /** Someone changes the user after the update read it and before it writes the same values. */
    @Test
    void rollbackRestoresWhatTheUpdateReplacedNotWhatItReadFirst() {
        String first = createPolicy("first");
        String between = createPolicy("between");
        String after = createPolicy("after");
        String tag = ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"%s\"}]";
        StackResource r = resource();
        owner.provision(r, appUser("\"PermissionsBoundary\": \"" + first + "\"" + tag.formatted("first")), ctx());
        doAnswer(call -> {
            Object read = call.callRealMethod();
            realIam.putUserPermissionsBoundary("app-user", between);
            realIam.tagUser("app-user", Map.of("team", "between"));
            return read;
        }).doCallRealMethod().when(realIam).withUser(any(), any());
        owner.provision(r, appUser("\"PermissionsBoundary\": \"" + after + "\"" + tag.formatted("after")),
                updateCtx("app-user"));
        assertEquals(after, realIam.getUser("app-user").getPermissionsBoundaryArn());
        assertEquals(Map.of("team", "after"), realIam.getUser("app-user").getTags());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(between, realIam.getUser("app-user").getPermissionsBoundaryArn());
        assertEquals(Map.of("team", "between"), realIam.getUser("app-user").getTags());
    }

    /** An update removes the old document before it writes the new one, and someone writes another in between. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void inlinePolicyWrittenBetweenTheUpdatesOwnStepsReturns(boolean updateFails) {
        StackResource r = resource();
        owner.provision(r, appUser(inline("app", DOCUMENT)), ctx());
        doAnswer(call -> {
            Object removed = call.callRealMethod();
            realIam.putUserPolicy("app-user", "app", document(300));
            return removed;
        }).when(realIam).deleteUserPolicyWithRollback("app-user", "app");
        JsonNode after = appUser(inline("app", document(200)) + ", " + TEAM.formatted("after"));

        if (updateFails) {
            doThrow(new AwsException("ServiceFailure", "tag failed", 500)).when(realIam).tagUser(any(), any());
            assertThrows(AwsException.class, () -> owner.provision(r, after, updateCtx("app-user")));
        } else {
            owner.provision(r, after, updateCtx("app-user"));
            assertEquals(Map.of("app", document(200)), realIam.getUser("app-user").getInlinePolicies());
            assertTrue(owner.rollbackUpdate(r));
        }

        assertEquals(Map.of("app", document(300)), realIam.getUser("app-user").getInlinePolicies());
    }

    /** The old document has no room, so the user has neither it nor the update's, and no boundary to limit them. */
    @Test
    void aReplacedPolicyWithoutRoomForTheOldOneStaysOff() {
        String boundary = createPolicy("boundary");
        StackResource r = updated(inline("app", document(2_000)),
                "\"PermissionsBoundary\": \"" + boundary + "\", " + inline("app", DOCUMENT));
        realIam.putUserPolicy("app-user", "other", document(200));

        assertEquals("LimitExceeded", refusedRollback(r).getErrorCode());
        assertEquals(Map.of("other", document(200)), realIam.getUser("app-user").getInlinePolicies());
        assertNull(realIam.getUser("app-user").getPermissionsBoundaryArn());

        realIam.deleteUserPolicy("app-user", "other");
        assertTrue(owner.rollbackUpdate(r));
        assertEquals(Map.of("app", document(2_000)), realIam.getUser("app-user").getInlinePolicies());
        assertNull(realIam.getUser("app-user").getPermissionsBoundaryArn());
    }

    /** Without its old boundary the user would have more rights than before. The path does not wait. */
    @Test
    void oldGrantsWaitForTheBoundaryThatLimitedThem() {
        String boundary = createPolicy("boundary");
        String policy = createPolicy("policy");
        realIam.createGroup("developers", "/");
        StackResource r = updated(boundary(boundary) + managed(policy) + ", \"Groups\": [\"developers\"], "
                        + "\"Path\": \"/before/\", " + TEAM.formatted("before") + ", "
                        + inline("removed", DOCUMENT, "replaced", document(200)),
                TEAM.formatted("after") + ", " + inline("replaced", document(300)));
        failOnce().when(realIam).restoreUserPermissionsBoundary(eq("app-user"), eq(boundary));

        assertEquals("failed once", refusedRollback(r).getMessage());

        IamUser user = realIam.getUser("app-user");
        assertEquals(List.of(), user.getAttachedPolicyArns());
        assertEquals(List.of(), user.getGroupNames());
        assertEquals(Map.of(), user.getInlinePolicies());
        assertEquals("/before/", user.getPath());
        assertEquals(Map.of("team", "after"), user.getTags());

        assertTrue(owner.rollbackUpdate(r));
        user = realIam.getUser("app-user");
        assertEquals(boundary, user.getPermissionsBoundaryArn());
        assertEquals(List.of(policy), user.getAttachedPolicyArns());
        assertEquals(List.of("developers"), user.getGroupNames());
        assertEquals(Map.of("team", "before"), user.getTags());
        assertEquals(Map.of("removed", DOCUMENT, "replaced", document(200)), user.getInlinePolicies());
    }

    /** The old boundary can allow more than the one the update set for its own grants. The tags wait as well. */
    @ParameterizedTest
    @ValueSource(strings = {"policy", "group", "inline"})
    void newBoundaryStaysWhileAGrantOfTheUpdateIsLeft(String kind) {
        String before = createPolicy("before");
        String after = createPolicy("after");
        String old = createPolicy("old");
        String added = createPolicy("added");
        realIam.createGroup("developers", "/");
        StackResource r = updated(boundary(before) + managed(old), boundary(after) + switch (kind) {
            case "policy" -> managed(added);
            case "group" -> "\"Groups\": [\"developers\"]";
            default -> inline("app", DOCUMENT);
        });
        switch (kind) {
            case "policy" -> failOnce().when(realIam).detachUserPolicy("app-user", added);
            case "group" -> failOnce().when(realIam).removeUserFromGroup("developers", "app-user");
            default -> failOnce().when(realIam).deleteUserPolicy("app-user", "app");
        }

        assertEquals("failed once", refusedRollback(r).getMessage());

        IamUser user = realIam.getUser("app-user");
        assertEquals(after, user.getPermissionsBoundaryArn());
        assertFalse(user.getAttachedPolicyArns().contains(old));

        assertTrue(owner.rollbackUpdate(r));
        user = realIam.getUser("app-user");
        assertEquals(before, user.getPermissionsBoundaryArn());
        assertEquals(List.of(old), user.getAttachedPolicyArns());
        assertEquals(List.of(), user.getGroupNames());
        assertEquals(Map.of(), user.getInlinePolicies());
    }

    /** One old document has no room. The new ones are off by then, so none of them meets the old boundary. */
    @Test
    void oldPoliciesReturnUnderTheirBoundaryAndOneWithoutRoomStaysOff() {
        String before = createPolicy("before");
        String after = createPolicy("after");
        String old = createPolicy("old");
        StackResource r = updated(
                boundary(before) + managed(old) + ", " + inline("small", document(300), "large", document(1_500)),
                boundary(after) + inline("small", document(200), "large", DOCUMENT));
        realIam.putUserPolicy("app-user", "other", document(300));

        assertEquals("LimitExceeded", refusedRollback(r).getErrorCode());

        IamUser user = realIam.getUser("app-user");
        assertEquals(before, user.getPermissionsBoundaryArn());
        assertEquals(Map.of("small", document(300), "other", document(300)), user.getInlinePolicies());
        assertEquals(List.of(old), user.getAttachedPolicyArns());

        realIam.deleteUserPolicy("app-user", "other");
        assertTrue(owner.rollbackUpdate(r));
        user = realIam.getUser("app-user");
        assertEquals(before, user.getPermissionsBoundaryArn());
        assertEquals(Map.of("small", document(300), "large", document(1_500)), user.getInlinePolicies());
        assertEquals(List.of(old), user.getAttachedPolicyArns());
    }

    /** The update fails on the user itself, and its own undo cannot put the old boundary back. */
    @Test
    void failedUpdateKeepsOldGrantsBackWithoutTheirBoundary() {
        String boundary = createPolicy("boundary");
        String old = createPolicy("old");
        StackResource r = resource();
        owner.provision(r, appUser(boundary(boundary) + managed(old) + ", " + inline("app", DOCUMENT)), ctx());
        realIam.putUserPolicy("app-user", "outside", document(200));
        doThrow(new AwsException("ServiceFailure", "tag failed", 500)).when(realIam).tagUser(any(), any());
        failOnce().when(realIam).restoreUserPermissionsBoundary(eq("app-user"), eq(boundary));

        assertThrows(AwsException.class, () -> owner.provision(r,
                appUser(TEAM.formatted("after") + ", " + inline("outside", DOCUMENT)), updateCtx("app-user")));

        IamUser user = realIam.getUser("app-user");
        assertEquals(List.of(), user.getAttachedPolicyArns());
        assertEquals(Map.of(), user.getInlinePolicies());

        assertTrue(owner.rollbackUpdate(r));
        user = realIam.getUser("app-user");
        assertEquals(boundary, user.getPermissionsBoundaryArn());
        assertEquals(List.of(old), user.getAttachedPolicyArns());
        assertEquals(Map.of("app", DOCUMENT, "outside", document(200)), user.getInlinePolicies());
    }

    @Test
    void failedUpdateKeepsItsBoundaryWhileItsPolicyIsLeft() {
        String before = createPolicy("before");
        String after = createPolicy("after");
        String added = createPolicy("added");
        StackResource r = resource();
        owner.provision(r, appUser(boundary(before) + inline("app", DOCUMENT)), ctx());
        doThrow(new AwsException("ServiceFailure", "tag failed", 500)).when(realIam).tagUser(any(), any());
        failOnce().when(realIam).detachUserPolicy("app-user", added);

        assertThrows(AwsException.class, () -> owner.provision(r,
                appUser(boundary(after) + managed(added) + ", " + TEAM.formatted("after")), updateCtx("app-user")));

        assertEquals(after, realIam.getUser("app-user").getPermissionsBoundaryArn());
        assertEquals(Map.of(), realIam.getUser("app-user").getInlinePolicies());

        assertTrue(owner.rollbackUpdate(r));
        IamUser user = realIam.getUser("app-user");
        assertEquals(before, user.getPermissionsBoundaryArn());
        assertEquals(List.of(), user.getAttachedPolicyArns());
        assertEquals(Map.of("app", DOCUMENT), user.getInlinePolicies());
    }

    /** The boundary the update set goes only after what the update granted under it. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void boundaryIsRemovedAfterTheGrantsOfTheUpdate(boolean updateFails) {
        String arn = createPolicy("added");
        StackResource r = resource();
        owner.provision(r, appUser(""), ctx());
        JsonNode after = appUser("\"PermissionsBoundary\": \"" + arn + "\", " + managed(arn) + ", "
                + inline("app", DOCUMENT) + ", \"Tags\": [{\"Key\": \"team\", \"Value\": \"after\"}]");
        List<List<Integer>> grants = new ArrayList<>();
        doAnswer(call -> {
            IamUser user = realIam.getUser("app-user");
            grants.add(List.of(user.getAttachedPolicyArns().size(), user.getInlinePolicies().size()));
            return call.callRealMethod();
        }).when(realIam).deleteUserPermissionsBoundary("app-user");

        if (updateFails) {
            doThrow(new AwsException("ServiceFailure", "tag failed", 500)).when(realIam).tagUser(any(), any());
            assertThrows(AwsException.class, () -> owner.provision(r, after, updateCtx("app-user")));
        } else {
            owner.provision(r, after, updateCtx("app-user"));
            assertTrue(owner.rollbackUpdate(r));
        }

        assertEquals(List.of(List.of(0, 0)), grants);
    }

    /** The stack held more than the quota before it was enforced, and each document grows while the other shrinks. */
    @Test
    void rollbackRestoresInlinePoliciesFromBeforeTheQuota() {
        StackResource r = resource();
        owner.provision(r, appUser(inline("a", DOCUMENT, "b", DOCUMENT)), ctx());
        realIam.getUser("app-user").getInlinePolicies().put("a", document(2_100));
        owner.provision(r, appUser(inline("a", document(200), "b", document(1_800))), updateCtx("app-user"));

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(Map.of("a", document(2_100), "b", DOCUMENT), realIam.getUser("app-user").getInlinePolicies());
    }

    /** Other tags and policies took the room of what the update removed, until someone frees it again. */
    @Test
    void retriedRollbackRestoresWhatHadNoRoom() {
        String added = createPolicy("added");
        StackResource r = updated("\"Tags\": [{\"Key\": \"team\", \"Value\": \"before\"}], "
                + inline("app", document(2_000)), managed(added));
        Map<String, String> others = new HashMap<>();
        for (int i = 0; i < 50; i++) {
            others.put("other-" + i, "value");
        }
        realIam.tagUser("app-user", others);
        realIam.putUserPolicy("app-user", "other", document(200));

        assertEquals("LimitExceeded", refusedRollback(r).getErrorCode());
        assertEquals(List.of(), realIam.getUser("app-user").getAttachedPolicyArns());

        realIam.untagUser("app-user", List.of("other-0"));
        realIam.deleteUserPolicy("app-user", "other");
        assertTrue(owner.rollbackUpdate(r));
        assertEquals("before", realIam.listUserTags("app-user").get("team"));
        assertEquals(Map.of("app", document(2_000)), realIam.getUser("app-user").getInlinePolicies());
    }

    /** The user's own update fails, and its undo leaves work for ContinueUpdateRollback. */
    @Test
    void rollbackFinishesTheUndoOfAFailedUpdate() {
        String added = createPolicy("added");
        StackResource previous = resource();
        owner.provision(previous, appUser(inline("app", document(2_000))), ctx());
        Map<String, String> originalAttributes = new HashMap<>(previous.getAttributes());
        StackResource attempted = resource();
        attempted.setPhysicalId(previous.getPhysicalId());
        attempted.getAttributes().putAll(previous.getAttributes());
        doThrow(new AwsException("ServiceFailure", "detach failed", 500))
                .doCallRealMethod().when(realIam).detachUserPolicy("app-user", added);
        // Another caller takes the room of the document the update removed before the update fails.
        doAnswer(call -> {
            realIam.putUserPolicy("app-user", "other", document(200));
            throw new AwsException("ServiceFailure", "tag failed", 500);
        }).when(realIam).tagUser("app-user", Map.of("team", "after"));

        assertThrows(AwsException.class, () -> owner.provision(attempted, appUser(
                "\"Tags\": [{\"Key\": \"team\", \"Value\": \"after\"}], " + managed(added) + ", "
                        + inline("app", DOCUMENT)), updateCtx("app-user")));
        owner.mergeFailedUpdateResourceTracking(previous, attempted);

        assertEquals("LimitExceeded", refusedRollback(previous).getErrorCode());
        assertEquals(List.of(), realIam.getUser("app-user").getAttachedPolicyArns());

        realIam.deleteUserPolicy("app-user", "other");
        assertTrue(owner.rollbackUpdate(previous));
        assertEquals(Map.of("app", document(2_000)), realIam.getUser("app-user").getInlinePolicies());
        assertEquals(originalAttributes, previous.getAttributes());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void rollbackPutsBackWhetherTheUserHadToChangeItsPassword(boolean before) {
        String loginProfile = "\"LoginProfile\": {\"Password\": \"Sup3r$ecret!\", \"PasswordResetRequired\": %s}";
        StackResource r = updated(loginProfile.formatted(before), loginProfile.formatted(!before));
        assertEquals(!before, realIam.getLoginProfile("app-user").isPasswordResetRequired());

        assertTrue(owner.rollbackUpdate(r));

        assertEquals(before, realIam.getLoginProfile("app-user").isPasswordResetRequired());
    }

    @Test
    void committedUpdateLeavesNothingToRollBack() {
        StackResource r = updated("", managed(createPolicy("added")));

        owner.completeUpdate(r);

        assertFalse(owner.rollbackUpdate(r));
        assertEquals(1, realIam.getUser("app-user").getAttachedPolicyArns().size());
    }
}
