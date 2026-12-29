package io.floci.aws.services.securityhub;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.core.lifecycle.Resettable;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.IntStream;
import java.util.stream.Stream;

@ApplicationScoped
public class SecurityHubFindingsService implements Resettable {
    private static final int MAX_FINDING_BYTES = 240 * 1024;
    private static final List<String> INVESTIGATION_FIELDS = List.of(
            "Note", "UserDefinedFields", "VerificationState", "Workflow");
    private static final List<String> PROVIDER_FIELDS = List.of(
            "Confidence", "Criticality", "RelatedFindings", "Severity", "Types");
    private static final List<String> UPDATED_FIELDS = Stream.of(INVESTIGATION_FIELDS, PROVIDER_FIELDS)
            .flatMap(List::stream).toList();
    private static final List<String> SEVERITY_MEMBERS = List.of("Label", "Normalized", "Product");
    private static final int MAX_UPDATED_FINDINGS = 100;
    /**
     * The provider fields BatchUpdateFindings has set on a stored finding, no attribute of the finding itself: a member
     * each, without a value, so that a keyword is not found in them.
     */
    private static final String SET_BY_CUSTOMER = "FlociSetByCustomer";

    private final AccountAwareStorageBackend<Map<String, ObjectNode>> findings;
    private final SecurityHubService securityHubService;
    private final AutomationRuleService automationRuleService;
    private final RegionResolver regionResolver;
    private final SecurityHubEventPublisher events;
    private final Clock clock;

    @Inject
    public SecurityHubFindingsService(StorageFactory storageFactory, SecurityHubService securityHubService,
                                      AutomationRuleService automationRuleService, RegionResolver regionResolver,
                                      SecurityHubEventPublisher events, Clock clock) {
        this(storageFactory.createPartitioned("securityhub", "securityhub-findings.json",
                        new TypeReference<Map<String, Map<String, ObjectNode>>>() {}, ObjectNode.class, 32),
                securityHubService, automationRuleService, regionResolver, events, clock);
    }

    SecurityHubFindingsService(AccountAwareStorageBackend<Map<String, ObjectNode>> findings,
                               SecurityHubService securityHubService, AutomationRuleService automationRuleService,
                               RegionResolver regionResolver, SecurityHubEventPublisher events, Clock clock) {
        this.findings = findings;
        this.securityHubService = securityHubService;
        this.automationRuleService = automationRuleService;
        this.regionResolver = regionResolver;
        this.events = events;
        this.clock = clock;
    }

    public synchronized ImportResult batchImportFindings(String region, JsonNode request) {
        JsonNode requestedFindings = request == null ? null : request.get("Findings");
        if (requestedFindings == null || !requestedFindings.isArray()) {
            throw invalid("Findings must contain between 1 and 100 findings.");
        }
        SecurityHubRequestShapes.checkFindingsSize(requestedFindings.size());
        String accountId = regionResolver.getAccountId();
        Map<String, ObjectNode> stored = stored(accountId, region);
        List<ImportFailure> failures = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<String> changed = new ArrayList<>();
        int successCount = 0;
        boolean enabled = securityHubService.state(region).isEnabled();
        FindingRules rules = automationRuleService.findingRules(region);
        for (JsonNode candidate : requestedFindings) {
            String id = text(candidate, "Id");
            ImportError error = enabled ? validateFinding(candidate, region, accountId)
                    : new ImportError("InvalidAccess", "Security Hub is not enabled for this account.");
            if (error != null) {
                failures.add(new ImportFailure(id == null ? "" : id,
                        error.code(), error.message()));
                continue;
            }
            String key = findingKey(candidate.path("ProductArn").stringValue(null), id);
            if (!seen.contains(key)) {
                ObjectNode previous = stored.get(key);
                JsonNode verificationState = candidate.get("VerificationState");
                if (previous == null && verificationState != null) {
                    try {
                        SecurityHubRequestShapes.checkInitialVerificationState(verificationState);
                    } catch (AwsException e) {
                        failures.add(new ImportFailure(id, "InvalidInput",
                                "VerificationState must be a valid verification state."));
                        continue;
                    }
                }
                ObjectNode imported = ((ObjectNode) candidate).deepCopy();
                Instant updatedAt = Instant.parse(imported.path("UpdatedAt").stringValue(null));
                if (previous != null && !updatedAt.isAfter(Instant.parse(previous.path("UpdatedAt").stringValue(null)))) {
                    seen.add(key);
                    successCount++;
                    continue;
                }
                addManagedFields(imported, previous, region);
                ObjectNode provided = rules.isEmpty() ? imported : asProvided(candidate, imported);
                keepSetByCustomer(imported, previous);
                rules.apply(provided, imported, clock.instant());
                stored.put(key, imported);
                seen.add(key);
                changed.add(key);
            }
            successCount++;
        }
        store(accountId, region, stored, changed);
        return new ImportResult(successCount, failures);
    }

