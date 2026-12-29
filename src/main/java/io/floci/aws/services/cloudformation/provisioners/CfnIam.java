package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.iam.IamRequestShapes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.InlinePolicyChange;
import io.floci.aws.services.iam.IamService.StoredInlinePolicyChange;
import io.floci.aws.services.iam.ServerCertificateReferenceProvider;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.services.iam.model.ContextProvider;
import io.floci.aws.services.iam.model.ContextProviderKeyDefinition;
import io.floci.aws.services.iam.model.IamGroup;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.IamUser;
import io.floci.aws.services.iam.model.InstanceProfile;
import io.floci.aws.services.iam.model.LoginProfile;
import io.floci.aws.services.iam.model.OpenIDConnectProvider;
import io.floci.aws.services.iam.model.PolicyVersion;
import io.floci.aws.services.iam.model.ServerCertificate;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * IAM as the provisioners of the {@code AWS::IAM::*} types use it: every write first asks whether the stack's service
 * role, or the caller of the operation, may make the same request of IAM itself ({@link CfnResourceAccess}), the
 * writes that undo a failed change among them. Those provisioners get IAM only through here, so none writes unasked.
 *
 * <p>With IAM enforcement on, a write that would leave IAM as it is is not made, and so needs no permission: an update
 * asks for what it changes, not for all the template says. Reads are not asked for.
 */
@ApplicationScoped
public class CfnIam {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final Runnable NOTHING_TO_UNDO = () -> {};

    private final IamService iam;
    private final CfnResourceAccess access;

    @Inject
    public CfnIam(IamService iam, CfnResourceAccess access) {
        this.iam = iam;
        this.access = access;
    }

    // Roles

    /**
     * Creates a role. {@code owned} says the stack made a role of this name before: while that one is there this
     * answers as IAM does for a taken name, which an update takes for the role it goes on to change, and
     * {@code iam:CreateRole} is not asked for, as nothing is created.
     */
    IamRole createRole(boolean owned, String roleName, String path, String trustPolicy, String description,
                       int maxSessionDuration, Integer maxSigninSessionDuration, Map<String, String> tags,
                       String permissionsBoundary) {
        if (owned && access.enforces() && held(() -> iam.getRole(roleName)).isPresent()) {
            throw alreadyExists("Role with name " + roleName + " already exists.");
        }
        Map<String, String> form = form("RoleName", roleName, "Path", path, "AssumeRolePolicyDocument", trustPolicy,
                "Description", description, "PermissionsBoundary", permissionsBoundary,
                "MaxSigninSessionDuration", maxSigninSessionDuration == null ? null
                        : Integer.toString(maxSigninSessionDuration));
        putTags(form, tags);
        access.requireIam("iam:CreateRole", form);
        return iam.createRole(roleName, path, trustPolicy, description, maxSessionDuration, maxSigninSessionDuration,
                tags, permissionsBoundary);
    }

    IamRole updateRole(String roleName, String description, int maxSessionDuration, String expectedRoleId) {
        return updateRole(roleName, description, maxSessionDuration, null, false, expectedRoleId);
    }

    /**
     * Updates a role. A {@code maxSigninSessionDuration} sets the console sign-in limit and
     * {@code resetMaxSigninSessionDuration} takes it off the role; with neither the limit stays as it is.
     */
    IamRole updateRole(String roleName, String description, int maxSessionDuration, Integer maxSigninSessionDuration,
                       boolean resetMaxSigninSessionDuration, String expectedRoleId) {
        if (access.enforces()) {
            IamRole role = iam.getRole(roleName);
            if (role.getRoleId().equals(expectedRoleId)
                    && (description == null || description.equals(Objects.requireNonNullElse(role.getDescription(), "")))
                    && (maxSessionDuration <= 0 || maxSessionDuration == role.getMaxSessionDuration())
                    && sameSigninLimit(role, maxSigninSessionDuration, resetMaxSigninSessionDuration)) {
                return role;
            }
        }
        access.requireIam("iam:UpdateRole", form("RoleName", roleName, "Description", description,
                "MaxSigninSessionDuration", maxSigninSessionDuration == null ? null
                        : Integer.toString(maxSigninSessionDuration),
                "ResetMaxSigninSessionDuration", resetMaxSigninSessionDuration ? "true" : null));
        return iam.updateRole(roleName, description, maxSessionDuration, maxSigninSessionDuration,
                resetMaxSigninSessionDuration, expectedRoleId);
    }

    /** Puts back the description that an update of a role replaced, or takes the update's away where it had none. */
    IamRole restoreRoleDescription(String roleName, String description, String expectedRoleId) {
        access.requireIam("iam:UpdateRole", form("RoleName", roleName,
                "Description", Objects.requireNonNullElse(description, "")));
        return iam.restoreRoleDescription(roleName, description, expectedRoleId);
    }

    private static boolean sameSigninLimit(IamRole role, Integer limit, boolean reset) {
        if (reset) {
            return role.getMaxSigninSessionDuration() == null;
        }
        return limit == null || limit.equals(role.getMaxSigninSessionDuration());
    }

    /** Updates the trust policy and answers it as the role holds it then. */
    String updateAssumeRolePolicy(String roleName, String document, String expectedRoleId) {
        if (access.enforces()) {
            IamRole role = iam.getRole(roleName);
            if (role.getRoleId().equals(expectedRoleId)
                    && sameJson(document, iam.renderAssumeRolePolicy(role.getAssumeRolePolicyDocument()))) {
                return role.getAssumeRolePolicyDocument();
            }
        }
        requireTrustUpdate(roleName, document);
        return iam.updateAssumeRolePolicy(roleName, document, expectedRoleId);
    }

