package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.cloudwatch.logs.model.AccountPolicy;
import io.floci.aws.services.cloudwatch.logs.model.LogDestination;
import io.floci.aws.services.iam.PolicyDocument;
import io.floci.aws.services.iam.StoredPolicyPrincipals;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

@ApplicationScoped
public class CloudWatchLogsCrossAccountService {
    private static final Pattern DESTINATION_NAME = Pattern.compile("[^:*]{1,512}");
    private static final Pattern METRIC_SELECTION_CRITERIA = Pattern.compile(
            "\\s*(LogGroupName|LogGroupNamePrefix)\\s+(IN|NOT\\s+IN)\\s*(\\[.*])\\s*",
            Pattern.DOTALL);
    private static final Pattern QUOTED_SELECTION_VALUE = Pattern.compile(
            "'(?:\\\\.|[^'\\\\])*'|\"(?:\\\\.|[^\"\\\\])*\"");
    private static final String DATA_PROTECTION = "DATA_PROTECTION_POLICY";
    private static final Set<String> POLICY_TYPES = Set.of(
            DATA_PROTECTION, "SUBSCRIPTION_FILTER_POLICY", "FIELD_INDEX_POLICY",
            "TRANSFORMER_POLICY", "METRIC_EXTRACTION_POLICY");
    private static final int DESTINATION_POLICY_MAX_BYTES = 5120;
    private static final int ACCOUNT_POLICY_MAX_CHARS = 30_720;
    private static final int SELECTION_CRITERIA_MAX_BYTES = 25 * 1024;

    private final StorageBackend<String, LogDestination> destinations;
    private final StorageBackend<String, AccountPolicy> accountPolicies;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private final CloudWatchLogsDestinationTargetService targets;
    private final Clock clock;
    private final SignedMarkers destinationMarkers = new SignedMarkers();
    private StoredPolicyPrincipals policyPrincipals = StoredPolicyPrincipals.NONE;

    @Inject
    public CloudWatchLogsCrossAccountService(StorageFactory storageFactory, RegionResolver regionResolver,
                                             ObjectMapper objectMapper,
                                             CloudWatchLogsDestinationTargetService targets) {
        this(
                storageFactory.create("cloudwatchlogs", "cwlogs-destinations.json",
                        new TypeReference<Map<String, LogDestination>>() {}),
                storageFactory.create("cloudwatchlogs", "cwlogs-account-policies.json",
                        new TypeReference<Map<String, AccountPolicy>>() {}),
                regionResolver, objectMapper, targets);
    }

    CloudWatchLogsCrossAccountService(StorageBackend<String, LogDestination> destinations,
                                      StorageBackend<String, AccountPolicy> accountPolicies,
                                      RegionResolver regionResolver, ObjectMapper objectMapper,
                                      CloudWatchLogsDestinationTargetService targets) {
        this(destinations, accountPolicies, regionResolver, objectMapper, targets, Clock.systemUTC());
    }

    CloudWatchLogsCrossAccountService(StorageBackend<String, LogDestination> destinations,
                                      StorageBackend<String, AccountPolicy> accountPolicies,
                                      RegionResolver regionResolver, ObjectMapper objectMapper,
                                      CloudWatchLogsDestinationTargetService targets, Clock clock) {
        this.destinations = destinations;
        this.accountPolicies = accountPolicies;
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
        this.targets = Objects.requireNonNull(targets);
        this.clock = Objects.requireNonNull(clock);
    }

    @Inject
    void policyPrincipals(StoredPolicyPrincipals policyPrincipals) {
        this.policyPrincipals = policyPrincipals;
    }

    public LogDestination putDestination(String destinationName, String targetArn, String roleArn, String region) {
        return putDestination(destinationName, targetArn, roleArn, null, region);
    }

    public synchronized LogDestination putDestination(String destinationName, String targetArn,
                                                       String roleArn, Map<String, String> tags, String region) {
        return shown(putDestination(destinationName, targetArn, roleArn, tags, region, destination -> { }));
    }

