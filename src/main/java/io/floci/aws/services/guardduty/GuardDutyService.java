package io.floci.aws.services.guardduty;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.Base64Url;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.core.common.SystemTags;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.core.storage.TagCommits;
import io.floci.aws.services.guardduty.model.AdminAccount;
import io.floci.aws.services.guardduty.model.Detector;
import io.floci.aws.services.guardduty.model.DetectorAdditionalConfiguration;
import io.floci.aws.services.guardduty.model.DetectorFeature;
import io.floci.aws.services.guardduty.model.MalwareProtectionPlan;
import io.floci.aws.services.guardduty.model.MemberAccount;
import io.floci.aws.services.guardduty.model.OrganizationAdditionalConfiguration;
import io.floci.aws.services.guardduty.model.OrganizationConfiguration;
import io.floci.aws.services.guardduty.model.OrganizationFeature;
import io.floci.aws.services.guardduty.model.PublishingDestination;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceLinkedRoles;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * GuardDuty detector lifecycle and organization configuration backed by the configured
 * Floci storage mode.
 *
 * <p>Organization state is shared across account partitions where AWS models it at organization
 * scope. Delegated-administrator status is therefore visible to requests made with the delegated
 * account's credentials, while detector and member resources remain scoped to their owning account.
 */
@ApplicationScoped
public class GuardDutyService implements StoredResourceArns {

    /**
     * The Terraform AWS provider matches this exact message to translate a
     * {@code BadRequestException} into resource removal from state.
     */
    static final String DETECTOR_NOT_FOUND_MESSAGE =
            "The request is rejected because the input detectorId is not owned by the current account.";

    /** Also matched verbatim by the Terraform AWS provider on delegated-admin delete. */
    static final String ADMIN_ALREADY_DISABLED_MESSAGE =
            "The request failed because the delegated administrator account has already been disabled "
                    + "and/or GuardDuty protection has been disabled.";

    private static final int DEFAULT_MAX_RESULTS = 50;
    private static final int MAX_RESULTS = 50;
    private static final String TOKEN_PREFIX = "guardduty:v1:";
    private static final Pattern ACCOUNT_ID_PATTERN = Pattern.compile("[0-9]{12}");
    private static final Set<String> FINDING_PUBLISHING_FREQUENCIES =
            Set.of("FIFTEEN_MINUTES", "ONE_HOUR", "SIX_HOURS");
    private static final Set<String> FEATURE_STATUSES = Set.of("ENABLED", "DISABLED");
    private static final int MAX_PLAN_OBJECT_PREFIXES = 5;
    private static final int MAX_PLAN_OBJECT_PREFIX_LENGTH = 1024;
    private static final int MAX_PLAN_TAGS = 200;
    /**
     * GuardDuty's documented TagKey pattern, {@code ^(?!aws:)[a-zA-Z+-=._:/]+$}, kept verbatim: the
     * {@code +-=} range spans the digits and {@code , - . / : ; <}, so a space, {@code @} or
     * {@code #} is rejected while a digit is not.
     */
    private static final Pattern PLAN_TAG_KEY_PATTERN = Pattern.compile("^(?!aws:)[a-zA-Z+-=._:/]+$");
    /** The documented default page size of ListMalwareProtectionPlans. */
    private static final int PLAN_PAGE_SIZE = 100;
    private static final String PLAN_TOKEN_PREFIX = "guardduty:v1:plan:";
    private static final String PLAN_ARN_RESOURCE_PREFIX = GuardDutyResourceType.MALWARE_PROTECTION_PLAN.prefix();
    private static final String DETECTOR_ARN_RESOURCE_PREFIX = GuardDutyResourceType.DETECTOR.prefix();
    /** What a detector's ARN has before the id of a publishing destination. */
    private static final String DESTINATION_PATH = "publishingdestination";
    static final String PLAN_NOT_FOUND_MESSAGE =
            "The request is rejected because the input malwareProtectionPlanId is not owned by the current account.";
    private static final Set<String> ORG_AUTO_ENABLE_VALUES = Set.of("NEW", "NONE", "ALL");
    private static final Set<String> DETECTOR_FEATURE_NAMES = Set.of(
            "S3_DATA_EVENTS", "EKS_AUDIT_LOGS", "EBS_MALWARE_PROTECTION", "RDS_LOGIN_EVENTS",
            "LAMBDA_NETWORK_LOGS", "EKS_RUNTIME_MONITORING", "RUNTIME_MONITORING",
            "AI_PROTECTION", "AI_ANALYST");
    private static final Set<String> ORG_FEATURE_NAMES = Set.of(
            "S3_DATA_EVENTS", "EKS_AUDIT_LOGS", "EBS_MALWARE_PROTECTION", "RDS_LOGIN_EVENTS",
            "LAMBDA_NETWORK_LOGS", "EKS_RUNTIME_MONITORING", "RUNTIME_MONITORING", "AI_PROTECTION");
    private static final Set<String> ADDITIONAL_CONFIGURATION_NAMES =
            Set.of("EKS_ADDON_MANAGEMENT", "ECS_FARGATE_AGENT_MANAGEMENT", "EC2_AGENT_MANAGEMENT");

    private final StorageBackend<String, Detector> detectorStore;
    private final StorageBackend<String, AdminAccount> adminAccountStore;
    private final StorageBackend<String, MemberAccount> memberStore;
    private final StorageBackend<String, MalwareProtectionPlan> malwareProtectionPlanStore;
    private final StorageBackend<String, PublishingDestination> destinationStore;
    /** The filters and lists of {@link GuardDutyListService}, here for their tags and their detector's delete. */
    private final StorageBackend<String, ObjectNode> itemStore;
    private final RegionResolver regionResolver;
    private final IamService iamService;

    @Inject
    public GuardDutyService(StorageFactory storageFactory, RegionResolver regionResolver, IamService iamService) {
        this(storageFactory.create(
                        "guardduty",
                        "guardduty-detectors.json",
                        new TypeReference<Map<String, Detector>>() {
                        }),
                storageFactory.create(
                        "guardduty",
                        "guardduty-admin-accounts.json",
                        new TypeReference<Map<String, AdminAccount>>() {
                        }),
                storageFactory.create(
                        "guardduty",
                        "guardduty-members.json",
                        new TypeReference<Map<String, MemberAccount>>() {
                        }),
                storageFactory.create(
                        "guardduty",
                        "guardduty-malware-protection-plans.json",
                        new TypeReference<Map<String, MalwareProtectionPlan>>() {
                        }),
                storageFactory.create(
                        "guardduty",
                        "guardduty-publishing-destinations.json",
                        new TypeReference<Map<String, PublishingDestination>>() {
                        }),
                storageFactory.create(
                        "guardduty",
                        "guardduty-filters-and-lists.json",
                        new TypeReference<Map<String, ObjectNode>>() {
                        }),
                regionResolver, iamService);
    }

    // Keeps the three-store arity existing fixtures construct this service with.
    GuardDutyService(
            StorageBackend<String, Detector> detectorStore,
            StorageBackend<String, AdminAccount> adminAccountStore,
            StorageBackend<String, MemberAccount> memberStore,
            IamService iamService) {
        this(detectorStore, adminAccountStore, memberStore, new InMemoryStorage<>(), iamService);
    }

    GuardDutyService(
            StorageBackend<String, Detector> detectorStore,
            StorageBackend<String, AdminAccount> adminAccountStore,
            StorageBackend<String, MemberAccount> memberStore,
            StorageBackend<String, MalwareProtectionPlan> malwareProtectionPlanStore,
            IamService iamService) {
        this(detectorStore, adminAccountStore, memberStore, malwareProtectionPlanStore, new InMemoryStorage<>(),
                iamService);
    }