    /**
     * BatchUpdateFindings: gives each finding the request names, the caller's or one of an account it administers, the
     * attributes the request gives. A finding's UpdatedAt is its provider's and stays.
     */
    public synchronized UpdateResult batchUpdateFindings(String region, JsonNode request) {
        requireEnabled(region);
        if (request == null || !request.isObject()) {
            throw invalid("BatchUpdateFindings request must be a JSON object.");
        }
        SecurityHubRequestShapes.check("BatchUpdateFindings", request);
        JsonNode identifiers = request.path("FindingIdentifiers");
        if (identifiers.size() > MAX_UPDATED_FINDINGS) {
            throw invalid("FindingIdentifiers must contain at most " + MAX_UPDATED_FINDINGS + " findings.");
        }
        Map<String, Map<String, ObjectNode>> stored = new LinkedHashMap<>();
        visibleAccounts(region).forEach(account -> stored.put(account, stored(account, region)));
        boolean withinLimits = withinFindingLimits(request);
        Instant now = clock.instant();
        List<JsonNode> processed = new ArrayList<>();
        List<UpdateFailure> failures = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        Map<String, List<String>> changed = new LinkedHashMap<>();
        for (JsonNode identifier : identifiers) {
            String key = keyOf(identifier);
            String account = stored.keySet().stream().filter(each -> stored.get(each).containsKey(key)).findFirst()
                    .orElse(null);
            ObjectNode finding = account == null ? null : stored.get(account).get(key);
            UpdateError error = !seen.add(key) ? UpdateError.DUPLICATED
                    : finding == null ? UpdateError.NOT_FOUND
                    : withinLimits ? null : UpdateError.INVALID;
            if (error == null) {
                ObjectNode updated = updated(finding, request, now);
                if (updated == null) {
                    error = UpdateError.TOO_LARGE;
                } else {
                    stored.get(account).put(key, updated);
                    changed.computeIfAbsent(account, each -> new ArrayList<>()).add(key);
                }
            }
            if (error == null) {
                processed.add(identifier);
            } else {
                failures.add(new UpdateFailure(identifier, error.code, error.message));
            }
        }
        changed.forEach((account, keys) -> store(account, region, stored.get(account), keys));
        return new UpdateResult(processed, failures);
    }

    /** Whether an update of findings, a request's or an automation rule's, gives any attribute a value. */
    static boolean updatesFindings(JsonNode update) {
        return UPDATED_FIELDS.stream().anyMatch(field -> gives(field, update.path(field)));
    }

    /** The finding with what an update gives, null when that makes it larger than a finding can be. */
    static ObjectNode updated(ObjectNode finding, JsonNode request, Instant now) {
        ObjectNode updated = finding.deepCopy();
        Set<String> set = setByCustomer(finding);
        for (String field : UPDATED_FIELDS) {
            JsonNode value = request.path(field);
            if (!gives(field, value)) {
                continue;
            }
            switch (field) {
                case "Note" -> updated.putObject(field).put("Text", text(value, "Text"))
                        .put("UpdatedBy", text(value, "UpdatedBy"))
                        .put("UpdatedAt", now.truncatedTo(ChronoUnit.MILLIS).toString());
                case "Severity" -> updated.set(field, updatedSeverity(finding.path(field), value));
                case "Workflow" -> updated.putObject(field).set("Status", value.get("Status"));
                default -> updated.set(field, value.deepCopy());
            }
            if (PROVIDER_FIELDS.contains(field)) {
                set.add(field);
            }
        }
        rememberSetByCustomer(updated, set);
        return sizeOf(published(updated)) > MAX_FINDING_BYTES ? null : updated;
    }