    /**
     * {@link #putDestination(String, String, String, Map, String)} with the access policy in the same write, null for
     * none: the accounts one policy lets in never reach the target of the other.
     */
    public synchronized LogDestination putDestinationWithPolicy(String destinationName, String targetArn,
                                                                String roleArn, String accessPolicy,
                                                                Map<String, String> tags, String region) {
        if (accessPolicy != null) {
            requireJsonObject(accessPolicy, "accessPolicy", DESTINATION_POLICY_MAX_BYTES);
        }
        LogDestination stored = putDestination(destinationName, targetArn, roleArn, tags, region,
                destination -> destination.setAccessPolicy(accessPolicy));
        policyPrincipals.keep(stored.getArn(), accessPolicy);
        return shown(stored);
    }

    private LogDestination putDestination(String destinationName, String targetArn, String roleArn,
                                          Map<String, String> tags, String region, Consumer<LogDestination> policy) {
        validateDestinationName(destinationName);
        requireArn(targetArn, "targetArn");
        requireArn(roleArn, "roleArn");
        String key = destinationKey(region, destinationName);
        LogDestination destination = destinations.get(key).map(CloudWatchLogsCrossAccountService::copyDestination)
                .orElseGet(LogDestination::new);
        destination.setDestinationName(destinationName);
        destination.setTargetArn(targetArn);
        destination.setRoleArn(roleArn);
        destination.setArn(AwsArnUtils.Arn.of("logs", region, regionResolver.getAccountId(), CloudWatchLogsResourceType.DESTINATION.prefix() + destinationName).toString());
        if (destination.getCreationTime() == 0) {
            destination.setCreationTime(clock.millis());
            destination.setTags(tags);
        }
        policy.accept(destination);
        targets.admit(destination);
        destinations.put(key, destination);
        return destination;
    }

    public synchronized PaginatedResult<LogDestination> describeDestinations(String namePrefix, int limit,
                                                                           String nextToken, String region) {
        return describeDestinations(namePrefix, Integer.valueOf(limit), nextToken, region);
    }