    void restoreAssumeRolePolicy(String roleName, String document, String expectedRoleId) {
        if (access.enforces()) {
            IamRole role = iam.getRole(roleName);
            if (role.getRoleId().equals(expectedRoleId) && document.equals(role.getAssumeRolePolicyDocument())) {
                return;
            }
        }
        requireTrustUpdate(roleName, document);
        iam.restoreAssumeRolePolicy(roleName, document, expectedRoleId);
    }

    private void requireTrustUpdate(String roleName, String document) {
        access.requireIam("iam:UpdateAssumeRolePolicy", form("RoleName", roleName, "PolicyDocument", document));
    }

    void putRolePermissionsBoundary(String roleName, String policyArn, String expectedRoleId) {
        requireRoleBoundaryWrite(roleName, policyArn);
        iam.putRolePermissionsBoundary(roleName, policyArn, expectedRoleId);
    }

    void restoreRolePermissionsBoundary(String roleName, String policyArn, String expectedRoleId) {
        requireRoleBoundaryWrite(roleName, policyArn);
        iam.restoreRolePermissionsBoundary(roleName, policyArn, expectedRoleId);
    }

    private void requireRoleBoundaryWrite(String roleName, String policyArn) {
        access.requireIam("iam:PutRolePermissionsBoundary",
                form("RoleName", roleName, "PermissionsBoundary", policyArn));
    }

    void deleteRolePermissionsBoundary(String roleName, String expectedRoleId) {
        access.requireIam("iam:DeleteRolePermissionsBoundary", form("RoleName", roleName));
        iam.deleteRolePermissionsBoundary(roleName, expectedRoleId);
    }

    void tagRole(String roleName, Map<String, String> tags) {
        Map<String, String> changed = changedTags(tags, () -> iam.getRole(roleName).getTags());
        if (access.enforces() && changed.isEmpty()) {
            return;
        }
        Map<String, String> form = form("RoleName", roleName);
        putTags(form, changed);
        access.requireIam("iam:TagRole", form);
        iam.tagRole(roleName, changed);
    }

    void untagRole(String roleName, List<String> keys) {
        List<String> held = heldKeys(keys, () -> iam.getRole(roleName).getTags());
        if (access.enforces() && held.isEmpty()) {
            return;
        }
        Map<String, String> form = form("RoleName", roleName);
        putTagKeys(form, held);
        access.requireIam("iam:UntagRole", form);
        iam.untagRole(roleName, held);
    }

    void attachRolePolicy(String roleName, String policyArn) {
        if (holds(() -> iam.getRole(roleName), role -> role.getAttachedPolicyArns().contains(policyArn))) {
            return;
        }
        requireAttach("Role", roleName, policyArn);
        iam.attachRolePolicy(roleName, policyArn);
    }

    void detachRolePolicy(String roleName, String policyArn) {
        requireDetach("Role", roleName, policyArn, () -> iam.getRole(roleName));
        iam.detachRolePolicy(roleName, policyArn);
    }

    Runnable detachRolePolicyWithRollback(String roleName, String policyArn) {
        requireDetach("Role", roleName, policyArn, () -> iam.getRole(roleName));
        Runnable reattach = iam.detachRolePolicyWithRollback(roleName, policyArn);
        return () -> {
            requireAttach("Role", roleName, policyArn);
            reattach.run();
        };
    }

    void putRolePolicy(String roleName, String policyName, String document) {
        if (holdsRolePolicy(roleName, policyName, document)) {
            return;
        }
        requirePut("Role", roleName, policyName, document);
        iam.putRolePolicy(roleName, policyName, document);
    }

    void restoreRolePolicy(String roleName, String policyName, String document) {
        if (holdsRolePolicy(roleName, policyName, document)) {
            return;
        }
        requirePut("Role", roleName, policyName, document);
        iam.restoreRolePolicy(roleName, policyName, document);
    }

    InlinePolicyChange putRolePolicyWithRollback(String roleName, String policyName, String document) {
        if (holdsRolePolicy(roleName, policyName, document)) {
            return new InlinePolicyChange(document, null, 0, NOTHING_TO_UNDO);
        }
        requirePut("Role", roleName, policyName, document);
        return checkedUndo("Role", roleName, policyName,
                iam.putRolePolicyWithRollback(roleName, policyName, document));
    }

    void deleteRolePolicy(String roleName, String policyName) {
        requireDelete("Role", roleName, policyName, () -> iam.getRole(roleName));
        iam.deleteRolePolicy(roleName, policyName);
    }

    InlinePolicyChange deleteRolePolicyWithRollback(String roleName, String policyName) {
        requireDelete("Role", roleName, policyName, () -> iam.getRole(roleName));
        return checkedUndo("Role", roleName, policyName, iam.deleteRolePolicyWithRollback(roleName, policyName));
    }

    private boolean holdsRolePolicy(String roleName, String policyName, String document) {
        return holds(() -> iam.getRole(roleName), role -> document.equals(role.getInlinePolicies().get(policyName)));
    }

    /**
     * The document of the role's policy {@code policyName}, empty when the role or the policy is gone. A resource
     * reads it before it takes the policy off, to leave one that another resource of the stack wrote
     * ({@link CfnWrittenPolicy}). Asked whatever enforcement is on, since it reads for the resource's own sake.
     */
    Optional<String> getRolePolicyDocument(String roleName, String policyName) {
        return held(() -> iam.getRolePolicy(roleName, policyName));
    }

    /** Deletes a role, but not another one that has taken its name when {@code expectedRoleId} is given. */
    void deleteRole(String roleName, String expectedRoleId) {
        access.requireIam("iam:DeleteRole", form("RoleName", roleName));
        iam.deleteRole(roleName, expectedRoleId);
    }

