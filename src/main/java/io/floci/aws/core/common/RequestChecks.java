package io.floci.aws.core.common;

import io.floci.aws.services.dynamodb.DynamoDbConditionKeys;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.s3.S3ObjectActions;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * What a JSON or Query request needs from IAM, read as the enforcement filter reads the same request directly, for a call
 * that is not an HTTP request of its own: a state machine's task to its integrated service, made as the role the task
 * runs as. That is the operation's action on each resource it names ({@link RequestResources#ofBody}), or on
 * {@code *} when it names none, as the filter falls back to; an operation AWS authorizes by actions its request's
 * parts each take is checked as each of them, keeping each part's action, resources and condition keys together,
 * with a key of whether the parts are checked on the same resource ({@code kms:ReEncryptOnSameKey}) from the
 * resources of all of them. Checks carry the tags where the operation's own action takes them;
 * {@code iam:PassRole} on each role it passes ({@link PassedRoles}), with {@code iam:PassedToService}; and the
 * service's tagging action on what it creates, for each set of tags it carries ({@link TagOnCreate}). Each action
 * the operation needs beside its own as the request sets it is checked too ({@link #companionChecks}). A
 * Resource Groups Tagging API write is also checked, for each resource it names, as its handler checks it
 * ({@link #taggingApiChecks}). A regeneration of any of those tables moves the call and the direct request
 * together.
 */
public final class RequestChecks {

    /** The checks of a create's tagging actions any one of which will do ({@link TagOnCreate.Tagging#anyTagging}). */
    private static final String TAGGING_ON_CREATE = "tagging on create";
    /** The Resource Groups Tagging API's writes: one the generated tables give no row is refused, never unchecked. */
    private static final Set<String> TAGGING_API_WRITE_NAMES = Set.of("tag:TagResources", "tag:UntagResources");
    /**
     * The Resource Groups Tagging API's writes, with the sides of each resource's tagging each needs and the members of
     * its request naming the resources and the tags, as the generated per-entry rows give them
     * ({@link IamAuthorizedActions#taggingWrites}), the rows the writes' handler reads the sides from.
     */
    static final Map<String, List<IamAuthorizedActions.TaggingWrite>> TAGGING_API_WRITES =
            IamAuthorizedActions.taggingWrites();

    /**
     * One action on one resource, with the condition keys the request gives it, and the part of the request it checks
     * ({@link RequestResources.Target#element}), a DynamoDB transaction's item or a PartiQL statement, whose own keys
     * only its service's reader reads; null for a check of the request itself. Checks sharing an {@code anyOf} group
     * are of several actions any one of which will do: the group passes where every check of any one of its actions
     * passes, as every other check must. The checks of the tagging actions a create needs any one of
     * ({@link TagOnCreate.Tagging#anyTagging}) are one group, and the candidates of each resource a Resource Groups
     * Tagging API write names another ({@link TaggingApiActions}). A check with a reason it is {@code unresolved} is one
     * the tables cannot say what it needs: the request is refused for it.
     */
    public record Check(String action, String resource, Map<String, List<String>> context, JsonNode part,
                        String anyOf, String unresolved) {

        public Check(String action, String resource, Map<String, List<String>> context) {
            this(action, resource, context, null, null, null);
        }

        public Check(String action, String resource, Map<String, List<String>> context, JsonNode part) {
            this(action, resource, context, part, null, null);
        }

        /** Whether the check is one of several actions any one of which will do. */
        public boolean anyAction() {
            return anyOf != null;
        }

        /** A check of {@code action} on {@code resource} the tables cannot resolve, for {@code reason}. */
        static Check unresolved(String action, String resource, String reason) {
            return new Check(action, resource, Map.of(), null, null, reason);
        }
    }

    /**
     * Reads the request condition keys a check takes from state the request table does not hold: the context of a
     * part, and the keys that hold what the resources a request names have. Both methods are abstract, so a caller
     * giving a reader gives those keys too.
     */
    public interface ContextReader {
        Map<String, List<String>> read(String action, JsonNode part);

        /**
         * The keys of a JSON request for {@code action} that hold what the resources it names have: the VPC its subnets
         * are in (lambda:VpcIds), or, where it names no VPC configuration, the stored VPC of the function the
         * {@code resources} name, and the network of the connections a job names (glue:VpcIds). Empty when it has none.
         */
        Map<String, List<String>> ofNamed(String action, JsonNode body, List<String> resources);
    }

    private RequestChecks() {
    }

    /**
     * The checks a JSON request for {@code operation}, as {@code <namespace>:<Operation>}, needs in the partition,
     * Region and account given, {@code stored} finding what it names by name ({@link StoredResourceArns}) and
     * {@code roles} the roles it passes, a task definition's among them, as a direct request's are found; none for an
     * operation the request-resource table does not read.
     */
    public static List<Check> of(String operation, JsonNode body, String partition, String region, String accountId,
                                 StoredResourceArns stored, PassedRoleLookups roles) {
        return of(operation, body, partition, region, accountId, stored, roles, null);
    }

    /**
     * {@link #of(String, JsonNode, String, String, String, StoredResourceArns, PassedRoleLookups)}, for a JSON request
     * or a Query request's form ({@link SentRequest}), the form read as the filter reads the same request made
     * directly: each tag of a CreateTopic's numbered {@code Tags} needs {@code sns:TagResource}, and a role an
     * attribute of its {@code Attributes} map names {@code iam:PassRole}.
     */
    public static List<Check> of(String operation, SentRequest request, String partition, String region,
                                 String accountId, StoredResourceArns stored, PassedRoleLookups roles) {
        return of(operation, request, partition, region, accountId, stored, roles, null, null);
    }

    /**
     * The same checks of a JSON request or a Query request's form, with the request condition keys its service can
     * resolve from stored metadata and the namespace's registered spelling.
     */
    public static List<Check> of(String operation, SentRequest request, String partition, String region,
                                 String accountId, StoredResourceArns stored, PassedRoleLookups roles,
                                 ContextReader conditionKeys, RequestConditionSpelling spelling) {
        return readChecks(operation, request.body(), request.form().isEmpty() ? null : request.form(),
                request.added(), request.endpoint(), partition, region, accountId, stored, roles, conditionKeys,
                spelling);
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
        return readChecks(operation, body, null, Map.of(), null, partition, region, accountId, stored, roles,
                conditionKeys, spelling);
    }

    /**
     * The same checks for Query parameters, preserving list members and the first value the handler consumes, with the
     * same condition-key reader as a JSON request.
     */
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
        return readChecks(operation, null, form, Map.of(), null, partition, region, accountId, stored, roles,
                conditionKeys, spelling);
    }

    /**
     * The checks alone of what a request for {@code operation} passes, for a call whose own action is not checked:
     * {@code iam:PassRole} on its roles ({@link #passedRoles}) and {@code lambda:PassNetworkConnector} on its network
     * connectors ({@link #passedConnectors}); none when it passes neither.
     *
     * @throws IllegalArgumentException for an operation the table of passed roles does not hold, whose roles would
     *         otherwise go unchecked
     */
    public static List<Check> ofPassedRoles(String operation, SentRequest request, String partition, String region,
                                            String accountId, PassedRoleLookups roles) {
        if (PassedRoleMembers.of(operation) == null) {
            throw new IllegalArgumentException("The generated IAM tables read no role of a " + operation + " request");
        }
        return RequestScopes.callInAccount(accountId, region, () -> {
            if (!request.form().isEmpty()) {
                return passedRolesOfForm(operation, request.form(), partition, region, accountId, roles);
            }
            List<Check> checks = passedRoles(operation, request.body(), partition, region, accountId, roles);
            checks.addAll(passedConnectors(operation, request.body(), region));
            return checks;
        });
    }

    /**
     * The checks {@link #checksOf} makes, in the account they are asked for: a service finds what a request names by
     * name, a task definition's roles too, in the account of the request scope, which is another one, or none, where a
     * service acts as a role of this account.
     */
    private static List<Check> readChecks(String operation, JsonNode body, Map<String, String> form,
                                          Map<String, String> added, String endpoint, String partition,
                                          String region, String accountId, StoredResourceArns stored,
                                          PassedRoleLookups roles, ContextReader conditionKeys,
                                          RequestConditionSpelling spelling) {
        Objects.requireNonNull(roles);
        return RequestScopes.callInAccount(accountId, region, () -> checksOf(operation, body, form, added, endpoint,
                partition, region, accountId, stored, roles, conditionKeys, spelling));
    }

    /**
     * The checks of an operation on what its request names, as the filter makes them. For one AWS authorizes by actions
     * its request's parts each take, they are: each part's action on what it names
     * ({@link RequestResources#targetsOfBody}), KMS's ReEncrypt as {@code kms:ReEncryptFrom} on its source key and
     * {@code kms:ReEncryptTo} on its destination key, each of a DynamoDB transaction's items as the action of its kind
     * on its table, and each PartiQL statement as the action of its verb on what it names, that part carried for its
     * own keys. A request naming nothing of any is checked as the operation's own action on {@code *}, with each
     * action the table checks on the same resources ({@link RequestResources#checkedWith}). The operation's own
     * action, where it is one of those, is checked with the keys its request's tags give it. A part taking a key of
     * whether the parts are checked on the same resource ({@code kms:ReEncryptOnSameKey}) has it from the resources of
     * all of them.
     */
    private static List<Check> checksOf(String operation, JsonNode body, Map<String, String> form,
                                        Map<String, String> added, String endpoint, String partition, String region,
                                        String accountId, StoredResourceArns stored, PassedRoleLookups roles,
                                        ContextReader conditionKeys, RequestConditionSpelling spelling) {
        if (!RequestResources.reads(operation)) {
            return isTaggingApiWrite(operation) ? taggingApiWrite(operation, body) : List.of();
        }
        String action = IamAuthorizedActions.actionOf(operation);
        SentRequest sent = (form == null ? SentRequest.json(body) : new SentRequest(null, form)).sentTo(endpoint);
        List<String> named = RequestResources.actsOnNoResource(operation) ? List.of()
                : RequestResources.ofRequest(operation, sent, partition, region, accountId, stored);
        // A request naming none of its resources is checked on *, as the filter checks it.
        List<String> resources = named.isEmpty() ? List.of("*") : named;
        // The tags a launch takes from its template are checked as its own are.
        Optional<TagOnCreate.Tagging> tagging = form == null
                ? TagOnCreate.ofBody(operation, body, S3ObjectActions.headersOfMembers(sent::value))
                : TagOnCreate.withTaken(operation, TagOnCreate.ofForm(operation, form), RequestResources.inheritance(
                        operation, form, partition, region, accountId, stored)
                        .map(RequestResources.Inheritance::parameters).orElse(null));
        // Those the sender puts there itself are over them for the operation's own action (SentRequest#added).
        Optional<TagOnCreate.Tagging> given = added.isEmpty() ? tagging
                : TagOnCreate.over(TagOnCreate.ofForm(operation, added), tagging);
        // The operation's own action takes the tags where the table says it does, once for each reading of them.
        List<Map<String, List<String>>> contexts = given.filter(TagOnCreate.Tagging::requestTags)
                .map(TagOnCreate::requestTagContexts).filter(found -> !found.isEmpty()).orElse(List.of(Map.of()));
        Map<String, List<Map<String, List<String>>>> checkedApart =
                given.map(TagOnCreate::checkedApart).orElse(Map.of());
        List<RequestResources.Target> targets = !checkedApart.isEmpty()
                ? checkedApart.keySet().stream()
                        .map(each -> new RequestResources.Target(each, resources, null)).toList()
                : RequestResources.checkedByParts(operation)
                ? form == null ? RequestResources.targetsOfBody(operation, body, partition, region, accountId, stored)
                        : RequestResources.targetsOfForm(operation, form, partition, region, accountId, stored)
                : List.of(new RequestResources.Target(action, resources, null));
        if (targets.isEmpty()) {
            targets = RequestResources.checkedWith(operation, action).stream()
                    .map(checked -> new RequestResources.Target(checked, List.of("*"), null)).toList();
        }
        // As the filter, which gives a request checked by its parts the tags of the whole.
        Map<String, List<Map<String, List<String>>>> ownTags = given.filter(TagOnCreate.Tagging::requestTags)
                .filter(tags -> checkedApart.isEmpty() && !RequestResources.checkedByParts(operation))
                .map(tags -> ownTags(tags, operation, body, form, partition, region, accountId, resources, stored))
                .orElse(Map.of());
        Map<String, List<String>> memberConditions = form == null
                ? IamConditionContextResolver.requestConditionsOfBody(operation, body, spelling, partition, region,
                        accountId)
                : IamConditionContextResolver.requestConditionsOfForm(operation, form, spelling);
        // What each part is checked on, for a key of whether the parts are checked on the same resource.
        List<List<String>> partResources = targets.stream().map(RequestResources.Target::resources).toList();
        List<Check> checks = new ArrayList<>();
        for (RequestResources.Target target : targets) {
            Map<String, List<String>> requestContext = new LinkedHashMap<>(isDynamoDbPart(operation, target.element())
                    ? Map.of() : memberConditions);
            requestContext.putAll(partConditions(operation, target.action(), target.element(), body, region));
            Map<String, List<String>> resolved = conditionKeys == null ? null
                    : conditionKeys.read(target.action(), target.element());
            if (resolved != null) {
                requestContext.putAll(resolved);
            }
            // The keys of a JSON request that hold what the resources it names have.
            if (conditionKeys != null && body != null && target.element() == null) {
                requestContext.putAll(conditionKeys.ofNamed(target.action(), body, target.resources()));
            }
            // As the filter gives them to a direct request: the request's tags go to the operation's own
            // action, not to another action a part of it is checked as, and a part taking a key of whether
            // the parts are checked on the same resource (kms:ReEncryptOnSameKey) has it from the resources
            // of all of them.
            boolean ownAction = target.action().equals(action) && target.element() == null;
            List<Map<String, List<String>>> tagContexts = IamConditionContextResolver.withSameResourceKeys(
                    checkedApart.getOrDefault(target.action(), ownAction ? contexts : List.of(Map.of())),
                    target.action(), partResources);
            // A tag set of a type that none of the resources is of is checked on the ARN of its type.
            Set<String> checkedOn = new LinkedHashSet<>(target.resources());
            if (ownAction) {
                checkedOn.addAll(ownTags.keySet());
            }
            for (String resource : checkedOn) {
                for (Map<String, List<String>> context : ownAction ? ownTags.getOrDefault(resource, tagContexts)
                        : tagContexts) {
                    Map<String, List<String>> combined = new LinkedHashMap<>(requestContext);
                    combined.putAll(context);
                    checks.add(new Check(target.action(), resource, Map.copyOf(combined), target.element()));
                }
            }
        }
        checks.addAll(form == null ? passedRoles(operation, body, partition, region, accountId, roles)
                : passedRolesOfForm(operation, form, partition, region, accountId, roles));
        if (form == null) {
            checks.addAll(passedConnectors(operation, body, region));
        }
        // Where any one of the tagging actions will do, each one's checks say so, as the filter decides them.
        boolean anyTagging = tagging.filter(TagOnCreate.Tagging::anyTagging).isPresent();
        for (String tagAction : tagging.map(TagOnCreate.Tagging::actions).orElse(List.of())) {
            tagChecks(operation, body, form, tagging.get(), tagAction, tagging.get().checked(), resources, partition,
                    region, accountId, stored).forEach(check -> checks.add(new Check(check.action(), check.resource(),
                    check.context(), check.part(), anyTagging ? TAGGING_ON_CREATE : null, null)));
        }
        // A member AWS checks a tagging action of its own for is checked for that action alone, as the filter does.
        for (TagOnCreate.Scoped scoped : tagging.map(TagOnCreate.Tagging::scoped).orElse(List.of())) {
            checks.addAll(tagChecks(operation, body, form, tagging.get(), scoped.action(), scoped.sets(), resources,
                    partition, region, accountId, stored));
        }
        // An action the operation needs beside its own takes the keys the request gives the operation's own
        // action, as the filter gives it them, with the tags. A Query request's form is read as the filter reads
        // one: a parameter it names, and a list's numbered members.
        Map<String, List<String>> ownKeys = new LinkedHashMap<>(memberConditions);
        Map<String, List<String>> ownResolved = conditionKeys == null ? null : conditionKeys.read(action, null);
        if (ownResolved != null) {
            ownKeys.putAll(ownResolved);
        }
        List<Map<String, List<String>>> besideContexts = new ArrayList<>();
        for (Map<String, List<String>> context : contexts) {
            Map<String, List<String>> combined = new LinkedHashMap<>(ownKeys);
            combined.putAll(context);
            besideContexts.add(combined);
        }
        checks.addAll(routedChecks(operation, action, sent, besideContexts, region, stored));
        checks.addAll(companionChecks(operation, action, sent, besideContexts, resources, partition, region,
                accountId, stored));
        checks.addAll(settingChecks(operation, sent, besideContexts, resources, checks));
        checks.addAll(preconditionChecks(operation, sent, resources, checks));
        checks.addAll(taggingApiChecks(operation, body));
        return List.copyOf(checks);
    }

    /** Whether {@code operation} is a Resource Groups Tagging API write, whose own store may keep a resource's tags. */
    public static boolean isTaggingApiWrite(String operation) {
        return TAGGING_API_WRITE_NAMES.contains(operation) || TAGGING_API_WRITES.containsKey(operation);
    }

    /**
     * The checks of a Resource Groups Tagging API write the request-resource table does not read: its own action on
     * {@code *}, as the filter checks it, the {@code tag} namespace taking no resource ARN, and those of each resource
     * it names ({@link #taggingApiChecks}).
     */
    private static List<Check> taggingApiWrite(String operation, JsonNode body) {
        int colon = operation.indexOf(':');
        List<Check> checks = new ArrayList<>();
        checks.add(new Check(IamAuthorizedActions.actionFor(operation.substring(0, colon),
                operation.substring(colon + 1)), "*", Map.of()));
        checks.addAll(taggingApiChecks(operation, body));
        return List.copyOf(checks);
    }

    /**
     * The checks a Resource Groups Tagging API write needs on each resource it names, beside its own action on
     * {@code *}, as its handler makes them: the action the authorized-actions table gives the operation on each entry,
     * chosen by the resource's type from the tagging API action table
     * ({@link IamAuthorizedActions.PerEntry#byResourceType}, {@link TaggingApiActions}). The type's candidates are one
     * {@code anyOf} group for each resource, each with the keys the request gives it, {@code aws:RequestTag/<key>} and
     * {@code aws:TagKeys} for the tags it writes or {@code aws:TagKeys} for the keys it removes; each action the type
     * also needs is a check of its own. The authorized-actions table names the members of the request holding each
     * ({@link IamAuthorizedActions.TaggingWrite}). A resource the tables give no action for, one the tagging API does
     * not tag, and a write the authorized-actions table gives no such row are each an {@code unresolved} check. Where
     * the handler answers a refused resource in its entry of {@code FailedResourcesMap} and writes the others, a call
     * checked so is refused whole: no service calls the tagging API as a role yet, and the refusal never lets through
     * what the direct request would refuse.
     */
    private static List<Check> taggingApiChecks(String operation, JsonNode body) {
        if (!isTaggingApiWrite(operation)) {
            return List.of();
        }
        List<IamAuthorizedActions.TaggingWrite> writes = TAGGING_API_WRITES.getOrDefault(operation, List.of());
        if (writes.isEmpty()) {
            return List.of(Check.unresolved(operation, "*", "the generated IAM tables give " + operation
                    + " no tagging action of the service owning each resource"));
        }
        List<Check> checks = new ArrayList<>();
        for (IamAuthorizedActions.TaggingWrite write : writes) {
            // Read as the handler reads them (TaggingApiMembers); a member it would answer as missing names nothing.
            Map<String, String> tags = TaggingApiMembers.tagsOrNull(member(body, write.tags()));
            List<String> tagKeys = TaggingApiMembers.stringsOrNull(member(body, write.tagKeys()));
            List<String> arns = TaggingApiMembers.stringsOrNull(member(body, write.resources()));
            for (String arn : arns == null ? List.<String>of() : arns) {
                checks.addAll(taggingApiChecks(operation, arn, write.side(), tags == null ? Map.of() : tags,
                        tagKeys == null ? List.of() : tagKeys));
            }
        }
        return checks;
    }

    /** The checks {@code operation} needs on {@code side} of the one resource {@code arn}. */
    private static List<Check> taggingApiChecks(String operation, String arn, TaggingApiActions.Side side,
                                                Map<String, String> tags, List<String> tagKeys) {
        TaggingApiActions.Needed needed = TaggingApiActions.needed(arn, side);
        if (needed.refusal() == TaggingApiActions.Refusal.NOT_TAGGABLE) {
            return List.of(Check.unresolved(operation, arn, "the Resource Groups Tagging API does not tag the "
                    + "resource type of " + arn));
        }
        if (needed.refusal() != null) {
            return List.of(Check.unresolved(operation, arn, "the generated IAM tables give no " + side.key()
                    + "ging action for " + arn));
        }
        List<Check> checks = new ArrayList<>();
        String group = side.key() + " " + arn;
        for (String candidate : needed.candidates()) {
            checks.add(new Check(candidate, needed.checkedOn(),
                    Map.copyOf(needed.conditions(candidate, tags, tagKeys)), null, group, null));
        }
        for (String also : needed.also()) {
            checks.add(new Check(also, needed.alsoOn(), Map.copyOf(needed.conditions(also, tags, tagKeys))));
        }
        return checks;
    }

    /** The member of the request's body the table names, null where the table names none or the request has no body. */
    private static JsonNode member(JsonNode body, String name) {
        return name == null || body == null ? null : body.get(name);
    }

    /**
     * The checks of what an S3 request sets where no member a companion of the generated table names reads it, as the
     * filter makes them from the same request's headers ({@link S3ObjectActions#settingActionsNamingNoMember}), read
     * here from the members botocore gives those headers ({@link S3ObjectActions#headersOfMembers}): each action the
     * user guide's table marks conditionally required for the operation, for any of its setting headers the request
     * gives a value, an ACL set by a grant ({@code GrantFullControl} and the rest) or an Object Lock retention period,
     * legal hold or event hold ({@code ObjectLockRetainUntilDate}, {@code ObjectLockLegalHoldStatus}, ...). Each is
     * checked on what the operation is checked on, with {@code contexts}, the keys the request gives the operation's own
     * action, and those {@link #requestKeysOf} gives it, unless {@code made} has that check already.
     */
    private static List<Check> settingChecks(String operation, SentRequest request,
                                             List<Map<String, List<String>>> contexts, List<String> resources,
                                             List<Check> made) {
        List<Check> checks = new ArrayList<>();
        if (!operation.startsWith("s3:")) {
            return checks;
        }
        for (String settingAction : S3ObjectActions.settingActionsNamingNoMember(operation,
                S3ObjectActions.headersOfMembers(request::value))) {
            for (String resource : resources) {
                for (Map<String, List<String>> context : contexts) {
                    Check check = new Check(settingAction, resource, Map.copyOf(context));
                    if (!made.contains(check)) {
                        checks.add(check);
                    }
                }
            }
        }
        return checks;
    }

    /**
     * The checks of what a request needs beside its own action when it sets a precondition in a header, as the filter
     * makes them ({@link IamAuthorizedActions#headerPreconditionActions}), each header read from the member botocore
     * gives it ({@link IamAuthorizedActions.Precondition#member}): a PutObject's {@code IfMatch} needs
     * {@code s3:GetObject} on the object, an {@code If-None-Match} or an {@code IfMatch} of {@code *} nothing more. The
     * read is checked as S3 authorizes it, without the object's tags, so with no context of its own
     * ({@link #requestKeysOf} gives it the request's keys). A precondition an operation reads only from a request
     * naming a query parameter or a header ({@link IamAuthorizedActions.Precondition#appliesTo}) is asked for wherever
     * its member is set. An entry's precondition, a DeleteObjects' {@code ETag}, is none the request sets as a whole.
     */
    private static List<Check> preconditionChecks(String operation, SentRequest request, List<String> resources,
                                                  List<Check> made) {
        List<Check> checks = new ArrayList<>();
        for (IamAuthorizedActions.Precondition precondition : IamAuthorizedActions.preconditions(operation)) {
            if (precondition.header() == null || precondition.member() == null
                    || !precondition.setBy(request.value(precondition.member()))) {
                continue;
            }
            for (String resource : resources) {
                Check check = new Check(precondition.action(), resource, Map.of());
                if (!made.contains(check) && !checks.contains(check)) {
                    checks.add(check);
                }
            }
        }
        return checks;
    }

    private static Map<String, List<String>> partConditions(String operation, String action, JsonNode part,
                                                            JsonNode request, String region) {
        return isDynamoDbPart(operation, part)
                ? DynamoDbConditionKeys.partConditionKeys(action, operation.substring(operation.indexOf(':') + 1),
                        part, request, ignored -> null, region) : Map.of();
    }

    private static boolean isDynamoDbPart(String operation, JsonNode part) {
        return part != null && operation.startsWith("dynamodb:");
    }

    /**
     * The checks of each action the generated table gives the operation beside its own ({@link
     * IamAuthorizedActions.Companion}), as the filter makes them for the same request: one
     * the table gives every request of the operation ({@code cloudwatch:ListMetrics} beside a QueryMetrics), and one a
     * member calls for where the request names it, or gives it one of the companion's values at a path into it:
     * a CreateSecret naming {@code AddReplicaRegions} needs {@code secretsmanager:ReplicateSecretToRegions}. Each is
     * checked on what the operation is checked on, those of its own types among them, or that the operation creates,
     * where it takes types of its own, and what the request names at its paths where it reads them, or where a key
     * reads its resource ({@link IamAuthorizedActions.Companion#keyResource}), none being none to check; with
     * {@code contexts}, the keys the request's tags give the operation's own action. One the table checks
     * on {@code *} is so checked, with the keys the request gives it, and one checked in the Region a value names
     * ({@link IamAuthorizedActions.Companion#regions}) on the operation's resource of its types in that Region, with
     * them too: a CreateEmailIdentity replicating a parent identity's signing key needs
     * {@code ses:ReplicateEmailIdentityDkimSigningKey} on the parent. One needed for some of the resources the
     * operation acts on ({@link IamAuthorizedActions.Companion#actingOn}) is checked where it is checked on one of
     * them. A member a direct request sends in a header calls for it at the values the header would ({@link #setIn}).
     * One a resource's record calls for ({@link IamAuthorizedActions.Companion#held}) is read from what {@code stored}
     * keeps, as the filter reads it: a DeleteDBCluster setting {@code DeleteDBInstances} needs
     * {@code rds:DeleteDBInstance} on each instance its cluster holds, and an UpdateTimeToLive its own action in the
     * Region of each replica its table has. A member sent in a query parameter or a label of
     * a URI is none the request sets, and a value only a copy's source or the caller carries is none either, nor is
     * what a companion's own service asks another for on what a record holds
     * ({@link IamAuthorizedActions.Companion#forwarded}), which only the filter reads. A companion
     * that another action may stand in for ({@link IamAuthorizedActions.Companion#or}) gives a check of each, any one
     * of which will do.
     */
    private static List<Check> companionChecks(String operation, String action, SentRequest request,
                                               List<Map<String, List<String>>> contexts, List<String> resources,
                                               String partition, String region, String accountId,
                                               StoredResourceArns stored) {
        List<Check> checks = new ArrayList<>();
        for (IamAuthorizedActions.Companion companion : IamAuthorizedActions.companions(operation)) {
            if (companion.keyResource() != null) {
                for (String resource : IamConditionContextResolver.placedResourceArns(operation,
                        companion.keyResource(), request::values, partition, region, accountId)) {
                    contexts.forEach(context -> checks.add(new Check(companion.action(), resource,
                            Map.copyOf(context))));
                }
                continue;
            }
            if (companion.held() != null) {
                if (!companion.leftOut(request::values)) {
                    continue;
                }
                Function<String, StoredResourceArns> services =
                        namespace -> stored != null && namespace.equals(stored.namespace()) ? stored : null;
                if (companion.namesRegion()) {
                    IamEnforcementFilter.heldIn(companion, action, resources, services, partition)
                            .forEach((where, there) -> there.forEach(resource -> contexts.forEach(context ->
                                    checks.add(new Check(companion.action(), resource,
                                            Map.copyOf(IamConditionContextResolver.invokedIn(context, where)))))));
                } else if (companion.replacesHeld()) {
                    for (String resource : IamEnforcementFilter.leftOut(companion, resources, services,
                            request.body())) {
                        contexts.forEach(context -> checks.add(new Check(companion.action(), resource,
                                Map.copyOf(context))));
                    }
                } else if (companion.callsForHeld(request::values)) {
                    List<String> held = IamEnforcementFilter.heldBy(companion, resources, services);
                    if (companion.anyResource() && !held.isEmpty()) {
                        checks.add(new Check(companion.action(), "*", Map.of()));
                        continue;
                    }
                    for (String resource : held) {
                        contexts.forEach(context -> checks.add(new Check(companion.action(), resource,
                                Map.copyOf(context))));
                    }
                }
                continue;
            }
            if (companion.member() == null && !companion.always() || companion.source() || companion.copied()
                    || !companion.actsOn(resources) || !setIn(operation, companion, request)
                    || S3ObjectActions.isDefaultAcl(companion, sentHeaders(request),
                            () -> S3ObjectActions.fixedAcl(stored, resources))) {
                continue;
            }
            Map<String, List<String>> keys = new LinkedHashMap<>();
            companion.keys().forEach((key, given) -> {
                List<String> values = given.valuesFor(request::values, region);
                if (!values.isEmpty()) {
                    keys.put(key, values);
                }
            });
            String anyOf = companion.or().isEmpty() ? null : String.join(" or ", companion.actions());
            if (companion.anyResource()) {
                companion.actions().forEach(needed ->
                        checks.add(new Check(needed, "*", Map.copyOf(keys), null, anyOf, null)));
                continue;
            }
            if (companion.checkedInRegions()) {
                List<String> own = RequestResources.ofTypes(operation, companion.types(), resources, request,
                        partition, region, accountId);
                for (String where : companion.regionsNamed(request.values(companion.regionMember()))) {
                    for (String resource : RequestResources.inRegion(own, where, partition)) {
                        contexts.forEach(context -> {
                            Map<String, List<String>> keyed = new HashMap<>(context);
                            keyed.putAll(keys);
                            checks.add(new Check(companion.action(), resource, Map.copyOf(companion.namesRegion()
                                    ? IamConditionContextResolver.invokedIn(keyed, where) : keyed)));
                        });
                    }
                }
                continue;
            }
            List<String> on = !companion.on().isEmpty()
                    ? RequestResources.namedIn(companion, request, partition, region, accountId)
                    : companion.types().isEmpty() ? resources
                    : RequestResources.ofTypes(operation, companion.types(), resources, request, partition,
                            region, accountId);
            for (String needed : companion.actions()) {
                for (String resource : on) {
                    contexts.forEach(context -> checks.add(new Check(needed, resource, Map.copyOf(context), null,
                            anyOf, null)));
                }
            }
        }
        return checks;
    }

    /**
     * The checks of what the request reaches through a thing it names ({@link RequestResources#routed}: the foundation
     * models an inference profile routes to), as the filter makes them: as {@code action}, the operation's own, or the
     * action the route names, with each of {@code contexts}, the keys the route gives in place of theirs, in the
     * Region the route gives.
     */
    private static List<Check> routedChecks(String operation, String action, SentRequest request,
                                            List<Map<String, List<String>>> contexts, String region,
                                            StoredResourceArns stored) {
        List<Check> checks = new ArrayList<>();
        for (RequestResources.Routed routed : RequestResources.routed(operation, request, region, stored)) {
            String where = IamConditionContextResolver.regionCalled(routed.keys());
            for (Map<String, List<String>> context : contexts) {
                Map<String, List<String>> keyed = new LinkedHashMap<>(context);
                keyed.putAll(routed.keys());
                checks.add(new Check(routed.action() == null ? action : routed.action(), routed.resource(),
                        Map.copyOf(where == null ? keyed : IamConditionContextResolver.invokedIn(keyed, where))));
            }
        }
        return checks;
    }

    /**
     * The headers a direct request would send for {@code request}'s members that {@link S3ObjectActions} reads: its
     * canned ACL, as {@code x-amz-acl}, and the grant and Object Lock headers ({@link S3ObjectActions#headersOfMembers}).
     * An explicit {@code private} ACL beside no grant sets no ACL, so it calls for no ACL action, as the filter reads it
     * ({@link S3ObjectActions#isDefaultAcl}).
     */
    private static Function<String, String> sentHeaders(SentRequest request) {
        Function<String, String> others = S3ObjectActions.headersOfMembers(request::value);
        return header -> "x-amz-acl".equals(header) ? request.value("ACL") : others.apply(header);
    }

    /**
     * Whether {@code request} sets what {@code companion} is needed for, as the filter reads a request. A member the
     * same request made directly sends in a header is read from the request as the filter reads that header
     * ({@link IamAuthorizedActions.Companion#setIn}): at one of the companion's values where it names any, and at its
     * default where the request leaves it out, so a CreateBucket whose {@code ACL} is {@code private} needs no
     * {@code s3:PutBucketAcl}.
     */
    private static boolean setIn(String operation, IamAuthorizedActions.Companion companion, SentRequest request) {
        if (companion.always()) {
            return true;
        }
        if (companion.header() != null) {
            String value = request.value(companion.member());
            return companion.setIn(header -> value);
        }
        if (!companion.memberTypes().isEmpty()) {
            return !RequestResources.arnsOfTypes(operation, companion.memberTypes(),
                    request.values(companion.member())).isEmpty();
        }
        return companion.readsPath() ? companion.givenIn(request.values(companion.member()))
                : !companion.values().isEmpty() ? companion.setTo(request.values(companion.member()))
                : request.names(companion.member());
    }

    /**
     * The action whose keys the request's members carry {@code check}, one of those {@link #of} gives a request for
     * {@code operation}, is given, as the filter gives them: the operation's own action its own, as each action the
     * operation needs beside it on what it acts on is, each the S3 user guide marks conditionally required for the
     * operation among them ({@link IamAuthorizedActions#conditionallyRequired}: a PutObject's
     * {@code s3:PutObjectRetention} for what {@link #settingChecks} reads, with its {@code s3:object-lock-mode}), the
     * read a precondition needs ({@link #preconditionChecks}), each action a request checked by parts takes as a whole
     * its own, and one checked on {@code *} beside the operation its own. Empty for a part's check, a passed role's and
     * a tagging action's, which have the keys their check gives them.
     */
    public static Optional<String> requestKeysOf(String operation, Check check) {
        if (check.part() != null) {
            return Optional.empty();
        }
        String action = IamAuthorizedActions.actionOf(operation);
        if (check.action().equals(action) || RequestResources.checkedByParts(operation) && RequestResourceMembers
                .table().checkedAs().getOrDefault(operation, Map.of()).containsKey(check.action())) {
            return Optional.of(check.action());
        }
        if (IamAuthorizedActions.preconditions(operation).stream()
                .anyMatch(precondition -> precondition.action().equals(check.action()))) {
            return Optional.of(action);
        }
        Optional<String> companion = IamAuthorizedActions.companions(operation).stream()
                .filter(each -> each.actions().contains(check.action()))
                .findFirst()
                .map(each -> each.anyResource() ? check.action() : action);
        if (companion.isPresent()) {
            return companion;
        }
        // The filter checks an action the user guide marks conditionally required for what the request sets with the
        // operation's own keys; the tagging action its tags need is checked with the tags alone (TagOnCreate).
        return IamAuthorizedActions.conditionallyRequired(operation).contains(check.action())
                && !IamConditionContextResolver.taggingActions(operation).contains(check.action())
                ? Optional.of(action) : Optional.empty();
    }

    /**
     * The resources that {@code action}, which a request for {@code operation} needs for what it makes (to tag it, or
     * to set a part of it), is checked on: those the request makes, where the action takes a resource of their type.
     * For a request known in part, which may not name what it makes, that is any resource of the one type it can be,
     * or {@code *} for one of several. None where AWS checks the tags on what the operation itself is checked on
     * ({@link TagOnCreate.Tagging#onOperation}), and none where the table reads nothing the request makes. The ARN
     * AWS checks the tags on while what the request makes has no ID, where it has one for that
     * ({@link TagOnCreateMembers.Entry#taggedOn}).
     */
    public static List<String> made(String operation, String action, SentRequest request, String partition,
                                    String region, String accountId) {
        TagOnCreateMembers.Entry tagged = TagOnCreateMembers.table().entries().get(operation);
        if (tagged != null && tagged.onOperation() && tagged.tagging().contains(action)) {
            return List.of();
        }
        if (tagged != null && tagged.taggedOn() != null && tagged.tagging().contains(action)) {
            return List.of(tagged.taggedOn().in(partition, region, accountId));
        }
        List<String> formats = RequestResources.arnFormatsOf(action);
        List<String> created = RequestResources.created(operation, action, request, partition, region, accountId)
                .stream().filter(arn -> formats.stream().anyMatch(format -> RequestResources.describes(format, arn)))
                .toList();
        List<String> kinds = created.isEmpty() ? RequestResources.arnFormatsMade(operation, action) : List.of();
        return kinds.isEmpty() ? created : List.of(kinds.size() > 1 ? "*"
                : RequestResources.openArn(kinds.getFirst(), partition, region, accountId));
    }

    /**
     * The tags a request gives each resource its own action is checked on, as the filter checks the same request made
     * directly with them ({@link TagOnCreate#ownChecks}): an instance's on the instance and a volume's on the volume,
     * and none on what the request makes without any.
     */
    private static Map<String, List<Map<String, List<String>>>> ownTags(
            TagOnCreate.Tagging tagging, String operation, JsonNode body, Map<String, String> form, String partition,
            String region, String accountId, List<String> resources, StoredResourceArns stored) {
        List<String> created = form == null
                ? RequestResources.created(operation, null, SentRequest.json(body), partition, region, accountId, stored)
                : RequestResources.createdOfForm(operation, null, form, partition, region, accountId, stored);
        List<Set<String>> entries = tagging.madeTagKeys().isEmpty() || form != null ? List.of()
                : RequestResources.ofEntries(operation, SentRequest.json(body), partition, region, accountId, null);
        return byResource(TagOnCreate.ownChecks(tagging, operation, partition, region, accountId, resources, created,
                entries, held(stored)));
    }

    /**
     * Whether a {@code request} for {@code operation} makes {@code resource}, one of the {@code resources} its own
     * action is checked on, or its action {@code tagging} where that is not null, with its tags as those of the
     * resource ({@code aws:ResourceTag/<key>}), or empty where that may be there already ({@link TagOnCreate#makes}).
     * {@code stored} gives the default resources of the service a request may leave out, and {@code held} says whether
     * a resource is there.
     */
    public static Optional<Boolean> makes(String operation, String tagging, String resource, List<String> resources,
                                          SentRequest request, String partition, String region, String accountId,
                                          StoredResourceArns stored, Function<String, Optional<Boolean>> held) {
        List<String> created = tagging == null
                ? RequestResources.created(operation, null, request, partition, region, accountId, stored)
                : made(operation, tagging, request, partition, region, accountId);
        return TagOnCreate.makes(operation, tagging != null, resource, resources, created, held);
    }

    /**
     * The prefixes of the condition keys a request's tags are under as those of what {@code operation} makes
     * ({@link #makes}), {@code aws:ResourceTag/} and the service's own, for each of the ways its own action, or with
     * {@code tagging} its tagging action, is checked, every one of which must be allowed. The last has every prefix.
     */
    public static List<List<String>> madeTagKeys(String operation, boolean tagging) {
        return TagOnCreate.tagKeys(operation, tagging);
    }

    /**
     * The condition keys for the request's tags that {@code resource}, one of the {@code resources} the own action of
     * {@code operation} is checked on, doesn't take, {@code aws:RequestTag/} as a prefix: the VPC a subnet is made in
     * takes none. One set for each of the ways the resource is checked, every one of which must be allowed.
     */
    public static List<Set<String>> tagKeysNotTaken(String operation, String resource, List<String> resources) {
        return TagOnCreate.tagKeysNotTaken(operation, resource, resources);
    }

    /** Whether {@code stored} holds a resource already, unknown for a namespace without one. */
    private static Function<String, Optional<Boolean>> held(StoredResourceArns stored) {
        return resource -> stored == null ? Optional.empty() : stored.holds(resource);
    }

    private static Map<String, List<Map<String, List<String>>>> byResource(List<TagOnCreate.OwnCheck> checks) {
        Map<String, List<Map<String, List<String>>>> tags = new LinkedHashMap<>();
        for (TagOnCreate.OwnCheck check : checks) {
            check.resources().forEach(resource -> tags.computeIfAbsent(resource, each -> new ArrayList<>())
                    .addAll(check.requestTags().isEmpty() ? List.of(Map.of()) : check.requestTags()));
        }
        return tags;
    }

    /**
     * The checks of a launch a request makes from a thing it names ({@link RequestResources#launches}), as its own
     * action: on each resource it takes from the thing and each it uses beside those, with the keys the thing gives it
     * ({@link RequestResources#inheritedKeys}) and the tags the launch gives it, once for each set of them
     * ({@link TagOnCreate#ofLaunch}), as a request of that action is checked with its own.
     */
    public static List<Check> ofLaunch(RequestResources.Launch launch, String partition, String region,
                                       String accountId) {
        List<String> resources = new ArrayList<>(launch.inheritance().taken());
        resources.addAll(launch.used());
        Map<String, List<Map<String, List<String>>>> tags = TagOnCreate.ofLaunch(launch)
                .filter(TagOnCreate.Tagging::requestTags).map(tagging -> byResource(TagOnCreate.ownChecks(tagging,
                        launch.action(), partition, region, accountId, resources, List.of(), List.of(), held(null))))
                .orElse(Map.of());
        List<Check> checks = new ArrayList<>();
        for (String resource : resources) {
            for (Map<String, List<String>> given : tags.getOrDefault(resource, List.of(Map.of()))) {
                Map<String, List<String>> context = new LinkedHashMap<>(
                        RequestResources.inheritedKeys(launch.action(), resource, launch.inheritance()));
                context.putAll(given);
                checks.add(new Check(launch.action(), resource, Map.copyOf(context)));
            }
        }
        return checks;
    }

    /**
     * The checks of the tagging action such a launch needs beside the request making it, for what the thing it
     * launches from tags ({@link TagOnCreate#taggedByLaunch}): a fleet's launch template's, each type's on the
     * resources of that type, as the tags of a request of the launch's action are.
     */
    public static List<Check> ofLaunchTags(RequestResources.Launch launch, String partition, String region,
                                           String accountId) {
        List<Check> checks = new ArrayList<>();
        TagOnCreate.taggedByLaunch(launch).ifPresent(tagging -> tagging.actions().forEach(tagAction ->
                checks.addAll(tagChecks(launch.action(), null, Map.of(), tagging, tagAction, tagging.checked(),
                        List.of("*"), partition, region, accountId, null))));
        return checks;
    }

    /** {@code tagAction} for each of {@code sets}, on the resources each goes to. */
    private static List<Check> tagChecks(String operation, JsonNode body, Map<String, String> form,
                                         TagOnCreate.Tagging tagging,
                                         String tagAction, List<TagOnCreate.TagSet> sets, List<String> resources,
                                         String partition, String region, String accountId,
                                         StoredResourceArns stored) {
        // As the filter places it: one the tags need as the tagging operation needs it, where that operation would.
        String through = tagging.through().get(tagAction);
        String placed = through == null ? tagAction : null;
        List<String> created = form == null
                ? RequestResources.created(operation, placed, SentRequest.json(body), partition, region, accountId, stored)
                : RequestResources.createdOfForm(operation, placed, form, partition, region, accountId, stored);
        List<Check> checks = new ArrayList<>();
        List<Set<String>> entries = tagging.madeTagKeys().isEmpty() || form != null ? List.of()
                : RequestResources.ofEntries(operation, SentRequest.json(body), partition, region, accountId, null);
        for (TagOnCreate.TagCheck check : TagOnCreate.checks(tagging, operation, tagAction, sets, created, resources,
                entries, partition, region, accountId, held(stored))) {
            (through == null ? check.resources() : RequestResources.taggedThrough(through, check.resources(),
                    partition, region, accountId)).forEach(resource -> checks.add(new Check(tagAction, resource,
                    Map.copyOf(check.context()))));
        }
        return checks;
    }

    /**
     * {@code iam:PassRole} on each role a request for {@code operation} passes (the table is keyed by operation,
     * as the Service Reference lists it, not by the action it is authorized as), with {@code iam:PassedToService} where AWS names the service ({@link PassedRoles}), the
     * roles found by {@code roles} in the partition, Region and account given.
     */
    private static List<Check> passedRoles(String operation, JsonNode body, String partition, String region,
                                           String accountId, PassedRoleLookups roles) {
        return passedRoleChecks(PassedRoles.ofBody(operation, body, roles.in(partition, accountId, region)));
    }

    private static List<Check> passedRolesOfForm(String operation, Map<String, String> form, String partition,
                                                 String region, String accountId, PassedRoleLookups roles) {
        return passedRoleChecks(PassedRoles.ofForm(operation, form, roles.in(partition, accountId, region)));
    }

    /** {@code lambda:PassNetworkConnector} on each network connector a request passes, as the filter checks it. */
    private static List<Check> passedConnectors(String operation, JsonNode body, String region) {
        return PassedNetworkConnectors.ofBody(operation, body, region).stream()
                .map(connector -> new Check(PassedNetworkConnectors.action(), connector, Map.of())).toList();
    }

    private static List<Check> passedRoleChecks(List<PassedRoles.PassedRole> passedRoles) {
        List<Check> checks = new ArrayList<>();
        for (PassedRoles.PassedRole passed : passedRoles) {
            checks.add(new Check(PassedRoles.action(), passed.roleArn(), passed.passedToService() == null ? Map.of()
                    : Map.of(PassedRoles.passedToServiceKey(), List.of(passed.passedToService()))));
        }
        return checks;
    }
}
