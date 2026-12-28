package io.floci.aws.services.resourcegroups;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.CloudFormationService;
import io.floci.aws.services.cloudformation.model.Stack;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.CapacityReservation;
import io.floci.aws.services.resourcegroups.model.ResourceGroup;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService;
import io.floci.aws.services.resourcegroupstagging.ResourceGroupsTaggingService.TagFilter;
import io.floci.aws.services.resourcegroupstagging.model.ResourceTagMapping;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.inject.Provider;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.stream.Stream;

@ApplicationScoped
public class ResourceGroupsService implements Resettable {
    static final String RESOURCE_TYPE = "AWS::EC2::CapacityReservation";
    private static final String POOL_TYPE = "AWS::EC2::CapacityReservationPool";
    private static final String GENERIC_TYPE = "AWS::ResourceGroups::Generic";
    private static final String MEMBERSHIP_FAILURE = "ResourceGroupsValidationException";
    private static final int MAX_TAGS = 50;
    static final int MAX_PAGES = 256;
    static final long PAGE_IDLE_MILLIS = 15 * 60 * 1000L;

    private final AccountAwareStorageBackend<ResourceGroup> groups;
    private final Ec2Service ec2;
    private final Clock clock;
    private final BiFunction<String, List<TagFilter>, List<String>> taggedResources;
    private final BiFunction<String, String, Optional<Stack>> stacks;
    private final Map<String, Page> pages = new LinkedHashMap<>();

    /** What is left of a listing: {@code owner} is the ARN of the group listed, or the scope of a search. */
    private record Page(String owner, String generation, List<String> filter,
                        List<String> remaining, long lastRead) {}

    /** A resource of a group, and its type where that is known. */
    private record Member(String arn, String type) {

        Map<String, String> identifier() {
            return type == null ? Map.of("ResourceArn", arn) : Map.of("ResourceArn", arn, "ResourceType", type);
        }
    }

    /** What a query selects, and the error AWS answers beside it when the stack of the query has nothing to select. */
    private record Answer(List<Member> members, Map<String, String> error) {}

    private record Slice(List<Member> members, String nextToken) {}

    /** One page of ListGroups: the groups in name order and the token for the page after it, if any. */
    public record GroupPage(List<ResourceGroup> groups, String nextToken) {}

    @Inject
    public ResourceGroupsService(StorageFactory storageFactory, Ec2Service ec2, ResourceGroupsTaggingService tagging,
                                 Provider<CloudFormationService> cloudFormation) {
        this(storageFactory.create("resource-groups", "resource-groups.json",
                new TypeReference<Map<String, ResourceGroup>>() {}), ec2, Clock.systemUTC(),
                (region, filters) -> tagging.getResources(null, filters, null, null, Integer.MAX_VALUE, region)
                        .items().stream().map(ResourceTagMapping::getResourceArn).toList(),
                (region, stack) -> found(cloudFormation.get(), stack, region));
    }

    private static Optional<Stack> found(CloudFormationService cloudFormation, String stack, String region) {
        try {
            return cloudFormation.describeStacks(stack, region).stream().findFirst();
        } catch (AwsException missing) {
            return Optional.empty();
        }
    }

    ResourceGroupsService(AccountAwareStorageBackend<ResourceGroup> groups, Ec2Service ec2, Clock clock,
                          BiFunction<String, List<TagFilter>, List<String>> taggedResources,
                          BiFunction<String, String, Optional<Stack>> stacks) {
        this.groups = groups;
        this.ec2 = ec2;
        this.clock = clock;
        this.taggedResources = taggedResources;
        this.stacks = stacks;
    }