    IamRole createServiceLinkedRole(String serviceName, String customSuffix, String description) {
        access.requireIam("iam:CreateServiceLinkedRole",
                form("AWSServiceName", serviceName, "CustomSuffix", customSuffix, "Description", description));
        return iam.createServiceLinkedRole(serviceName, customSuffix, description);
    }

    void deleteServiceLinkedRoleIfPresent(String roleName) {
        if (requireServiceLinkedDelete(roleName, null)) {
            iam.deleteServiceLinkedRoleIfPresent(roleName);
        }
    }

    void deleteServiceLinkedRoleIfPresent(String roleName, String expectedRoleId) {
        if (requireServiceLinkedDelete(roleName, expectedRoleId)) {
            iam.deleteServiceLinkedRoleIfPresent(roleName, expectedRoleId);
        }
    }

    /** False where there is no such role to delete, which needs no permission. */
    private boolean requireServiceLinkedDelete(String roleName, String expectedRoleId) {
        if (access.enforces()) {
            Optional<IamRole> role = held(() -> iam.getRole(roleName)).filter(IamRole::isServiceLinkedRole)
                    .filter(found -> expectedRoleId == null || expectedRoleId.equals(found.getRoleId()));
            if (role.isEmpty()) {
                return false;
            }
            access.requireIam("iam:DeleteServiceLinkedRole", form("RoleName", roleName));
        }
        return true;
    }

    // Users

    /** Creates a user; {@code owned} as in {@link #createRole}. */
    IamUser createUser(boolean owned, String userName, String path, String permissionsBoundary) {
        if (owned && access.enforces() && held(() -> iam.getUser(userName)).isPresent()) {
            throw alreadyExists("User with name " + userName + " already exists.");
        }
        access.requireIam("iam:CreateUser",
                form("UserName", userName, "Path", path, "PermissionsBoundary", permissionsBoundary));
        return iam.createUser(userName, path, permissionsBoundary);
    }

    void updateUser(String userName, String newPath, String expectedUserId) {
        access.requireIam("iam:UpdateUser", form("UserName", userName, "NewPath", newPath));
        iam.updateUser(userName, null, newPath, expectedUserId);
    }

    void putUserPermissionsBoundary(String userName, String policyArn, String expectedUserId) {
        requireUserBoundaryWrite(userName, policyArn);
        iam.putUserPermissionsBoundary(userName, policyArn, expectedUserId);
    }

    void restoreUserPermissionsBoundary(String userName, String policyArn, String expectedUserId) {
        requireUserBoundaryWrite(userName, policyArn);
        iam.restoreUserPermissionsBoundary(userName, policyArn, expectedUserId);
    }

    private void requireUserBoundaryWrite(String userName, String policyArn) {
        access.requireIam("iam:PutUserPermissionsBoundary",
                form("UserName", userName, "PermissionsBoundary", policyArn));
    }

    void deleteUserPermissionsBoundary(String userName, String expectedUserId) {
        access.requireIam("iam:DeleteUserPermissionsBoundary", form("UserName", userName));
        iam.deleteUserPermissionsBoundary(userName, expectedUserId);
    }

    void tagUser(String userName, Map<String, String> tags) {
        Map<String, String> changed = changedTags(tags, () -> iam.getUser(userName).getTags());
        if (access.enforces() && changed.isEmpty()) {
            return;
        }
        Map<String, String> form = form("UserName", userName);
        putTags(form, changed);
        access.requireIam("iam:TagUser", form);
        iam.tagUser(userName, changed);
    }

    void untagUser(String userName, List<String> keys) {
        List<String> held = heldKeys(keys, () -> iam.getUser(userName).getTags());
        if (access.enforces() && held.isEmpty()) {
            return;
        }
        Map<String, String> form = form("UserName", userName);
        putTagKeys(form, held);
        access.requireIam("iam:UntagUser", form);
        iam.untagUser(userName, held);
    }

    void addUserToGroup(String groupName, String userName) {
        if (holds(() -> iam.getUser(userName), user -> user.getGroupNames().contains(groupName))) {
            return;
        }
        access.requireIam("iam:AddUserToGroup", form("GroupName", groupName, "UserName", userName));
        iam.addUserToGroup(groupName, userName);
    }

    void removeUserFromGroup(String groupName, String userName) {
        requireHeld(() -> iam.getGroup(groupName));
        access.requireIam("iam:RemoveUserFromGroup", form("GroupName", groupName, "UserName", userName));
        iam.removeUserFromGroup(groupName, userName);
    }

    void attachUserPolicy(String userName, String policyArn) {
        if (holds(() -> iam.getUser(userName), user -> user.getAttachedPolicyArns().contains(policyArn))) {
            return;
        }
        requireAttach("User", userName, policyArn);
        iam.attachUserPolicy(userName, policyArn);
    }

    void detachUserPolicy(String userName, String policyArn) {
        requireDetach("User", userName, policyArn, () -> iam.getUser(userName));
        iam.detachUserPolicy(userName, policyArn);
    }

    Runnable detachUserPolicyWithRollback(String userName, String policyArn) {
        requireDetach("User", userName, policyArn, () -> iam.getUser(userName));
        Runnable reattach = iam.detachUserPolicyWithRollback(userName, policyArn);
        return () -> {
            requireAttach("User", userName, policyArn);
            reattach.run();
        };
    }

    void putUserPolicy(String userName, String policyName, String document) {
        if (holdsUserPolicy(userName, policyName, document)) {
            return;
        }
        requirePut("User", userName, policyName, document);
        iam.putUserPolicy(userName, policyName, document);
    }

