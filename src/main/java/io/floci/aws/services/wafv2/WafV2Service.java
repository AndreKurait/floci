package io.floci.aws.services.wafv2;

import io.floci.aws.core.common.ArnResourcePrefix;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsPartition;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.iam.StoredPolicyPrincipals;
import io.floci.aws.services.wafv2.model.IpSet;
import io.floci.aws.services.wafv2.model.RegexPatternSet;
import io.floci.aws.services.wafv2.model.RuleGroup;
import io.floci.aws.services.wafv2.model.WafV2Resource;
import io.floci.aws.services.wafv2.model.WebAcl;
import io.floci.core.storage.StorageBackend;
import jakarta.annotation.PostConstruct;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.net.Inet4Address;
import java.net.InetAddress;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * WAF v2 management-plane business logic. Resources are stored by Region, Scope and Id: WAF v2 is Regional, a
 * {@code CLOUDFRONT}-scoped resource living in the partition's CloudFront Region, which its ARN names. Get, update,
 * and delete operations also validate Name.
 * Updates/deletes enforce the LockToken optimistic-concurrency contract.
 * Recursive rule structures are stored opaquely as raw JSON.
 */
@ApplicationScoped
public class WafV2Service {

    // The service's own monitor is the one lock of a stored resource's writes: the tag writes, the updates and the
    // deletes of web ACLs, IP sets, regex pattern sets and rule groups, so a failed tag store's restore never
    // overwrites a committed change and an update never stores tags a tag write has not yet had accepted. It is a
    // leaf: nothing is locked while it is held but the stores.

    private static final int MAX_TAGS = 50;
    private static final int MAX_TAG_KEY_LENGTH = 128;
    private static final int MAX_TAG_VALUE_LENGTH = 256;
    private static final Pattern TAG_PATTERN = Pattern.compile("^[\\p{L}\\p{Z}\\p{N}_.:/=+\\-@]*$");
    private static final int MAX_LOGGING_FILTERS = 100;
    private static final int MAX_FILTER_CONDITIONS = 100;
    private static final int MAX_REDACTED_FIELDS = 100;
    private static final int MAX_HEADER_NAME_LENGTH = 40;
    private static final int MAX_LABEL_NAME_LENGTH = 1024;
    private static final Pattern LABEL_NAME_PATTERN = Pattern.compile("[0-9A-Za-z_\\-:]+");
    private static final Set<String> LOG_BEHAVIORS = Set.of("KEEP", "DROP");
    private static final Set<String> FILTER_REQUIREMENTS = Set.of("MEETS_ALL", "MEETS_ANY");
    private static final Set<String> CONDITION_ACTIONS =
            Set.of("ALLOW", "BLOCK", "COUNT", "CAPTCHA", "CHALLENGE", "EXCLUDED_AS_COUNT");
    private static final Set<String> REDACTABLE_FIELDS = Set.of("UriPath", "QueryString", "SingleHeader", "Method");
    private static final Set<String> ANALYTICS_MODES = Set.of("CROSS_REGION", "DISABLED");
    private static final Set<String> ALB_LOW_REPUTATION_MODES = Set.of("ACTIVE_UNDER_DDOS", "ALWAYS_ON");
    private static final Set<String> CURRENCY_MODES = Set.of("REAL", "TEST");
    private static final int MAX_APPLICATION_ATTRIBUTES = 10;
    private static final int MAX_ATTRIBUTE_VALUES = 10;
    private static final Pattern ATTRIBUTE_PATTERN = Pattern.compile("[\\w\\-]{1,64}");

    /** Separates a key's Region from the {@code Scope:Id} part. */
    private static final String KEY_SEPARATOR = "::";

    private final AccountAwareStorageBackend<WebAcl> webAclStore;
    private final AccountAwareStorageBackend<IpSet> ipSetStore;
    private final AccountAwareStorageBackend<RegexPatternSet> regexStore;
    private final AccountAwareStorageBackend<RuleGroup> ruleGroupStore;
    private final StorageBackend<String, String> loggingStore;
    private final StorageBackend<String, String> associationStore;
    private final StorageBackend<String, String> policyStore;
    private final RegionResolver regionResolver;
    private final ObjectMapper objectMapper;
    private StoredPolicyPrincipals policyPrincipals = StoredPolicyPrincipals.NONE;

    @Inject
    public WafV2Service(StorageFactory storageFactory, RegionResolver regionResolver,
                        ObjectMapper objectMapper) {
        this.webAclStore = storageFactory.create("wafv2", "wafv2-webacls.json",
                new TypeReference<Map<String, WebAcl>>() {});
        this.ipSetStore = storageFactory.create("wafv2", "wafv2-ipsets.json",
                new TypeReference<Map<String, IpSet>>() {});
        this.regexStore = storageFactory.create("wafv2", "wafv2-regex-sets.json",
                new TypeReference<Map<String, RegexPatternSet>>() {});
        this.ruleGroupStore = storageFactory.create("wafv2", "wafv2-rule-groups.json",
                new TypeReference<Map<String, RuleGroup>>() {});
        this.loggingStore = storageFactory.create("wafv2", "wafv2-logging.json",
                new TypeReference<Map<String, String>>() {});
        this.associationStore = storageFactory.create("wafv2", "wafv2-associations.json",
                new TypeReference<Map<String, String>>() {});
        this.policyStore = storageFactory.create("wafv2", "wafv2-policies.json",
                new TypeReference<Map<String, String>>() {});
        this.regionResolver = regionResolver;
        this.objectMapper = objectMapper;
    }

    @Inject
    void policyPrincipals(StoredPolicyPrincipals policyPrincipals) {
        this.policyPrincipals = policyPrincipals;
    }

    /**
     * Moves the web ACLs, IP sets, regex pattern sets and rule groups stored before they were keyed by Region, in
     * every account, from {@code Scope:Id} onto the key of the Region they live in: the one their ARN names for a
     * {@code REGIONAL} resource, that Region's partition's CloudFront Region for a {@code CLOUDFRONT} one, and the
     * default Region for a resource without an ARN, so each is listed and found again.
     */
    @PostConstruct
    void migrateLegacyKeys() {
        webAclStore.migrateLegacyEntriesInAllAccounts(k -> !k.contains(KEY_SEPARATOR), this::keyOf);
        ipSetStore.migrateLegacyEntriesInAllAccounts(k -> !k.contains(KEY_SEPARATOR), this::keyOf);
        regexStore.migrateLegacyEntriesInAllAccounts(k -> !k.contains(KEY_SEPARATOR), this::keyOf);
        ruleGroupStore.migrateLegacyEntriesInAllAccounts(k -> !k.contains(KEY_SEPARATOR), this::keyOf);
    }