    public synchronized ResourceGroup create(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("CreateGroup", request);
        String name = text(request, "Name", true);
        validName(name);
        if (name.toLowerCase(Locale.ROOT).startsWith("aws")) {
            throw bad("Group names beginning with AWS are reserved.");
        }
        boolean queried = request.hasNonNull("ResourceQuery");
        if (queried && request.hasNonNull("Configuration")) {
            throw bad("A resource group can contain either a Configuration or a ResourceQuery, but not both.");
        }
        Map<String, String> resourceQuery = queried ? ResourceGroupsQuery.stored(request.get("ResourceQuery")) : null;
        List<Map<String, Object>> configuration = queried ? List.of() : configuration(request.get("Configuration"));
        refuseApplicationMembers(request);
        String description = text(request, "Description", false);
        Map<String, String> tags = tags(request.get("Tags"));
        String key = key(region, name);
        if (groups.getForAccount(account, key).isPresent()) {
            throw bad("A resource group with this name already exists.");
        }
        ResourceGroup group = new ResourceGroup(name,
                AwsArnUtils.Arn.of("resource-groups", region, account, ResourceGroupsResourceType.GROUP.prefix() + name).toString(),
                description, tags, configuration, List.of(), UUID.randomUUID().toString(), resourceQuery);
        groups.putForAccount(account, key, group);
        return group;
    }

    public synchronized ResourceGroup query(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("GetGroupQuery", request);
        return requireQueried(selected("GetGroupQuery", region, account, request));
    }

    private static ResourceGroup requireQueried(ResourceGroup group) {
        if (group.resourceQuery() == null) {
            throw bad("The group is not defined by a resource query.");
        }
        return group;
    }

    /** Replaces the description; a request without one changes nothing. */
    public synchronized ResourceGroup update(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("UpdateGroup", request);
        ResourceGroup group = selected("UpdateGroup", region, account, request);
        refuseApplicationMembers(request);
        String description = text(request, "Description", false);
        return description == null ? group : store(region, account, group.withDescription(description));
    }

    public synchronized ResourceGroup updateQuery(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("UpdateGroupQuery", request);
        ResourceGroup group = requireQueried(selected("UpdateGroupQuery", region, account, request));
        Map<String, String> query = ResourceGroupsQuery.stored(request.get("ResourceQuery"));
        forgetPages(group);
        return store(region, account, group.withResourceQuery(query, UUID.randomUUID().toString()));
    }

    public synchronized ResourceGroup configured(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("GetGroupConfiguration", request);
        return requireConfigured(selected("GetGroupConfiguration", region, account, request));
    }

    public synchronized void putConfiguration(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("PutGroupConfiguration", request);
        ResourceGroup group = requireConfigured(selected("PutGroupConfiguration", region, account, request));
        store(region, account, group.withConfiguration(configuration(request.get("Configuration"))));
    }

    private static ResourceGroup requireConfigured(ResourceGroup group) {
        if (group.resourceQuery() != null) {
            throw bad("The group is defined by a resource query and has no service configuration.");
        }
        return group;
    }

    /** The tags of the group {@code request} names by its ARN. */
    public synchronized Map<String, String> groupTags(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("GetTags", request);
        return tagged(region, account, request).tags();
    }

    /** Adds the request's tags, replacing the value of a key the group already has, and returns the added ones. */
    public synchronized Map<String, String> tag(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("Tag", request);
        ResourceGroup group = tagged(region, account, request);
        Map<String, String> added = tags(request.get("Tags"));
        Map<String, String> merged = new LinkedHashMap<>(group.tags());
        merged.putAll(added);
        if (SystemTags.counted(merged) > MAX_TAGS) {
            throw bad("A resource group can have at most " + MAX_TAGS + " tags.");
        }
        store(region, account, group.withTags(merged));
        return added;
    }

    /** Removes the tags with the request's keys and returns those keys. */
    public synchronized List<String> untag(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("Untag", request);
        ResourceGroup group = tagged(region, account, request);
        List<String> keys = ResourceGroupsQuery.strings(request.get("Keys"), "Keys");
        Map<String, String> remaining = new LinkedHashMap<>(group.tags());
        keys.forEach(remaining::remove);
        store(region, account, group.withTags(remaining));
        return keys;
    }

    private ResourceGroup tagged(String region, String account, JsonNode request) {
        return selected(region, account, JsonNodeFactory.instance.objectNode().set("Group", request.get("Arn")));
    }

    /**
     * Turns group lifecycle events off, which they always are here. AWS closed the feature to accounts that had not
     * used it, so turning it on is refused.
     */
    public void updateAccountSettings(JsonNode request) {
        ResourceGroupsRequestShapes.check("UpdateAccountSettings", request);
        if ("ACTIVE".equals(text(request, "GroupLifecycleEventsDesiredStatus", false))) {
            throw bad("Group lifecycle events are no longer open to new customers.");
        }
    }