    void restoreUserPolicy(String userName, String policyName, String document) {
        if (holdsUserPolicy(userName, policyName, document)) {
            return;
        }
        requirePut("User", userName, policyName, document);
        iam.restoreUserPolicy(userName, policyName, document);
    }

    InlinePolicyChange putUserPolicyWithRollback(String userName, String policyName, String document) {
        if (holdsUserPolicy(userName, policyName, document)) {
            return new InlinePolicyChange(document, null, 0, NOTHING_TO_UNDO);
        }
        requirePut("User", userName, policyName, document);
        return checkedUndo("User", userName, policyName,
                iam.putUserPolicyWithRollback(userName, policyName, document));
    }

    void deleteUserPolicy(String userName, String policyName) {
        requireDelete("User", userName, policyName, () -> iam.getUser(userName));
        iam.deleteUserPolicy(userName, policyName);
    }

    InlinePolicyChange deleteUserPolicyWithRollback(String userName, String policyName) {
        requireDelete("User", userName, policyName, () -> iam.getUser(userName));
        return checkedUndo("User", userName, policyName, iam.deleteUserPolicyWithRollback(userName, policyName));
    }

    private boolean holdsUserPolicy(String userName, String policyName, String document) {
        return holds(() -> iam.getUser(userName), user -> document.equals(user.getInlinePolicies().get(policyName)));
    }

    /** As {@link #getRolePolicyDocument} for a user. */
    Optional<String> getUserPolicyDocument(String userName, String policyName) {
        return held(() -> iam.getUserPolicy(userName, policyName));
    }

    /** The password is no part of what the permission is decided on, so the check is not given it. */
    LoginProfile createLoginProfile(String userName, String password, boolean passwordResetRequired) {
        access.requireIam("iam:CreateLoginProfile", form("UserName", userName));
        return iam.createLoginProfile(userName, password, passwordResetRequired);
    }

    /** As the one above, for a profile that limits its sign-in session, which the check is given. */
    LoginProfile createLoginProfile(String userName, String password, boolean passwordResetRequired,
                                    Integer maxSigninSessionDuration) {
        if (maxSigninSessionDuration == null) {
            return createLoginProfile(userName, password, passwordResetRequired);
        }
        access.requireIam("iam:CreateLoginProfile", form("UserName", userName,
                "MaxSigninSessionDuration", Integer.toString(maxSigninSessionDuration)));
        return iam.createLoginProfile(userName, password, passwordResetRequired, maxSigninSessionDuration);
    }

    /** A {@code null} password or reset flag is left as it is, as {@code UpdateLoginProfile} leaves it. */
    void updateLoginProfile(String userName, String password, Boolean passwordResetRequired) {
        access.requireIam("iam:UpdateLoginProfile", form("UserName", userName));
        iam.updateLoginProfile(userName, password, passwordResetRequired);
    }

    /**
     * As the one above, where the limit of the sign-in session changes too: {@code maxSigninSessionDuration} sets it
     * and {@code resetMaxSigninSessionDuration} takes it off.
     */
    void updateLoginProfile(String userName, String password, Boolean passwordResetRequired,
                            Integer maxSigninSessionDuration, boolean resetMaxSigninSessionDuration) {
        if (maxSigninSessionDuration == null && !resetMaxSigninSessionDuration) {
            updateLoginProfile(userName, password, passwordResetRequired);
            return;
        }
        access.requireIam("iam:UpdateLoginProfile", form("UserName", userName,
                "MaxSigninSessionDuration", maxSigninSessionDuration == null ? null
                        : Integer.toString(maxSigninSessionDuration),
                "ResetMaxSigninSessionDuration", resetMaxSigninSessionDuration ? "true" : null));
        iam.updateLoginProfile(userName, password, passwordResetRequired, maxSigninSessionDuration,
                resetMaxSigninSessionDuration);
    }

    /** A user without a login profile has none to delete, which needs no permission. */
    void deleteLoginProfile(String userName) {
        requireHeld(() -> iam.getLoginProfile(userName));
        access.requireIam("iam:DeleteLoginProfile", form("UserName", userName));
        iam.deleteLoginProfile(userName);
    }

    void deleteUser(String userName) {
        access.requireIam("iam:DeleteUser", form("UserName", userName));
        iam.deleteUser(userName);
    }

    AccessKey createAccessKey(String userName) {
        access.requireIam("iam:CreateAccessKey", form("UserName", userName));
        return iam.createAccessKey(userName);
    }

    void updateAccessKey(String userName, String accessKeyId, String status) {
        if (holds(() -> iam.listAccessKeys(userName), keys -> keys.stream().anyMatch(key ->
                accessKeyId.equals(key.getAccessKeyId()) && status.equals(key.getStatus())))) {
            return;
        }
        access.requireIam("iam:UpdateAccessKey",
                form("UserName", userName, "AccessKeyId", accessKeyId, "Status", status));
        iam.updateAccessKey(userName, accessKeyId, status);
    }

    void deleteAccessKey(String userName, String accessKeyId) {
        requireHeld(() -> iam.getUser(userName));
        access.requireIam("iam:DeleteAccessKey", form("UserName", userName, "AccessKeyId", accessKeyId));
        iam.deleteAccessKey(userName, accessKeyId);
    }

    // Groups

    IamGroup createGroup(String groupName, String path) {
        access.requireIam("iam:CreateGroup", form("GroupName", groupName, "Path", path));
        return iam.createGroup(groupName, path);
    }

    void updateGroup(String groupName, String newPath) {
        access.requireIam("iam:UpdateGroup", form("GroupName", groupName, "NewPath", newPath));
        iam.updateGroup(groupName, null, newPath);
    }

