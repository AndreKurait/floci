package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestChecks.Check;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import tools.jackson.databind.node.ObjectNode;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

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
        Map<RoleRequest, List<Check>> passed = checks(requests, region);
        String allowed = roles(passed);
        if ((changed && !restores) || !allowed.equals(resource.getAttributes().get(PASSED_ROLES_ATTR))) {
            passed.forEach((request, checks) ->
                    access.requirePassedRoles(request.operation(), request.body(), region, checks));
        }
        remember(resource, allowed);
    }

    /**
     * As {@link #require}, for a resource whose service is sent all its roles again where it is changed where it is: a
     * role it has, by {@code held}, and was allowed for the stack is not asked for again, though others are added or
     * taken away. Where nothing is remembered for the resource, each role it has counts as allowed. A rollback puts the
     * allowed ones back whether or not the resource still has them, and all of them where nothing is remembered.
     */
    void requireOthers(StackResource resource, List<RoleRequest> held, List<RoleRequest> requests, String region) {
        String remembered = resource.getAttributes().get(PASSED_ROLES_ATTR);
        Set<String> has = checks(held, region).values().stream().flatMap(List::stream).map(CfnPassedRoles::role)
                .collect(Collectors.toSet());
        Map<RoleRequest, List<Check>> passed = checks(requests, region);
        passed.forEach((request, checks) -> {
            List<Check> others = checks.stream().filter(check -> !isAmong(remembered, role(check))
                    || !restores && !has.contains(role(check))).toList();
            if (!others.isEmpty()) {
                access.requirePassedRoles(request.operation(), request.body(), region, others);
            }
        });
        remember(resource, roles(passed));
    }

    /** Whether {@code role} is one of the {@code remembered}, which are never split: a context can hold a blank. */
    private static boolean isAmong(String remembered, String role) {
        return remembered == null || (" " + remembered + " ").contains(" " + role + " ");
    }

    private void remember(StackResource resource, String allowed) {
        String before = resource.getAttributes().put(PASSED_ROLES_ATTR, allowed);
        if (!remembers) {
            former = before;
            remembers = true;
        }
    }

    private Map<RoleRequest, List<Check>> checks(List<RoleRequest> requests, String region) {
        Map<RoleRequest, List<Check>> passed = new LinkedHashMap<>();
        requests.forEach(request ->
                passed.put(request, access.passedRoles(request.operation(), request.body(), region)));
        return passed;
    }

    private static String roles(Map<RoleRequest, List<Check>> passed) {
        return passed.values().stream().flatMap(List::stream).map(CfnPassedRoles::role).distinct()
                .sorted().collect(Collectors.joining(" "));
    }

    private static String role(Check check) {
        return check.resource() + check.context();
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