    /**
     * Whether an update gives the attribute a value. An empty one has no {@code securityhub:ASFFSyntaxPath} condition
     * key, so a policy that denies the attribute doesn't see it, and it must not change the finding.
     */
    private static boolean gives(String field, JsonNode value) {
        return switch (field) {
            case "Workflow" -> value.hasNonNull("Status");
            case "Severity" -> SEVERITY_MEMBERS.stream().anyMatch(value::hasNonNull);
            default -> value.isContainer() ? value.valueStream().anyMatch(each -> !each.isNull())
                    : !value.isMissingNode() && !value.isNull();
        };
    }

    /** The severity with what the update gives, its label or its number following the one given alone. */
    private static ObjectNode updatedSeverity(JsonNode severity, JsonNode update) {
        ObjectNode updated = severity.isObject() ? ((ObjectNode) severity).deepCopy()
                : JacksonConfig.jsonMapper().createObjectNode();
        if (update.hasNonNull("Label") || update.hasNonNull("Normalized")) {
            updated.remove(List.of("Label", "Normalized"));
        }
        for (String member : SEVERITY_MEMBERS) {
            if (update.hasNonNull(member)) {
                updated.set(member, update.get(member));
            }
        }
        if (updated.has("Label") || updated.has("Normalized")) {
            normalizeSeverity(updated);
        }
        return updated;
    }

    /** The limits the API Reference gives the attributes of a finding, which the request's own shapes don't have. */
    static boolean withinFindingLimits(JsonNode request) {
        JsonNode related = request.path("RelatedFindings");
        JsonNode fields = request.path("UserDefinedFields");
        return request.path("Types").size() <= 50
                && (!related.isArray() || !related.isEmpty() && related.size() <= 10)
                && request.path("Note").path("Text").stringValue("").length() <= 512
                && fields.size() <= 50 && fields.properties().stream().allMatch(field -> field.getKey().length() <= 128
                        && field.getValue().stringValue("").length() <= 1024);
    }

    private static Set<String> setByCustomer(JsonNode finding) {
        return new TreeSet<>(finding.path(SET_BY_CUSTOMER).propertyNames());
    }

    private static void rememberSetByCustomer(ObjectNode finding, Set<String> fields) {
        finding.remove(SET_BY_CUSTOMER);
        if (!fields.isEmpty()) {
            ObjectNode set = finding.putObject(SET_BY_CUSTOMER);
            fields.forEach(field -> set.put(field, ""));
        }
    }

    /** A finding as Security Hub gives it out. */
    private static ObjectNode published(ObjectNode stored) {
        ObjectNode finding = stored.deepCopy();
        finding.remove(SET_BY_CUSTOMER);
        return finding;
    }

    /** The caller's account, then those it administers. */
    private List<String> visibleAccounts(String region) {
        return Stream.concat(Stream.of(regionResolver.getAccountId()),
                securityHubService.administeredAccounts(region).stream()).toList();
    }

    private Map<String, ObjectNode> stored(String accountId, String region) {
        return new LinkedHashMap<>(findings.getForAccount(accountId, region).orElseGet(LinkedHashMap::new));
    }

    /** Stores the findings at {@code changed}, and tells EventBridge of each, in the administrator's account too. */
    private void store(String accountId, String region, Map<String, ObjectNode> stored, List<String> changed) {
        if (changed.isEmpty()) {
            return;
        }
        if (findings.writesEntries()) {
            changed.forEach(key -> findings.putEntryForAccount(accountId, region, key, stored.get(key)));
        } else {
            findings.putForAccount(accountId, region, stored);
        }
        Optional<String> administrator = securityHubService.administratorOf(region, accountId);
        for (String key : changed) {
            ObjectNode finding = published(stored.get(key));
            events.imported(accountId, region, finding);
            administrator.ifPresent(account -> events.imported(account, region, finding));
        }
    }