    void deleteGroup(String groupName) {
        requireHeld(() -> iam.getGroup(groupName));
        access.requireIam("iam:DeleteGroup", form("GroupName", groupName));
        iam.deleteGroup(groupName);
    }

    void attachGroupPolicy(String groupName, String policyArn) {
        if (holds(() -> iam.getGroup(groupName), group -> group.getAttachedPolicyArns().contains(policyArn))) {
            return;
        }
        requireAttach("Group", groupName, policyArn);
        iam.attachGroupPolicy(groupName, policyArn);
    }

    void detachGroupPolicy(String groupName, String policyArn) {
        requireDetach("Group", groupName, policyArn, () -> iam.getGroup(groupName));
        iam.detachGroupPolicy(groupName, policyArn);
    }

    void putGroupPolicy(String groupName, String policyName, String document) {
        if (holdsGroupPolicy(groupName, policyName, document)) {
            return;
        }
        requirePut("Group", groupName, policyName, document);
        iam.putGroupPolicy(groupName, policyName, document);
    }

    void restoreGroupPolicy(String groupName, String policyName, String document) {
        if (holdsGroupPolicy(groupName, policyName, document)) {
            return;
        }
        requirePut("Group", groupName, policyName, document);
        iam.restoreGroupPolicy(groupName, policyName, document);
    }

    InlinePolicyChange putGroupPolicyWithRollback(String groupName, String policyName, String document) {
        if (holdsGroupPolicy(groupName, policyName, document)) {
            return new InlinePolicyChange(document, null, 0, NOTHING_TO_UNDO);
        }
        requirePut("Group", groupName, policyName, document);
        return checkedUndo("Group", groupName, policyName,
                iam.putGroupPolicyWithRollback(groupName, policyName, document));
    }

    void deleteGroupPolicy(String groupName, String policyName) {
        requireDelete("Group", groupName, policyName, () -> iam.getGroup(groupName));
        iam.deleteGroupPolicy(groupName, policyName);
    }

    InlinePolicyChange deleteGroupPolicyWithRollback(String groupName, String policyName) {
        requireDelete("Group", groupName, policyName, () -> iam.getGroup(groupName));
        return checkedUndo("Group", groupName, policyName, iam.deleteGroupPolicyWithRollback(groupName, policyName));
    }

    private boolean holdsGroupPolicy(String groupName, String policyName, String document) {
        return holds(() -> iam.getGroup(groupName),
                group -> document.equals(group.getInlinePolicies().get(policyName)));
    }

    /** As {@link #getRolePolicyDocument} for a group. */
    Optional<String> getGroupPolicyDocument(String groupName, String policyName) {
        return held(() -> iam.getGroupPolicy(groupName, policyName));
    }

    // Managed policies

    /** Creates a policy; {@code ownedArn} is the one the stack made under this name, as in {@link #createRole}. */
    IamPolicy createPolicy(String ownedArn, String policyName, String path, String description, String document) {
        if (ownedArn != null && access.enforces() && held(() -> iam.getPolicy(ownedArn)).isPresent()) {
            throw alreadyExists("A policy called " + policyName
                    + " already exists. Duplicate names are not allowed.");
        }
        access.requireIam("iam:CreatePolicy", form("PolicyName", policyName, "Path", path,
                "Description", description, "PolicyDocument", document));
        return iam.createPolicy(policyName, path, description, document, Map.of());
    }

    /**
     * Whether an update, or the undo of one, has to publish {@code document} as the policy's new default version, with
     * the permission for it asked for here, before a version is deleted to make room. With enforcement on it does not
     * where the default version holds the document already.
     */
    boolean needsPolicyVersion(String policyArn, String document) {
        if (holds(() -> iam.getPolicy(policyArn), policy -> document.equals(policy.getDefaultDocument()))) {
            return false;
        }
        requireVersion(policyArn, document, true);
        return true;
    }

    PolicyVersion createPolicyVersion(String policyArn, String document, boolean setAsDefault) {
        requireVersion(policyArn, document, setAsDefault);
        return iam.createPolicyVersion(policyArn, document, setAsDefault);
    }

    PolicyVersion restorePolicyVersion(String policyArn, String document, boolean setAsDefault) {
        requireVersion(policyArn, document, setAsDefault);
        return iam.restorePolicyVersion(policyArn, document, setAsDefault);
    }

    private void requireVersion(String policyArn, String document, boolean setAsDefault) {
        access.requireIam("iam:CreatePolicyVersion", form("PolicyArn", policyArn, "PolicyDocument", document,
                "SetAsDefault", Boolean.toString(setAsDefault)));
    }

    void deletePolicyVersion(String policyArn, String versionId) {
        requireHeld(() -> iam.getPolicy(policyArn));
        access.requireIam("iam:DeletePolicyVersion", form("PolicyArn", policyArn, "VersionId", versionId));
        iam.deletePolicyVersion(policyArn, versionId);
    }

    void clearNonDefaultPolicyVersions(String policyArn) {
        if (access.enforces()) {
            for (PolicyVersion version : iam.listPolicyVersions(policyArn)) {
                if (!version.isDefaultVersion()) {
                    access.requireIam("iam:DeletePolicyVersion",
                            form("PolicyArn", policyArn, "VersionId", version.getVersionId()));
                }
            }
        }
        iam.clearNonDefaultPolicyVersions(policyArn);
    }

    void deletePolicy(String policyArn) {
        requireHeld(() -> iam.getPolicy(policyArn));
        access.requireIam("iam:DeletePolicy", form("PolicyArn", policyArn));
        iam.deletePolicy(policyArn);
    }

    // OpenID Connect providers

