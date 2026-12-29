package io.floci.aws.services.ce;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.account.AccountService;
import io.floci.aws.services.ce.model.CostCategory;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.YearMonth;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.function.UnaryOperator;

/**
 * Cost categories, whose rules give the costs of an account values to filter and group them by. A definition holds
 * from the start of a month, so a category keeps those it had for the months before.
 *
 * @see <a href="https://docs.aws.amazon.com/awsaccountbilling/latest/aboutv2/manage-cost-categories.html">Organizing costs using AWS Cost Categories</a>
 */
@ApplicationScoped
public class CostCategoryService implements Resettable {

    private static final int MAX_CATEGORIES = 50;
    private static final int MAX_PAGE = 100;
    private static final String RULE_VERSION = "CostCategoryExpression.v1";

    private final AccountAwareStorageBackend<CostCategory> categories;
    private final ObjectMapper mapper;
    private final RegionResolver regionResolver;
    private final UnaryOperator<String> accountNames;
    private final Clock clock;
    private final SignedMarkers markers = new SignedMarkers();

    @Inject
    public CostCategoryService(StorageFactory storageFactory, ObjectMapper mapper, RegionResolver regionResolver,
                               AccountService accounts, Clock clock) {
        this(storageFactory.create("ce", "cost-categories.json", new TypeReference<Map<String, CostCategory>>() {}),
                mapper, regionResolver, id -> accounts.nameOf(id).orElse(id), clock);
    }

    CostCategoryService(AccountAwareStorageBackend<CostCategory> categories, ObjectMapper mapper,
                        RegionResolver regionResolver, UnaryOperator<String> accountNames, Clock clock) {
        this.categories = categories;
        this.mapper = mapper;
        this.regionResolver = regionResolver;
        this.accountNames = accountNames;
        this.clock = clock;
    }

    public synchronized ObjectNode create(JsonNode request) {
        CostExplorerRequestShapes.check("CreateCostCategoryDefinition", request);
        CostCategory.Definition definition = definition(request);
        Map<String, String> tags = CostResourceTags.of(request, false);
        String name = JsonNodes.asText(request.path("Name"));
        String account = categories.accountId();
        List<CostCategory> all = categories.scanForAccount(account, key -> true);
        List<CostCategory> current = all.stream().filter(this::isCurrent).toList();
        if (current.stream().anyMatch(category -> category.name().equals(name))) {
            throw invalid("A cost category named '" + name + "' already exists.");
        }
        if (current.size() >= MAX_CATEGORIES) {
            throw new AwsException("ServiceQuotaExceededException",
                    "The account's limit of " + MAX_CATEGORIES + " cost categories has been reached.", 400);
        }
        // A deleted category of the name keeps the months before this one starts.
        all.stream().filter(category -> category.name().equals(name))
                .forEach(category -> store(account, category.endedAt(definition.start())));
        String arn = regionResolver.buildGlobalArn("ce", account,
                CostCategoryResourceType.COST_CATEGORY.resource(UUID.randomUUID().toString()));
        store(account, new CostCategory(arn, name, tags, List.of(definition)));
        return changed(arn).put("EffectiveStart", definition.start().toString());
    }

    public ObjectNode describe(JsonNode request) {
        CostExplorerRequestShapes.check("DescribeCostCategoryDefinition", request);
        Instant on = effectiveOn(request);
        CostCategory category = held(JsonNodes.asText(request.path("CostCategoryArn"))).orElseThrow(this::notFound);
        CostCategory.Definition definition = category.effectiveOn(on).orElseThrow(this::notFound);
        ObjectNode response = mapper.createObjectNode();
        ObjectNode described = response.putObject("CostCategory");
        reference(described, category, definition);
        described.put("RuleVersion", RULE_VERSION);
        described.set("Rules", definition.rules().deepCopy());
        if (definition.splitChargeRules() != null) {
            described.set("SplitChargeRules", definition.splitChargeRules().deepCopy());
        }
        return response;
    }

    public synchronized ObjectNode update(JsonNode request) {
        CostExplorerRequestShapes.check("UpdateCostCategoryDefinition", request);
        CostCategory category = current(request.path("CostCategoryArn"));
        CostCategory.Definition definition = definition(request);
        store(categories.accountId(), category.with(definition));
        return changed(category.arn()).put("EffectiveStart", definition.start().toString());
    }