    /** The metadata of an application group, which a group made by a request here is not. */
    private static void refuseApplicationMembers(JsonNode request) {
        if (request.hasNonNull("Criticality") || request.hasNonNull("Owner") || request.hasNonNull("DisplayName")) {
            throw bad("Unsupported parameter for this operation");
        }
    }

    /** The group {@code name}, empty when there is none. */
    public Optional<ResourceGroup> find(String region, String account, String name) {
        return groups.getForAccount(account, key(region, name));
    }

    /** Gives a group back what it was, all but its tags: the state {@code held}, read before it was changed. */
    public synchronized void restore(String region, String account, ResourceGroup held) {
        find(region, account, held.name()).ifPresent(group -> {
            forgetPages(group);
            store(region, account, held.withTags(group.tags()));
        });
    }

    private ResourceGroup store(String region, String account, ResourceGroup group) {
        groups.putForAccount(account, key(region, group.name()), group);
        return group;
    }

    public synchronized ResourceGroup get(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("GetGroup", request);
        return selected("GetGroup", region, account, request);
    }
    /**
     * The groups of {@code account} in {@code region} that pass every filter, in name order. {@code maxResults} and
     * {@code nextToken} are the query-string members of ListGroups; the token names the last group of the page
     * before, so it stays valid while groups come and go.
     */
    public synchronized GroupPage groups(String region, String account, JsonNode request,
                                         String maxResults, String nextToken) {
        ResourceGroupsRequestShapes.check("ListGroups", request);
        int maximum = 50;
        if (maxResults != null) {
            if (!maxResults.matches("[0-9]{1,2}") || Integer.parseInt(maxResults) < 1
                    || Integer.parseInt(maxResults) > 50) {
                throw bad("MaxResults must be between 1 and 50.");
            }
            maximum = Integer.parseInt(maxResults);
        }
        JsonNode filters = request.get("Filters");
        // A token carries the account, the Region and the filters it was issued for, so a page asked for from
        // another account or Region, or with other filters, is refused rather than answered from the middle of a
        // different listing.
        String scope = Integer.toHexString((account + "/" + region + "/"
                + (filters == null || filters.isNull() || filters.isEmpty() ? "" : filters.toString())).hashCode());
        String after = nextToken == null || nextToken.isEmpty() ? null : groupAfter(nextToken, scope);
        String prefix = region + "::";
        List<ResourceGroup> matching = groups.scanForAccount(account, key -> key.startsWith(prefix)).stream()
                .filter(group -> after == null || group.name().compareTo(after) > 0)
                .filter(group -> matches(group, filters))
                .sorted(Comparator.comparing(ResourceGroup::name))
                .toList();
        if (matching.size() <= maximum) {
            return new GroupPage(matching, null);
        }
        List<ResourceGroup> page = matching.subList(0, maximum);
        return new GroupPage(page, Base64.getEncoder().encodeToString(
                (scope + "/" + page.getLast().name()).getBytes(StandardCharsets.UTF_8)));
    }