    // ──────────────────────────── Web ACL ────────────────────────────

    public synchronized WebAcl createWebAcl(WebAcl acl, String scope, String name, String region) {
        validateScope(scope, region);
        requireName("CreateWebACL", name);
        if (findByName(webAclStore, scope, name, region) != null) {
            throw new AwsException("WAFDuplicateItemException",
                    "AWS WAF couldn't perform the operation because some resource "
                            + "in your request is a duplicate of an existing one.", 400);
        }
        validateTags(acl.getTags());
        requireWebAclSettings(acl);
        acl.setId(UUID.randomUUID().toString());
        acl.setName(name);
        acl.setScope(scope);
        acl.setRegion(region);
        acl.setLockToken(UUID.randomUUID().toString());
        acl.setCreationTime(Instant.now());
        acl.setCapacity(computeCapacity(acl.getRules()));
        acl.setLabelNamespace("awswaf:" + regionResolver.getAccountId() + ":webacl:" + name + ":");
        acl.setArn(buildArn(scope, WafV2ResourceType.WEB_ACL, name, acl.getId(), region));
        webAclStore.put(key(scope, acl.getId(), region), acl);
        return acl;
    }

    public WebAcl getWebAcl(String arn) {
        return requireArn(webAclStore, arn);
    }

    public WebAcl getWebAcl(String scope, String id, String name) {
        return require(webAclStore, scope, id, name);
    }

    public synchronized String updateWebAcl(WebAcl changes, String scope, String id, String name, String lockToken) {
        WebAcl existing = require(webAclStore, scope, id, name);
        checkLock(existing.getLockToken(), lockToken);
        requireWebAclSettings(changes);
        checkApplicationConfigUnchanged(existing.getApplicationConfig(), changes.getApplicationConfig());
        existing.setDescription(changes.getDescription());
        existing.setDefaultAction(changes.getDefaultAction());
        existing.setRules(changes.getRules());
        existing.setVisibilityConfig(changes.getVisibilityConfig());
        existing.setCustomResponseBodies(changes.getCustomResponseBodies());
        existing.setCaptchaConfig(changes.getCaptchaConfig());
        existing.setChallengeConfig(changes.getChallengeConfig());
        existing.setTokenDomains(changes.getTokenDomains());
        existing.setAssociationConfig(changes.getAssociationConfig());
        existing.setDataProtectionConfig(changes.getDataProtectionConfig());
        existing.setOnSourceDDoSProtectionConfig(changes.getOnSourceDDoSProtectionConfig());
        if (changes.getApplicationConfig() != null) {
            existing.setApplicationConfig(changes.getApplicationConfig());
        }
        existing.setMonetizationConfig(changes.getMonetizationConfig());
        existing.setAnalyticsConfig(changes.getAnalyticsConfig());
        existing.setCapacity(computeCapacity(changes.getRules()));
        return rotate(existing, webAclStore);
    }

    /**
     * Refuses an {@code AnalyticsConfig}, {@code ApplicationConfig}, {@code MonetizationConfig} or
     * {@code OnSourceDDoSProtectionConfig} that names a value outside the documented ones, before a web ACL is
     * created or changed, so the API and a stack refuse the same input. A member that is not set passes.
     */
    private void requireWebAclSettings(WebAcl acl) {
        JsonNode analytics = parseConfig(acl.getAnalyticsConfig());
        if (isSet(analytics)) {
            requireMember("ANALYTICS_CONFIG", "Mode", analytics.path("Mode"), ANALYTICS_MODES);
        }
        JsonNode onSource = parseConfig(acl.getOnSourceDDoSProtectionConfig());
        if (isSet(onSource)) {
            requireMember("ON_SOURCE_DDOS_PROTECTION_CONFIG", "ALBLowReputationMode",
                    onSource.path("ALBLowReputationMode"), ALB_LOW_REPUTATION_MODES);
        }
        requireCurrencyMode(acl.getMonetizationConfig());
        JsonNode application = parseConfig(acl.getApplicationConfig());
        if (isSet(application)) {
            requireApplicationAttributes(application.path("Attributes"));
        }
    }

    private void requireCurrencyMode(String monetizationConfig) {
        JsonNode monetization = parseConfig(monetizationConfig);
        if (monetization.has("CurrencyMode")) {
            requireMember("MONETIZATION_CONFIG", "CurrencyMode", monetization.path("CurrencyMode"), CURRENCY_MODES);
        }
    }

    /** The stored JSON of a setting, a missing node when it is not set and an empty object when it is not JSON. */
    private JsonNode parseConfig(String rawJson) {
        if (rawJson == null) {
            return objectMapper.missingNode();
        }
        try {
            return objectMapper.readTree(rawJson);
        } catch (JacksonException ignored) {
            // a template can hand a plain string where an object belongs: the checks then find no member
            return objectMapper.createObjectNode();
        }
    }

    private static void requireApplicationAttributes(JsonNode attributes) {
        requireSized("APPLICATION_CONFIG", "Attributes", attributes, MAX_APPLICATION_ATTRIBUTES);
        for (JsonNode attribute : attributes) {
            requireAttributeText(attribute.path("Name"), "Name");
            JsonNode values = attribute.path("Values");
            requireSized("APPLICATION_CONFIG", "Values", values, MAX_ATTRIBUTE_VALUES);
            for (JsonNode value : values) {
                requireAttributeText(value, "Values");
            }
        }
    }

    private static void requireAttributeText(JsonNode node, String member) {
        String text = stringOf(node);
        if (text == null || !ATTRIBUTE_PATTERN.matcher(text).matches()) {
            throw invalidParameter("APPLICATION_CONFIG", member + "=" + text,
                    "must be 1 to 64 letters, digits, underscores or hyphens.");
        }
    }

