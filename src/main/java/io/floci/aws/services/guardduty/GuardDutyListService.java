package io.floci.aws.services.guardduty;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static io.floci.aws.services.guardduty.GuardDutyService.badRequest;

/**
 * A detector's finding filters and its lists of trusted and of threatening addresses and entities. They are kept and
 * answered, and nothing is matched against them: Floci makes no findings, and the file of a list isn't read. A list is
 * {@code ACTIVE} or {@code INACTIVE} as soon as its call returns.
 *
 * <p>The records, their tags and the lock are {@link GuardDutyService}'s, which deletes them with their detector.
 */
@ApplicationScoped
public class GuardDutyListService {

    /** What a detector has several of, each named in paths and ARNs by {@link #path}. */
    public enum Kind {
        FILTER("filter", "filterName"),
        IP_SET("ipset", "ipSetId"),
        THREAT_INTEL_SET("threatintelset", "threatIntelSetId"),
        TRUSTED_ENTITY_SET("trustedentityset", "trustedEntitySetId"),
        THREAT_ENTITY_SET("threatentityset", "threatEntitySetId");

        private final String path;
        private final String idMember;

        Kind(String path, String idMember) {
            this.path = path;
            this.idMember = idMember;
        }

        public String idMember() {
            return idMember;
        }
    }

    private static final Set<String> FORMATS =
            Set.of("TXT", "STIX", "OTX_CSV", "ALIEN_VAULT", "PROOF_POINT", "FIRE_EYE");
    private static final Set<String> LIST_CONDITIONS = Set.of("eq", "neq", "equals", "notEquals", "matches",
            "notMatches");
    private static final Set<String> NUMBER_CONDITIONS = Set.of("gt", "gte", "lt", "lte", "greaterThan",
            "greaterThanOrEqual", "lessThan", "lessThanOrEqual");
    private static final int MAX_CONDITION_VALUES = 50;
    private static final Pattern FILTER_NAME = Pattern.compile("[a-zA-Z0-9._-]{3,64}");
    private static final Pattern LOCATION = Pattern.compile("(s3|https?)://[^/]+/.+");
    private static final Pattern ACCOUNT = Pattern.compile("[0-9]{12}");
    private static final int MAX_LENGTH = 300;
    private static final int MAX_DESCRIPTION = 512;

    private final GuardDutyService guardDuty;

    @Inject
    public GuardDutyListService(GuardDutyService guardDuty) {
        this.guardDuty = guardDuty;
    }

    /** Makes one, or returns the one an earlier request with the same {@code clientToken} made. */
    public ObjectNode create(Kind kind, String region, String accountId, String detectorId, JsonNode request) {
        ObjectNode item = JsonNodeFactory.instance.objectNode();
        String token = GuardDutyService.optionalText(request, "clientToken");
        if (kind == Kind.FILTER) {
            String name = GuardDutyService.requireText(request, "name");
            if (!FILTER_NAME.matcher(name).matches()) {
                throw badRequest("The request is rejected because the given filter name is invalid.");
            }
            item.put("name", name).put("action", "NOOP");
            if (!request.path("findingCriteria").isObject()) {
                throw badRequest("findingCriteria must be a JSON object.");
            }
            filter(item, request);
        } else {
            String format = GuardDutyService.requireText(request, "format");
            if (!FORMATS.contains(format)) {
                throw badRequest("format must be one of " + FORMATS.stream().sorted().toList() + ".");
            }
            GuardDutyService.requireText(request, "name");
            GuardDutyService.requireText(request, "location");
            GuardDutyService.requireBoolean(request, "activate");
            list(item.put("format", format), request);
        }
        Map<String, String> tags = GuardDutyService.readTags(request);
        ObjectNode stored = item.putObject("tags");
        if (tags != null) {
            tags.forEach(stored::put);
        }
        return locked(() -> {
            guardDuty.getDetector(region, detectorId);
            List<ObjectNode> held = all(kind, region, detectorId);
            if (token != null) {
                for (ObjectNode other : held) {
                    if (token.equals(text(other, "clientToken"))) {
                        return other;
                    }
                }
                item.put("clientToken", token);
            }
            String id = kind == Kind.FILTER ? text(item, "name") : UUID.randomUUID().toString().replace("-", "");
            if (held.stream().anyMatch(other -> id.equals(text(other, "id")))) {
                throw badRequest("The request is rejected because a filter with the given name already exists.");
            }
            if (kind == Kind.FILTER && !item.has("rank")) {
                item.put("rank", Math.min(held.size() + 1, 100));
            }
            item.put("id", id);
            item.put("arn", AwsArnUtils.Arn.of("guardduty", region, accountId, GuardDutyResourceType.DETECTOR.prefix()
                    + detectorId + "/" + kind.path + "/" + id).toString());
            long now = now();
            item.put("createdAt", now).put("updatedAt", now).put("version", 1);
            store().put(key(kind, region, detectorId, id), item);
            return item.deepCopy();
        });
    }

    public ObjectNode get(Kind kind, String region, String detectorId, String id) {
        guardDuty.getDetector(region, detectorId);
        return store().get(key(kind, region, detectorId, id)).map(ObjectNode::deepCopy)
                .orElseThrow(GuardDutyService::itemNotFound);
    }

    /** Changes what {@code request} names; the rest stays. */
    public ObjectNode update(Kind kind, String region, String detectorId, String id, JsonNode request) {
        return locked(() -> {
            ObjectNode item = get(kind, region, detectorId, id);
            if (kind == Kind.FILTER) {
                filter(item, request);
            } else {
                list(item, request);
            }
            item.put("updatedAt", now()).put("version", JsonNodes.asInt(item.path("version"), 0) + 1);
            store().put(key(kind, region, detectorId, id), item);
            return item.deepCopy();
        });
    }