    private static String groupAfter(String token, String scope) {
        requireBase64Token(token);
        String position;
        try {
            position = new String(Base64.getDecoder().decode(token), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException error) {
            throw bad("NextToken must be a base64 token.");
        }
        String prefix = scope + "/";
        if (!position.startsWith(prefix) || !isGroupName(position.substring(prefix.length()))) {
            throw bad("NextToken does not match this listing and its filters.");
        }
        return position.substring(prefix.length());
    }

    private static void requireBase64Token(String token) {
        if (token.length() > 8192 || !token.matches("[a-zA-Z0-9+/]*={0,2}")) {
            throw bad("NextToken must be a base64 token.");
        }
    }

    private static boolean matches(ResourceGroup group, JsonNode filters) {
        if (filters == null || filters.isNull()) {
            return true;
        }
        for (JsonNode filter : filters) {
            List<String> values = ResourceGroupsQuery.strings(filter.get("Values"), "Values");
            boolean matched = switch (text(filter, "Name", true)) {
                case "resource-type" -> group.resourceQuery() != null
                        && ResourceGroupsQuery.of(group.resourceQuery()).resourceTypes().stream()
                        .anyMatch(values::contains);
                case "configuration-type" -> group.configuration().stream()
                        .anyMatch(item -> values.contains(String.valueOf(item.get("Type"))));
                // No stored group carries an owner, a display name or a criticality: CreateGroup refuses them.
                default -> false;
            };
            if (!matched) {
                return false;
            }
        }
        return true;
    }

    public List<String> capacityReservationMembers(String region, String account, String groupArn) {
        // EC2 holds its capacity lock; GroupResources calls EC2 while holding this service's monitor.
        // Read the immutable storage snapshot without acquiring that monitor in the reverse order.
        if (!AwsArnUtils.looksLikeArn(groupArn)) {
            throw bad("A capacity reservation group ARN is required.");
        }
        return selected(region, account, JsonNodeFactory.instance.objectNode().put("Group", groupArn)).members();
    }

    public synchronized ResourceGroup delete(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("DeleteGroup", request);
        ResourceGroup group = selected("DeleteGroup", region, account, request);
        groups.deleteForAccount(account, key(region, group.name()));
        forgetPages(group);
        return group;
    }

    private void forgetPages(ResourceGroup group) {
        pages.values().removeIf(page -> page.generation().equals(group.generation()));
    }

    private static void requireMembership(ResourceGroup group) {
        if (group.resourceQuery() != null) {
            throw bad("Resources cannot be added to or removed from a group that is defined by a resource query.");
        }
    }

    /** The distinct ARNs of a request that adds or removes members, in its order. */
    private static Set<String> resourceArns(JsonNode request) {
        JsonNode resources = request.get("ResourceArns");
        if (resources == null || !resources.isArray() || resources.isEmpty() || resources.size() > 10) {
            throw bad("ResourceArns must contain one to ten resource ARNs.");
        }
        Set<String> requested = new LinkedHashSet<>();
        for (JsonNode resource : resources) {
            if (!resource.isString() || JsonNodes.asText(resource).length() > 2048
                    || !AwsArnUtils.isArn(JsonNodes.asText(resource))) {
                throw bad("ResourceArns must contain valid resource ARNs.");
            }
            requested.add(JsonNodes.asText(resource));
        }
        return requested;
    }

    public synchronized Map<String, Object> add(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("GroupResources", request);
        ResourceGroup group = selected("GroupResources", region, account, request);
        requireMembership(group);
        Set<String> requested = resourceArns(request);
        List<String> succeeded = new ArrayList<>();
        List<Map<String, String>> failed = new ArrayList<>();
        for (String resource : requested) {
            String failure = reservationFailure(region, account, resource);
            if (failure == null) {
                succeeded.add(resource);
            } else {
                failed.add(Map.of("ResourceArn", resource, "ErrorCode", failure,
                        "ErrorMessage", "The reservation identity or state does not allow membership."));
            }
        }
        // Validate every lookup before changing the stored group, including unexpected backend failures.
        Set<String> members = new LinkedHashSet<>(group.members());
        members.addAll(succeeded);
        store(region, account, group.withMembers(new ArrayList<>(members)));
        return Map.of("Succeeded", succeeded, "Failed", failed, "Pending", List.of());
    }

    /** Removes members from a group GroupResources fills; a resource that is not a member is reported as failed. */
    public synchronized Map<String, Object> remove(String region, String account, JsonNode request) {
        ResourceGroupsRequestShapes.check("UngroupResources", request);
        ResourceGroup group = selected("UngroupResources", region, account, request);
        requireMembership(group);
        Set<String> members = new LinkedHashSet<>(group.members());
        List<String> succeeded = new ArrayList<>();
        List<Map<String, String>> failed = new ArrayList<>();
        for (String resource : resourceArns(request)) {
            if (members.remove(resource)) {
                succeeded.add(resource);
            } else {
                failed.add(Map.of("ResourceArn", resource, "ErrorCode", MEMBERSHIP_FAILURE,
                        "ErrorMessage", "The resource is not a member of the group."));
            }
        }
        store(region, account, group.withMembers(new ArrayList<>(members)));
        return Map.of("Succeeded", succeeded, "Failed", failed, "Pending", List.of());
    }

    private String reservationFailure(String region, String account, String resource) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(resource);
        if (!arn.partition().equals(AwsRegions.partitionFor(region)) || !arn.service().equals("ec2")
                || !arn.resource().startsWith(Ec2ResourceType.CAPACITY_RESERVATION.prefix())) {
            return "ResourceArnValidationException";
        }
        if (!arn.region().equals(region)) {
            return "ValidationException";
        }
        if (!arn.accountId().equals(account)
                || !arn.resource().matches(Ec2ResourceType.CAPACITY_RESERVATION.prefix() + "cr-[0-9a-f]{17}")) {
            return MEMBERSHIP_FAILURE;
        }
        List<CapacityReservation> found;
        try {
            found = ec2.describeCapacityReservations(region,
                    List.of(arn.resource().substring(Ec2ResourceType.CAPACITY_RESERVATION.prefix().length())), Map.of());
        } catch (AwsException error) {
            if ("InvalidCapacityReservationId.NotFound".equals(error.getErrorCode())) {
                return MEMBERSHIP_FAILURE;
            }
            throw error;
        }
        if (found.size() != 1 || !resource.equals(found.getFirst().getCapacityReservationArn())
                || !account.equals(found.getFirst().getOwnerId())) {
            throw new AwsException("InternalServerErrorException", "Reservation lookup returned an inconsistent identity.", 500);
        }
        return "active".equals(found.getFirst().getState()) ? null : MEMBERSHIP_FAILURE;
    }