    /** UpdateWebACL keeps an omitted ApplicationConfig and refuses one that changes the stored entries. */
    private void checkApplicationConfigUnchanged(String stored, String requested) {
        if (stored != null && requested != null
                && !parseConfig(stored).equals(parseConfig(requested))) {
            throw new AwsException("WAFInvalidParameterException",
                    "ApplicationConfig entries must match the existing values.", 400);
        }
    }

    public synchronized void deleteWebAcl(String scope, String id, String name, String lockToken) {
        WebAcl existing = require(webAclStore, scope, id, name);
        checkLock(existing.getLockToken(), lockToken);
        boolean associated = associationStore.scan(k -> true).stream()
                .anyMatch(arn -> arn.equals(existing.getArn()));
        if (associated) {
            throw new AwsException("WAFAssociatedItemException",
                    "AWS WAF couldn't perform the operation because your resource is "
                            + "associated with one or more web requests sources.", 400);
        }
        webAclStore.delete(keyOf(existing));
    }

    /** What a list marker is bound to, so one issued for another account, Region or scope is refused. */
    public String pageScope(String scope) {
        validateScope(scope);
        return regionResolver.getAccountId() + ":" + homeRegion(scope, regionResolver.getRegion()) + ":" + scope;
    }

    public List<WebAcl> listWebAcls(String scope) {
        validateScope(scope);
        return listByScope(webAclStore, scope);
    }

    // ──────────────────────────── IP set ────────────────────────────

    public IpSet createIpSet(IpSet ipSet, String scope, String name, String region) {
        validateScope(scope, region);
        requireName("CreateIPSet", name);
        if (findByName(ipSetStore, scope, name, region) != null) {
            throw new AwsException("WAFDuplicateItemException", "Duplicate IPSet name: " + name, 400);
        }
        validateTags(ipSet.getTags());
        validateAddresses(ipSet.getAddresses(), ipSet.getIpAddressVersion());
        ipSet.setId(UUID.randomUUID().toString());
        ipSet.setName(name);
        ipSet.setScope(scope);
        ipSet.setRegion(region);
        ipSet.setLockToken(UUID.randomUUID().toString());
        ipSet.setArn(buildArn(scope, WafV2ResourceType.IP_SET, name, ipSet.getId(), region));
        ipSetStore.put(key(scope, ipSet.getId(), region), ipSet);
        return ipSet;
    }

    public IpSet getIpSet(String scope, String id, String name) {
        return require(ipSetStore, scope, id, name);
    }

    public synchronized String updateIpSet(String scope, String id, String description,
                              List<String> addresses, String name, String lockToken) {
        IpSet existing = require(ipSetStore, scope, id, name);
        checkLock(existing.getLockToken(), lockToken);
        validateAddresses(addresses, existing.getIpAddressVersion());
        existing.setDescription(description);
        existing.setAddresses(addresses);
        return rotate(existing, ipSetStore);
    }

    public synchronized void deleteIpSet(String scope, String id, String name, String lockToken) {
        IpSet existing = require(ipSetStore, scope, id, name);
        checkLock(existing.getLockToken(), lockToken);
        requireUnreferenced(existing);
        ipSetStore.delete(keyOf(existing));
    }

    public List<IpSet> listIpSets(String scope) {
        validateScope(scope);
        return listByScope(ipSetStore, scope);
    }

    // ──────────────────────────── Regex pattern set ────────────────────────────

    public RegexPatternSet createRegexPatternSet(RegexPatternSet set, String scope, String name, String region) {
        validateScope(scope, region);
        requireName("CreateRegexPatternSet", name);
        if (findByName(regexStore, scope, name, region) != null) {
            throw new AwsException("WAFDuplicateItemException", "Duplicate RegexPatternSet name: " + name, 400);
        }
        validateTags(set.getTags());
        set.setId(UUID.randomUUID().toString());
        set.setName(name);
        set.setScope(scope);
        set.setRegion(region);
        set.setLockToken(UUID.randomUUID().toString());
        set.setArn(buildArn(scope, WafV2ResourceType.REGEX_PATTERN_SET, name, set.getId(), region));
        regexStore.put(key(scope, set.getId(), region), set);
        return set;
    }

    public RegexPatternSet getRegexPatternSet(String scope, String id, String name) {
        return require(regexStore, scope, id, name);
    }

    public synchronized String updateRegexPatternSet(String scope, String id, String description,
                                        List<String> regexList, String name, String lockToken) {
        RegexPatternSet existing = require(regexStore, scope, id, name);
        checkLock(existing.getLockToken(), lockToken);
        existing.setDescription(description);
        existing.setRegularExpressionList(regexList);
        return rotate(existing, regexStore);
    }

    public synchronized void deleteRegexPatternSet(String scope, String id, String name, String lockToken) {
        RegexPatternSet existing = require(regexStore, scope, id, name);
        checkLock(existing.getLockToken(), lockToken);
        requireUnreferenced(existing);
        regexStore.delete(keyOf(existing));
    }

    public List<RegexPatternSet> listRegexPatternSets(String scope) {
        validateScope(scope);
        return listByScope(regexStore, scope);
    }

    // ──────────────────────────── Rule group ────────────────────────────

    public synchronized RuleGroup createRuleGroup(RuleGroup group, String scope, String name, String region) {
        validateScope(scope, region);
        requireName("CreateRuleGroup", name);
        if (findByName(ruleGroupStore, scope, name, region) != null) {
            throw new AwsException("WAFDuplicateItemException", "Duplicate RuleGroup name: " + name, 400);
        }
        validateTags(group.getTags());
        requireCurrencyMode(group.getMonetizationConfig());
        group.setId(UUID.randomUUID().toString());
        group.setName(name);
        group.setScope(scope);
        group.setRegion(region);
        group.setLockToken(UUID.randomUUID().toString());
        group.setLabelNamespace("awswaf:" + regionResolver.getAccountId() + ":rulegroup:" + name + ":");
        group.setArn(buildArn(scope, WafV2ResourceType.RULE_GROUP, name, group.getId(), region));
        ruleGroupStore.put(key(scope, group.getId(), region), group);
        return group;
    }

    public RuleGroup getRuleGroup(String arn) {
        return requireArn(ruleGroupStore, arn);
    }

    public RuleGroup getRuleGroup(String scope, String id, String name) {
        return require(ruleGroupStore, scope, id, name);
    }