    /** Puts back everything but the tags of a filter or list as {@link #get} returned it before a change. */
    public void restore(Kind kind, String region, String detectorId, ObjectNode earlier) {
        locked(() -> {
            String id = text(earlier, "id");
            ObjectNode item = earlier.deepCopy();
            item.set("tags", get(kind, region, detectorId, id).path("tags").deepCopy());
            store().put(key(kind, region, detectorId, id), item);
            return item;
        });
    }

    public void delete(Kind kind, String region, String detectorId, String id) {
        locked(() -> {
            ObjectNode item = get(kind, region, detectorId, id);
            store().delete(key(kind, region, detectorId, id));
            return item;
        });
    }

    /** The IDs of a detector's lists, or the names of its filters in the order they are applied. */
    public GuardDutyService.Page<String> list(Kind kind, String region, String detectorId, String maxResults,
                                              String nextToken) {
        guardDuty.getDetector(region, detectorId);
        int limit = GuardDutyService.parseMaxResults(maxResults);
        List<String> ids = all(kind, region, detectorId).stream()
                .sorted((one, other) -> Integer.compare(JsonNodes.asInt(one.path("rank"), 0),
                        JsonNodes.asInt(other.path("rank"), 0)))
                .map(item -> text(item, "id")).toList();
        int offset = GuardDutyService.decodeOffset(nextToken, ids.size());
        int end = Math.min(ids.size(), offset + limit);
        return new GuardDutyService.Page<>(ids.subList(offset, end),
                end < ids.size() ? GuardDutyService.encodeOffset(end) : null);
    }

    private void filter(ObjectNode item, JsonNode request) {
        String description = GuardDutyService.optionalText(request, "description");
        if (description != null) {
            if (description.length() > MAX_DESCRIPTION) {
                throw badRequest("description must be at most " + MAX_DESCRIPTION + " characters.");
            }
            item.put("description", description);
        }
        String action = GuardDutyService.optionalText(request, "action");
        if (action != null) {
            if (!Set.of("NOOP", "ARCHIVE").contains(action)) {
                throw badRequest("action must be NOOP or ARCHIVE.");
            }
            item.put("action", action);
        }
        if (request.hasNonNull("rank")) {
            int rank = JsonNodes.asInt(request.get("rank"), 0);
            if (rank < 1 || rank > 100) {
                throw badRequest("rank must be between 1 and 100.");
            }
            item.put("rank", rank);
        }
        if (request.hasNonNull("findingCriteria")) {
            requireCriteria(request.get("findingCriteria"));
            item.set("findingCriteria", request.get("findingCriteria").deepCopy());
        }
    }

    private static void requireCriteria(JsonNode criteria) {
        JsonNode criterion = criteria.path("criterion");
        if (!criterion.isObject()) {
            throw badRequest("findingCriteria must have a criterion.");
        }
        criterion.properties().forEach(field -> field.getValue().properties().forEach(condition -> {
            JsonNode value = condition.getValue();
            boolean valid = LIST_CONDITIONS.contains(condition.getKey())
                    ? value.isArray() && value.size() <= MAX_CONDITION_VALUES
                    : NUMBER_CONDITIONS.contains(condition.getKey()) && value.isIntegralNumber();
            if (!valid) {
                throw badRequest("The condition " + condition.getKey() + " of " + field.getKey() + " is invalid.");
            }
        }));
    }

    private void list(ObjectNode item, JsonNode request) {
        String name = GuardDutyService.optionalText(request, "name");
        if (name != null) {
            if (name.isBlank() || name.length() > MAX_LENGTH) {
                throw badRequest("name must have between 1 and " + MAX_LENGTH + " characters.");
            }
            item.put("name", name);
        }
        String location = GuardDutyService.optionalText(request, "location");
        if (location != null) {
            if (location.length() > MAX_LENGTH || !LOCATION.matcher(location).matches()) {
                throw badRequest("location must be the URL of an object in Amazon S3.");
            }
            item.put("location", location);
        }
        String owner = GuardDutyService.optionalText(request, "expectedBucketOwner");
        if (owner != null) {
            if (!ACCOUNT.matcher(owner).matches()) {
                throw badRequest("expectedBucketOwner must be a 12-digit account ID.");
            }
            item.put("expectedBucketOwner", owner);
        }
        if (request.hasNonNull("activate")) {
            item.put("status", GuardDutyService.requireBoolean(request, "activate") ? "ACTIVE" : "INACTIVE");
        }
    }

    private List<ObjectNode> all(Kind kind, String region, String detectorId) {
        String prefix = key(kind, region, detectorId, "");
        return store().keys().stream().filter(key -> key.startsWith(prefix)).sorted()
                .flatMap(key -> store().get(key).stream()).map(ObjectNode::deepCopy).toList();
    }

    private StorageBackend<String, ObjectNode> store() {
        return guardDuty.items();
    }

    private static String key(Kind kind, String region, String detectorId, String id) {
        return GuardDutyService.itemKey(region, detectorId, kind.path, id);
    }

    private static String text(JsonNode node, String member) {
        return node.hasNonNull(member) ? JsonNodes.asText(node.get(member)) : null;
    }

    private static long now() {
        return Instant.now().getEpochSecond();
    }

    private <T> T locked(Supplier<T> change) {
        synchronized (guardDuty) {
            return change.get();
        }
    }
}