    public Map<String, Object> list(String region, String account, JsonNode request) {
        return list(region, account, request, (action, resource) -> { });
    }

    /**
     * As above, giving {@code permitted} each action and resource the caller needs beside the request's own before a
     * query reads what it selects, and none for a capacity pool, whose membership is stored: a refusal it throws
     * leaves the tags or the stack unread.
     */
    public Map<String, Object> list(String region, String account, JsonNode request,
                                    BiConsumer<String, String> permitted) {
        ResourceGroupsRequestShapes.check("ListGroupResources", request);
        ResourceGroup group = selected("ListGroupResources", region, account, request);
        if (group.resourceQuery() == null) {
            List<Member> members = group.members().stream().map(arn -> new Member(arn, RESOURCE_TYPE)).toList();
            List<String> filter = filter(request.get("Filters"));
            synchronized (this) {
                return page(group, filter, members, request);
            }
        }
        ResourceGroupsQuery query = ResourceGroupsQuery.of(group.resourceQuery());
        List<String> filter = queryFilter(query, request.get("Filters"));
        // A query reads the resources of every service, so it is answered before this service's monitor is held.
        Answer answer = answer(query, filter, region, account, permitted);
        synchronized (this) {
            Map<String, Object> response = page(group, filter, answer.members(), request);
            if (!answer.error().isEmpty()) {
                response.put("QueryErrors", List.of(answer.error()));
            }
            return response;
        }
    }

    /**
     * The resources the query of the request matches, as a group defined by that query would list them;
     * {@code permitted} as in {@link #list}.
     */
    public Map<String, Object> search(String region, String account, JsonNode request,
                                      BiConsumer<String, String> permitted) {
        ResourceGroupsRequestShapes.check("SearchResources", request);
        Map<String, String> query = ResourceGroupsQuery.stored(request.get("ResourceQuery"));
        Answer answer = answer(ResourceGroupsQuery.of(query), List.of(), region, account, permitted);
        Slice slice;
        synchronized (this) {
            slice = slice("search/" + account + "/" + region, "", List.copyOf(query.values()), answer.members(),
                    request);
        }
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ResourceIdentifiers", identifiers(slice));
        response.put("QueryErrors", answer.error().isEmpty() ? List.of() : List.of(answer.error()));
        if (slice.nextToken() != null) {
            response.put("NextToken", slice.nextToken());
        }
        return response;
    }