    public synchronized PaginatedResult<ObjectNode> getFindings(String region, JsonNode request) {
        requireEnabled(region);
        if (request == null || !request.isObject()) {
            throw invalid("GetFindings request must be a JSON object.");
        }
        SecurityHubRequestShapes.check("GetFindings", request);
        FindingFilters filters = FindingFilters.of(request.get("Filters"), FindingFilters.Use.GET_FINDINGS);
        JsonNode criteria = request.path("SortCriteria");
        Comparator<JsonNode> order = FindingFilters.order(criteria).thenComparing(SecurityHubFindingsService::keyOf);
        List<ObjectNode> matching = matching(region, filters).stream().sorted(order).toList();
        String scope = "GetFindings:" + regionResolver.getAccountId() + ":" + region + filters.scope();
        if (criteria.isEmpty()) {
            return SecurityHubPages.page(matching, SecurityHubFindingsService::keyOf, request, scope);
        }
        // Its key doesn't say where a finding stands in this order, so the next page starts at the place after the last.
        PaginatedResult<Integer> page = SecurityHubPages.page(IntStream.range(0, matching.size()).boxed().toList(),
                "%08d"::formatted, request, scope + criteria);
        return new PaginatedResult<>(page.items().stream().map(matching::get).toList(), page.nextToken());
    }

    /** The findings the request's account sees in the Region that meet {@code filters}, as they are given out. */
    synchronized List<ObjectNode> matching(String region, FindingFilters filters) {
        Instant now = clock.instant();
        return visibleAccounts(region).stream()
                .flatMap(account -> findings.getForAccount(account, region).orElseGet(Map::of).values().stream())
                .filter(finding -> filters.matches(finding, now)).map(SecurityHubFindingsService::published).toList();
    }

    private ImportError validateFinding(JsonNode finding, String region, String accountId) {
        if (finding == null || !finding.isObject()) {
            return invalidFinding("Finding must be a JSON object.");
        }
        if (sizeOf(finding) > MAX_FINDING_BYTES) {
            return invalidFinding("Finding exceeds the 240 KB size limit.");
        }
        try {
            SecurityHubRequestShapes.checkFinding(finding);
        } catch (AwsException e) {
            return invalidFinding(e.getMessage());
        }
        if (!"2018-10-08".equals(text(finding, "SchemaVersion"))) {
            return invalidFinding("SchemaVersion must be 2018-10-08.");
        }
        for (Map.Entry<String, Integer> field : Map.of("Id", 512, "ProductArn", 2048,
                "GeneratorId", 512, "Title", 256, "Description", 1024).entrySet()) {
            String value = text(finding, field.getKey());
            if (value.length() > field.getValue()) {
                return invalidFinding(field.getKey() + " must not exceed " + field.getValue() + " characters.");
            }
        }
        for (String field : List.of("ProductName", "CompanyName")) {
            if (finding.has(field)) {
                String value = text(finding, field);
                if (value == null || value.length() > 128) {
                    return invalidFinding(field + " must contain between 1 and 128 characters.");
                }
            }
        }
        String findingAccount = text(finding, "AwsAccountId");
        if (findingAccount == null || !findingAccount.matches("\\d{12}")) {
            return invalidFinding("AwsAccountId must be a 12 digit account ID.");
        }
        if (!accountId.equals(findingAccount)) {
            return new ImportError("InvalidAccess", "AwsAccountId must match the caller account for the default product.");
        }
        String defaultProductArn = regionResolver.buildArn("securityhub", region,
                SecurityHubResourceType.PRODUCT.prefix() + accountId + "/default");
        if (!defaultProductArn.equals(text(finding, "ProductArn"))) {
            return new ImportError("InvalidAccess", "ProductArn must be the caller's default product ARN in this Region.");
        }
        for (String field : List.of("CreatedAt", "UpdatedAt")) {
            String timestamp = text(finding, field);
            if (timestamp == null || timestamp.isBlank()) {
                return invalidFinding(field + " is required.");
            }
            try {
                Instant.parse(timestamp);
            } catch (DateTimeParseException e) {
                return invalidFinding(field + " must be an ISO 8601 timestamp.");
            }
        }
        JsonNode resources = finding.get("Resources");
        if (resources == null || !resources.isArray() || resources.isEmpty() || resources.size() > 32) {
            return invalidFinding("Resources must contain between 1 and 32 resources.");
        }
        JsonNode compliance = finding.get("Compliance");
        if (compliance != null) {
            if (!compliance.isObject()) {
                return invalidFinding("Compliance must be a JSON object.");
            }
            if (compliance.has("Status") && text(compliance, "Status") == null) {
                return invalidFinding("Compliance.Status must be a valid compliance status.");
            }
        }
        if (finding.has("RecordState") && text(finding, "RecordState") == null) {
            return invalidFinding("RecordState must be a valid record state.");
        }
        JsonNode providerFields = finding.path("FindingProviderFields");
        if (!providerFields.isMissingNode() && !providerFields.isObject()) {
            return invalidFinding("FindingProviderFields must be a JSON object.");
        }
        for (JsonNode severity : new JsonNode[] {finding.get("Severity"), providerFields.get("Severity")}) {
            if (severity != null) {
                if (!severity.isObject()) {
                    return invalidFinding("Severity must be a JSON object.");
                }
                if (!severity.has("Label") && !severity.has("Normalized")) {
                    return invalidFinding("Severity requires Label or Normalized.");
                }
                if (severity.has("Label")) {
                    String label = text(severity, "Label");
                    if (label == null) {
                        return invalidFinding("Severity.Label must be a valid severity label.");
                    }
                }
                if (severity.has("Normalized") && (!severity.path("Normalized").isIntegralNumber()
                        || !JsonNodes.canConvertToInt(severity.path("Normalized"))
                        || JsonNodes.intValue(severity.path("Normalized")) < 0
                        || JsonNodes.intValue(severity.path("Normalized")) > 100)) {
                    return invalidFinding("Severity.Normalized must be between 0 and 100.");
                }
            }
        }
        for (JsonNode types : new JsonNode[] {finding.get("Types"), providerFields.get("Types")}) {
            if (types != null) {
                if (!types.isArray() || types.isEmpty() || types.size() > 50) {
                    return invalidFinding("Types must contain between 1 and 50 finding types.");
                }
            }
        }
        return null;
    }