    OpenIDConnectProvider createOidcProvider(String url, List<String> clientIds, List<String> thumbprints,
                                             Map<String, String> tags, ContextProvider context, String instanceArn) {
        access.requireIam("iam:CreateOpenIDConnectProvider",
                oidcProviderForm(url, clientIds, thumbprints, tags, context, instanceArn));
        return iam.createOpenIDConnectProvider(url, clientIds, thumbprints, tags, context, instanceArn);
    }

    void addOidcClientId(String arn, String clientId) {
        access.requireIam("iam:AddClientIDToOpenIDConnectProvider",
                form("OpenIDConnectProviderArn", arn, "ClientID", clientId));
        iam.addClientIdToOpenIDConnectProvider(arn, clientId);
    }

    void removeOidcClientId(String arn, String clientId) {
        access.requireIam("iam:RemoveClientIDFromOpenIDConnectProvider",
                form("OpenIDConnectProviderArn", arn, "ClientID", clientId));
        iam.removeClientIdFromOpenIDConnectProvider(arn, clientId);
    }

    void updateOidcThumbprints(String arn, List<String> thumbprints) {
        Map<String, String> form = form("OpenIDConnectProviderArn", arn);
        putMembers(form, "ThumbprintList", thumbprints);
        access.requireIam("iam:UpdateOpenIDConnectProviderThumbprint", form);
        iam.updateOpenIDConnectProviderThumbprint(arn, thumbprints);
    }

    /** Sets the context provider, or with {@code null} takes it off the provider. */
    void updateOidcContextProvider(String arn, ContextProvider context) {
        Map<String, String> form = form("OpenIDConnectProviderArn", arn,
                "RemoveContextProvider", context == null ? "true" : null);
        putContextProvider(form, context);
        access.requireIam("iam:UpdateOpenIDConnectProvider", form);
        iam.updateOpenIDConnectProvider(arn, context, null, context == null, false);
    }

    /** Associates the IAM Identity Center instance, or with {@code null} ends the association there is. */
    void updateOidcIdentityCenterInstance(String arn, String instanceArn) {
        access.requireIam("iam:UpdateOpenIDConnectProvider", form("OpenIDConnectProviderArn", arn,
                "IdentityCenterInstanceArn", instanceArn,
                "RemoveIdentityCenterInstance", instanceArn == null ? "true" : null));
        iam.updateOpenIDConnectProvider(arn, null, instanceArn, false, instanceArn == null);
    }

    void tagOidcProvider(String arn, Map<String, String> tags) {
        Map<String, String> changed = changedTags(tags, () -> iam.getOpenIDConnectProvider(arn).getTags());
        if (access.enforces() && changed.isEmpty()) {
            return;
        }
        Map<String, String> form = form("OpenIDConnectProviderArn", arn);
        putTags(form, changed);
        access.requireIam("iam:TagOpenIDConnectProvider", form);
        iam.tagOpenIDConnectProvider(arn, changed);
    }

    void untagOidcProvider(String arn, List<String> keys) {
        List<String> held = heldKeys(keys, () -> iam.getOpenIDConnectProvider(arn).getTags());
        if (access.enforces() && held.isEmpty()) {
            return;
        }
        Map<String, String> form = form("OpenIDConnectProviderArn", arn);
        putTagKeys(form, held);
        access.requireIam("iam:UntagOpenIDConnectProvider", form);
        iam.untagOpenIDConnectProvider(arn, held);
    }

    void deleteOidcProvider(String arn) {
        requireHeld(() -> iam.getOpenIDConnectProvider(arn));
        access.requireIam("iam:DeleteOpenIDConnectProvider", form("OpenIDConnectProviderArn", arn));
        iam.deleteOpenIDConnectProvider(arn);
    }

    /** The form of a {@code CreateOpenIDConnectProvider} request. */
    static Map<String, String> oidcProviderForm(String url, List<String> clientIds, List<String> thumbprints,
                                                Map<String, String> tags, ContextProvider context,
                                                String instanceArn) {
        Map<String, String> form = form("Url", url, "IdentityCenterInstanceArn", instanceArn);
        putMembers(form, "ClientIDList", clientIds);
        putMembers(form, "ThumbprintList", thumbprints);
        putTags(form, tags);
        putContextProvider(form, context);
        return form;
    }

    static void putContextProvider(Map<String, String> form, ContextProvider context) {
        if (context == null) {
            return;
        }
        form.putAll(form("ContextProvider.SubjectSourceKey", context.getSubjectSourceKey(),
                "ContextProvider.SubjectTypeValue", context.getSubjectTypeValue(),
                "ContextProvider.SubjectTypeSourceKey", context.getSubjectTypeSourceKey()));
        int index = 1;
        for (ContextProviderKeyDefinition definition : context.getKeyDefinitionList()) {
            String member = "ContextProvider.KeyDefinitionList.member." + index + ".";
            form.putAll(form(member + "SourceKey", definition.getSourceKey(),
                    member + "TargetKey", definition.getTargetKey()));
            index++;
        }
    }

    // Server certificates

    /** Uploads a certificate. No permission depends on its private key, so the check does not see it. */
    ServerCertificate uploadServerCertificate(String name, String path, String body, String privateKey, String chain,
                                              Map<String, String> tags) {
        Map<String, String> form = form("ServerCertificateName", name, "Path", path, "CertificateBody", body,
                "CertificateChain", chain);
        putTags(form, tags);
        access.requireIam("iam:UploadServerCertificate", form);
        return iam.uploadServerCertificate(name, path, body, privateKey, chain, tags);
    }

    void moveServerCertificate(String name, String path) {
        access.requireIam("iam:UpdateServerCertificate", form("ServerCertificateName", name, "NewPath", path));
        iam.updateServerCertificate(name, null, path);
    }

