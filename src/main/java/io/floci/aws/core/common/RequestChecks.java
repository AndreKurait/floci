package io.floci.aws.core.common;

import io.floci.aws.services.dynamodb.DynamoDbConditionKeys;
import io.floci.aws.services.iam.IamAuthorizedActions;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * What a JSON or Query request needs from IAM, read as the enforcement filter reads the same request directly, for a call
 * that is not an HTTP request of its own: a state machine's task to its integrated service, made as the role the task
 * runs as. That is the operation's action on each resource it names ({@link RequestResources#ofBody}), or on
 * {@code *} when it names none, as the filter falls back to; an operation checked by parts keeps each part's action,
 * resources and condition keys together. Checks carry the tags where the action takes them;
 * {@code iam:PassRole} on each role it passes ({@link PassedRoles}), with {@code iam:PassedToService}; and the
 * service's tagging action on what it creates, for each set of tags it carries ({@link TagOnCreate}). A regeneration
 * of any of those tables moves the call and the direct request together.
 */
public final class RequestChecks {

    /** One action on one resource, with the condition keys the request gives it. */
    public record Check(String action, String resource, Map<String, List<String>> context) {
    }

    /** Reads request condition keys for a check, with the element an operation authorizes separately, if any. */
    @FunctionalInterface
    public interface ContextReader {
        Map<String, List<String>> read(String action, JsonNode part);
    }

    private RequestChecks() {
    }

    /**
     * The checks a JSON request for {@code operation}, as {@code <namespace>:<Operation>}, needs in the partition,
     * Region and account given, {@code stored} finding what it names by name ({@link StoredResourceArns}); none for an
     * operation the request-resource table does not read. A role given by name is the account's of that name. A tagged
     * request whose tags need any one of several tagging actions ({@link TagOnCreate.Tagging#anyTagging}), which no
     * list of checks that must all pass can say.
     */
    public static List<Check> of(String operation, JsonNode body, String partition, String region, String accountId,
                                 StoredResourceArns stored) {
        return of(operation, body, partition, region, accountId, stored, null);
    }

    /**
     * {@link #of(String, JsonNode, String, String, String, StoredResourceArns)}, {@code roles} finding the roles the
     * request passes as a direct request's are found; without it a role given by name is the account's of that name.
     */
    public static List<Check> of(String operation, JsonNode body, String partition, String region, String accountId,
                                 StoredResourceArns stored, PassedRoleLookups roles) {
        return of(operation, body, partition, region, accountId, stored, roles, null);
    }

    /** The same checks, with the request condition keys its service can resolve from stored metadata. */
    public static List<Check> of(String operation, JsonNode body, String partition, String region, String accountId,
                                 StoredResourceArns stored, PassedRoleLookups roles, ContextReader conditionKeys) {
        return of(operation, body, partition, region, accountId, stored, roles, conditionKeys, null);
    }

    /** The same checks with the namespace's registered spelling and execution defaults. */
    public static List<Check> of(String operation, JsonNode body, String partition, String region, String accountId,
                                 StoredResourceArns stored, PassedRoleLookups roles, ContextReader conditionKeys,
                                 RequestConditionSpelling spelling) {
        return readChecks(operation, body, null, partition, region, accountId, stored, roles, conditionKeys, spelling);
    }

    /** The same checks for Query parameters, preserving list members and the first value the handler consumes. */
    public static List<Check> ofForm(String operation, MultivaluedMap<String, String> parameters, String partition,
                                     String region, String accountId, StoredResourceArns stored) {
        return ofForm(operation, parameters, partition, region, accountId, stored, null, null);
    }

    /** Query checks with the same optional stored-role and condition-key readers as a JSON request. */
    public static List<Check> ofForm(String operation, MultivaluedMap<String, String> parameters, String partition,
                                     String region, String accountId, StoredResourceArns stored,
                                     PassedRoleLookups roles, ContextReader conditionKeys) {
        return ofForm(operation, parameters, partition, region, accountId, stored, roles, conditionKeys, null);
    }

    /** Query checks with the namespace's registered spelling of member values. */
    public static List<Check> ofForm(String operation, MultivaluedMap<String, String> parameters, String partition,
                                     String region, String accountId, StoredResourceArns stored,
                                     PassedRoleLookups roles, ContextReader conditionKeys,
                                     RequestConditionSpelling spelling) {
        Map<String, String> form = parameters == null ? Map.of()
                : IamConditionContextResolver.firstValues(parameters);
        return readChecks(operation, null, form, partition, region, accountId, stored, roles, conditionKeys, spelling);
    }