    private static int sizeOf(JsonNode finding) {
        return finding.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    private void addManagedFields(ObjectNode imported, ObjectNode previous, String region) {
        imported.remove(SET_BY_CUSTOMER);
        JsonNode providerFields = imported.path("FindingProviderFields");
        ObjectNode provider = providerFields.isObject() ? (ObjectNode) providerFields : null;
        for (String field : PROVIDER_FIELDS) {
            if (provider != null && provider.has(field) && (previous == null || !imported.has(field))) {
                imported.set(field, provider.get(field).deepCopy());
            } else if (imported.has(field)) {
                if (provider == null) {
                    provider = imported.putObject("FindingProviderFields");
                }
                if (!provider.has(field)) {
                    provider.set(field, imported.get(field).deepCopy());
                }
            }
        }
        if (imported.path("Severity").isObject()) {
            normalizeSeverity((ObjectNode) imported.get("Severity"));
        }
        if (provider != null && provider.path("Severity").isObject()) {
            normalizeSeverity((ObjectNode) provider.get("Severity"));
        }
        if (previous != null) {
            for (String field : INVESTIGATION_FIELDS) {
                JsonNode old = previous.get(field);
                if (old == null) {
                    imported.remove(field);
                } else {
                    imported.set(field, old.deepCopy());
                }
            }
        }
        if (!imported.has("ProductName")) {
            imported.put("ProductName", previous == null ? "Default" : JsonNodes.asText(previous.path("ProductName"), "Default"));
        }
        if (!imported.has("CompanyName")) {
            imported.put("CompanyName", previous == null ? "Personal" : JsonNodes.asText(previous.path("CompanyName"), "Personal"));
        }
        imported.put("Region", region);
        if (!imported.hasNonNull("RecordState")) {
            imported.put("RecordState", "ACTIVE");
        }
        if (previous == null || needsReviewAgain(previous, imported)) {
            imported.putObject("Workflow").put("Status", "NEW");
        }
    }

    private static void keepSetByCustomer(ObjectNode imported, ObjectNode previous) {
        if (previous != null) {
            Set<String> set = setByCustomer(previous);
            set.forEach(field -> imported.set(field, previous.get(field).deepCopy()));
            rememberSetByCustomer(imported, set);
        }
    }

    /** Whether the finding is active or failed again after someone was notified of it or resolved it. */
    private static boolean needsReviewAgain(JsonNode previous, JsonNode imported) {
        boolean activeAgain = "ARCHIVED".equals(text(previous, "RecordState"))
                && "ACTIVE".equals(text(imported, "RecordState"));
        boolean failedAgain = "PASSED".equals(text(previous.get("Compliance"), "Status"))
                && List.of("WARNING", "FAILED", "NOT_AVAILABLE")
                .contains(imported.path("Compliance").path("Status").stringValue(""));
        return (activeAgain || failedAgain) && List.of("NOTIFIED", "RESOLVED")
                .contains(previous.path("Workflow").path("Status").stringValue(""));
    }

    /**
     * The finding automation rules look at: {@code imported} without what users or rules made of it before, and with
     * the workflow status {@code NEW} when its provider gives none.
     */
    private static ObjectNode asProvided(JsonNode candidate, ObjectNode imported) {
        ObjectNode provided = imported.deepCopy();
        provided.putObject("Workflow").put("Status", "NEW");
        for (String field : INVESTIGATION_FIELDS) {
            if (candidate.hasNonNull(field)) {
                provided.set(field, candidate.get(field));
            } else if (!"Workflow".equals(field)) {
                provided.remove(field);
            }
        }
        return provided;
    }

    static void normalizeSeverity(ObjectNode severity) {
        if (!severity.has("Normalized")) {
            int normalized = switch (JsonNodes.asText(severity.path("Label"))) {
                case "INFORMATIONAL" -> 0;
                case "LOW" -> 1;
                case "MEDIUM" -> 40;
                case "HIGH" -> 70;
                case "CRITICAL" -> 90;
                default -> -1;
            };
            if (normalized >= 0) {
                severity.put("Normalized", normalized);
            }
        } else if (!severity.has("Label")) {
            int normalized = JsonNodes.asInt(severity.path("Normalized"), 0);
            String label = normalized == 0 ? "INFORMATIONAL" : normalized < 40 ? "LOW"
                    : normalized < 70 ? "MEDIUM" : normalized < 90 ? "HIGH" : "CRITICAL";
            severity.put("Label", label);
        }
    }

    private static String keyOf(JsonNode finding) {
        return findingKey(text(finding, "ProductArn"), text(finding, "Id"));
    }

    private static String findingKey(String productArn, String id) {
        return Base64Url.encode(productArn + "\u0000" + id);
    }

    private void requireEnabled(String region) {
        if (!securityHubService.state(region).isEnabled()) {
            throw new AwsException("InvalidAccessException", "Security Hub is not enabled for this account.", 401);
        }
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node == null ? null : node.get(field);
        return value != null && value.isString() ? value.stringValue(null) : null;
    }

    private static AwsException invalid(String message) {
        return new AwsException("InvalidInputException", message, 400);
    }

    private static ImportError invalidFinding(String message) {
        return new ImportError("InvalidInput", message);
    }

    @Override
    public void clear() {
        findings.clear();
    }

    public record ImportFailure(String id, String errorCode, String errorMessage) {}

    public record ImportResult(int successCount, List<ImportFailure> failedFindings) {}

    /** The finding identifiers BatchUpdateFindings updated, and those it didn't. */
    public record UpdateResult(List<JsonNode> processed, List<UpdateFailure> failures) {}

    public record UpdateFailure(JsonNode identifier, String errorCode, String errorMessage) {}

    /** Why BatchUpdateFindings didn't update a finding, as BatchUpdateFindingsUnprocessedFinding words it. */
    private enum UpdateError {
        DUPLICATED("DuplicatedFindingIdentifier", "Finding Identifier is duplicated"),
        NOT_FOUND("FindingNotFound", "Finding Not Found"),
        TOO_LARGE("FindingSizeExceeded", "Finding size exceeded 240 KB"),
        INVALID("InvalidInput", "Invalid Input");

        private final String code;
        private final String message;

        UpdateError(String code, String message) {
            this.code = code;
            this.message = message;
        }
    }

    private record ImportError(String code, String message) {}
}