    private Answer answer(ResourceGroupsQuery query, List<String> filter, String region, String account,
                          BiConsumer<String, String> permitted) {
        if (query.stack() == null) {
            permitted.accept("tag:GetResources", "*");
            return new Answer(taggedResources.apply(region, query.tagFilters()).stream().flatMap(arn -> {
                Set<String> types = ResourceGroupsTypes.of(arn);
                if (!query.selects(types) || !filter.isEmpty() && types.stream().noneMatch(filter::contains)) {
                    return Stream.empty();
                }
                return Stream.of(new Member(arn, types.size() == 1 ? types.iterator().next() : null));
            }).toList(), Map.of());
        }
        permitted.accept("cloudformation:DescribeStacks", query.stack());
        permitted.accept("cloudformation:ListStackResources", query.stack());
        Optional<Stack> stack = stacks.apply(region, query.stack());
        if (stack.isEmpty() || "DELETE_COMPLETE".equals(stack.get().getStatus())) {
            return new Answer(List.of(), Map.of("ErrorCode", stack.isEmpty() ? "CLOUDFORMATION_STACK_NOT_EXISTING"
                    : "CLOUDFORMATION_STACK_INACTIVE", "Message", "The stack " + query.stack() + (stack.isEmpty()
                    ? " does not exist." : " is deleted.")));
        }
        return new Answer(stack.get().resourcesSnapshot().values().stream()
                .filter(resource -> query.selects(Set.of(resource.getResourceType())))
                .filter(resource -> filter.isEmpty() || filter.contains(resource.getResourceType()))
                .flatMap(resource -> member(resource, region, account).stream()).toList(), Map.of());
    }

    /** A resource that is a stub, as its type is none Floci makes, has nothing an ARN could name. */
    private static Optional<Member> member(StackResource resource, String region, String account) {
        if (CfnResourceDispatcher.isStub(resource.getPhysicalId(), resource.getAttributes())) {
            return Optional.empty();
        }
        return ResourceGroupsTypes.arn(resource.getResourceType(), resource.getPhysicalId(),
                        resource.getAttributes().entrySet().stream()
                                .filter(attribute -> !attribute.getKey().startsWith("__Floci"))
                                .map(Map.Entry::getValue), region, account)
                .map(arn -> new Member(arn, resource.getResourceType()));
    }

    private Map<String, Object> page(ResourceGroup group, List<String> filter, List<Member> members,
                                     JsonNode request) {
        Slice slice = slice(group.arn(), group.generation(), filter, members, request);
        List<Map<String, String>> identifiers = identifiers(slice);
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("ResourceIdentifiers", identifiers);
        response.put("Resources", identifiers.stream().map(identifier -> Map.of("Identifier", identifier)).toList());
        if (slice.nextToken() != null) {
            response.put("NextToken", slice.nextToken());
        }
        return response;
    }

    private static List<Map<String, String>> identifiers(Slice slice) {
        return slice.members().stream().map(Member::identifier).toList();
    }

    /** The page of {@code members} the request asks for; the caller holds this service's monitor. */
    private Slice slice(String owner, String generation, List<String> filter, List<Member> members,
                        JsonNode request) {
        int maximum = 50;
        if (request.hasNonNull("MaxResults")) {
            JsonNode value = request.get("MaxResults");
            if (!value.isIntegralNumber() || !JsonNodes.canConvertToInt(value) || JsonNodes.intValue(value) < 1
                    || JsonNodes.intValue(value) > 50) {
                throw bad("MaxResults must be between 1 and 50.");
            }
            maximum = JsonNodes.intValue(value);
        }
        String token = text(request, "NextToken", false);
        if (token != null) {
            requireBase64Token(token);
        }
        long now = clock.millis();
        pages.values().removeIf(page -> now - page.lastRead() >= PAGE_IDLE_MILLIS);
        List<Member> selected;
        if (token == null) {
            selected = members;
        } else {
            Page page = pages.get(token);
            if (page == null || !page.owner().equals(owner)
                    || !page.generation().equals(generation) || !page.filter().equals(filter)) {
                throw bad("NextToken does not match this listing, or has expired.");
            }
            pages.remove(token);
            pages.put(token, new Page(page.owner(), page.generation(), page.filter(), page.remaining(), now));
            Map<String, Member> current = new HashMap<>();
            members.forEach(member -> current.put(member.arn(), member));
            selected = page.remaining().stream().map(current::get).filter(Objects::nonNull).toList();
        }
        if (selected.size() <= maximum) {
            return new Slice(selected, null);
        }
        if (pages.size() >= MAX_PAGES) {
            pages.remove(pages.keySet().iterator().next());
        }
        String next = Base64.getEncoder().encodeToString(
                UUID.randomUUID().toString().getBytes(StandardCharsets.US_ASCII));
        pages.put(next, new Page(owner, generation, filter,
                selected.subList(maximum, selected.size()).stream().map(Member::arn).toList(), now));
        return new Slice(selected.subList(0, maximum), next);
    }

