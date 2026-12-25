package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestChecks.Check;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

/**
 * The permission to pass a resource the roles its template gives it ({@code iam:PassRole}), needed as the resource's
 * service needs it of a direct request, by whoever the stack operation acts as ({@link CfnResourceAccess}). It is asked
 * for when the resource is created, when one of its properties changed and when it would get another role than the ones
 * allowed for it last, which the resource remembers: an instance profile, an SSM parameter or an export the template
 * names can hold another role with the template unchanged. A resource left as it was needs none, as CloudFormation
 * makes no call for it, though Floci provisions it again.
 */
public final class CfnPassedRoles {

    /** The roles last allowed for the resource, each with the service it is passed to. */
    static final String PASSED_ROLES_ATTR = "__FlociPassedRoles";

    private final CfnResourceAccess access;
    private final boolean restores;
    private boolean remembers;
    private String former;

    /**
     * @param restores whether the resource is put back on its previous properties by a rollback, which needs no
     *                 permission for the roles the resource had when the update began
     */
    CfnPassedRoles(CfnResourceAccess access, boolean restores) {
        this.access = access;
        this.restores = restores;
    }

    /** Whether a rollback puts the resource back on its previous properties. */
    boolean restores() {
        return restores;
    }

    /** Whether IAM enforcement is on; without it no role is asked for or remembered. */
    boolean enforced() {
        return access.enforces();
    }

    /**
     * Requires the permission for the roles {@code requests} pass.
     *
     * @throws AwsException {@code AccessDenied} when one of them may not be passed
     */
    void require(StackResource resource, boolean changed, List<RoleRequest> requests, String region) {
        Map<RoleRequest, List<Check>> passed = new LinkedHashMap<>();
        TreeSet<String> roles = new TreeSet<>();
        for (RoleRequest request : requests) {
            List<Check> checks = access.passedRoles(request.operation(), request.body(), region);
            passed.put(request, checks);
            checks.forEach(check -> roles.add(check.resource() + check.context()));
        }
        String allowed = String.join(" ", roles);
        if ((changed && !restores) || !allowed.equals(resource.getAttributes().get(PASSED_ROLES_ATTR))) {
            passed.forEach((request, checks) ->
                    access.requirePassedRoles(request.operation(), request.body(), region, checks));
        }
        String before = resource.getAttributes().put(PASSED_ROLES_ATTR, allowed);
        if (!remembers) {
            former = before;
            remembers = true;
        }
    }

    /**
     * Puts the roles the resource had when the update began into {@code attributes}, which its provisioner read after
     * the update's own were remembered.
     */
    void putFormer(ObjectNode attributes) {
        if (!remembers) {
            return;
        }
        if (former == null) {
            attributes.remove(PASSED_ROLES_ATTR);
        } else {
            attributes.put(PASSED_ROLES_ATTR, former);
        }
    }
}