    public synchronized ObjectNode delete(JsonNode request) {
        CostExplorerRequestShapes.check("DeleteCostCategoryDefinition", request);
        CostCategory category = current(request.path("CostCategoryArn"));
        Instant end = startOf(currentMonth());
        store(categories.accountId(), category.endedAt(end));
        return changed(category.arn()).put("EffectiveEnd", lastSecondBefore(end).toString());
    }

    public ObjectNode list(JsonNode request) {
        CostExplorerRequestShapes.check("ListCostCategoryDefinitions", request);
        Instant on = effectiveOn(request);
        // Floci shares no benefits and has no billing views of a category, so no category supports a resource type.
        List<CostCategory> all = !request.path("SupportedResourceTypes").isEmpty() ? List.of()
                : categories.scanForAccount(categories.accountId(), key -> true).stream()
                        .filter(category -> category.effectiveOn(on).isPresent())
                        .sorted(Comparator.comparing(CostCategory::name)).toList();
        int limit = request.hasNonNull("MaxResults") ? JsonNodes.intValue(request.path("MaxResults")) : MAX_PAGE;
        PaginatedResult<CostCategory> page = Pagination.slice(all, CostCategory::name, limit,
                JsonNodes.asText(request.path("NextToken"), null), markers, "definitions/" + categories.accountId()
                        + "/" + JsonNodes.asText(request.path("EffectiveOn"), ""), token -> invalidToken());
        ObjectNode response = mapper.createObjectNode();
        ArrayNode references = response.putArray("CostCategoryReferences");
        for (CostCategory category : page.items()) {
            CostCategory.Definition definition = category.effectiveOn(on).orElseThrow();
            ObjectNode reference = references.addObject();
            reference(reference, category, definition);
            reference.put("NumberOfRules", definition.rules().size());
            values(definition).forEach(reference.putArray("Values")::add);
        }
        return page.nextToken() == null ? response : response.put("NextToken", page.nextToken());
    }

    /** The billing resources that use a category to group accounts, of which Floci has none. */
    public ObjectNode listResourceAssociations(JsonNode request) {
        CostExplorerRequestShapes.check("ListCostCategoryResourceAssociations", request);
        if (request.hasNonNull("CostCategoryArn")) {
            current(request.path("CostCategoryArn"));
        }
        if (request.hasNonNull("NextToken")) {
            throw invalidToken();
        }
        ObjectNode response = mapper.createObjectNode();
        response.putArray("CostCategoryResourceAssociations");
        return response;
    }

    public ObjectNode listTags(JsonNode request) {
        ObjectNode response = mapper.createObjectNode();
        ArrayNode tags = response.putArray("ResourceTags");
        current(request.path("ResourceArn")).tags()
                .forEach((key, value) -> tags.addObject().put("Key", key).put("Value", value));
        return response;
    }

    public synchronized void tagResource(JsonNode request) {
        CostCategory category = current(request.path("ResourceArn"));
        Map<String, String> tags = new LinkedHashMap<>(category.tags());
        tags.putAll(CostResourceTags.of(request, true));
        CostResourceTags.requireFits(SystemTags.counted(tags));
        store(categories.accountId(), category.withTags(tags));
    }

    public synchronized void untagResource(JsonNode request) {
        CostCategory category = current(request.path("ResourceArn"));
        Map<String, String> tags = new LinkedHashMap<>(category.tags());
        CostResourceTags.keys(request).forEach(tags::remove);
        store(categories.accountId(), category.withTags(tags));
    }

    /** The tags of the category {@code arn}, in the request's account, where the operations read it. */
    public Map<String, String> storedTags(String arn) {
        return held(arn).map(CostCategory::tags).orElse(Map.of());
    }

    /** What the categories of the caller's account make of its costs. */
    CostCategoryValues values() {
        return new CostCategoryValues(categories.scanForAccount(categories.accountId(), key -> true), accountNames);
    }

    @Override
    public synchronized void clear() {
        categories.clear();
    }