    public synchronized void deleteDestination(String name, String region) {
        validateDestinationName(name);
        String arn = regionResolver.buildArn("logs", region, CloudWatchLogsResourceType.DESTINATION.prefix() + name);
        resolveDestination(arn, region);
        if (destinations instanceof AccountAwareStorageBackend<?> raw) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<LogDestination> aware = (AccountAwareStorageBackend<LogDestination>) raw;
            aware.deleteMatchingIncludingLegacyAtomically(destination -> arn.equals(destination.getArn())
                    && name.equals(destination.getDestinationName()));
        } else {
            destinations.delete(destinationKey(region, name));
        }
        policyPrincipals.keep(arn, null);
    }

    public static boolean isCrossAccountDestinationArn(String arn) {
        if (!AwsArnUtils.isArn(arn)) {
            return false;
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return "logs".equals(parsed.service()) && parsed.resource().startsWith(CloudWatchLogsResourceType.DESTINATION.prefix());
    }

    public synchronized Map<String, String> listDestinationTags(String arn, String region) {
        return new LinkedHashMap<>(destinationByArn(arn, region).getTags());
    }

    public synchronized void tagDestination(String arn, Map<String, String> tags, String region) {
        LogDestination destination = destinationByArn(arn, region);
        Map<String, String> previous = destination.getTags();
        destination.setTags(TagCommits.with(previous, tags));
        TagCommits.put(destinations, destinationKey(region, destination.getDestinationName()), destination, previous,
                destination::setTags);
    }

    public synchronized void untagDestination(String arn, List<String> tagKeys, String region) {
        LogDestination destination = destinationByArn(arn, region);
        Map<String, String> previous = destination.getTags();
        destination.setTags(TagCommits.without(previous, tagKeys));
        TagCommits.put(destinations, destinationKey(region, destination.getDestinationName()), destination, previous,
                destination::setTags);
    }

    /**
     * The access policy of the destination {@code arn} names, read in the account and Region the ARN names, whichever
     * account asks: the one that lets another account subscribe its log groups to it; empty for another ARN, a
     * destination Logs does not hold, or one with no policy.
     */
    public Optional<String> storedDestinationPolicy(String arn) {
        if (!isCrossAccountDestinationArn(arn)) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return AccountAwareStorageBackend.readInAccount(destinations, parsed.accountId(),
                        destinationKey(parsed.region(),
                                parsed.resource().substring(CloudWatchLogsResourceType.DESTINATION.prefix().length())))
                .filter(destination -> arn.equals(destination.getArn()))
                .map(this::policyOf);
    }

    /**
     * The tags of the destination {@code arn} names, read in the account and Region the ARN names, whichever account
     * asks, as a copy taken under the monitor its tag changes hold; empty for another ARN or a destination Logs does
     * not hold.
     */
    public synchronized Map<String, String> storedDestinationTags(String arn) {
        if (!isCrossAccountDestinationArn(arn)) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        return AccountAwareStorageBackend.readInAccount(destinations, parsed.accountId(),
                        destinationKey(parsed.region(),
                                parsed.resource().substring(CloudWatchLogsResourceType.DESTINATION.prefix().length())))
                .filter(destination -> arn.equals(destination.getArn()))
                .map(LogDestination::getTags)
                .<Map<String, String>>map(LinkedHashMap::new)
                .orElse(Map.of());
    }

    private LogDestination destinationByArn(String arn, String region) {
        if (!isCrossAccountDestinationArn(arn)) {
            throw destinationNotFound();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!region.equals(parsed.region()) || !regionResolver.getAccountId().equals(parsed.accountId())
                || !regionResolver.partitionForRegion(region).equals(parsed.partition())) {
            throw destinationNotFound();
        }
        String name = parsed.resource().substring(CloudWatchLogsResourceType.DESTINATION.prefix().length());
        return destinations.get(destinationKey(region, name))
                .filter(destination -> arn.equals(destination.getArn()))
                .orElseThrow(CloudWatchLogsCrossAccountService::destinationNotFound);
    }

    private static AwsException destinationNotFound() {
        return new AwsException("ResourceNotFoundException", "The specified destination does not exist.", 400);
    }

    /**
     * A new access policy grants to accounts, by their IDs or root ARNs, or to everybody under a condition, as to an
     * organization. One stored before stays as it is.
     */
    public void requireAccountGrants(String accessPolicy) {
        JsonNode policy = parseJson(accessPolicy, "accessPolicy", DESTINATION_POLICY_MAX_BYTES, true);
        for (JsonNode statement : PolicyDocument.statementsOf(policy)) {
            JsonNode principal = statement.path("Principal");
            if ("Allow".equals(statement.path("Effect").stringValue(null)) && PolicyDocument.namesEveryone(principal)
                    && statement.path("Condition").isEmpty()) {
                throw invalid("Error occurred while parsing accessPolicy. Please check if the accessPolicy has been "
                        + "constructed correctly using IAM grammar.");
            }
            JsonNode named = principal.isObject() ? principal.path("AWS") : principal;
            for (JsonNode value : named.isArray() ? named : List.of(named)) {
                String name = value.stringValue(null);
                if (AwsArnUtils.isArn(name) && !AwsArnShapes.isAccountRoot(name)) {
                    throw invalid("Principal section of policy contains ARN instead of account ID: " + name);
                }
            }
        }
    }

    public synchronized void putDestinationPolicy(String destinationName, String accessPolicy, String region) {
        validateDestinationName(destinationName);
        requireJsonObject(accessPolicy, "accessPolicy", DESTINATION_POLICY_MAX_BYTES);
        requireAccountGrants(accessPolicy);
        String key = destinationKey(region, destinationName);
        LogDestination destination = destinations.get(key).map(CloudWatchLogsCrossAccountService::copyDestination)
                .orElseThrow(() -> invalid("The specified destination does not exist."));
        destination.setAccessPolicy(accessPolicy);
        destinations.put(key, destination);
        policyPrincipals.keep(destination.getArn(), accessPolicy);
    }

    /** Explicit account lookup never resolves through the ambient request account. */
    public synchronized LogDestination resolveDestination(String arn, String region) {
        if (!isCrossAccountDestinationArn(arn)) {
            throw destinationNotFound();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String name = parsed.resource().substring(CloudWatchLogsResourceType.DESTINATION.prefix().length());
        if (!region.equals(parsed.region()) || !parsed.accountId().matches("[0-9]{12}")
                || !regionResolver.partitionForRegion(region).equals(parsed.partition())
                || !DESTINATION_NAME.matcher(name).matches()) {
            throw destinationNotFound();
        }
        String key = destinationKey(region, name);
        Optional<LogDestination> found;
        if (destinations instanceof AccountAwareStorageBackend<?> raw) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<LogDestination> aware = (AccountAwareStorageBackend<LogDestination>) raw;
            found = aware.getForAccount(parsed.accountId(), key);
            if (found.isEmpty()) {
                found = aware.getLegacyForAccount(parsed.accountId(), key);
            }
        } else {
            found = destinations.get(key);
        }
        return found.filter(value -> arn.equals(value.getArn()) && name.equals(value.getDestinationName()))
                .map(this::shown)
                .orElseThrow(CloudWatchLogsCrossAccountService::destinationNotFound);
    }

    public synchronized PaginatedResult<LogDestination> describeDestinations(
            String prefix, Integer limit, String nextToken, String region) {
        if (prefix != null) {
            validateDestinationName(prefix);
        }
        if (limit != null && (limit < 1 || limit > 50)) {
            throw invalid("limit must be between 1 and 50.");
        }
        if (nextToken != null && nextToken.isEmpty()) {
            throw CloudWatchLogsService.invalidNextToken();
        }
        String account = regionResolver.getAccountId();
        List<LogDestination> values = destinations.scan(key -> key.startsWith(region + "::")).stream()
                .filter(value -> prefix == null || value.getDestinationName().startsWith(prefix))
                .filter(value -> regionResolver.buildArn("logs", region, account,
                        CloudWatchLogsResourceType.DESTINATION.prefix() + value.getDestinationName()).equals(value.getArn()))
                .map(this::shown).toList();
        String scope = "logs-destinations\n" + account + "\n" + region + "\n" + (prefix == null ? "" : prefix);
        return Pagination.paginateExpiring(values, LogDestination::getDestinationName,
                limit == null ? 50 : limit, nextToken, scope, clock, Duration.ofHours(24), destinationMarkers,
                ignored -> invalid("Invalid nextToken."));
    }

    /** A copy of the stored destination with its access policy as it is shown and evaluated. */
    private LogDestination shown(LogDestination stored) {
        LogDestination shown = copyDestination(stored);
        shown.setAccessPolicy(policyOf(stored));
        return shown;
    }

    private String policyOf(LogDestination destination) {
        return policyPrincipals.shown(destination.getArn(), destination.getAccessPolicy());
    }

    private static LogDestination copyDestination(LogDestination original) {
        LogDestination copy = new LogDestination();
        copy.setDestinationName(original.getDestinationName());
        copy.setTargetArn(original.getTargetArn());
        copy.setRoleArn(original.getRoleArn());
        copy.setAccessPolicy(original.getAccessPolicy());
        copy.setArn(original.getArn());
        copy.setCreationTime(original.getCreationTime());
        copy.setTags(original.getTags());

        return copy;
    }

    public synchronized AccountPolicy putAccountPolicy(String policyName, String policyDocument,
                                                        String policyType, String selectionCriteria, String scope,
                                                        String region) {
        validatePolicyName(policyName);
        if (policyType == null || !POLICY_TYPES.contains(policyType)) {
            throw invalid("policyType is invalid.");
        }
        requirePolicyDocument(policyDocument, policyType);
        if (scope != null && !"ALL".equals(scope)) {
            throw invalid("scope must be ALL.");
        }
        validateSelectionCriteria(policyType, selectionCriteria);

        String key = policyKey(region, policyType, policyName);
        validatePolicyQuota(region, policyType, policyName, selectionCriteria);

        AccountPolicy policy = accountPolicies.get(key).orElseGet(AccountPolicy::new);
        policy.setAccountId(regionResolver.getAccountId());
        policy.setPolicyName(policyName);
        policy.setPolicyDocument(policyDocument);
        policy.setPolicyType(policyType);
        policy.setSelectionCriteria(selectionCriteria);
        policy.setScope(scope == null || scope.isBlank() ? "ALL" : scope);
        policy.setLastUpdatedTime(System.currentTimeMillis());
        accountPolicies.put(key, policy);
        return policy;
    }

    /**
     * The documents of the account's data protection policies in {@code region}, at most one, which every log group
     * there has beside its own; {@code accountId} null is the calling account.
     */
    List<String> dataProtectionPolicies(String accountId, String region) {
        String prefix = policyKey(region, DATA_PROTECTION, "");
        return AccountAwareStorageBackend.scanInAccount(accountPolicies, accountId, key -> key.startsWith(prefix))
                .stream().map(AccountPolicy::getPolicyDocument).toList();
    }

    public synchronized void deleteAccountPolicy(String policyName, String policyType, String region) {
        deleteAccountPolicy(policyName, policyType, false, region);
    }

    public List<AccountPolicy> describeAccountPolicies(String policyType, String policyName, String region) {
        if (policyType == null || !POLICY_TYPES.contains(policyType)) {
            throw invalid("policyType is required and must be valid.");
        }
        List<AccountPolicy> result = accountPolicies.scan(key -> key.startsWith(region + "::" + policyType + "::")).stream()
                .filter(policy -> policyName == null || policyName.equals(policy.getPolicyName()))
                .sorted(Comparator.comparing(AccountPolicy::getPolicyName))
                .toList();
        if (policyName != null && result.isEmpty()) {
            throw new AwsException("ResourceNotFoundException", "The specified account policy does not exist.", 400);
        }
        return result;
    }

    public synchronized void deleteAccountPolicy(String policyName, String policyType, boolean dryRun,
                                                 String region) {
        validatePolicyName(policyName);
        if (policyType == null || !POLICY_TYPES.contains(policyType)) {
            throw invalid("policyType is required and must be valid.");
        }
        if (dryRun) {
            throw invalid("dryRun is valid only for RETENTION_POLICY.");
        }
        String key = policyKey(region, policyType, policyName);
        if (accountPolicies.scan(key::equals).isEmpty()) {
            throw new AwsException("ResourceNotFoundException", deleteNotFoundMessage(policyType), 400);
        }
        accountPolicies.delete(key);
    }

    private static String deleteNotFoundMessage(String policyType) {
        // AWS answers these two types with its own wording, the data protection one misspelled as sent.
        return switch (policyType) {
            case "FIELD_INDEX_POLICY" -> "Specified resource does not exist!";
            case "DATA_PROTECTION_POLICY" -> "Specified resource does not exists!";
            default -> "The specified account policy does not exist.";
        };
    }

    private void validatePolicyQuota(String region, String type, String policyName, String selectionCriteria) {
        List<AccountPolicy> others = accountPolicies.scan(key -> key.startsWith(region + "::" + type + "::")).stream()
                .filter(policy -> !policyName.equals(policy.getPolicyName()))
                .toList();
        boolean scoped = hasSelectionCriteria(selectionCriteria);

        switch (type) {
            case "DATA_PROTECTION_POLICY", "SUBSCRIPTION_FILTER_POLICY" -> {
                if (!others.isEmpty()) {
                    throw quotaExceeded(type);
                }
            }
            case "TRANSFORMER_POLICY" -> validateExclusiveScopedQuota(type, scoped, 20, others);
            case "METRIC_EXTRACTION_POLICY" -> validateExclusiveScopedQuota(type, scoped, 5, others);
            case "FIELD_INDEX_POLICY" -> validateFieldIndexQuota(selectionCriteria, others);
            default -> {
                // policyType is validated before this method is called.
            }
        }
    }

    private static void validateExclusiveScopedQuota(String type, boolean scoped, int scopedLimit,
                                                     List<AccountPolicy> others) {
        long scopedCount = others.stream()
                .filter(policy -> hasSelectionCriteria(policy.getSelectionCriteria()))
                .count();
        boolean hasUnscoped = others.stream()
                .anyMatch(policy -> !hasSelectionCriteria(policy.getSelectionCriteria()));
        if (scoped ? hasUnscoped || scopedCount >= scopedLimit : !others.isEmpty()) {
            throw quotaExceeded(type);
        }
    }

    private static void validateFieldIndexQuota(String selectionCriteria, List<AccountPolicy> others) {
        FieldIndexScope requestedScope = fieldIndexScope(selectionCriteria);
        long prefixCount = others.stream()
                .filter(policy -> fieldIndexScope(policy.getSelectionCriteria()) == FieldIndexScope.PREFIX)
                .count();
        long dataSourceCount = others.stream()
                .filter(policy -> fieldIndexScope(policy.getSelectionCriteria()) == FieldIndexScope.DATA_SOURCE)
                .count();
        boolean hasGlobal = others.stream()
                .anyMatch(policy -> fieldIndexScope(policy.getSelectionCriteria()) == FieldIndexScope.GLOBAL);

        boolean exceeded = switch (requestedScope) {
            case GLOBAL -> hasGlobal || prefixCount > 0;
            case PREFIX -> hasGlobal || prefixCount >= 20;
            case DATA_SOURCE -> dataSourceCount >= 20;
        };
        if (exceeded) {
            throw quotaExceeded("FIELD_INDEX_POLICY");
        }
    }

    private static boolean hasSelectionCriteria(String selectionCriteria) {
        return selectionCriteria != null && !selectionCriteria.isBlank();
    }

    private static FieldIndexScope fieldIndexScope(String selectionCriteria) {
        if (!hasSelectionCriteria(selectionCriteria)) {
            return FieldIndexScope.GLOBAL;
        }
        String operators = fieldIndexOperators(selectionCriteria);
        if (operators.contains("DataSourceName") && operators.contains("DataSourceType")) {
            return FieldIndexScope.DATA_SOURCE;
        }
        return FieldIndexScope.PREFIX;
    }

    private static String fieldIndexOperators(String selectionCriteria) {
        return QUOTED_SELECTION_VALUE.matcher(selectionCriteria).replaceAll("");
    }

    private static AwsException quotaExceeded(String policyType) {
        return new AwsException("LimitExceededException",
                "The account policy quota for " + policyType + " has been exceeded.", 400);
    }

    private void validateSelectionCriteria(String policyType, String selectionCriteria) {
        if (selectionCriteria == null || selectionCriteria.isBlank()) {
            return;
        }
        if (selectionCriteria.getBytes(StandardCharsets.UTF_8).length > SELECTION_CRITERIA_MAX_BYTES) {
            throw invalid("selectionCriteria exceeds 25 KB.");
        }
        switch (policyType) {
            case "DATA_PROTECTION_POLICY" ->
                    throw invalid("selectionCriteria is not supported for data protection policies.");
            case "METRIC_EXTRACTION_POLICY" -> validateMetricSelectionCriteria(selectionCriteria);
            case "SUBSCRIPTION_FILTER_POLICY" -> {
                if (!selectionCriteria.matches("\\s*LogGroupName\\s+NOT\\s+IN\\s*\\[.*]\\s*")) {
                    throw invalid("Subscription filter selectionCriteria must use LogGroupName NOT IN [...].");
                }
            }
            case "TRANSFORMER_POLICY" -> {
                if (!selectionCriteria.contains("LogGroupNamePrefix")) {
                    throw invalid("Transformer selectionCriteria must use LogGroupNamePrefix.");
                }
            }
            case "FIELD_INDEX_POLICY" -> {
                String operators = fieldIndexOperators(selectionCriteria);
                boolean prefix = operators.contains("LogGroupNamePrefix");
                boolean dataSourceName = operators.contains("DataSourceName");
                boolean dataSourceType = operators.contains("DataSourceType");
                boolean prefixOnly = prefix && !dataSourceName && !dataSourceType;
                boolean dataSourcePairOnly = !prefix && dataSourceName && dataSourceType;
                if (!prefixOnly && !dataSourcePairOnly) {
                    throw invalid("Field index selectionCriteria must use either LogGroupNamePrefix or DataSourceName and DataSourceType.");
                }
            }
            default -> throw invalid("policyType is invalid.");
        }
    }

    private void validateMetricSelectionCriteria(String selectionCriteria) {
        Matcher matcher = METRIC_SELECTION_CRITERIA.matcher(selectionCriteria);
        if (!matcher.matches()) {
            throw invalid("Metric extraction selectionCriteria must use LogGroupName or LogGroupNamePrefix with IN or NOT IN.");
        }
        try {
            JsonNode values = objectMapper.readTree(matcher.group(3));
            if (!values.isArray() || values.isEmpty() || values.size() > 50) {
                throw invalid("Metric extraction selectionCriteria must contain between 1 and 50 values.");
            }
            for (JsonNode value : values) {
                if (!value.isString() || value.stringValue(null).isBlank()) {
                    throw invalid("Metric extraction selectionCriteria values must be non-empty strings.");
                }
            }
        } catch (AwsException e) {
            throw e;
        } catch (Exception e) {
            throw invalid("Metric extraction selectionCriteria must contain a valid JSON string array.");
        }
    }

    private enum FieldIndexScope {
        GLOBAL,
        PREFIX,
        DATA_SOURCE
    }

    private void requireJsonObject(String value, String field, int maxBytes) {
        JsonNode document = parseJson(value, field, maxBytes, true);
        if (!document.isObject()) {
            throw invalid(field + " must contain a JSON object.");
        }
    }

    private void requirePolicyDocument(String value, String policyType) {
        if (DATA_PROTECTION.equals(policyType)) {
            DataProtectionPolicyDocument.requested(value);
            return;
        }
        JsonNode document = parseJson(value, "policyDocument", ACCOUNT_POLICY_MAX_CHARS, false);
        if ("TRANSFORMER_POLICY".equals(policyType)) {
            if (!document.isArray() && !document.isObject()) {
                throw invalid("policyDocument must contain a JSON object or processor array.");
            }
            return;
        }
        if (!document.isObject()) {
            throw invalid("policyDocument must contain a JSON object.");
        }
    }

    private JsonNode parseJson(String value, String field, int max, boolean countUtf8Bytes) {
        if (value == null || value.isBlank()) {
            throw invalid(field + " is required.");
        }
        int size = countUtf8Bytes ? value.getBytes(StandardCharsets.UTF_8).length : value.length();
        if (size > max) {
            throw invalid(field + " exceeds the maximum size.");
        }
        try {
            return objectMapper.readTree(value);
        } catch (Exception e) {
            throw invalid(field + " must contain valid JSON.");
        }
    }

    private static void validateDestinationName(String value) {
        if (value == null || !DESTINATION_NAME.matcher(value).matches()) {
            throw invalid("destinationName is invalid.");
        }
    }
    private static void validatePolicyName(String value) {
        if (value == null || value.isBlank() || value.startsWith("aws/") || value.length() > 256) {
            throw invalid("policyName is invalid.");
        }
    }
    private static void requireArn(String value, String field) {
        if (!AwsArnUtils.looksLikeArn(value) || value.length() < 10) {
            throw invalid(field + " must be a valid ARN.");
        }
    }
    private static String destinationKey(String region, String name) { return region + "::" + name; }
    private static String policyKey(String region, String type, String name) { return region + "::" + type + "::" + name; }
    private static AwsException invalid(String message) { return new AwsException("InvalidParameterException", message, 400); }
}