    GuardDutyService(
            StorageBackend<String, Detector> detectorStore,
            StorageBackend<String, AdminAccount> adminAccountStore,
            StorageBackend<String, MemberAccount> memberStore,
            StorageBackend<String, MalwareProtectionPlan> malwareProtectionPlanStore,
            StorageBackend<String, PublishingDestination> destinationStore,
            IamService iamService) {
        this(detectorStore, adminAccountStore, memberStore, malwareProtectionPlanStore, destinationStore,
                new InMemoryStorage<>(),
                new RegionResolver("us-east-1", "000000000000"), // partition-literal: test-shaped constructor default
                iamService);
    }

    GuardDutyService(
            StorageBackend<String, Detector> detectorStore,
            StorageBackend<String, AdminAccount> adminAccountStore,
            StorageBackend<String, MemberAccount> memberStore,
            StorageBackend<String, MalwareProtectionPlan> malwareProtectionPlanStore,
            StorageBackend<String, PublishingDestination> destinationStore,
            StorageBackend<String, ObjectNode> itemStore,
            RegionResolver regionResolver,
            IamService iamService) {
        this.regionResolver = regionResolver;
        this.iamService = iamService;
        this.detectorStore = detectorStore;
        this.adminAccountStore = adminAccountStore;
        this.memberStore = memberStore;
        this.malwareProtectionPlanStore = malwareProtectionPlanStore;
        this.destinationStore = destinationStore;
        this.itemStore = itemStore;
    }

    StorageBackend<String, ObjectNode> items() {
        return itemStore;
    }

    public synchronized Detector createDetector(String region, String accountId, JsonNode request) {
        boolean enable = requireBoolean(request, "enable");
        String frequency = readFindingPublishingFrequency(request, "SIX_HOURS");
        List<DetectorFeature> features = readDetectorFeatures(request);
        Map<String, String> tags = readTags(request);

        boolean detectorExists = detectorStore.scan(key -> key.startsWith(region + "::")).stream()
                .anyMatch(detector -> accountId.equals(accountIdFromServiceRole(detector.getServiceRole())));
        if (detectorExists) {
            throw badRequest("The request is rejected because a detector already exists for the current account.");
        }
        if (enable) {
            ensureServiceLinkedRole();
        }

        String now = isoTimestamp();
        Detector detector = new Detector(
                UUID.randomUUID().toString().replace("-", ""),
                enable ? "ENABLED" : "DISABLED",
                frequency,
                serviceRoleArn(region, accountId),
                now,
                now,
                tags,
                features,
                null);
        detectorStore.put(storageKey(region, detector.getId()), detector);
        return detector;
    }

    public Detector getDetector(String region, String detectorId) {
        return detectorStore.get(storageKey(region, detectorId)).orElseThrow(GuardDutyService::detectorNotFound);
    }

    public synchronized void updateDetector(String region, String detectorId, JsonNode request) {
        String key = storageKey(region, detectorId);
        Detector detector = detectorStore.get(key).orElseThrow(GuardDutyService::detectorNotFound);

        // The whole request is read, and the role made, before the detector changes: the store can
        // hand back the object it holds, so a refusal after a change would keep the change.
        String status = request.has("enable")
                ? (requireBoolean(request, "enable") ? "ENABLED" : "DISABLED")
                : detector.getStatus();
        String frequency = readFindingPublishingFrequency(request, null);
        List<DetectorFeature> features = readDetectorFeatures(request);
        if ("ENABLED".equals(status)) {
            ensureServiceLinkedRole();
        }
        detector.setStatus(status);
        if (frequency != null) {
            detector.setFindingPublishingFrequency(frequency);
        }
        if (features != null) {
            detector.setFeatures(mergeDetectorFeatures(detector.getFeatures(), features));
        }
        detector.setUpdatedAt(isoTimestamp());
        detectorStore.put(key, detector);
    }

    /** Puts back the settings {@code earlier} had. An update can add a feature, but not take one away again. */
    public synchronized void restoreSettings(String region, Detector earlier) {
        Detector detector = getDetector(region, earlier.getId());
        detector.setStatus(earlier.getStatus());
        detector.setFindingPublishingFrequency(earlier.getFindingPublishingFrequency());
        detector.setFeatures(earlier.getFeatures());
        detector.setUpdatedAt(isoTimestamp());
        detectorStore.put(storageKey(region, detector.getId()), detector);
    }

    /**
     * The role "is automatically created when you enable GuardDuty for the first time or enable
     * GuardDuty in a supported Region where you previously didn't have it enabled", so it comes with
     * a detector that is enabled, on create or on update, and not with one created disabled.
     */
    private void ensureServiceLinkedRole() {
        iamService.ensureServiceLinkedRole(ServicePrincipals.of("guardduty"), null, null);
    }

    public synchronized void deleteDetector(String region, String detectorId) {
        String key = storageKey(region, detectorId);
        if (detectorStore.get(key).isEmpty()) {
            throw detectorNotFound();
        }
        detectorStore.delete(key);
        String prefix = destinationKey(region, detectorId, "");
        destinationStore.scan(k -> k.startsWith(prefix)).forEach(d ->
                destinationStore.delete(destinationKey(region, detectorId, d.destinationId())));
        itemStore.keys().stream().filter(item -> item.startsWith(prefix)).toList().forEach(itemStore::delete);
    }

    public Page<String> listDetectorIds(String region, String accountId, String maxResultsValue, String nextToken) {
        int maxResults = parseMaxResults(maxResultsValue);
        List<Detector> detectors = detectorStore.scan(key -> key.startsWith(region + "::")).stream()
                .filter(detector -> accountId.equals(accountIdFromServiceRole(detector.getServiceRole())))
                .collect(Collectors.toCollection(ArrayList::new));
        detectors.sort(Comparator.comparing(Detector::getId));
        List<String> ids = detectors.stream().map(Detector::getId).toList();

        int offset = decodeOffset(nextToken, ids.size());
        int end = Math.min(offset + maxResults, ids.size());
        String responseToken = end < ids.size() ? encodeOffset(end) : null;
        return new Page<>(ids.subList(offset, end), responseToken);
    }

    public OrganizationConfiguration describeOrganizationConfiguration(String region, String detectorId) {
        Detector detector = getDetector(region, detectorId);
        OrganizationConfiguration configuration = detector.getOrganizationConfiguration();
        if (configuration == null) {
            return new OrganizationConfiguration(false, "NONE", List.of());
        }
        return configuration;
    }

    public synchronized void updateOrganizationConfiguration(String region, String detectorId, JsonNode request) {
        String key = storageKey(region, detectorId);
        Detector detector = detectorStore.get(key).orElseThrow(GuardDutyService::detectorNotFound);

        OrganizationConfiguration current = detector.getOrganizationConfiguration();
        boolean autoEnable = current != null && Boolean.TRUE.equals(current.getAutoEnable());
        String members = current == null ? "NONE" : current.getAutoEnableOrganizationMembers();
        List<OrganizationFeature> features = current == null ? List.of() : current.getFeatures();

        if (request.has("autoEnableOrganizationMembers")) {
            members = requireText(request, "autoEnableOrganizationMembers");
            if (!ORG_AUTO_ENABLE_VALUES.contains(members)) {
                throw badRequest("autoEnableOrganizationMembers must be one of NEW, ALL, or NONE.");
            }
            autoEnable = !"NONE".equals(members);
        } else if (request.has("autoEnable")) {
            autoEnable = requireBoolean(request, "autoEnable");
            members = autoEnable ? "NEW" : "NONE";
        }
        if (request.has("features")) {
            features = mergeOrganizationFeatures(features, readOrganizationFeatures(request));
        }

        detector.setOrganizationConfiguration(new OrganizationConfiguration(autoEnable, members, features));
        detectorStore.put(key, detector);
    }