    public synchronized String updateRuleGroup(RuleGroup changes, String scope, String id, String name, String lockToken) {
        RuleGroup existing = require(ruleGroupStore, scope, id, name);
        checkLock(existing.getLockToken(), lockToken);
        requireCurrencyMode(changes.getMonetizationConfig());
        existing.setDescription(changes.getDescription());
        existing.setRules(changes.getRules());
        existing.setVisibilityConfig(changes.getVisibilityConfig());
        existing.setCustomResponseBodies(changes.getCustomResponseBodies());
        existing.setMonetizationConfig(changes.getMonetizationConfig());
        return rotate(existing, ruleGroupStore);
    }

    public synchronized void deleteRuleGroup(String scope, String id, String name, String lockToken) {
        RuleGroup existing = require(ruleGroupStore, scope, id, name);
        checkLock(existing.getLockToken(), lockToken);
        requireUnreferenced(existing);
        ruleGroupStore.delete(keyOf(existing));
    }

    public List<RuleGroup> listRuleGroups(String scope) {
        validateScope(scope);
        return listByScope(ruleGroupStore, scope);
    }

    public long checkCapacity(String rulesJson) {
        return computeCapacity(rulesJson);
    }

    // ──────────────────────────── Association ────────────────────────────

    public void associateWebAcl(String webAclArn, String resourceArn) {
        WebAcl acl = webAclArn == null ? null : scanArn(webAclStore, webAclArn);
        if (acl == null) {
            throw nonexistentItem();
        }
        if (AwsArnUtils.isArnFor(resourceArn, "amplify", "apps") && !("CLOUDFRONT".equals(acl.getScope())
                && AwsArnUtils.parse(resourceArn).partition().equals(AwsArnUtils.parse(webAclArn).partition()))) {
            // The CloudFront of its own partition is in front of an app, so no other web ACL fits it.
            throw new AwsException("WAFInvalidParameterException",
                    "The resource is not supported in current region", 400);
        }
        associationStore.put(resourceArn, webAclArn);
    }

    /** The web ACL {@code resourceArn} is associated with, whichever Region asks, for the service that has it. */
    public Optional<String> associatedWebAclArn(String resourceArn) {
        return associationStore.get(resourceArn);
    }

    /** Drops the association of a resource that is deleted, which would keep its web ACL from being deleted. */
    public void releaseResource(String resourceArn) {
        associationStore.delete(resourceArn);
    }

    /** Removes the association of {@code resourceArn}, if its web ACL is one the request's Region reaches. */
    public void disassociateWebAcl(String resourceArn) {
        if (resourceArn != null && associationStore.get(resourceArn).filter(this::reachable).isPresent()) {
            associationStore.delete(resourceArn);
        }
    }

    public WebAcl getWebAclForResource(String resourceArn) {
        String webAclArn = associationStore.get(resourceArn).orElse(null);
        if (webAclArn == null) {
            return null;
        }
        return scanArn(webAclStore, webAclArn);
    }

    /**
     * Whether {@code webAclArn} names a {@code CLOUDFRONT}-scope web ACL of the request's account that the request
     * reaches, the only kind a CloudFront distribution tenant can use.
     */
    public boolean cloudFrontWebAclExists(String webAclArn) {
        WebAcl acl = webAclArn == null ? null : scanArn(webAclStore, webAclArn);
        return acl != null && "CLOUDFRONT".equals(acl.getScope());
    }

    public List<String> listResourcesForWebAcl(String webAclArn) {
        List<String> resources = new ArrayList<>();
        if (!reachable(webAclArn)) {
            return resources;
        }
        for (String resourceArn : associationStore.keys()) {
            associationStore.get(resourceArn)
                    .filter(webAclArn::equals)
                    .ifPresent(a -> resources.add(resourceArn));
        }
        return resources;
    }

    // ──────────────────────────── Logging ────────────────────────────

    public String putLoggingConfiguration(String resourceArn, String loggingConfigJson) {
        if (resourceArn == null || scanArn(webAclStore, resourceArn) == null) {
            throw nonexistentItem();
        }
        JsonNode config = objectMapper.readTree(loggingConfigJson);
        requireLoggingSettings(config.path("LoggingFilter"), config.path("RedactedFields"));
        loggingStore.put(resourceArn, loggingConfigJson);
        return loggingConfigJson;
    }

    /**
     * Refuses a {@code LoggingFilter} or {@code RedactedFields} that {@code PutLoggingConfiguration} would reject,
     * also called by {@code WafV2CfnProvisioner} so a template fails before it touches the stored configuration.
     * A member that is absent or null is not set and passes.
     */
    public static void requireLoggingSettings(JsonNode loggingFilter, JsonNode redactedFields) {
        if (isSet(loggingFilter)) {
            requireLoggingFilter(loggingFilter);
        }
        if (isSet(redactedFields)) {
            requireRedactedFields(redactedFields);
        }
    }

    private static void requireLoggingFilter(JsonNode loggingFilter) {
        if (!loggingFilter.isObject()) {
            throw invalidParameter("LOGGING_FILTER", "LoggingFilter", "must be an object.");
        }
        requireMember("LOGGING_FILTER", "DefaultBehavior", loggingFilter.path("DefaultBehavior"), LOG_BEHAVIORS);
        JsonNode filters = loggingFilter.path("Filters");
        requireSized("LOGGING_FILTER", "Filters", filters, MAX_LOGGING_FILTERS);
        for (JsonNode filter : filters) {
            requireMember("LOGGING_FILTER", "Behavior", filter.path("Behavior"), LOG_BEHAVIORS);
            requireMember("LOGGING_FILTER", "Requirement", filter.path("Requirement"), FILTER_REQUIREMENTS);
            JsonNode conditions = filter.path("Conditions");
            requireSized("FILTER_CONDITION", "Conditions", conditions, MAX_FILTER_CONDITIONS);
            for (JsonNode condition : conditions) {
                requireFilterCondition(condition);
            }
        }
    }