    /**
     * The group a request of {@code operation} names: by Group, or by the deprecated GroupName where the operation's
     * model has that member. A request of another operation is not read for it, as a member its model lacks is
     * ignored, so the group a request is checked on is the one it reaches.
     */
    private ResourceGroup selected(String operation, String region, String account, JsonNode request) {
        return selected(region, account, request, ResourceGroupsRequestShapes.declares(operation, "GroupName"));
    }

    private ResourceGroup selected(String region, String account, JsonNode request) {
        return selected(region, account, request, false);
    }

    private ResourceGroup selected(String region, String account, JsonNode request, boolean byGroupName) {
        if (byGroupName && request.hasNonNull("Group") && request.hasNonNull("GroupName")) {
            throw bad("Specify Group or GroupName, not both.");
        }
        String selected = text(request, byGroupName && !request.hasNonNull("Group") ? "GroupName" : "Group", true);
        String name = selected;
        if (AwsArnUtils.looksLikeArn(selected)) {
            if (!AwsArnUtils.isArn(selected)) {
                throw bad("Invalid group ARN.");
            }
            AwsArnUtils.Arn arn = AwsArnUtils.parse(selected);
            if (!arn.partition().equals(AwsRegions.partitionFor(region)) || !arn.service().equals("resource-groups")
                    || !arn.region().equals(region) || !arn.accountId().equals(account)
                    || !arn.resource().startsWith(ResourceGroupsResourceType.GROUP.prefix())) {
                throw bad("The group ARN must belong to the calling account and region.");
            }
            name = arn.resource().substring(ResourceGroupsResourceType.GROUP.prefix().length());
        }
        validName(name);
        ResourceGroup group = groups.getForAccount(account, key(region, name))
                .orElseThrow(() -> new AwsException("NotFoundException", "The resource group was not found.", 404));
        String expected = AwsArnUtils.Arn.of("resource-groups", region, account, ResourceGroupsResourceType.GROUP.prefix() + name).toString();
        if (!group.arn().equals(expected)) {
            throw new AwsException("InternalServerErrorException", "Stored group identity is inconsistent.", 500);
        }
        return group;
    }

    private static List<Map<String, Object>> configuration(JsonNode configuration) {
        if (configuration == null || !configuration.isArray() || configuration.size() != 2) {
            throw bad("A capacity reservation pool Configuration is required.");
        }
        Set<String> types = new LinkedHashSet<>();
        for (JsonNode item : configuration) {
            requireObject(item);
            String type = text(item, "Type", true);
            if (!types.add(type)) {
                throw bad("Configuration types must be distinct.");
            }
            JsonNode parameters = item.get("Parameters");
            if (POOL_TYPE.equals(type)) {
                if (parameters != null && (!parameters.isArray() || !parameters.isEmpty())) {
                    throw bad("CapacityReservationPool does not accept these parameters.");
                }
            } else if (GENERIC_TYPE.equals(type)) {
                if (parameters == null || !parameters.isArray() || parameters.size() != 1) {
                    throw bad("The allowed-resource-types parameter is required.");
                }
                JsonNode parameter = parameters.get(0);
                requireObject(parameter);
                JsonNode values = parameter.get("Values");
                if (!"allowed-resource-types".equals(text(parameter, "Name", true))
                        || values == null || !values.isArray() || values.size() != 1
                        || !values.get(0).isString() || !RESOURCE_TYPE.equals(JsonNodes.asText(values.get(0)))) {
                    throw bad("Only CapacityReservation resources are supported.");
                }
            } else {
                throw bad("Only capacity reservation pool configurations are supported.");
            }
        }
        return List.of(Map.of("Type", POOL_TYPE), Map.of("Type", GENERIC_TYPE, "Parameters",
                List.of(Map.of("Name", "allowed-resource-types", "Values", List.of(RESOURCE_TYPE)))));
    }