    public synchronized void enableOrganizationAdminAccount(String region, JsonNode request) {
        String adminAccountId = readAdminAccountId(request);
        List<AdminAccount> existing = organizationAdminAccounts(region);
        if (!existing.isEmpty() && !existing.get(0).getAdminAccountId().equals(adminAccountId)) {
            throw badRequest("The request is rejected because the organization already has a "
                    + "delegated administrator account for GuardDuty.");
        }
        adminAccountStore.put(storageKey(region, adminAccountId), new AdminAccount(adminAccountId, "ENABLED"));
    }

    public synchronized void disableOrganizationAdminAccount(String region, JsonNode request) {
        String adminAccountId = readAdminAccountId(request);
        String key = storageKey(region, adminAccountId);
        if (adminAccountStore.get(key).isEmpty()) {
            throw badRequest(ADMIN_ALREADY_DISABLED_MESSAGE);
        }
        adminAccountStore.delete(key);
    }

    public Page<AdminAccount> listOrganizationAdminAccounts(
            String region, String maxResultsValue, String nextToken) {
        int maxResults = parseMaxResults(maxResultsValue);
        List<AdminAccount> accounts = new ArrayList<>(organizationAdminAccounts(region));
        accounts.sort(Comparator.comparing(AdminAccount::getAdminAccountId));

        int offset = decodeOffset(nextToken, accounts.size());
        int end = Math.min(offset + maxResults, accounts.size());
        String responseToken = end < accounts.size() ? encodeOffset(end) : null;
        return new Page<>(accounts.subList(offset, end), responseToken);
    }

    public synchronized void createMembers(String region, String detectorId, JsonNode request) {
        Detector detector = getDetector(region, detectorId);
        JsonNode details = request.get("accountDetails");
        if (details == null || !details.isArray() || details.size() < 1 || details.size() > 50) {
            throw badRequest("accountDetails must contain between 1 and 50 accounts.");
        }
        String administratorId = accountIdFromServiceRole(detector.getServiceRole());
        boolean organizationDelegatedAdministrator = organizationAdminAccounts(region).stream()
                .anyMatch(account -> administratorId.equals(account.getAdminAccountId())
                        && "ENABLED".equals(account.getAdminStatus()));
        String relationshipStatus = organizationDelegatedAdministrator ? "Enabled" : "Created";
        String now = Instant.now().toString();
        List<MemberWrite> writes = new ArrayList<>(details.size());
        for (JsonNode detail : details) {
            String accountId = requireText(detail, "accountId");
            if (!ACCOUNT_ID_PATTERN.matcher(accountId).matches()) {
                throw badRequest("accountId must be a 12-digit account ID.");
            }
            String email = requireText(detail, "email");
            if (!validMemberEmail(email)) {
                throw badRequest("email must be a valid GuardDuty member email address.");
            }
            String key = memberKey(region, detectorId, accountId);
            MemberAccount existing = memberStore.get(key).orElse(null);
            writes.add(new MemberWrite(key, new MemberAccount(
                    accountId,
                    email,
                    relationshipStatus,
                    administratorId,
                    detectorId,
                    existing == null ? now : existing.invitedAt(),
                    now)));
        }
        for (MemberWrite write : writes) {
            memberStore.put(write.key(), write.member());
        }
    }

    public Optional<MemberAccount> findMember(String region, String detectorId, String accountId) {
        return memberStore.get(memberKey(region, detectorId, accountId));
    }

    /** Stores {@code member} as it is, for a stack that invites a member or puts back an earlier one. */
    public synchronized void putMember(String region, MemberAccount member) {
        memberStore.put(memberKey(region, member.detectorId(), member.accountId()), member);
    }

    public synchronized void deleteMember(String region, String detectorId, String accountId) {
        memberStore.delete(memberKey(region, detectorId, accountId));
    }

    private static String memberKey(String region, String detectorId, String accountId) {
        return region + "::" + detectorId + "::" + accountId;
    }

    public Page<MemberAccount> listMembers(String region, String detectorId, String maxResults,
                                           String nextToken, String onlyAssociated) {
        Detector detector = getDetector(region, detectorId);
        int limit = parseMaxResults(maxResults);
        if (onlyAssociated != null && !onlyAssociated.equalsIgnoreCase("true")
                && !onlyAssociated.equalsIgnoreCase("false")) {
            throw badRequest("onlyAssociated must be true or false.");
        }
        String prefix = region + "::" + detectorId + "::";
        List<MemberAccount> members = memberStore.scan(key -> key.startsWith(prefix)).stream()
                .filter(member -> !"true".equalsIgnoreCase(onlyAssociated)
                        || isAssociatedRelationship(member.relationshipStatus()))
                .sorted(Comparator.comparing(MemberAccount::accountId)).toList();
        int offset = decodeOffset(nextToken, members.size());
        int end = Math.min(members.size(), offset + limit);
        return new Page<>(members.subList(offset, end), end < members.size() ? encodeOffset(end) : null);
    }

    public List<MemberAccount> listMembers(String region, String detectorId) {
        return listMembers(region, detectorId, null, null, null).items();
    }

    public synchronized PublishingDestination createPublishingDestination(
            String region, String detectorId, JsonNode request) {
        getDetector(region, detectorId);
        if (!"S3".equals(requireText(request, "destinationType"))) {
            throw badRequest("destinationType must be S3.");
        }
        JsonNode properties = request.get("destinationProperties");
        requireObject(properties, "destinationProperties");
        String clientToken = optionalText(request, "clientToken");
        if (clientToken != null && clientToken.codePointCount(0, clientToken.length()) > 64) {
            // botocore's ClientToken shape: string, min 0, max 64.
            throw badRequest("clientToken must be at most 64 characters.");
        }
        if (clientToken != null) {
            // Idempotent replay: a retried create returns the destination the token already made.
            String prefix = destinationKey(region, detectorId, "");
            for (PublishingDestination existing : destinationStore.scan(k -> k.startsWith(prefix))) {
                if (clientToken.equals(existing.clientToken())) {
                    return existing;
                }
            }
        }
        PublishingDestination destination = new PublishingDestination(
                UUID.randomUUID().toString().replace("-", ""),
                "S3",
                optionalText(properties, "destinationArn"),
                optionalText(properties, "kmsKeyArn"),
                "PUBLISHING",
                clientToken,
                readTags(request));
        destinationStore.put(destinationKey(region, detectorId, destination.destinationId()), destination);
        return destination;
    }

    public PublishingDestination describePublishingDestination(
            String region, String detectorId, String destinationId) {
        getDetector(region, detectorId);
        return destinationStore.get(destinationKey(region, detectorId, destinationId))
                .orElseThrow(GuardDutyService::destinationNotFound);
    }