    private CostCategory.Definition definition(JsonNode request) {
        CostCategoryRules.check(request.path("Rules"));
        CostCategoryRules.checkSplitCharges(request.path("SplitChargeRules"));
        return new CostCategory.Definition(effectiveStart(request), null, request.path("Rules").deepCopy(),
                JsonNodes.asText(request.path("DefaultValue"), null),
                request.hasNonNull("SplitChargeRules") ? request.path("SplitChargeRules").deepCopy() : null);
    }

    /** "It can only be a billing start date", from twelve months ago to this month, which is the default. */
    private Instant effectiveStart(JsonNode request) {
        YearMonth current = currentMonth();
        if (!request.hasNonNull("EffectiveStart")) {
            return startOf(current);
        }
        Instant start = time(request, "EffectiveStart");
        YearMonth month = YearMonth.from(start.atOffset(ZoneOffset.UTC));
        if (!start.equals(startOf(month))) {
            throw invalid("EffectiveStart must be the first day of a month.");
        }
        if (month.isAfter(current) || month.isBefore(current.minusMonths(12))) {
            throw invalid("EffectiveStart must not be in the future or before the previous twelve months.");
        }
        return start;
    }

    private Instant effectiveOn(JsonNode request) {
        return request.hasNonNull("EffectiveOn") ? time(request, "EffectiveOn") : clock.instant();
    }

    private static Instant time(JsonNode request, String member) {
        try {
            return OffsetDateTime.parse(JsonNodes.asText(request.path(member))).toInstant();
        } catch (DateTimeParseException noSuchTime) {
            throw invalid(member + " is not a date.");
        }
    }

    private YearMonth currentMonth() {
        return YearMonth.from(clock.instant().atOffset(ZoneOffset.UTC));
    }

    static Instant startOf(YearMonth month) {
        return month.atDay(1).atStartOfDay(ZoneOffset.UTC).toInstant();
    }

    /** A definition's end as AWS gives it, the last second it is in effect, where Floci stores the next one. */
    private static Instant lastSecondBefore(Instant end) {
        return end.minusSeconds(1);
    }

    private Optional<CostCategory> held(String arn) {
        return AccountAwareStorageBackend.readInAccount(categories, categories.accountId(), arn);
    }

    /** The category an ARN names, unless it was deleted. */
    private CostCategory current(JsonNode arn) {
        return held(JsonNodes.asText(arn, "")).filter(this::isCurrent).orElseThrow(this::notFound);
    }

    private boolean isCurrent(CostCategory category) {
        return category.definitions().getLast().end() == null;
    }

    /** Keeps the category, unless there is no month left that it was in effect in. */
    private void store(String account, CostCategory category) {
        if (category.definitions().isEmpty()) {
            categories.deleteForAccount(account, category.arn());
        } else {
            categories.putForAccount(account, category.arn(), category);
        }
    }

    private static Set<String> values(CostCategory.Definition definition) {
        Set<String> values = new LinkedHashSet<>();
        for (JsonNode rule : definition.rules()) {
            if (rule.hasNonNull("Value")) {
                values.add(JsonNodes.asText(rule.path("Value")));
            }
        }
        if (definition.defaultValue() != null) {
            values.add(definition.defaultValue());
        }
        return values;
    }

    private static void reference(ObjectNode reference, CostCategory category, CostCategory.Definition definition) {
        reference.put("CostCategoryArn", category.arn()).put("Name", category.name())
                .put("EffectiveStart", definition.start().toString());
        if (definition.end() != null) {
            reference.put("EffectiveEnd", lastSecondBefore(definition.end()).toString());
        }
        if (definition.defaultValue() != null) {
            reference.put("DefaultValue", definition.defaultValue());
        }
        reference.putArray("ProcessingStatus").addObject().put("Component", "COST_EXPLORER").put("Status", "APPLIED");
    }

    private ObjectNode changed(String arn) {
        return mapper.createObjectNode().put("CostCategoryArn", arn);
    }

    private AwsException notFound() {
        return new AwsException("ResourceNotFoundException", "The specified ARN in the request doesn't exist.", 400);
    }

    private static AwsException invalidToken() {
        return invalid("The NextToken is not valid.");
    }

    private static AwsException invalid(String message) {
        return CostAnomalyService.invalid(message);
    }
}
