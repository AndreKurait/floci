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
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.LoginProfile;
import io.floci.aws.testutil.IamInlinePolicyMock;
import io.floci.aws.testutil.IamServiceTestHelper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import org.mockito.stubbing.Answer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;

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

        verify(iam).addUserToGroup("developers", "app-user");
        verify(iam).addUserToGroup("qa", "app-user");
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
    void updatingUserNameRequiresReplacement() {
        StackResource r = resource();
        r.setPhysicalId("old-user");

        AwsException failure = assertThrows(AwsException.class, () ->
                provisioner.provision(r, props("""
                        {
                          "UserName": "new-user"
                        }
                        """), updateCtx("old-user")));

        assertEquals("ValidationError", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("resource replacement"));
        verify(iam, never()).createUser(any(), any(), any());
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
        r.getAttributes().put("__FlociUserId", "AIDAuser");
        r.getAttributes().put("__FlociGroups", "keep-group\ndrop-group");
        r.getAttributes().put("__FlociManagedPolicyArns", "arn:aws:iam::aws:policy/Keep\narn:aws:iam::aws:policy/Drop");
        r.getAttributes().put("__FlociInlinePolicyNames", "keep-inline\ndrop-inline");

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
        IamUser existing = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        existing.getTags().put("keep-tag", "old");
        existing.getTags().put("drop-tag", "restore-me");
        when(iam.createUser(eq("my-user"), eq("/"), any()))
                .thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(existing);
        doThrow(new AwsException("ServiceFailure", "tag removal failed", 500))
                .when(iam).untagUser("my-user", List.of("drop-tag"));

        StackResource r = resource();
        r.setPhysicalId("my-user");
        r.getAttributes().put("__FlociUserId", "AIDAuser");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {
                  "UserName": "my-user",
                  "Tags": [
                    {"Key": "keep-tag", "Value": "new"},
                    {"Key": "add-tag", "Value": "added"}
                  ]
                }
                """), updateCtx("my-user")));

        verify(iam).tagUser("my-user", Map.of("keep-tag", "new", "add-tag", "added"));
        verify(iam).untagUser("my-user", List.of("drop-tag"));
        verify(iam).untagUser("my-user", List.of("add-tag"));
        verify(iam).tagUser("my-user", Map.of("keep-tag", "old", "drop-tag", "restore-me"));
    }

    @Test
    void updateReconcilesPathChange() {
        IamUser existing = new IamUser("AIDAuser", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        when(iam.createUser(eq("my-user"), eq("/new-path/"), any())).thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(existing);

        StackResource r = resource();
        r.setPhysicalId("my-user");
        r.getAttributes().put("__FlociUserId", "AIDAuser");

        provisioner.provision(r, props("""
                {
                  "UserName": "my-user",
                  "Path": "/new-path/"
                }
                """), updateCtx("my-user"));

        verify(iam).updateUser("my-user", null, "/new-path/", "AIDAuser");
    }

    @Test
    void updateRefusesToAdoptReplacementUserWithDifferentUserId() {
        IamUser replacement = new IamUser("AIDAnew-user", "my-user", "/", "arn:aws:iam::" + ACCOUNT_ID + ":user/my-user");
        when(iam.createUser(eq("my-user"), eq("/"), any())).thenThrow(new AwsException("EntityAlreadyExists", "exists", 409));
        when(iam.getUser("my-user")).thenReturn(replacement);

        StackResource r = resource();
        r.setPhysicalId("my-user");
        r.getAttributes().put("__FlociUserId", "AIDAold-user");

        AwsException failure = assertThrows(AwsException.class, () ->
                provisioner.provision(r, props("""
                        {
                          "UserName": "my-user"
                        }
                        """), updateCtx("my-user")));

        assertEquals("EntityAlreadyExists", failure.getErrorCode());
        verify(iam, never()).addUserToGroup(any(), any());
        verify(iam, never()).attachUserPolicy(any(), any());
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
        r.getAttributes().put("__FlociUserId", "AIDAuser");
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

        verify(iam).putUserPermissionsBoundary("my-user", BOUNDARY_NEW, "AIDAuser");
        verify(iam, never()).deleteUserPermissionsBoundary(any(), any());
    }

    @Test
    void updateRemovesAPermissionsBoundaryTheTemplateDropped() {
        StackResource r = adoptExistingUser(BOUNDARY_OLD);

        provisioner.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtx("my-user"));

        verify(iam).deleteUserPermissionsBoundary("my-user", "AIDAuser");
    }

    @Test
    void updateLeavesAnUnchangedOrAbsentPermissionsBoundaryAlone() {
        // deleteUserPermissionsBoundary raises NoSuchEntity on a user without one.
        StackResource r = adoptExistingUser(null);

        provisioner.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtx("my-user"));

        verify(iam, never()).deleteUserPermissionsBoundary(any(), any());
        verify(iam, never()).putUserPermissionsBoundary(any(), any(), any());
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

        verify(iam).deleteUserPermissionsBoundary("my-user", "AIDAuser");
        verify(iam, never()).putUserPermissionsBoundary(any(), any(), any());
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
        StackResource r = adoptExistingUser(BOUNDARY_OLD);
        doThrow(new AwsException("NoSuchEntity", "missing policy", 404))
                .when(iam).attachUserPolicy("my-user", "arn:aws:iam::aws:policy/Missing");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserName": "my-user", "PermissionsBoundary": "%s",
                 "ManagedPolicyArns": ["arn:aws:iam::aws:policy/Missing"]}
                """.formatted(BOUNDARY_NEW)), updateCtx("my-user")));

        InOrder order = inOrder(iam);
        order.verify(iam).putUserPermissionsBoundary("my-user", BOUNDARY_NEW, "AIDAuser");
        order.verify(iam).putUserPermissionsBoundary("my-user", BOUNDARY_OLD, "AIDAuser");
        verify(iam, never()).deleteUser(any());
    }

    @Test
    void failedUpdateRemovesTheBoundaryItAddedOnlyFromTheAdoptedUser() {
        StackResource r = adoptExistingUser(null);
        doThrow(new AwsException("NoSuchEntity", "missing policy", 404))
                .when(iam).attachUserPolicy("my-user", "arn:aws:iam::aws:policy/Missing");

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserName": "my-user", "PermissionsBoundary": "%s",
                 "ManagedPolicyArns": ["arn:aws:iam::aws:policy/Missing"]}
                """.formatted(BOUNDARY_NEW)), updateCtx("my-user")));

        // The ID makes IamService refuse the delete if the name now belongs to a replacement user.
        verify(iam).deleteUserPermissionsBoundary("my-user", "AIDAuser");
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
        when(iam.getLoginProfile("my-user")).thenReturn(new LoginProfile("my-user", "0ld$ecret!", false));

        provisioner.provision(r, props("""
                {"UserName": "my-user", "LoginProfile": {"Password": "N3w$ecret!", "PasswordResetRequired": false}}
                """), updateCtx("my-user"));

        verify(iam).updateLoginProfile("my-user", "N3w$ecret!", null);
        verify(iam, never()).createLoginProfile(any(), any(), anyBoolean());
    }

    @Test
    void updateChangesOnlyTheResetFlagWhenThePasswordIsTheStoredOne() {
        StackResource r = adoptExistingUser(null);
        when(iam.getLoginProfile("my-user")).thenReturn(new LoginProfile("my-user", "Sup3r$ecret!", false));

        provisioner.provision(r, props("""
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!", "PasswordResetRequired": true}}
                """), updateCtx("my-user"));

        verify(iam).updateLoginProfile("my-user", null, true);
    }

    @Test
    void updateLeavesAnUnchangedLoginProfileAlone() {
        StackResource r = adoptExistingUser(null);
        when(iam.getLoginProfile("my-user")).thenReturn(new LoginProfile("my-user", "Sup3r$ecret!", true));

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
        when(iam.getLoginProfile("my-user")).thenReturn(new LoginProfile("my-user", "0ld$ecret!", false));
        doThrow(new AwsException("PasswordPolicyViolation", "reused", 400))
                .when(iam).updateLoginProfile("my-user", "N3w$ecret!", null);

        assertThrows(AwsException.class, () -> provisioner.provision(r, props("""
                {"UserName": "my-user", "Groups": ["ops"],
                 "LoginProfile": {"Password": "N3w$ecret!"}}
                """), updateCtx("my-user")));

        InOrder order = inOrder(iam);
        order.verify(iam).addUserToGroup("ops", "my-user");
        order.verify(iam).updateLoginProfile("my-user", "N3w$ecret!", null);
        order.verify(iam).removeUserFromGroup("ops", "my-user");
        verify(iam, never()).deleteUser(any());
    }

    private IamUserCfnProvisioner provisionerRefusing(String action) {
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
        when(iam.getLoginProfile("my-user")).thenReturn(new LoginProfile("my-user", "0ld$ecret!", false));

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

        verify(iam).putUserPermissionsBoundary("my-user", BOUNDARY_OLD, "AIDAuser");
        verify(iam).updateUser("my-user", null, "/", "AIDAuser");
        verify(iam).addUserToGroup("drop-group", "my-user");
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
        verify(iam, never()).addUserToGroup("outside-group", "my-user");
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

    @Test
    void rollbackRefusesAUserThatWasReplacedOutsideTheStack() {
        // Catches: a rollback that restores groups and policies onto a user of the same name that the stack never
        // made, found by a different user id.
        StackResource r = adoptExistingUser(null);
        IamUser existing = iam.getUser("my-user");
        provisioner.provision(r, props("""
                {"UserName": "my-user", "Groups": ["ops"]}
                """), updateCtx("my-user"));
        existing.setUserId("AIDAreplacement");
        existing.getGroupNames().add("ops");

        IllegalStateException refused = assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(r));

        assertTrue(refused.getMessage().contains("replaced outside the stack"));
        verify(iam, never()).removeUserFromGroup(any(), any());
        assertNotNull(r.getAttributes().get(SNAPSHOT));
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
                .when(iam).putUserPermissionsBoundary("my-user", BOUNDARY_OLD, "AIDAuser");

        AwsException failed = assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));

        assertEquals("ServiceFailure", failed.getErrorCode());
        verify(iam).removeUserFromGroup("new-group", "my-user");
        verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        verify(iam, never()).addUserToGroup("drop-group", "my-user");
        verify(iam, never()).attachUserPolicy("my-user", DROP_POLICY);
        assertNotNull(r.getAttributes().get(SNAPSHOT));
    }

    @Test
    void rollbackPutsTheBoundaryTheUserHadBackBeforeAddingAnything() {
        // Catches: a rollback that puts the groups and policies back before the permissions boundary.
        StackResource r = updatedUserThatHeldABoundary();

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(iam);
        order.verify(iam).putUserPermissionsBoundary("my-user", BOUNDARY_OLD, "AIDAuser");
        order.verify(iam).addUserToGroup("drop-group", "my-user");
        order.verify(iam).attachUserPolicy("my-user", DROP_POLICY);
        assertNull(r.getAttributes().get(SNAPSHOT));
    }

    @Test
    void aLaterRetryAddsWhatWasHeldBackOnceTheBoundaryIsBack() {
        // Catches: a rollback that forgets what it held back while the boundary was missing.
        StackResource r = updatedUserThatHeldABoundary();
        IamUser existing = iam.getUser("my-user");
        doThrow(new AwsException("ServiceFailure", "boundary write failed", 500))
                .when(iam).putUserPermissionsBoundary("my-user", BOUNDARY_OLD, "AIDAuser");
        assertThrows(AwsException.class, () -> provisioner.rollbackUpdate(r));
        clearInvocations(iam);
        doNothing().when(iam).putUserPermissionsBoundary("my-user", BOUNDARY_OLD, "AIDAuser");
        leave(existing, List.of(), List.of(), Map.of(), Map.of());

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(iam);
        order.verify(iam).putUserPermissionsBoundary("my-user", BOUNDARY_OLD, "AIDAuser");
        order.verify(iam).addUserToGroup("drop-group", "my-user");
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
        verify(iam, never()).deleteUserPermissionsBoundary(any(), any());
        assertNotNull(r.getAttributes().get(SNAPSHOT));
    }

    @Test
    void rollbackTakesTheBoundaryTheUpdateAddedOffLastOnceEveryRemovalWorked() {
        // Catches: a rollback that leaves the boundary the update added on the user, or removes it first.
        StackResource r = updatedUserThatGotABoundary();

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(iam);
        order.verify(iam).removeUserFromGroup("ops", "my-user");
        order.verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        order.verify(iam).deleteUserPermissionsBoundary("my-user", "AIDAuser");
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
        order.verify(iam).deleteUserPermissionsBoundary("my-user", "AIDAuser");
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
        }).when(iam).updateUser(eq("my-user"), isNull(), anyString(), eq("AIDAuser"));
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

        verify(iam).updateUser("my-user", null, "/", "AIDAuser");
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

        verify(iam).updateUser("my-user", null, "/", "AIDAuser");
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
        when(iam.getLoginProfile("my-user")).thenReturn(new LoginProfile("my-user", "0ld$ecret!", false));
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
                .when(iam).putUserPermissionsBoundary("my-user", BOUNDARY_OLD, "AIDAuser");

        failUpdateOfAUserThatHeldABoundary();

        verify(iam).removeUserFromGroup("new-group", "my-user");
        verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        verify(iam, never()).addUserToGroup("drop-group", "my-user");
        verify(iam, never()).attachUserPolicy("my-user", DROP_POLICY);
    }

    @Test
    void aFailedUpdatePutsTheBoundaryTheUserHadBackBeforeAddingAnything() {
        // Catches: a failed update that puts the group and policy it removed back before the boundary.
        failUpdateOfAUserThatHeldABoundary();

        InOrder order = inOrder(iam);
        order.verify(iam).putUserPermissionsBoundary("my-user", BOUNDARY_NEW, "AIDAuser");
        order.verify(iam).putUserPermissionsBoundary("my-user", BOUNDARY_OLD, "AIDAuser");
        order.verify(iam).addUserToGroup("drop-group", "my-user");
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
        when(iam.getLoginProfile("my-user")).thenReturn(new LoginProfile("my-user", "0ld$ecret!", false));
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
        verify(iam, never()).addUserToGroup("drop-group", "my-user");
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
        order.verify(iam).addUserToGroup("drop-group", "my-user");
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
        order.verify(iam).addUserToGroup("drop-group", "my-user");
        assertNull(r.getAttributes().get(SNAPSHOT));
    }

    /** Runs an update that gives an adopted user without a boundary one, a group and a policy, then fails. */
    private void failUpdateOfAUserThatGotABoundary() {
        StackResource r = adoptExistingUser(null);
        when(iam.getLoginProfile("my-user")).thenReturn(new LoginProfile("my-user", "0ld$ecret!", false));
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
        verify(iam, never()).deleteUserPermissionsBoundary(any(), any());
    }

    @Test
    void aFailedUpdateTakesTheBoundaryItAddedOffLast() {
        // Catches: a failed update that takes the boundary it added off before what it attached and added.
        failUpdateOfAUserThatGotABoundary();

        InOrder order = inOrder(iam);
        order.verify(iam).detachUserPolicy("my-user", NEW_POLICY);
        order.verify(iam).removeUserFromGroup("ops", "my-user");
        order.verify(iam).deleteUserPermissionsBoundary("my-user", "AIDAuser");
    }

    /** Checks that the boundary, group and policy the user held went back to it in none of the three stages. */
    private void assertNothingWentBackWhileTheUpdateStaysOn() {
        verify(iam, never()).putUserPermissionsBoundary("my-user", BOUNDARY_OLD, "AIDAuser");
        verify(iam, never()).addUserToGroup("drop-group", "my-user");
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
        order.verify(iam).putUserPermissionsBoundary("my-user", BOUNDARY_OLD, "AIDAuser");
        order.verify(iam).addUserToGroup("drop-group", "my-user");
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
        when(iam.getLoginProfile("my-user")).thenReturn(new LoginProfile("my-user", "0ld$ecret!", false));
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

        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam).deleteLoginProfile("my-user");
    }

    @Test
    void rollbackPutsBackTheResetFlagTheUpdateChanged() {
        // Catches: a failed update leaving the user free of the forced password change it had before it.
        StackResource r = adoptExistingUser(null);
        when(iam.getLoginProfile("my-user")).thenReturn(new LoginProfile("my-user", "Sup3r$ecret!", false));
        provisioner.provision(r, props("""
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!", "PasswordResetRequired": true}}
                """), updateCtx("my-user"));
        verify(iam).updateLoginProfile("my-user", null, true);

        assertTrue(provisioner.rollbackUpdate(r));

        verify(iam).updateLoginProfile("my-user", null, false);
    }

    @Test
    void rollbackRestoresTheRestAndReportsThePasswordItCannotRestore() {
        // Catches: a rollback that reports success while the update's new console password is still the user's,
        // or one that gives up on the groups because the password cannot be put back.
        StackResource r = adoptExistingUser(null);
        IamUser existing = iam.getUser("my-user");
        when(iam.getLoginProfile("my-user")).thenReturn(new LoginProfile("my-user", "0ld$ecret!", false));
        provisioner.provision(r, props("""
                {"UserName": "my-user", "Groups": ["ops"], "LoginProfile": {"Password": "N3w$ecret!"}}
                """), updateCtx("my-user"));
        existing.getGroupNames().add("ops");

        IllegalStateException failed = assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(r));

        assertTrue(failed.getMessage().contains("console password of user my-user cannot be restored"));
        verify(iam).removeUserFromGroup("ops", "my-user");
        verify(iam, never()).deleteLoginProfile(any());
        assertNotNull(r.getAttributes().get(SNAPSHOT));
    }

    @Test
    void rollbackReportsTheLoginProfileTheTemplateDroppedAndCannotBeRestored() {
        // Catches: a rollback that reports success after an update deleted the user's console password.
        StackResource r = adoptExistingUser(null);
        when(iam.getLoginProfile("my-user")).thenReturn(new LoginProfile("my-user", "Sup3r$ecret!", false));
        provisioner.provision(r, props("""
                {"UserName": "my-user"}
                """), updateCtxFrom("my-user", """
                {"UserName": "my-user", "LoginProfile": {"Password": "Sup3r$ecret!"}}
                """));

        IllegalStateException failed = assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(r));

        assertTrue(failed.getMessage().contains("console password of user my-user cannot be restored"));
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
}