    void tagServerCertificate(String name, Map<String, String> tags) {
        Map<String, String> form = form("ServerCertificateName", name);
        putTags(form, tags);
        access.requireIam("iam:TagServerCertificate", form);
        iam.tagServerCertificate(name, tags);
    }

    void untagServerCertificate(String name, List<String> keys) {
        Map<String, String> form = form("ServerCertificateName", name);
        putTagKeys(form, keys);
        access.requireIam("iam:UntagServerCertificate", form);
        iam.untagServerCertificate(name, keys);
    }

    /** Deletes a certificate no {@code user} still refers to. */
    void deleteServerCertificate(String name, List<ServerCertificateReferenceProvider> users) {
        requireHeld(() -> iam.getServerCertificate(name));
        access.requireIam("iam:DeleteServerCertificate", form("ServerCertificateName", name));
        iam.deleteServerCertificate(name, users);
    }

    // Instance profiles

    /** Creates an instance profile; {@code owned} as in {@link #createRole}. */
    InstanceProfile createInstanceProfile(boolean owned, String profileName, String path) {
        if (owned && access.enforces() && held(() -> iam.getInstanceProfile(profileName)).isPresent()) {
            throw alreadyExists("Instance Profile " + profileName + " already exists.");
        }
        access.requireIam("iam:CreateInstanceProfile", form("InstanceProfileName", profileName, "Path", path));
        return iam.createInstanceProfile(profileName, path);
    }

    void deleteInstanceProfile(String profileName) {
        access.requireIam("iam:DeleteInstanceProfile", form("InstanceProfileName", profileName));
        iam.deleteInstanceProfile(profileName);
    }

    void addRoleToInstanceProfile(String profileName, String roleName) {
        requireRoleForInstanceProfile(profileName, roleName);
        iam.addRoleToInstanceProfile(profileName, roleName);
    }

    /** Asks for the permission to add the role alone, before another is removed to make room for it. */
    void requireRoleForInstanceProfile(String profileName, String roleName) {
        access.requireIam("iam:AddRoleToInstanceProfile",
                form("InstanceProfileName", profileName, "RoleName", roleName));
    }

    void removeRoleFromInstanceProfile(String profileName, String roleName) {
        requireHeld(() -> iam.getInstanceProfile(profileName));
        access.requireIam("iam:RemoveRoleFromInstanceProfile",
                form("InstanceProfileName", profileName, "RoleName", roleName));
        iam.removeRoleFromInstanceProfile(profileName, roleName);
    }

    // Reads

    IamRole getRole(String roleName) {
        return iam.getRole(roleName);
    }

    /** {@link IamService#withVerifiedRole}: what {@code operation} calls here is checked as it is outside. */
    <T> T withVerifiedRole(String roleName, String expectedRoleId, Function<IamRole, T> operation) {
        return iam.withVerifiedRole(roleName, expectedRoleId, operation);
    }

    List<IamRole> listRoles(String pathPrefix) {
        return iam.listRoles(pathPrefix);
    }

    void requireNotHeldByAnInstanceProfile(String roleName) {
        iam.requireNotHeldByAnInstanceProfile(roleName);
    }

    IamUser getUser(String userName) {
        return iam.getUser(userName);
    }

    /** {@link IamService#withVerifiedUser}, whose calls are checked as those of {@link #withVerifiedRole} are. */
    <T> T withVerifiedUser(String userName, String expectedUserId, Function<IamUser, T> operation) {
        return iam.withVerifiedUser(userName, expectedUserId, operation);
    }

    List<IamUser> listUsers(String pathPrefix) {
        return iam.listUsers(pathPrefix);
    }

    List<AccessKey> listAccessKeys(String userName) {
        return iam.listAccessKeys(userName);
    }

    Optional<String> findUserNameByAccessKeyId(String accessKeyId) {
        return iam.findUserNameByAccessKeyId(accessKeyId);
    }

    LoginProfile getLoginProfile(String userName) {
        return iam.getLoginProfile(userName);
    }

    IamGroup getGroup(String groupName) {
        return iam.getGroup(groupName);
    }

    /** The group with this ID under the name it has now; see {@link IamService#getGroupById}. */
    IamGroup getGroupById(String groupId, String groupName) {
        return iam.getGroupById(groupId, groupName);
    }

    List<IamGroup> listGroupsForUser(String userName) {
        return iam.listGroupsForUser(userName);
    }

    List<IamGroup> listGroups(String pathPrefix) {
        return iam.listGroups(pathPrefix);
    }

    IamPolicy getPolicy(String policyArn) {
        return iam.getPolicy(policyArn);
    }

    String canonicalPolicyArn(String policyArn) {
        return iam.canonicalPolicyArn(policyArn);
    }

    Optional<String> getCustomerPolicyId(String policyArn) {
        return iam.customerPolicyId(policyArn);
    }

    PolicyVersion getPolicyVersion(String policyArn, String versionId) {
        return iam.getPolicyVersion(policyArn, versionId);
    }

    List<PolicyVersion> listPolicyVersions(String policyArn) {
        return iam.listPolicyVersions(policyArn);
    }

    IamService.PolicyEntities listEntitiesForPolicy(String policyArn) {
        return iam.listEntitiesForPolicy(policyArn);
    }

    OpenIDConnectProvider getOidcProvider(String arn) {
        return iam.getOpenIDConnectProvider(arn);
    }

    ServerCertificate getServerCertificate(String name) {
        return iam.getServerCertificate(name);
    }

    InstanceProfile getInstanceProfile(String profileName) {
        return iam.getInstanceProfile(profileName);
    }

    // The checks of the requests users, groups and roles share

    private void requireAttach(String kind, String principal, String policyArn) {
        access.requireIam("iam:Attach" + kind + "Policy", form(kind + "Name", principal, "PolicyArn", policyArn));
    }