    public synchronized void updatePublishingDestination(
            String region, String detectorId, String destinationId, JsonNode request) {
        PublishingDestination current = describePublishingDestination(region, detectorId, destinationId);
        JsonNode properties = request.get("destinationProperties");
        if (properties == null) {
            return;
        }
        requireObject(properties, "destinationProperties");
        destinationStore.put(destinationKey(region, detectorId, destinationId), new PublishingDestination(
                destinationId,
                current.destinationType(),
                properties.has("destinationArn") ? optionalText(properties, "destinationArn") : current.destinationArn(),
                properties.has("kmsKeyArn") ? optionalText(properties, "kmsKeyArn") : current.kmsKeyArn(),
                current.status(),
                current.clientToken(),
                current.tags()));
    }

    public synchronized void deletePublishingDestination(String region, String detectorId, String destinationId) {
        describePublishingDestination(region, detectorId, destinationId);
        destinationStore.delete(destinationKey(region, detectorId, destinationId));
    }

    public Page<PublishingDestination> listPublishingDestinations(
            String region, String detectorId, String maxResults, String nextToken) {
        getDetector(region, detectorId);
        int limit = parseMaxResults(maxResults);
        String prefix = destinationKey(region, detectorId, "");
        List<PublishingDestination> destinations = destinationStore.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(PublishingDestination::destinationId)).toList();
        int offset = decodeOffset(nextToken, destinations.size());
        int end = Math.min(destinations.size(), offset + limit);
        return new Page<>(destinations.subList(offset, end), end < destinations.size() ? encodeOffset(end) : null);
    }

    private static String destinationKey(String region, String detectorId, String destinationId) {
        return region + "::" + detectorId + "::" + destinationId;
    }

    static String optionalText(JsonNode parent, String field) {
        JsonNode value = parent.get(field);
        if (value == null || value.isNull()) {
            return null;
        }
        if (!value.isString()) {
            throw badRequest(field + " must be a string.");
        }
        return value.stringValue(null);
    }

    /** Matched verbatim by the Terraform AWS provider to detect a deleted publishing destination. */
    private static AwsException destinationNotFound() {
        return badRequest("The request is rejected because the one or more input parameters have invalid values.");
    }

    private static boolean isAssociatedRelationship(String status) {
        return "Enabled".equals(status) || "Invited".equals(status) || "EmailVerificationInProgress".equals(status);
    }

    private static boolean validMemberEmail(String email) {
        if (email == null || email.length() < 6 || email.length() > 64 || !email.chars().allMatch(ch -> ch < 128)) {
            return false;
        }
        int at = email.indexOf('@');
        if (at <= 0 || at != email.lastIndexOf('@') || at == email.length() - 1) {
            return false;
        }
        String local = email.substring(0, at);
        String domain = email.substring(at + 1);
        if (local.startsWith(".") || local.matches(".*[\\s\"'()<>\\[\\]:,\\\\|%&].*")) {
            return false;
        }
        if (!domain.matches("[A-Za-z0-9.-]+") || !domain.contains(".")
                || domain.startsWith(".") || domain.endsWith(".") || domain.startsWith("-") || domain.endsWith("-")) {
            return false;
        }
        return true;
    }
    // ── Malware Protection plans ─────────────────────────────────────────────────

    public synchronized MalwareProtectionPlan createMalwareProtectionPlan(
            String region, String accountId, JsonNode request) {
        JsonNode resource = request.get("protectedResource");
        requireObject(resource, "protectedResource");
        JsonNode bucket = resource.get("s3Bucket");
        requireObject(bucket, "protectedResource.s3Bucket");
        String bucketName = requireText(bucket, "bucketName");
        if (bucketName.length() < 3 || bucketName.length() > 63) {
            throw badRequest("bucketName must be between 3 and 63 characters.");
        }
        String role = readRole(request);
        List<String> prefixes = readObjectPrefixes(bucket);
        String taggingStatus = readTaggingStatus(request);
        Map<String, String> tags = readPlanTags(request);
        String clientToken = request.hasNonNull("clientToken") ? requireText(request, "clientToken") : null;
        if (clientToken != null && clientToken.length() > 64) {
            throw badRequest("clientToken must be at most 64 characters.");
        }

        String prefix = region + "::";
        List<MalwareProtectionPlan> existing = malwareProtectionPlanStore.scan(key -> key.startsWith(prefix));
        if (clientToken != null) {
            for (MalwareProtectionPlan plan : existing) {
                if (clientToken.equals(plan.getClientToken())) {
                    return plan;
                }
            }
        }
        for (MalwareProtectionPlan plan : existing) {
            if (bucketName.equals(plan.getBucketName())) {
                throw new AwsException("ConflictException",
                        "A Malware Protection plan already exists for the bucket " + bucketName + ".", 409);
            }
        }

        MalwareProtectionPlan plan = new MalwareProtectionPlan();
        plan.setId(UUID.randomUUID().toString().replace("-", ""));
        plan.setArn(AwsArnUtils.Arn.of("guardduty", region, accountId, PLAN_ARN_RESOURCE_PREFIX + plan.getId())
                .toString());
        plan.setRole(role);
        plan.setBucketName(bucketName);
        plan.setObjectPrefixes(prefixes);
        plan.setTaggingStatus(taggingStatus);
        plan.setStatus("ACTIVE");
        plan.setCreatedAt(isoTimestamp());
        plan.setClientToken(clientToken);
        plan.setTags(tags);
        malwareProtectionPlanStore.put(storageKey(region, plan.getId()), plan);
        return plan;
    }

    public MalwareProtectionPlan getMalwareProtectionPlan(String region, String planId) {
        return malwareProtectionPlanStore.get(storageKey(region, planId))
                .orElseThrow(GuardDutyService::planNotFound);
    }

    /** Only role, object prefixes and the tagging action can change; the bucket is fixed at creation. */
    public synchronized void updateMalwareProtectionPlan(String region, String planId, JsonNode request) {
        String key = storageKey(region, planId);
        MalwareProtectionPlan plan = malwareProtectionPlanStore.get(key).orElseThrow(GuardDutyService::planNotFound);

        // Every supplied field is validated before any of them is applied: the store hands back the
        // live object, so a change made before a later field is rejected would outlive the 400.
        boolean roleSupplied = request.has("role");
        String role = roleSupplied ? readRole(request) : null;
        JsonNode resource = request.get("protectedResource");
        boolean prefixesSupplied = false;
        List<String> prefixes = null;
        if (resource != null && resource.has("s3Bucket")) {
            JsonNode bucket = resource.get("s3Bucket");
            requireObject(bucket, "protectedResource.s3Bucket");
            prefixesSupplied = bucket.has("objectPrefixes");
            prefixes = prefixesSupplied ? readObjectPrefixes(bucket) : null;
        }
        boolean actionsSupplied = request.has("actions");
        String taggingStatus = actionsSupplied ? readTaggingStatus(request) : null;

        if (roleSupplied) {
            plan.setRole(role);
        }
        if (prefixesSupplied) {
            plan.setObjectPrefixes(prefixes);
        }
        if (actionsSupplied) {
            plan.setTaggingStatus(taggingStatus);
        }
        malwareProtectionPlanStore.put(key, plan);
    }

    /**
     * Puts a plan's mutable settings back exactly as given, nulls included. Not an AWS operation:
     * it is how a failed CloudFormation stack update undoes an in-place change, which the partial
     * update above cannot express because it treats an absent field as "leave alone".
     */
    public synchronized void restoreMalwareProtectionPlan(String region, String planId, String role,
            List<String> objectPrefixes, String taggingStatus, Map<String, String> tags) {
        String key = storageKey(region, planId);
        MalwareProtectionPlan plan = malwareProtectionPlanStore.get(key).orElseThrow(GuardDutyService::planNotFound);
        plan.setRole(role);
        plan.setObjectPrefixes(objectPrefixes);
        plan.setTaggingStatus(taggingStatus);
        plan.setTags(tags);
        malwareProtectionPlanStore.put(key, plan);
    }

    public synchronized void deleteMalwareProtectionPlan(String region, String planId) {
        String key = storageKey(region, planId);
        if (malwareProtectionPlanStore.get(key).isEmpty()) {
            throw planNotFound();
        }
        malwareProtectionPlanStore.delete(key);
    }

    /**
     * Pages by plan id rather than position: the token names the last id returned and the next page
     * starts at the first id after it, so a plan created or deleted between pages (the token's own
     * plan included) neither fails the request nor skips or repeats a plan.
     */
    public Page<MalwareProtectionPlan> listMalwareProtectionPlans(String region, String nextToken) {
        String prefix = region + "::";
        String after = decodePlanToken(nextToken);
        List<MalwareProtectionPlan> remaining = malwareProtectionPlanStore.scan(key -> key.startsWith(prefix)).stream()
                .sorted(Comparator.comparing(MalwareProtectionPlan::getId))
                .filter(plan -> after == null || plan.getId().compareTo(after) > 0)
                .toList();
        if (remaining.size() <= PLAN_PAGE_SIZE) {
            return new Page<>(remaining, null);
        }
        List<MalwareProtectionPlan> page = remaining.subList(0, PLAN_PAGE_SIZE);
        return new Page<>(page, encodePlanToken(page.get(page.size() - 1).getId()));
    }

    private static String encodePlanToken(String lastId) {
        return Base64.getUrlEncoder().withoutPadding()
                .encodeToString((PLAN_TOKEN_PREFIX + lastId).getBytes(StandardCharsets.UTF_8));
    }

    private static String decodePlanToken(String token) {
        if (token == null) {
            return null;
        }
        try {
            String decoded = Base64Url.decode(token);
            if (decoded.startsWith(PLAN_TOKEN_PREFIX) && decoded.length() > PLAN_TOKEN_PREFIX.length()) {
                return decoded.substring(PLAN_TOKEN_PREFIX.length());
            }
        } catch (IllegalArgumentException e) {
            // falls through to the rejection below
        }
        throw badRequest("nextToken is invalid.");
    }

    /** The role must be an IAM role ARN; any other well-formed ARN is rejected. */
    private static String readRole(JsonNode request) {
        String role = requireText(request, "role");
        boolean iamRole;
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(role);
            iamRole = "iam".equals(arn.service()) && arn.resource().startsWith(IamResourceType.ROLE.prefix())
                    && arn.resource().length() > IamResourceType.ROLE.prefix().length();
        } catch (IllegalArgumentException e) {
            iamRole = false;
        }
        if (!iamRole) {
            throw badRequest("role must be the ARN of an IAM role.");
        }
        return role;
    }

    private static List<String> readObjectPrefixes(JsonNode bucket) {
        if (!bucket.has("objectPrefixes")) {
            return null;
        }
        JsonNode node = bucket.get("objectPrefixes");
        if (!node.isArray() || node.size() > MAX_PLAN_OBJECT_PREFIXES) {
            throw badRequest("objectPrefixes must be an array of at most " + MAX_PLAN_OBJECT_PREFIXES + " strings.");
        }
        List<String> prefixes = new ArrayList<>(node.size());
        for (JsonNode item : node) {
            if (!item.isString() || item.stringValue(null).length() > MAX_PLAN_OBJECT_PREFIX_LENGTH) {
                throw badRequest("objectPrefixes must contain strings of at most "
                        + MAX_PLAN_OBJECT_PREFIX_LENGTH + " characters.");
            }
            prefixes.add(item.stringValue(null));
        }
        // An empty list means "the whole bucket", the same as none, so it is stored as none and a
        // plan created without prefixes and one updated to have none read back identically.
        return prefixes.isEmpty() ? null : prefixes;
    }

    private static String readTaggingStatus(JsonNode request) {
        JsonNode actions = request.get("actions");
        if (actions == null || actions.isNull()) {
            return null;
        }
        requireObject(actions, "actions");
        JsonNode tagging = actions.get("tagging");
        if (tagging == null || tagging.isNull()) {
            return null;
        }
        requireObject(tagging, "actions.tagging");
        String status = requireText(tagging, "status");
        if (!FEATURE_STATUSES.contains(status)) {
            throw badRequest("actions.tagging.status must be ENABLED or DISABLED.");
        }
        return status;
    }

    private static Map<String, String> readPlanTags(JsonNode request) {
        if (!request.has("tags")) {
            return null;
        }
        JsonNode tagsNode = request.get("tags");
        if (!tagsNode.isObject() || SystemTags.counted(tagsNode) > MAX_PLAN_TAGS) {
            throw badRequest("tags must be an object with at most " + MAX_PLAN_TAGS + " entries.");
        }
        Map<String, String> tags = new LinkedHashMap<>();
        tagsNode.properties().iterator().forEachRemaining(entry -> {
            JsonNode valueNode = entry.getValue();
            if (!valueNode.isString()) {
                throw badRequest("tags contains a non-string value.");
            }
            requireValidPlanTag(entry.getKey(), valueNode.stringValue(null));
            tags.put(entry.getKey(), valueNode.stringValue(null));
        });
        return tags;
    }

    /** The tag rules of a Malware Protection plan, shared by creation and the tag routes. */
    private static void requireValidPlanTag(String key, String value) {
        if (key.length() > 128 || !PLAN_TAG_KEY_PATTERN.matcher(key).matches() && !SystemTags.given(key)) {
            throw badRequest("tags contains an invalid key: " + key);
        }
        if (value.length() > 256) {
            throw badRequest("tags contains a value longer than 256 characters.");
        }
    }

    private static boolean isMalwareProtectionPlanArn(String arn) {
        try {
            return AwsArnUtils.parse(arn).resource().startsWith(PLAN_ARN_RESOURCE_PREFIX);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * Resolves the plan a tag route names. The store is keyed by region and id alone, so the whole
     * supplied ARN must equal the stored plan's: a matching id under another partition, service or
     * account does not identify this plan.
     */
    private MalwareProtectionPlan planFromArn(String arn, DetectorRef ref) {
        MalwareProtectionPlan plan = malwareProtectionPlanStore.get(ref.key())
                .orElseThrow(GuardDutyService::planNotFound);
        if (!arn.equals(plan.getArn())) {
            throw planNotFound();
        }
        return plan;
    }

    private static DetectorRef parsePlanArn(String arn) {
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String id = parsed.resource().substring(PLAN_ARN_RESOURCE_PREFIX.length());
        if (id.isEmpty()) {
            throw badRequest("The request is rejected because an invalid resource ARN is specified: " + arn);
        }
        return new DetectorRef(parsed.region(), id);
    }

    private static AwsException planNotFound() {
        return new AwsException("ResourceNotFoundException", PLAN_NOT_FOUND_MESSAGE, 404);
    }

    public Map<String, String> listTags(String arn) {
        if (isMalwareProtectionPlanArn(arn)) {
            MalwareProtectionPlan plan = planFromArn(arn, parsePlanArn(arn));
            return plan.getTags() == null ? Map.of() : plan.getTags();
        }
        Optional<DetectorChild> destination = destinationChild(arn);
        if (destination.isPresent()) {
            return heldDestination(arn, destination.get()).tags();
        }
        Optional<String> item = itemKey(arn);
        if (item.isPresent()) {
            return tagsOf(item(item.get(), arn));
        }
        Detector detector = detectorFromArn(arn);
        return detector.getTags() == null ? Map.of() : detector.getTags();
    }

    public synchronized void tagResource(String arn, Map<String, String> tags) {
        if (isMalwareProtectionPlanArn(arn)) {
            DetectorRef ref = parsePlanArn(arn);
            MalwareProtectionPlan plan = planFromArn(arn, ref);
            tags.forEach(GuardDutyService::requireValidPlanTag);
            Map<String, String> previous = plan.getTags();
            Map<String, String> merged = TagCommits.with(previous, tags);
            if (SystemTags.counted(merged) > MAX_PLAN_TAGS) {
                throw badRequest("A Malware Protection plan can have at most " + MAX_PLAN_TAGS + " tags.");
            }
            plan.setTags(merged);
            TagCommits.put(malwareProtectionPlanStore, ref.key(), plan, previous, plan::setTags);
            return;
        }
        Optional<DetectorChild> destination = destinationChild(arn);
        if (destination.isPresent()) {
            PublishingDestination held = heldDestination(arn, destination.get());
            putTags(destination.get(), held, TagCommits.with(held.tags(), tags));
            return;
        }
        Optional<String> item = itemKey(arn);
        if (item.isPresent()) {
            ObjectNode held = item(item.get(), arn);
            putTags(item.get(), held, TagCommits.with(tagsOf(held), tags));
            return;
        }
        DetectorRef ref = parseDetectorArn(arn);
        Detector detector = detectorStore.get(ref.key()).orElseThrow(GuardDutyService::detectorNotFound);
        Map<String, String> previous = detector.getTags();
        detector.setTags(TagCommits.with(previous, tags));
        TagCommits.put(detectorStore, ref.key(), detector, previous, detector::setTags);
    }

    public synchronized void untagResource(String arn, List<String> tagKeys) {
        if (isMalwareProtectionPlanArn(arn)) {
            DetectorRef ref = parsePlanArn(arn);
            MalwareProtectionPlan plan = planFromArn(arn, ref);
            if (plan.getTags() == null) {
                return;
            }
            Map<String, String> previous = plan.getTags();
            plan.setTags(TagCommits.without(previous, tagKeys));
            TagCommits.put(malwareProtectionPlanStore, ref.key(), plan, previous, plan::setTags);
            return;
        }
        Optional<DetectorChild> destination = destinationChild(arn);
        if (destination.isPresent()) {
            PublishingDestination held = heldDestination(arn, destination.get());
            putTags(destination.get(), held, TagCommits.without(held.tags(), tagKeys));
            return;
        }
        Optional<String> item = itemKey(arn);
        if (item.isPresent()) {
            ObjectNode held = item(item.get(), arn);
            putTags(item.get(), held, TagCommits.without(tagsOf(held), tagKeys));
            return;
        }
        DetectorRef ref = parseDetectorArn(arn);
        Detector detector = detectorStore.get(ref.key()).orElseThrow(GuardDutyService::detectorNotFound);
        if (detector.getTags() == null) {
            return;
        }
        Map<String, String> previous = detector.getTags();
        detector.setTags(TagCommits.without(previous, tagKeys));
        TagCommits.put(detectorStore, ref.key(), detector, previous, detector::setTags);
    }

    /** What an ARN of something a detector has several of names: its Region, its detector, its kind and its id. */
    private record DetectorChild(String region, String detectorId, String kind, String id) {
    }

    private static Optional<DetectorChild> detectorChild(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "guardduty")) {
            return Optional.empty();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        if (!parsed.resource().startsWith(DETECTOR_ARN_RESOURCE_PREFIX)) {
            return Optional.empty();
        }
        String[] names = parsed.resource().substring(DETECTOR_ARN_RESOURCE_PREFIX.length()).split("/", -1);
        return names.length == 3 ? Optional.of(new DetectorChild(parsed.region(), names[0], names[1], names[2]))
                : Optional.empty();
    }

    /** The key of a detector's filter or list, when {@code arn} names one. */
    private static Optional<String> itemKey(String arn) {
        return detectorChild(arn).filter(child -> !DESTINATION_PATH.equals(child.kind()))
                .map(child -> itemKey(child.region(), child.detectorId(), child.kind(), child.id()));
    }

    /** The publishing destination of a detector, when {@code arn} names one. */
    private static Optional<DetectorChild> destinationChild(String arn) {
        return detectorChild(arn).filter(child -> DESTINATION_PATH.equals(child.kind()));
    }

    /** The ARN of a destination of {@code detector}: the account of its service role has it, as it has the detector. */
    private String destinationArn(DetectorChild child, Detector detector) {
        return AwsArnUtils.Arn.of("guardduty", child.region(), accountIdFromServiceRole(detector.getServiceRole()),
                DETECTOR_ARN_RESOURCE_PREFIX + child.detectorId() + "/" + DESTINATION_PATH + "/" + child.id())
                .toString();
    }

    /** The ARN of the publishing destination {@code destinationId} of a held detector. */
    public String publishingDestinationArn(String region, String detectorId, String destinationId) {
        return destinationArn(new DetectorChild(region, detectorId, DESTINATION_PATH, destinationId),
                getDetector(region, detectorId));
    }

    /** The destination {@code arn} names, which is none when its Region, its account or its ids are not a held one's. */
    private PublishingDestination heldDestination(String arn, DetectorChild child) {
        Detector detector = getDetector(child.region(), child.detectorId());
        return destinationStore.get(destinationKey(child.region(), child.detectorId(), child.id()))
                .filter(held -> arn.equals(destinationArn(child, detector)))
                .orElseThrow(GuardDutyService::itemNotFound);
    }

    private void putTags(DetectorChild child, PublishingDestination held, Map<String, String> tags) {
        destinationStore.put(destinationKey(child.region(), child.detectorId(), child.id()), held.withTags(tags));
    }

    static String itemKey(String region, String detectorId, String kind, String id) {
        return destinationKey(region, detectorId, kind + "/" + id);
    }

    private ObjectNode item(String key, String arn) {
        return itemStore.get(key).filter(held -> arn.equals(JsonNodes.asText(held.path("arn"))))
                .orElseThrow(GuardDutyService::itemNotFound);
    }

    static Map<String, String> tagsOf(ObjectNode item) {
        Map<String, String> tags = new LinkedHashMap<>();
        item.path("tags").properties().forEach(tag -> tags.put(tag.getKey(), JsonNodes.asText(tag.getValue())));
        return tags;
    }

    private void putTags(String key, ObjectNode held, Map<String, String> tags) {
        ObjectNode changed = held.deepCopy();
        ObjectNode stored = changed.putObject("tags");
        tags.forEach(stored::put);
        itemStore.put(key, changed);
    }

    /** Matched verbatim by the Terraform AWS provider to detect a deleted filter or list. */
    static AwsException itemNotFound() {
        return badRequest("The request is rejected since no such resource found.");
    }

    @Override
    public String namespace() {
        return "guardduty";
    }

    /** A request names a detector or a plan by the id GuardDuty minted, which its ARN ends in: nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /**
     * The tags of the detector, its filter or list, or the Malware Protection plan at {@code arn}, in the request's
     * account, where the tag handlers read: an ARN of another account names none. Read in place under the Region the
     * ARN names and the id, a record stored before storage was account-aware included. A plan, a filter and a list are
     * matched on the ARN they record; a detector, which records none, on the ARN its Region, the account of its service
     * role and its id give. Tags are only ever replaced by a new, unmodifiable map under this service's lock, so the
     * read is of one whole set.
     */
    @Override
    public Map<String, String> storedTags(String arn) {
        if (!AwsArnUtils.isArnFor(arn, "guardduty")) {
            return Map.of();
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(arn);
        String account = parsed.accountId();
        if (parsed.region().isEmpty() || !isRequestAccount(account)) {
            return Map.of();
        }
        String resource = parsed.resource();
        Map<String, String> tags;
        if (resource.startsWith(PLAN_ARN_RESOURCE_PREFIX)) {
            tags = AccountAwareStorageBackend.readInAccount(malwareProtectionPlanStore, account,
                            storageKey(parsed.region(), resource.substring(PLAN_ARN_RESOURCE_PREFIX.length())))
                    .filter(plan -> arn.equals(plan.getArn()))
                    .map(MalwareProtectionPlan::getTags)
                    .orElse(Map.of());
        } else if (resource.startsWith(DETECTOR_ARN_RESOURCE_PREFIX)) {
            String detectorId = resource.substring(DETECTOR_ARN_RESOURCE_PREFIX.length());
            Optional<DetectorChild> destination = destinationChild(arn);
            if (destination.isPresent()) {
                return storedDestinationTags(arn, account, destination.get());
            }
            Optional<String> item = itemKey(arn);
            if (item.isPresent()) {
                return AccountAwareStorageBackend.readInAccount(itemStore, account, item.get())
                        .filter(held -> arn.equals(JsonNodes.asText(held.path("arn"))))
                        .map(GuardDutyService::tagsOf).orElse(Map.of());
            }
            tags = AccountAwareStorageBackend.readInAccount(detectorStore, account,
                            storageKey(parsed.region(), detectorId))
                    .filter(detector -> arn.equals(AwsArnUtils.Arn.of("guardduty", parsed.region(),
                            accountIdFromServiceRole(detector.getServiceRole()),
                            DETECTOR_ARN_RESOURCE_PREFIX + detectorId).toString()))
                    .map(Detector::getTags)
                    .orElse(Map.of());
        } else {
            return Map.of();
        }
        return new LinkedHashMap<>(tags);
    }

    /** The tags of the destination at {@code arn}, read in place in {@code account}, where its detector is held too. */
    private Map<String, String> storedDestinationTags(String arn, String account, DetectorChild child) {
        return AccountAwareStorageBackend.readInAccount(detectorStore, account,
                        storageKey(child.region(), child.detectorId()))
                .flatMap(detector -> AccountAwareStorageBackend.readInAccount(destinationStore, account,
                                destinationKey(child.region(), child.detectorId(), child.id()))
                        .filter(held -> arn.equals(destinationArn(child, detector))))
                .<Map<String, String>>map(held -> new LinkedHashMap<>(held.tags()))
                .orElse(Map.of());
    }

    /** Whether {@code account} is the request's, the one the stores answer for; a store not scoped by account, any. */
    private boolean isRequestAccount(String account) {
        return !(detectorStore instanceof AccountAwareStorageBackend<Detector> scoped)
                || account.equals(scoped.accountId());
    }

    private Detector detectorFromArn(String arn) {
        DetectorRef ref = parseDetectorArn(arn);
        return detectorStore.get(ref.key()).orElseThrow(GuardDutyService::detectorNotFound);
    }

    private static DetectorRef parseDetectorArn(String arn) {
        AwsArnUtils.Arn parsed;
        try {
            parsed = AwsArnUtils.parse(arn);
        } catch (IllegalArgumentException e) {
            throw badRequest("The request is rejected because an invalid resource ARN is specified: " + arn);
        }
        String resource = parsed.resource();
        if (!resource.startsWith(DETECTOR_ARN_RESOURCE_PREFIX)
                || resource.length() == DETECTOR_ARN_RESOURCE_PREFIX.length()) {
            throw badRequest("The request is rejected because an invalid resource ARN is specified: " + arn);
        }
        return new DetectorRef(parsed.region(), resource.substring(DETECTOR_ARN_RESOURCE_PREFIX.length()));
    }

    private static List<DetectorFeature> mergeDetectorFeatures(
            List<DetectorFeature> current, List<DetectorFeature> submitted) {
        List<DetectorFeature> merged = current == null ? new ArrayList<>() : new ArrayList<>(current);
        for (DetectorFeature update : submitted) {
            DetectorFeature existing = merged.stream()
                    .filter(feature -> feature.getName().equals(update.getName()))
                    .findFirst()
                    .orElse(null);
            if (existing == null) {
                merged.add(update);
            } else {
                existing.setStatus(update.getStatus());
                existing.setUpdatedAt(update.getUpdatedAt());
                if (update.getAdditionalConfiguration() != null) {
                    existing.setAdditionalConfiguration(update.getAdditionalConfiguration());
                }
            }
        }
        return merged;
    }

    private static List<OrganizationFeature> mergeOrganizationFeatures(
            List<OrganizationFeature> current, List<OrganizationFeature> submitted) {
        List<OrganizationFeature> merged = current == null ? new ArrayList<>() : new ArrayList<>(current);
        for (OrganizationFeature update : submitted) {
            OrganizationFeature existing = merged.stream()
                    .filter(feature -> feature.getName().equals(update.getName()))
                    .findFirst()
                    .orElse(null);
            if (existing == null) {
                merged.add(update);
            } else {
                existing.setAutoEnable(update.getAutoEnable());
                if (update.getAdditionalConfiguration() != null) {
                    existing.setAdditionalConfiguration(update.getAdditionalConfiguration());
                }
            }
        }
        return merged;
    }

    private static List<DetectorFeature> readDetectorFeatures(JsonNode request) {
        if (!request.has("features")) {
            return null;
        }
        JsonNode featuresNode = request.get("features");
        if (!featuresNode.isArray()) {
            throw badRequest("features must be an array.");
        }
        long now = Instant.now().getEpochSecond();
        List<DetectorFeature> features = new ArrayList<>(featuresNode.size());
        for (JsonNode featureNode : featuresNode) {
            requireObject(featureNode, "features member");
            String name = requireText(featureNode, "name");
            if (!DETECTOR_FEATURE_NAMES.contains(name)) {
                throw badRequest("features contains an unsupported feature name: " + name);
            }
            String status = requireText(featureNode, "status");
            if (!FEATURE_STATUSES.contains(status)) {
                throw badRequest("features contains an invalid status: " + status);
            }
            features.add(new DetectorFeature(
                    name, status, now, readDetectorAdditionalConfiguration(featureNode, now)));
        }
        return features;
    }

    private static List<DetectorAdditionalConfiguration> readDetectorAdditionalConfiguration(
            JsonNode featureNode, long now) {
        if (!featureNode.has("additionalConfiguration")) {
            return null;
        }
        JsonNode configurationNode = featureNode.get("additionalConfiguration");
        if (!configurationNode.isArray()) {
            throw badRequest("additionalConfiguration must be an array.");
        }
        List<DetectorAdditionalConfiguration> configurations = new ArrayList<>(configurationNode.size());
        for (JsonNode node : configurationNode) {
            requireObject(node, "additionalConfiguration member");
            String name = requireText(node, "name");
            if (!ADDITIONAL_CONFIGURATION_NAMES.contains(name)) {
                throw badRequest("additionalConfiguration contains an unsupported name: " + name);
            }
            String status = requireText(node, "status");
            if (!FEATURE_STATUSES.contains(status)) {
                throw badRequest("additionalConfiguration contains an invalid status: " + status);
            }
            configurations.add(new DetectorAdditionalConfiguration(name, status, now));
        }
        return configurations;
    }

    private static List<OrganizationFeature> readOrganizationFeatures(JsonNode request) {
        JsonNode featuresNode = request.get("features");
        if (!featuresNode.isArray()) {
            throw badRequest("features must be an array.");
        }
        List<OrganizationFeature> features = new ArrayList<>(featuresNode.size());
        for (JsonNode featureNode : featuresNode) {
            requireObject(featureNode, "features member");
            String name = requireText(featureNode, "name");
            if (!ORG_FEATURE_NAMES.contains(name)) {
                throw badRequest("features contains an unsupported feature name: " + name);
            }
            String autoEnable = requireText(featureNode, "autoEnable");
            if (!ORG_AUTO_ENABLE_VALUES.contains(autoEnable)) {
                throw badRequest("features contains an invalid autoEnable value: " + autoEnable);
            }
            features.add(new OrganizationFeature(
                    name, autoEnable, readOrganizationAdditionalConfiguration(featureNode)));
        }
        return features;
    }

    private static List<OrganizationAdditionalConfiguration> readOrganizationAdditionalConfiguration(
            JsonNode featureNode) {
        if (!featureNode.has("additionalConfiguration")) {
            return null;
        }
        JsonNode configurationNode = featureNode.get("additionalConfiguration");
        if (!configurationNode.isArray()) {
            throw badRequest("additionalConfiguration must be an array.");
        }
        List<OrganizationAdditionalConfiguration> configurations = new ArrayList<>(configurationNode.size());
        for (JsonNode node : configurationNode) {
            requireObject(node, "additionalConfiguration member");
            String name = requireText(node, "name");
            if (!ADDITIONAL_CONFIGURATION_NAMES.contains(name)) {
                throw badRequest("additionalConfiguration contains an unsupported name: " + name);
            }
            String autoEnable = requireText(node, "autoEnable");
            if (!ORG_AUTO_ENABLE_VALUES.contains(autoEnable)) {
                throw badRequest("additionalConfiguration contains an invalid autoEnable value: " + autoEnable);
            }
            configurations.add(new OrganizationAdditionalConfiguration(name, autoEnable));
        }
        return configurations;
    }

    private static String readFindingPublishingFrequency(JsonNode request, String defaultValue) {
        if (!request.has("findingPublishingFrequency")) {
            return defaultValue;
        }
        String frequency = requireText(request, "findingPublishingFrequency");
        if (!FINDING_PUBLISHING_FREQUENCIES.contains(frequency)) {
            throw badRequest("findingPublishingFrequency must be one of FIFTEEN_MINUTES, ONE_HOUR, or SIX_HOURS.");
        }
        return frequency;
    }

    static Map<String, String> readTags(JsonNode request) {
        if (!request.has("tags")) {
            return null;
        }
        JsonNode tagsNode = request.get("tags");
        if (!tagsNode.isObject() || SystemTags.counted(tagsNode) > 50) {
            throw badRequest("tags must be an object with at most 50 entries.");
        }
        Map<String, String> tags = new LinkedHashMap<>();
        tagsNode.properties().iterator().forEachRemaining(entry -> {
            JsonNode valueNode = entry.getValue();
            if (!valueNode.isString()) {
                throw badRequest("tags contains a non-string value.");
            }
            tags.put(entry.getKey(), valueNode.stringValue(null));
        });
        return tags;
    }

    private List<AdminAccount> organizationAdminAccounts(String region) {
        String prefix = region + "::";
        return AccountAwareStorageBackend.valuesInEveryAccount(adminAccountStore, key -> key.startsWith(prefix));
    }

    private static String readAdminAccountId(JsonNode request) {
        String adminAccountId = requireText(request, "adminAccountId");
        if (!ACCOUNT_ID_PATTERN.matcher(adminAccountId).matches()) {
            throw badRequest("adminAccountId must be a 12-digit account ID.");
        }
        return adminAccountId;
    }

    private static String storageKey(String region, String id) {
        return region + "::" + id;
    }

    private static String serviceRoleArn(String region, String accountId) {
        return AwsArnUtils.Arn.global(AwsRegions.partitionFor(region), "iam", accountId,
                IamResourceType.SERVICE_LINKED_ROLE.prefix() + ServicePrincipals.of("guardduty") + "/"
                        + ServiceLinkedRoles.roleName(ServicePrincipals.of("guardduty")).orElseThrow())
                .toString();
    }

    private static String isoTimestamp() {
        return Instant.now().truncatedTo(ChronoUnit.MILLIS).toString();
    }

    private static void requireObject(JsonNode value, String field) {
        if (value == null || !value.isObject()) {
            throw badRequest(field + " must be a JSON object.");
        }
    }

    static String requireText(JsonNode parent, String field) {
        JsonNode value = parent.get(field);
        if (value == null || !value.isString()) {
            throw badRequest(field + " must be a string.");
        }
        return value.stringValue(null);
    }

    static boolean requireBoolean(JsonNode parent, String field) {
        JsonNode value = parent.get(field);
        if (value == null || !value.isBoolean()) {
            throw badRequest(field + " must be a boolean.");
        }
        return value.booleanValue(false);
    }

    static int parseMaxResults(String value) {
        if (value == null) {
            return DEFAULT_MAX_RESULTS;
        }
        Integer parsed;
        try {
            parsed = Integer.parseInt(value);
        } catch (NumberFormatException e) {
            throw badRequest("maxResults must be an integer between 1 and " + MAX_RESULTS + ".");
        }
        return Pagination.validatePageSize(parsed, DEFAULT_MAX_RESULTS, MAX_RESULTS, "BadRequestException",
                "maxResults must be between 1 and " + MAX_RESULTS + ".");
    }

    static int decodeOffset(String token, int resultSize) {
        if (token == null) {
            return 0;
        }
        try {
            String decoded = Base64Url.decode(token);
            if (!decoded.startsWith(TOKEN_PREFIX)) {
                throw badRequest("nextToken is invalid.");
            }
            int offset = Integer.parseInt(decoded.substring(TOKEN_PREFIX.length()));
            if (offset < 1 || offset >= resultSize) {
                throw badRequest("nextToken is invalid.");
            }
            return offset;
        } catch (IllegalArgumentException e) {
            throw badRequest("nextToken is invalid.");
        }
    }

    static String encodeOffset(int offset) {
        return Base64Url.encode(TOKEN_PREFIX + offset);
    }

    private static AwsException detectorNotFound() {
        return badRequest(DETECTOR_NOT_FOUND_MESSAGE);
    }

    static AwsException badRequest(String message) {
        return new AwsException("BadRequestException", message, 400);
    }

    /**
     * The account that owns a stored detector, which is the account of the service-linked role
     * {@link #createDetector} minted for it; no request supplies the role. A record whose role is missing or
     * is no ARN of an account was not written by this service, and is read as the deployment's default account's.
     */
    private String accountIdFromServiceRole(String serviceRole) {
        if (AwsArnUtils.isArn(serviceRole)) {
            String accountId = AwsArnUtils.parse(serviceRole).accountId();
            if (ACCOUNT_ID_PATTERN.matcher(accountId).matches()) {
                return accountId;
            }
        }
        return regionResolver.getDefaultAccountId();
    }


    public record Page<T>(List<T> items, String nextToken) {
        public Page {
            items = List.copyOf(items);
        }
    }

    private record DetectorRef(String region, String detectorId) {
        String key() {
            return storageKey(region, detectorId);
        }
    }

    private record MemberWrite(String key, MemberAccount member) {
    }
}