    /** The types a listing of a queried group is narrowed to, each one the query itself admits. */
    private static List<String> queryFilter(ResourceGroupsQuery query, JsonNode filters) {
        List<String> types = new ArrayList<>();
        if (filters != null && !filters.isNull()) {
            filters.forEach(filter -> types.addAll(ResourceGroupsQuery.strings(filter.get("Values"), "Values")));
        }
        List<String> others = types.stream().filter(type -> !query.selects(Set.of(type))).toList();
        if (!others.isEmpty()) {
            throw bad("The resource types specified as filters in the request are not valid: "
                    + String.join(", ", others));
        }
        return types;
    }

    private static List<String> filter(JsonNode filters) {
        if (filters == null || filters.isArray() && filters.isEmpty()) {
            return List.of();
        }
        if (!filters.isArray() || filters.size() != 1) {
            throw bad("Only one resource-type filter is supported.");
        }
        JsonNode filter = filters.get(0);
        requireObject(filter);
        JsonNode values = filter.get("Values");
        if (!"resource-type".equals(text(filter, "Name", true)) || values == null
                || !values.isArray() || values.isEmpty() || values.size() > 5) {
            throw bad("Invalid resource-type filter.");
        }
        for (JsonNode value : values) {
            if (!value.isString() || !RESOURCE_TYPE.equals(JsonNodes.asText(value))) {
                throw bad("The resource type is not allowed by the group configuration.");
            }
        }
        return List.of(RESOURCE_TYPE);
    }

    private static Map<String, String> tags(JsonNode tags) {
        Map<String, String> result = new LinkedHashMap<>();
        if (tags == null || tags.isNull()) {
            return result;
        }
        if (!tags.isObject() || SystemTags.counted(tags) > MAX_TAGS) {
            throw bad("Tags must be an object containing at most " + MAX_TAGS + " entries.");
        }
        tags.properties().iterator().forEachRemaining(entry -> {
            result.put(entry.getKey(), JsonNodes.asText(entry.getValue()));
        });
        return result;
    }

    private static void validName(String name) {
        if (!isGroupName(name)) {
            throw bad("Invalid resource group name.");
        }
    }

    private static boolean isGroupName(String name) {
        return name != null && name.matches("[A-Za-z0-9_.-]{1,300}");
    }

    private static String key(String region, String name) {
        return region + "::" + name;
    }

    /**
     * The tags of the group whose ARN is {@code arn} in {@code account}, read in place under the key the handlers read,
     * its name in the ARN's Region, and matched on the whole ARN it records; none when there is no such group. A group
     * is stored whole, so the read is of one whole set.
     */
    Map<String, String> groupTagsInAccount(String account, String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.resource().startsWith(ResourceGroupsResourceType.GROUP.prefix())) {
            return Map.of();
        }
        return AccountAwareStorageBackend.readInAccount(groups, account,
                        key(parsed.region(), parsed.resource().substring(ResourceGroupsResourceType.GROUP.prefix().length())))
                .filter(group -> arn.equals(group.arn()))
                .map(ResourceGroup::tags).orElse(Map.of());
    }

    private static String text(JsonNode object, String field, boolean required) {
        JsonNode value = object.get(field);
        if ((value == null || value.isNull()) && !required) {
            return null;
        }
        if (value == null || !value.isString() || required && JsonNodes.asText(value).isEmpty()) {
            throw bad(field + " must be a string.");
        }
        return JsonNodes.asText(value);
    }

    private static void requireObject(JsonNode request) {
        if (request == null || !request.isObject()) {
            throw bad("A JSON object is required.");
        }
    }

    private static AwsException bad(String message) {
        return new AwsException("BadRequestException", message, 400);
    }

    @Override
    public synchronized void clear() {
        groups.clear();
        pages.clear();
    }
}