    private void requireDetach(String kind, String principal, String policyArn, Supplier<?> lookup) {
        requireHeld(lookup);
        access.requireIam("iam:Detach" + kind + "Policy", form(kind + "Name", principal, "PolicyArn", policyArn));
    }

    private void requirePut(String kind, String principal, String policyName, String document) {
        access.requireIam("iam:Put" + kind + "Policy",
                form(kind + "Name", principal, "PolicyName", policyName, "PolicyDocument", document));
    }

    private void requireDelete(String kind, String principal, String policyName, Supplier<?> lookup) {
        requireHeld(lookup);
        access.requireIam("iam:Delete" + kind + "Policy", form(kind + "Name", principal, "PolicyName", policyName));
    }

    /** {@code change} with an undo that asks for the request it stands for: a put of the earlier document, or a delete. */
    private InlinePolicyChange checkedUndo(String kind, String principal, String policyName,
                                           InlinePolicyChange change) {
        String previous = change.previousDocument();
        return new InlinePolicyChange(previous, change.principalId(), change.previousSize(), () -> {
            if (previous == null) {
                access.requireIam("iam:Delete" + kind + "Policy",
                        form(kind + "Name", principal, "PolicyName", policyName));
            } else {
                requirePut(kind, principal, policyName, previous);
            }
            change.rollback().run();
        });
    }

    /**
     * Undoes {@code change} as {@link IamService#undoInlinePolicyChange} does, asking for the request it stands for:
     * a put of the earlier document, or a delete. One that is as it was before the change already needs none.
     */
    void undoInlinePolicyChange(String kind, String principal, String policyName, StoredInlinePolicyChange change) {
        String before = change.before();
        if (access.enforces() && !Objects.equals(before, change.after())
                && !Objects.equals(before, policyDocument(kind, principal, policyName).orElse(null))) {
            if (before == null) {
                access.requireIam("iam:Delete" + kind + "Policy",
                        form(kind + "Name", principal, "PolicyName", policyName));
            } else {
                requirePut(kind, principal, policyName, before);
            }
        }
        iam.undoInlinePolicyChange(kind, principal, policyName, change);
    }

    private Optional<String> policyDocument(String kind, String principal, String policyName) {
        return switch (kind) {
            case "Role" -> getRolePolicyDocument(principal, policyName);
            case "User" -> getUserPolicyDocument(principal, policyName);
            case "Group" -> getGroupPolicyDocument(principal, policyName);
            default -> throw new IllegalArgumentException(kind);
        };
    }

    /**
     * Has IAM answer {@code NoSuchEntity} for a principal or policy that is gone before the permission to take
     * something from it is asked for: what is gone has no ARN to decide on, and its delete is done.
     */
    private void requireHeld(Supplier<?> lookup) {
        if (access.enforces()) {
            lookup.get();
        }
    }

    /** Whether IAM holds already what a write would make it hold, asked with enforcement on alone. */
    private <T> boolean holds(Supplier<T> lookup, Predicate<T> same) {
        return access.enforces() && held(lookup).filter(same).isPresent();
    }

    private static <T> Optional<T> held(Supplier<T> lookup) {
        try {
            return Optional.ofNullable(lookup.get());
        } catch (AwsException e) {
            if (!"NoSuchEntity".equals(e.getErrorCode())) {
                throw e;
            }
            return Optional.empty();
        }
    }

    private Map<String, String> changedTags(Map<String, String> tags, Supplier<Map<String, String>> current) {
        if (!access.enforces()) {
            return tags;
        }
        Map<String, String> changed = new LinkedHashMap<>(tags);
        changed.entrySet().removeAll(current.get().entrySet());
        return changed;
    }

    private List<String> heldKeys(List<String> keys, Supplier<Map<String, String>> current) {
        if (!access.enforces()) {
            return keys;
        }
        Map<String, String> tags = current.get();
        return keys.stream().filter(key -> tags.keySet().stream().anyMatch(key::equalsIgnoreCase)).toList();
    }

    private static AwsException alreadyExists(String message) {
        return new AwsException("EntityAlreadyExists", message, 409);
    }

    private static boolean sameJson(String one, String other) {
        try {
            return MAPPER.readTree(one).equals(MAPPER.readTree(other));
        } catch (JacksonException | IllegalArgumentException e) {
            return false;
        }
    }

    static Map<String, String> form(String... membersAndValues) {
        Map<String, String> form = new LinkedHashMap<>();
        for (int i = 0; i < membersAndValues.length; i += 2) {
            if (membersAndValues[i + 1] != null) {
                form.put(membersAndValues[i], membersAndValues[i + 1]);
            }
        }
        return form;
    }

    static void putTags(Map<String, String> form, Map<String, String> tags) {
        int index = 1;
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            form.put("Tags.member." + index + ".Key", tag.getKey());
            form.put("Tags.member." + index + ".Value", tag.getValue());
            index++;
        }
    }

    /** Adds the tags to {@code form} and holds it to what IAM's shape of an {@code operation} request declares. */
    static void putCheckedTags(String operation, Map<String, String> form, Map<String, String> tags) {
        putTags(form, tags);
        MultivaluedMap<String, String> request = new MultivaluedHashMap<>();
        form.forEach(request::putSingle);
        IamRequestShapes.check(operation, request);
    }

    static void putTagKeys(Map<String, String> form, List<String> keys) {
        putMembers(form, "TagKeys", keys);
    }

    private static void putMembers(Map<String, String> form, String list, List<String> values) {
        for (int i = 0; values != null && i < values.size(); i++) {
            form.put(list + ".member." + (i + 1), values.get(i));
        }
    }
}