    private static void requireFilterCondition(JsonNode condition) {
        boolean action = isSet(condition.path("ActionCondition"));
        boolean label = isSet(condition.path("LabelNameCondition"));
        if (action == label) {
            throw invalidParameter("FILTER_CONDITION", condition.toString(),
                    "must hold exactly one of ActionCondition and LabelNameCondition.");
        }
        if (action) {
            requireMember("FILTER_CONDITION", "Action", condition.path("ActionCondition").path("Action"),
                    CONDITION_ACTIONS);
            return;
        }
        String labelName = stringOf(condition.path("LabelNameCondition").path("LabelName"));
        if (labelName == null || labelName.length() > MAX_LABEL_NAME_LENGTH
                || !LABEL_NAME_PATTERN.matcher(labelName).matches()) {
            throw invalidParameter("FILTER_CONDITION", String.valueOf(labelName),
                    "LabelName must be 1 to 1024 letters, digits, underscores, hyphens or colons.");
        }
    }

    private static void requireRedactedFields(JsonNode redactedFields) {
        if (!redactedFields.isArray() || redactedFields.size() > MAX_REDACTED_FIELDS) {
            throw invalidParameter("FIELD_TO_MATCH", "RedactedFields",
                    "must be a list of at most " + MAX_REDACTED_FIELDS + " fields.");
        }
        for (JsonNode field : redactedFields) {
            requireRedactableField(field);
        }
    }

    private static void requireRedactableField(JsonNode field) {
        if (!field.isObject() || field.size() != 1
                || !REDACTABLE_FIELDS.contains(field.propertyNames().iterator().next())) {
            throw invalidParameter("FIELD_TO_MATCH", field.toString(),
                    "a redacted field must be exactly one of UriPath, QueryString, SingleHeader and Method.");
        }
        JsonNode header = field.path("SingleHeader");
        if (!header.isMissingNode()) {
            String name = stringOf(header.path("Name"));
            if (name == null || name.isBlank() || name.length() > MAX_HEADER_NAME_LENGTH) {
                throw invalidParameter("SINGLE_HEADER", String.valueOf(name),
                        "the header name must be 1 to 40 characters.");
            }
        }
    }

    private static boolean isSet(JsonNode node) {
        return !node.isMissingNode() && !node.isNull();
    }

    private static String stringOf(JsonNode node) {
        return node.isString() ? node.asString("") : null;
    }

    private static void requireMember(String field, String member, JsonNode value, Set<String> allowed) {
        String text = stringOf(value);
        if (text == null || !allowed.contains(text)) {
            throw invalidParameter(field, member + "=" + text, "must be one of " + new TreeSet<>(allowed) + ".");
        }
    }

    private static void requireSized(String field, String member, JsonNode list, int max) {
        if (!list.isArray() || list.isEmpty() || list.size() > max) {
            throw invalidParameter(field, member, "must be a list of 1 to " + max + " items.");
        }
    }

    public String getLoggingConfiguration(String resourceArn) {
        return loggingStore.get(resourceArn).filter(stored -> reachable(resourceArn)).orElseThrow(() -> new AwsException(
                "WAFNonexistentItemException", "No logging configuration for: " + resourceArn, 400));
    }

    public void deleteLoggingConfiguration(String resourceArn) {
        if (reachable(resourceArn)) {
            loggingStore.delete(resourceArn);
        }
    }

    /** The logging configurations of the web ACLs of {@code scope} in the request's Region. */
    public List<String> listLoggingConfigurations(String scope) {
        validateScope(scope);
        String prefix = "CLOUDFRONT".equals(scope) ? WafV2Scope.CLOUDFRONT.prefix() : WafV2Scope.REGIONAL.prefix();
        return new ArrayList<>(loggingStore.scan(arn -> reachableArn(arn)
                .filter(parsed -> parsed.resource().startsWith(prefix)).isPresent()));
    }

    // ──────────────────────────── Permission policy ────────────────────────────

    /** Puts the policy of a rule group the request's Region reaches: AWS shares rule groups this way. */
    public void putPermissionPolicy(String resourceArn, String policy) {
        if (resourceArn == null || scanArn(ruleGroupStore, resourceArn) == null) {
            throw nonexistentItem();
        }
        policyStore.put(resourceArn, policy);
        policyPrincipals.keep(resourceArn, policy);
    }