    private static List<Check> readChecks(String operation, JsonNode body, Map<String, String> form,
                                           String partition, String region, String accountId,
                                           StoredResourceArns stored, PassedRoleLookups roles,
                                           ContextReader conditionKeys, RequestConditionSpelling spelling) {
        if (!RequestResources.reads(operation)) {
            return List.of();
        }
        int colon = operation.indexOf(':');
        String action = IamAuthorizedActions.actionFor(operation.substring(0, colon), operation.substring(colon + 1));
        List<String> named = RequestResources.actsOnNoResource(operation) ? List.of()
                : form == null ? RequestResources.ofBody(operation, body, partition, region, accountId, stored)
                        : RequestResources.ofForm(operation, form, partition, region, accountId, stored);
        // A request naming none of its resources is checked on *, as the filter checks it.
        List<String> resources = named.isEmpty() ? List.of("*") : named;
        Optional<TagOnCreate.Tagging> tagging = form == null ? TagOnCreate.ofBody(operation, body)
                : TagOnCreate.ofForm(operation, form);
        if (tagging.filter(TagOnCreate.Tagging::anyTagging).isPresent()) {
            throw new IllegalArgumentException(operation + " needs any one of " + tagging.get().actions()
                    + ", which a list of checks that must all pass cannot say");
        }
        // The operation's own action takes the tags where the table says it does, once for each reading of them.
        List<Map<String, List<String>>> contexts = tagging.filter(TagOnCreate.Tagging::requestTags)
                .map(TagOnCreate::requestTagContexts).filter(found -> !found.isEmpty()).orElse(List.of(Map.of()));
        List<RequestResources.Target> targets = RequestResources.checkedByParts(operation)
                ? form == null ? RequestResources.targetsOfBody(operation, body, partition, region, accountId, stored)
                        : RequestResources.targetsOfForm(operation, form, partition, region, accountId, stored)
                : List.of(new RequestResources.Target(action, resources, null));
        if (targets.isEmpty()) {
            targets = RequestResources.checkedWith(operation, action).stream()
                    .map(checked -> new RequestResources.Target(checked, List.of("*"), null)).toList();
        }
        Map<String, List<String>> memberConditions = form == null
                ? IamConditionContextResolver.requestConditionsOfBody(operation, body, spelling)
                : IamConditionContextResolver.requestConditionsOfForm(operation, form, spelling);
        List<Check> checks = new ArrayList<>();
        for (RequestResources.Target target : targets) {
            Map<String, List<String>> requestContext = new LinkedHashMap<>(isDynamoDbPart(operation, target.element())
                    ? Map.of() : memberConditions);
            requestContext.putAll(partConditions(operation, target.action(), target.element(), region));
            Map<String, List<String>> resolved = conditionKeys == null ? null
                    : conditionKeys.read(target.action(), target.element());
            if (resolved != null) {
                requestContext.putAll(resolved);
            }
            for (String resource : target.resources()) {
                for (Map<String, List<String>> context : contexts) {
                    Map<String, List<String>> combined = new LinkedHashMap<>(requestContext);
                    combined.putAll(context);
                    checks.add(new Check(target.action(), resource, Map.copyOf(combined)));
                }
            }
        }
        checks.addAll(form == null ? passedRoles(operation, body, partition, region, accountId, roles)
                : passedRolesOfForm(operation, form, partition, region, accountId, roles));
        for (String tagAction : tagging.map(TagOnCreate.Tagging::actions).orElse(List.of())) {
            checks.addAll(tagChecks(operation, body, form, tagging.get(), tagAction, tagging.get().checked(), resources,
                    partition, region, accountId));
        }
        // A member AWS checks a tagging action of its own for is checked for that action alone, as the filter does.
        for (TagOnCreate.Scoped scoped : tagging.map(TagOnCreate.Tagging::scoped).orElse(List.of())) {
            checks.addAll(tagChecks(operation, body, form, tagging.get(), scoped.action(), scoped.sets(), resources,
                    partition, region, accountId));
        }
        return List.copyOf(checks);
    }

    private static Map<String, List<String>> partConditions(String operation, String action, JsonNode part,
                                                            String region) {
        return isDynamoDbPart(operation, part)
                ? DynamoDbConditionKeys.partConditionKeys(action, operation.substring(operation.indexOf(':') + 1),
                        part, ignored -> null, region) : Map.of();
    }

    private static boolean isDynamoDbPart(String operation, JsonNode part) {
        return part != null && operation.startsWith("dynamodb:");
    }

    /** {@code tagAction} for each of {@code sets}, on the resources each goes to. */
    private static List<Check> tagChecks(String operation, JsonNode body, Map<String, String> form,
                                         TagOnCreate.Tagging tagging,
                                         String tagAction, List<TagOnCreate.TagSet> sets, List<String> resources,
                                         String partition, String region, String accountId) {
        List<String> created = form == null
                ? RequestResources.created(operation, tagAction, body, partition, region, accountId)
                : RequestResources.createdOfForm(operation, tagAction, form, partition, region, accountId);
        List<Check> checks = new ArrayList<>();
        for (TagOnCreate.TagCheck check : TagOnCreate.checks(tagging, operation, tagAction, sets, created, resources,
                partition, region, accountId)) {
            check.resources().forEach(resource -> checks.add(new Check(tagAction, resource,
                    Map.copyOf(check.context()))));
        }
        return checks;
    }

    /**
     * {@code iam:PassRole} on each role a JSON request for {@code operation} passes (the table is keyed by operation,
     * as the Service Reference lists it, not by the action it is authorized as), with {@code iam:PassedToService} where AWS names the service ({@link PassedRoles}), the
     * roles found by {@code roles} in the partition, Region and account given; without it a role given by name is the
     * account's of that name and a resource holding roles holds none.
     */
    public static List<Check> passedRoles(String operation, JsonNode body, String partition, String region,
                                          String accountId, PassedRoleLookups roles) {
        PassedRoleLookups lookups = roles != null ? roles : new PassedRoleLookups(null, List.of());
        return passedRoleChecks(PassedRoles.ofBody(operation, body, lookups.in(partition, accountId, region)));
    }

    private static List<Check> passedRolesOfForm(String operation, Map<String, String> form, String partition,
                                                 String region, String accountId, PassedRoleLookups roles) {
        PassedRoleLookups lookups = roles != null ? roles : new PassedRoleLookups(null, List.of());
        return passedRoleChecks(PassedRoles.ofForm(operation, form, lookups.in(partition, accountId, region)));
    }

    private static List<Check> passedRoleChecks(List<PassedRoles.PassedRole> passedRoles) {
        List<Check> checks = new ArrayList<>();
        for (PassedRoles.PassedRole passed : passedRoles) {
            checks.add(new Check("iam:PassRole", passed.roleArn(), passed.passedToService() == null ? Map.of()
                    : Map.of("iam:PassedToService", List.of(passed.passedToService()))));
        }
        return checks;
    }
}