    /**
     * The permission policy of the rule group {@code arn} names, read in the account the ARN names, whichever account
     * asks: the one that shares the rule group with other accounts; empty for another ARN or a rule group with none.
     */
    public Optional<String> storedPermissionPolicy(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "wafv2")) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(policyStore, AwsArnUtils.parse(arn).accountId(), arn)
                .map(policy -> policyPrincipals.shown(arn, policy));
    }

    public String getPermissionPolicy(String resourceArn) {
        return policyStore.get(resourceArn).filter(stored -> reachable(resourceArn))
                .map(policy -> policyPrincipals.shown(resourceArn, policy))
                .orElseThrow(() -> new AwsException("WAFNonexistentItemException", "No policy for: " + resourceArn,
                        400));
    }

    public void deletePermissionPolicy(String resourceArn) {
        if (reachable(resourceArn)) {
            policyStore.delete(resourceArn);
            policyPrincipals.keep(resourceArn, null);
        }
    }

    // ──────────────────────────── Tags ────────────────────────────

    public Map<String, String> listTagsForResource(String resourceArn) {
        return taggable(resourceArn).getTags();
    }

    public synchronized void tagResource(String resourceArn, Map<String, String> tags) {
        validateTags(tags);
        WafV2Resource resource = taggable(resourceArn);
        Map<String, String> previous = resource.getTags();
        Map<String, String> merged = TagCommits.with(previous, tags);
        requireTagCount(SystemTags.counted(merged));
        resource.setTags(merged);
        TagCommits.commit(() -> persistTagged(resource), previous, resource::setTags);
    }

    public synchronized void untagResource(String resourceArn, List<String> keys) {
        keys.forEach(key -> requireValidTagKey(key, "TAG_KEYS"));
        WafV2Resource resource = taggable(resourceArn);
        Map<String, String> previous = resource.getTags();
        resource.setTags(TagCommits.without(previous, keys));
        TagCommits.commit(() -> persistTagged(resource), previous, resource::setTags);
    }

    // ──────────────────────────── What IAM reads ────────────────────────────

    /**
     * The tags WAF v2 keeps on the web ACL, IP set, regex pattern set or rule group {@code arn} names, read in the
     * account, Region and scope the ARN names without moving it and matched on the whole ARN, as ListTagsForResource
     * lists them; none for an ARN naming nothing it keeps. IAM reads them for an {@code aws:ResourceTag} condition.
     */
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "wafv2")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String[] path = parsed.resource().split("/", -1);
        if (path.length != 4 || !WafV2Scope.REGIONAL.stem().equals(path[0]) && !WafV2Scope.CLOUDFRONT.stem().equals(path[0])) {
            return Map.of();
        }
        WafV2ResourceType type = ArnResourcePrefix.forStem(WafV2ResourceType.values(), path[1]);
        if (type == null) {
            return Map.of();
        }
        String key;
        try {
            key = key(WafV2Scope.CLOUDFRONT.stem().equals(path[0]) ? "CLOUDFRONT" : "REGIONAL", path[3], parsed.region());
        } catch (AwsException e) {
            return Map.of();
        }
        return AccountAwareStorageBackend.readInAccount(storeOf(type), parsed.accountId(), key)
                .filter(resource -> arn.equals(resource.getArn()) && resource.getTags() != null)
                .<Map<String, String>>map(resource -> new LinkedHashMap<>(resource.getTags()))
                .orElse(Map.of());
    }

    // ──────────────────────────── Helpers ────────────────────────────

    private WafV2Resource taggable(String resourceArn) {
        if (resourceArn == null) {
            throw new AwsException("WAFInvalidParameterException", "ResourceARN is required.", 400);
        }
        WebAcl acl = scanArn(webAclStore, resourceArn);
        if (acl != null) {
            return acl;
        }
        IpSet ip = scanArn(ipSetStore, resourceArn);
        if (ip != null) {
            return ip;
        }
        RegexPatternSet rx = scanArn(regexStore, resourceArn);
        if (rx != null) {
            return rx;
        }
        RuleGroup rg = scanArn(ruleGroupStore, resourceArn);
        if (rg != null) {
            return rg;
        }
        throw new AwsException("WAFNonexistentItemException", "Resource not found: " + resourceArn, 400);
    }

    private void persistTagged(WafV2Resource resource) {
        if (resource instanceof WebAcl a) {
            webAclStore.put(keyOf(a), a);
        } else if (resource instanceof IpSet i) {
            ipSetStore.put(keyOf(i), i);
        } else if (resource instanceof RegexPatternSet r) {
            regexStore.put(keyOf(r), r);
        } else if (resource instanceof RuleGroup g) {
            ruleGroupStore.put(keyOf(g), g);
        }
    }

    private <V extends WafV2Resource> V requireArn(StorageBackend<String, V> store, String arn) {
        V resource = scanArn(store, arn);
        if (resource != null) {
            return resource;
        }
        Optional<AwsArnUtils.Arn> parsed = reachableArn(arn);
        if (parsed.isEmpty()) {
            throw invalidParameter("RESOURCE_ARN", arn, "The ARN isn't valid. A valid ARN begins with arn: and includes "
                    + "other information separated by colons or slashes.");
        }
        if (store == webAclStore && parsed.get().accountId().equals(regionResolver.getAccountId())
                && parsed.get().resource().matches("regional/ipset/[^/:]+/[^/:]+")) {
            throw new AwsException("AccessDeniedException", "Invalid ARN provided for GetWebACLRequest " + arn, 400);
        }
        throw nonexistentItem();
    }

    /** The resource {@code arn} names, if the request's Region reaches it ({@link #reachableArn}). */
    private <V extends WafV2Resource> V scanArn(StorageBackend<String, V> store, String arn) {
        return reachableArn(arn).map(parsed -> {
            String prefix = parsed.region() + KEY_SEPARATOR;
            return store.scan(k -> k.startsWith(prefix)).stream()
                    .filter(v -> arn.equals(v.getArn()))
                    .findFirst().orElse(null);
        }).orElse(null);
    }

    private boolean reachable(String arn) {
        return reachableArn(arn).isPresent();
    }

    /**
     * {@code arn} parsed, when a request in the request's Region reaches the resource it names: a regional resource
     * of that Region, or a global ({@code CLOUDFRONT}) one of its partition's CloudFront Region. Another Region's
     * resource does not exist there, as on AWS.
     */
    private Optional<AwsArnUtils.Arn> reachableArn(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "wafv2")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String scope = parsed.resource().startsWith(WafV2Scope.CLOUDFRONT.prefix()) ? "CLOUDFRONT" : "REGIONAL";
        try {
            String home = homeRegion(scope, regionResolver.getRegion());
            return parsed.region().equals(home) && parsed.partition().equals(regionResolver.partitionForRegion(home))
                    ? Optional.of(parsed) : Optional.empty();
        } catch (AwsException e) {
            return Optional.empty();
        }
    }

    private StorageBackend<String, ? extends WafV2Resource> storeOf(WafV2ResourceType type) {
        return switch (type) {
            case WEB_ACL -> webAclStore;
            case IP_SET -> ipSetStore;
            case REGEX_PATTERN_SET -> regexStore;
            case RULE_GROUP -> ruleGroupStore;
        };
    }

    /** Whether a resource of {@code type} is stored in the request's Region under this scope, ID and name. */
    boolean holds(WafV2ResourceType type, String scope, String id, String name) {
        return id != null && name != null && storeOf(type).get(key(scope, id, regionResolver.getRegion()))
                .filter(resource -> name.equals(resource.getName())).isPresent();
    }

    private <V extends WafV2Resource> V require(StorageBackend<String, V> store, String scope, String id, String name) {
        validateScope(scope);
        if (id == null) {
            throw new AwsException("WAFInvalidParameterException", "Id is required.", 400);
        }
        if (name == null || name.isBlank()) {
            throw new AwsException("WAFInvalidParameterException", "Name is required.", 400);
        }
        V resource = store.get(key(scope, id, regionResolver.getRegion())).orElseThrow(WafV2Service::nonexistentItem);
        if (!name.equals(resource.getName())) {
            throw nonexistentItem();
        }
        return resource;
    }

    static AwsException nonexistentItem() {
        return new AwsException("WAFNonexistentItemException",
                "AWS WAF couldn\u2019t perform the operation because your resource doesn\u2019t exist.", 400);
    }

    /** The resource of {@code scope} named {@code name} in {@code region}: a name is unique within one Region. */
    private <V extends WafV2Resource> V findByName(StorageBackend<String, V> store, String scope, String name,
                                                   String region) {
        String prefix = homeRegion(scope, region) + KEY_SEPARATOR + scope + ":";
        return store.scan(k -> k.startsWith(prefix)).stream()
                .filter(v -> name.equals(v.getName()))
                .findFirst().orElse(null);
    }

    /** The resources of {@code scope} in the request's Region. */
    private <V> List<V> listByScope(StorageBackend<String, V> store, String scope) {
        String prefix = homeRegion(scope, regionResolver.getRegion()) + KEY_SEPARATOR + scope + ":";
        return new ArrayList<>(store.scan(k -> k.startsWith(prefix)));
    }

    /** Refuses to delete a resource a rule of a web ACL or rule group of its scope still references. */
    private void requireUnreferenced(WafV2Resource resource) {
        boolean referenced = Stream.concat(
                        listByScope(webAclStore, resource.getScope()).stream().map(WebAcl::getRules),
                        listByScope(ruleGroupStore, resource.getScope()).stream().map(RuleGroup::getRules))
                .anyMatch(rules -> references(rules, resource.getArn()));
        if (referenced) {
            throw new AwsException("WAFAssociatedItemException",
                    "AWS WAF couldn\u2019t perform the operation because your resource is being used by another "
                            + "resource or it\u2019s associated with another resource.", 400);
        }
    }

    /** Whether a statement at any depth names {@code arn}: the API spells the member ARN, CloudFormation Arn. */
    private boolean references(String rulesJson, String arn) {
        if (rulesJson == null || rulesJson.isBlank()) {
            return false;
        }
        try {
            JsonNode rules = objectMapper.readTree(rulesJson);
            return Stream.of("ARN", "Arn").flatMap(member -> rules.findValues(member).stream())
                    .anyMatch(value -> arn.equals(JsonNodes.asText(value)));
        } catch (JacksonException ignored) {
            // Rules that are not JSON (a CloudFormation string property) name no resource.
            return false;
        }
    }

    private <V extends WafV2Resource> String rotate(V resource, StorageBackend<String, V> store) {
        String next = UUID.randomUUID().toString();
        resource.setLockToken(next);
        store.put(keyOf(resource), resource);
        return next;
    }

    private void checkLock(String current, String supplied) {
        if (supplied == null || !supplied.equals(current)) {
            throw new AwsException("WAFOptimisticLockException",
                    "AWS WAF couldn't save your changes because someone changed the resource "
                            + "after you started to edit it. Reapply your changes.", 400);
        }
    }

    private void validateScope(String scope) {
        if (!"CLOUDFRONT".equals(scope) && !"REGIONAL".equals(scope)) {
            throw new AwsException("WAFInvalidParameterException",
                    "Scope must be CLOUDFRONT or REGIONAL.", 400);
        }
    }

    private void validateScope(String scope, String region) {
        validateScope(scope);
        if ("CLOUDFRONT".equals(scope)) {
            requireCloudFrontScope(region);
        }
    }

    private void requireName(String operation, String name) {
        if (name == null || name.isBlank()) {
            throw new AwsException("WAFInvalidParameterException", "Name is required.", 400);
        }
        WafV2RequestShapes.checkName(operation, name);
    }

    /**
     * Enforces the WAFv2 tag contract: at most {@value #MAX_TAGS} tags per resource, keys of
     * 1-{@value #MAX_TAG_KEY_LENGTH} characters, values of up to {@value #MAX_TAG_VALUE_LENGTH}
     * characters, both restricted to letters, numbers, spaces and {@code _ . : / = + - @}.
     */
    private void validateTags(Map<String, String> tags) {
        if (tags == null) {
            return;
        }
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            requireValidTagKey(tag.getKey(), "TAGS");
            String value = tag.getValue();
            if (value != null
                    && (value.length() > MAX_TAG_VALUE_LENGTH || !TAG_PATTERN.matcher(value).matches())) {
                throw invalidParameter("TAGS", tag.getKey(), "ILLEGAL_ARGUMENT");
            }
        }
        requireTagCount(SystemTags.counted(tags));
    }

    private void requireValidTagKey(String key, String field) {
        if (key == null || key.isEmpty() || key.length() > MAX_TAG_KEY_LENGTH
                || !TAG_PATTERN.matcher(key).matches()) {
            throw invalidParameter(field, key == null ? "" : key, "INVALID_TAG_KEY");
        }
    }

    private void requireTagCount(int count) {
        if (count > MAX_TAGS) {
            throw new AwsException("WAFLimitsExceededException",
                    "AWS WAF couldn't perform the operation because you exceeded your resource limit. "
                            + "A resource can have at most " + MAX_TAGS + " tags.", 400);
        }
    }

    /**
     * The single IPV4/IPV6 rule for a set's {@code IPAddressVersion}, also called by
     * {@code WafV2CfnProvisioner}: an in-place update never sends the member to
     * {@code UpdateIPSet}, so the provisioner would otherwise accept a value WAFv2 never sees.
     */
    public static void requireIpAddressVersion(String ipAddressVersion) {
        if (!"IPV4".equals(ipAddressVersion) && !"IPV6".equals(ipAddressVersion)) {
            throw invalidParameter("IP_ADDRESS_VERSION", ipAddressVersion, "must be IPV4 or IPV6.");
        }
    }

    /**
     * Validates that every entry in an IPSet's {@code Addresses} is a CIDR block matching
     * the declared {@code IPAddressVersion}, per the {@code CreateIPSet}/{@code UpdateIPSet}
     * contract: a bare IP address with no prefix is rejected, as is a prefix outside
     * 1-32 for IPv4 or 1-128 for IPv6 (AWS WAF supports all CIDR ranges except {@code /0}).
     */
    private void validateAddresses(List<String> addresses, String ipAddressVersion) {
        requireIpAddressVersion(ipAddressVersion);
        boolean ipv6 = "IPV6".equals(ipAddressVersion);
        if (addresses == null || addresses.isEmpty()) {
            return;
        }
        for (String address : addresses) {
            validateCidrAddress(address, ipv6);
        }
    }

    private void validateCidrAddress(String address, boolean ipv6) {
        int maxPrefix = ipv6 ? 128 : 32;
        int slash = address == null ? -1 : address.lastIndexOf('/');
        if (slash < 1 || slash == address.length() - 1) {
            throw invalidAddress(address,
                    "must be specified in CIDR notation, e.g. \"203.0.113.10/32\" (a bare IP address is not valid).");
        }
        String addressPart = address.substring(0, slash);
        int prefixLength;
        try {
            prefixLength = Integer.parseInt(address.substring(slash + 1));
        } catch (NumberFormatException e) {
            throw invalidAddress(address, "the CIDR prefix length must be an integer.");
        }
        InetAddress parsed;
        try {
            parsed = InetAddress.ofLiteral(addressPart);
        } catch (IllegalArgumentException e) {
            throw invalidAddress(address, "the address portion is not a valid IP literal.");
        }
        boolean isIpv4Address = parsed instanceof Inet4Address;
        if (ipv6 == isIpv4Address) {
            throw invalidAddress(address,
                    "the address does not match the IPSet's IPAddressVersion (" + (ipv6 ? "IPV6" : "IPV4") + ").");
        }
        if (prefixLength < 1 || prefixLength > maxPrefix) {
            throw invalidAddress(address,
                    "the CIDR prefix length must be between 1 and " + maxPrefix + ".");
        }
    }

    private AwsException invalidAddress(String address, String reason) {
        return invalidParameter("IP_ADDRESS", address, reason);
    }

    /**
     * Builds a {@code WAFInvalidParameterException} with the Field/Parameter/Reason triple
     * carried as structured extendedData, matching the real WAFV2 {@code ParameterExceptionField}
     * enum (e.g. {@code IP_ADDRESS}, {@code IP_ADDRESS_VERSION}), and in the message as AWS words it.
     * {@code field} is null where WAF names none.
     */
    static AwsException invalidParameter(String field, String parameter, String reason) {
        Map<String, Object> extendedData = new LinkedHashMap<>();
        if (field != null) {
            extendedData.put("Field", field);
        }
        extendedData.put("Parameter", parameter);
        extendedData.put("Reason", reason);
        return new AwsException("WAFInvalidParameterException",
                "Error reason: " + reason + ", field: " + field + ", parameter: " + parameter, 400, extendedData);
    }

    /**
     * The Region a resource of {@code scope} lives in for a request in {@code region}: the request's for
     * {@code REGIONAL}, the partition's CloudFront Region for {@code CLOUDFRONT}, the Region its ARN names.
     */
    String homeRegion(String scope, String region) {
        return "CLOUDFRONT".equals(scope) ? cloudFrontScopeRegion(region) : region;
    }

    private String key(String scope, String id, String region) {
        return homeRegion(scope, region) + KEY_SEPARATOR + scope + ":" + id;
    }

    /**
     * The key a stored resource belongs under: {@link #key} for the Region its ARN names, or, when it has none, the
     * Region it records it was created in, or else the default Region. Null for a {@code CLOUDFRONT} resource of a
     * partition without CloudFront, which no request reaches.
     */
    private String keyOf(WafV2Resource resource) {
        String arn = resource.getArn();
        String region = AwsArnUtils.isArnFor(arn, "wafv2") ? AwsArnUtils.parse(arn).region()
                : Optional.ofNullable(resource.getRegion()).orElseGet(regionResolver::getDefaultRegion);
        try {
            return key(resource.getScope(), resource.getId(), region);
        } catch (AwsException e) {
            return null;
        }
    }

    private String buildArn(String scope, WafV2ResourceType type, String name, String id, String region) {
        String prefix = "CLOUDFRONT".equals(scope) ? WafV2Scope.CLOUDFRONT.prefix() : WafV2Scope.REGIONAL.prefix();
        String arnRegion = "CLOUDFRONT".equals(scope) ? cloudFrontScopeRegion(region) : region;
        return regionResolver.buildArn("wafv2", arnRegion, prefix + type.resource(name + "/" + id));
    }

    /** A CLOUDFRONT-scoped resource lives in the partition's implicit global region (us-east-1, cn-northwest-1). */
    private String cloudFrontScopeRegion(String region) {
        cloudFrontPartition(region);
        return AwsRegions.globalRegionFor(region);
    }

    /**
     * Refuses the CLOUDFRONT scope for a request sent to another Region than the one CloudFront's resources live in,
     * or to a partition without CloudFront, for every operation, so a List or Get answers the same error a Create does.
     */
    public void requireCloudFrontScope(String region) {
        if (!cloudFrontScopeRegion(region).equals(region)) {
            throw invalidParameter("SCOPE_VALUE", "CLOUDFRONT", "The scope is not valid.");
        }
    }

    /**
     * The partition of {@code region}, provided it has CloudFront: GovCloud and the ISO partitions
     * do not, so the CLOUDFRONT scope is invalid there.
     */
    private AwsPartition cloudFrontPartition(String region) {
        AwsPartition partition = AwsPartitions.forRegionOrCommercial(region);
        if (!partition.offers("cloudfront")) {
            throw invalidParameter("SCOPE_VALUE", "CLOUDFRONT",
                    "The CLOUDFRONT scope is not available in partition " + partition.id() + ".");
        }
        return partition;
    }

    /**
     * Deterministic WCU approximation: 1 base unit per rule plus a small premium for
     * recursive logical statements. Real AWS computes exact WCUs per statement type;
     * Phase 1 only needs a stable, positive number.
     */
    private long computeCapacity(String rulesJson) {
        if (rulesJson == null || rulesJson.isBlank()) {
            return 0L;
        }
        try {
            JsonNode rules = objectMapper.readTree(rulesJson);
            if (!rules.isArray()) {
                return 1L;
            }
            long total = 0L;
            for (JsonNode rule : rules) {
                total += 1 + countStatements(rule.path("Statement"));
            }
            return Math.max(1L, total);
        } catch (Exception e) {
            return 1L;
        }
    }

    private long countStatements(JsonNode statement) {
        if (statement == null || !statement.isObject()) {
            return 0L;
        }
        long count = 0L;
        for (String logical : List.of("AndStatement", "OrStatement", "NotStatement")) {
            JsonNode nested = statement.path(logical).path("Statements");
            if (nested.isArray()) {
                for (JsonNode s : nested) {
                    count += 1 + countStatements(s);
                }
            }
            JsonNode single = statement.path(logical).path("Statement");
            if (single.isObject()) {
                count += 1 + countStatements(single);
            }
        }
        return count;
    }
}
