package io.floci.aws.services.route53;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.DomainNames;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.core.common.dns.DnsClientVpcSource.ClientVpc;
import io.floci.aws.core.common.dns.DnsLookupHelper;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.route53.model.AliasTarget;
import io.floci.aws.services.route53.model.AzAffinity;
import io.floci.aws.services.route53.model.ChangeInfo;
import io.floci.aws.services.route53.model.CidrCollection;
import io.floci.aws.services.route53.model.CidrRoutingConfig;
import io.floci.aws.services.route53.model.DelegationSet;
import io.floci.aws.services.route53.model.GeoLocation;
import io.floci.aws.services.route53.model.HealthCheck;
import io.floci.aws.services.route53.model.HealthCheckConfig;
import io.floci.aws.services.route53.model.HostedZone;
import io.floci.aws.services.route53.model.HostedZoneFeatures;
import io.floci.aws.services.route53.model.HostedZoneSigning;
import io.floci.aws.services.route53.model.QueryLoggingConfig;
import io.floci.aws.services.route53.model.ResourceRecord;
import io.floci.aws.services.route53.model.ResourceRecordSet;
import io.floci.aws.services.route53.model.VpcAssociation;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.math.BigInteger;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.function.LongUnaryOperator;
import java.util.function.Predicate;
import java.util.function.UnaryOperator;
import java.util.stream.Collectors;
import java.util.stream.Stream;

@ApplicationScoped
public class Route53Service implements Resettable, AccountPurgeable, RequestConditionSpelling {

    private static final String CHARS = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final List<String> DEFAULT_NAME_SERVERS = List.of("ns-1.awsdns-01.org", "ns-2.awsdns-02.net",
            "ns-3.awsdns-03.com", "ns-4.awsdns-04.co.uk");
    private static final List<String> NAME_SERVER_TLDS = List.of("org", "net", "com", "co.uk");
    private static final long DEFAULT_SOA_TTL = 900;
    private static final int MAX_ALIAS_NAMES = 8;
    private static final int MAX_HEALTH_CHECK_ID_LENGTH = 64;
    private static final int MAX_VPC_ASSOCIATIONS_PER_ZONE = 300;
    private static final int MAX_VPC_ASSOCIATION_AUTHORIZATIONS = 1000;

    public record CreateZoneResult(HostedZone zone, ChangeInfo change) {}
    public record TestDnsAnswerResult(String nameserver, String protocol, String recordName, String recordType,
                                      String responseCode, List<String> recordData) {}
    private record OwnedZone(String accountId, HostedZone zone) {}

    private final StorageBackend<String, HostedZone> zoneStore;
    private final StorageBackend<String, DelegationSet> delegationSetStore;
    private final StorageBackend<String, List<ResourceRecordSet>> recordStore;
    private final StorageBackend<String, HealthCheck> healthCheckStore;
    private final StorageBackend<String, ChangeInfo> changeStore;
    private final StorageBackend<String, Map<String, String>> tagStore;
    private final StorageBackend<String, List<VpcAssociation>> vpcAuthorizationStore;
    private final StorageBackend<String, QueryLoggingConfig> queryLoggingStore;
    private final CidrCollections cidrCollections;
    private final Route53QueryLogDestinations queryLogDestinations;
    private final List<String> nameServers;
    private final List<Boolean> configuredNameServerSlots;
    private final String defaultAccountId;
    private final RegionResolver regionResolver;
    private final Ec2Service ec2Service;
    private final long vpcAssociationControlPlaneDelayMs;
    private final Clock clock;
    private final Route53QueryActivity queryActivity;
    private final Route53ChangeGuardrails guardrails;
    private final Map<String, Long> hostedZoneMutationBusyUntilNanos = new ConcurrentHashMap<>();
    private final Map<String, Long> authorizationMutationBusyUntilNanos = new ConcurrentHashMap<>();
    private final Map<String, Integer> privateZoneNameCounts = new ConcurrentHashMap<>();
    private final Map<String, Integer> publicZoneNameCounts = new ConcurrentHashMap<>();
    private final Map<String, List<PublicAliasZone>> publicAliasZones = new ConcurrentHashMap<>();

    /** For a caller that has no CloudWatch Logs behind it: any log group is taken as a destination for query logs. */
    public Route53Service(StorageFactory factory, EmulatorConfig config, RegionResolver regionResolver,
                          Ec2Service ec2Service) {
        this(factory, config, regionResolver, ec2Service, (logGroupArn, hostedZoneId) -> { }, Clock.systemUTC());
    }

    @Inject
    public Route53Service(StorageFactory factory, EmulatorConfig config, RegionResolver regionResolver,
                          Ec2Service ec2Service, Route53QueryLogDestinations queryLogDestinations, Clock clock) {
        this.zoneStore = factory.create("route53", "route53-zones.json",
                new TypeReference<Map<String, HostedZone>>() {});
        this.delegationSetStore = factory.create("route53", "route53-delegation-sets.json",
                new TypeReference<Map<String, DelegationSet>>() {});
        this.recordStore = factory.create("route53", "route53-records.json",
                new TypeReference<Map<String, List<ResourceRecordSet>>>() {});
        this.healthCheckStore = factory.create("route53", "route53-health-checks.json",
                new TypeReference<Map<String, HealthCheck>>() {});
        this.changeStore = factory.create("route53", "route53-changes.json",
                new TypeReference<Map<String, ChangeInfo>>() {});
        this.tagStore = factory.create("route53", "route53-tags.json",
                new TypeReference<Map<String, Map<String, String>>>() {});
        this.vpcAuthorizationStore = factory.create("route53", "route53-vpc-association-authorizations.json",
                new TypeReference<Map<String, List<VpcAssociation>>>() {});
        this.queryLoggingStore = factory.create("route53", "route53-query-logging-configs.json",
                new TypeReference<Map<String, QueryLoggingConfig>>() {});
        this.cidrCollections = new CidrCollections(factory, regionResolver);
        this.queryLogDestinations = queryLogDestinations;
        this.clock = clock;
        this.queryActivity = new Route53QueryActivity(clock);
        this.guardrails = new Route53ChangeGuardrails(queryActivity, this::servedZones);

        EmulatorConfig.Route53ServiceConfig r53 = config.services().route53();
        List<Optional<String>> configuredNames = List.of(
                r53.defaultNameserver1(),
                r53.defaultNameserver2(),
                r53.defaultNameserver3(),
                r53.defaultNameserver4()
        );
        List<String> effectiveNames = new ArrayList<>(4);
        List<Boolean> configuredSlots = new ArrayList<>(4);
        for (int i = 0; i < 4; i++) {
            configuredSlots.add(configuredNames.get(i).isPresent());
            effectiveNames.add(delegationName(configuredNames.get(i).orElse(DEFAULT_NAME_SERVERS.get(i))));
        }
        this.configuredNameServerSlots = List.copyOf(configuredSlots);
        this.nameServers = List.copyOf(effectiveNames);
        this.defaultAccountId = config.defaultAccountId();
        this.regionResolver = regionResolver;
        this.ec2Service = ec2Service;
        this.vpcAssociationControlPlaneDelayMs = Math.max(0, r53.vpcAssociationControlPlaneDelayMs());
        for (OwnedZone owned : allHostedZonesAcrossAccounts()) {
            zoneNameCounts(owned.zone().isPrivateZone()).merge(
                    lowerName(owned.zone().getName()), 1, Integer::sum);
            indexPublicAliases(owned.zone(), owned.accountId(),
                    getRecordsForZoneAcrossAccounts(owned.accountId(), owned.zone().getId()));
        }
    }

    public TestDnsAnswerResult testDnsAnswer(String hostedZoneId, String recordName, String recordType,
                                             String resolverIp, String subnetIp, String subnetMask) {
        String id = Route53TestDnsAnswer.validate(hostedZoneId, recordName, recordType, resolverIp, subnetIp, subnetMask);
        HostedZone zone = getHostedZoneOwnedByCaller(id);
        if (zone.isPrivateZone()) {
            throw new AwsException("InvalidInput", "TestDNSAnswer supports public hosted zones only.", 400);
        }
        String client = Route53TestDnsAnswer.client(resolverIp, subnetIp, subnetMask);
        return Route53TestDnsAnswer.answer(zone, recordStore.get(id).orElse(List.of()),
                assignedNameServers(zone), recordName, recordType,
                collection -> cidrCollections.locationOf(regionResolver.getAccountId(), collection, client));
    }

    public synchronized DelegationSet createReusableDelegationSet(String callerReference, String hostedZoneId) {
        if (callerReference == null || callerReference.isEmpty() || callerReference.length() > 128) {
            throw new AwsException("InvalidInput", "CallerReference must contain between 1 and 128 characters.", 400);
        }
        for (DelegationSet existing : delegationSetStore.scan(k -> true)) {
            if (existing.callerReference().equals(callerReference)) {
                throw new AwsException("DelegationSetAlreadyCreated",
                        "A reusable delegation set with this caller reference already exists.", 400);
            }
        }
        if (delegationSetStore.keys().size() >= 100) {
            throw new AwsException("LimitsExceeded", "The reusable delegation set limit has been reached.", 400);
        }
        HostedZone source = null;
        if (hostedZoneId != null) {
            String zoneId = hostedZoneId.startsWith(("/" + Route53ResourceType.HOSTED_ZONE.prefix())) ? hostedZoneId.substring(1 + Route53ResourceType.HOSTED_ZONE.prefix().length()) : hostedZoneId;
            if (zoneId.isEmpty() || zoneId.length() > 32) {
                throw new AwsException("InvalidInput", "HostedZoneId must contain between 1 and 32 characters.", 400);
            }
            try {
                source = getHostedZoneOwnedByCaller(zoneId);
            } catch (AwsException e) {
                if (!"NoSuchHostedZone".equals(e.getErrorCode())) {
                    throw e;
                }
                throw new AwsException("HostedZoneNotFound", "The specified hosted zone cannot be found.", 400);
            }
            if (source.isPrivateZone()) {
                throw new AwsException("InvalidArgument", "A private hosted zone cannot have a reusable delegation set.", 400);
            }
            if (source.getDelegationSetId() != null) {
                throw new AwsException("DelegationSetAlreadyReusable", "The hosted zone's delegation set is already reusable.", 400);
            }
        }
        String id = "N" + generateZoneId().substring(1);
        DelegationSet set = new DelegationSet(id, callerReference,
                source == null ? newNameServers(id) : assignedNameServers(source));
        delegationSetStore.put(id, set);
        if (source != null) {
            source.setDelegationSetId(id);
            source.setDelegationNameServers(set.nameServers());
            zoneStore.put(source.getId(), source);
        }
        return set;
    }

    public DelegationSet getReusableDelegationSet(String id) {
        String cleanId = delegationSetId(id);
        return delegationSetStore.get(cleanId).orElseThrow(() ->
                new AwsException("NoSuchDelegationSet", "No reusable delegation set found with ID: " + cleanId, 400));
    }

    public synchronized void deleteReusableDelegationSet(String id) {
        DelegationSet set = getReusableDelegationSet(id);
        if (zoneStore.scan(k -> true).stream().anyMatch(zone -> set.id().equals(zone.getDelegationSetId()))) {
            throw new AwsException("DelegationSetInUse", "The reusable delegation set is associated with a hosted zone.", 400);
        }
        delegationSetStore.delete(set.id());
    }

    public DelegationSet getDelegationSet(HostedZone zone) {
        return zone.getDelegationSetId() == null ? new DelegationSet(null, null, assignedNameServers(zone))
                : getReusableDelegationSet(zone.getDelegationSetId());
    }

    private List<String> newNameServers(String id) {
        BigInteger value = new BigInteger(id, 36);
        List<String> assigned = new ArrayList<>(4);
        for (int i = 0; i < 4; i++) {
            if (configuredNameServerSlots.get(i)) {
                assigned.add(nameServers.get(i));
            } else {
                int slot = value.shiftRight(i * 18).intValue() & 0x3ffff;
                assigned.add(String.format(Locale.ROOT, "ns-%d.awsdns-%02d.%s",
                        (slot & 0x7ff) + 1, (slot >>> 11) % 100, NAME_SERVER_TLDS.get(i)));
            }
        }
        return List.copyOf(assigned);
    }

    public long getReusableDelegationSetCount() {
        return delegationSetStore.keys().size();
    }

    Route53Pagination.Page<DelegationSet> pageReusableDelegationSets(String marker, String maxItems) {
        if (marker != null && marker.length() > 64) {
            throw new AwsException("InvalidInput", "Marker must contain at most 64 characters.", 400);
        }
        int pageSize;
        try {
            BigInteger requested = new BigInteger(maxItems);
            if (requested.signum() <= 0) {
                throw new NumberFormatException("Nonpositive page size");
            }
            pageSize = requested.min(BigInteger.valueOf(100)).intValueExact();
        } catch (NumberFormatException e) {
            throw new AwsException("InvalidInput", "MaxItems must be a positive integer.", 400);
        }
        List<DelegationSet> sets = delegationSetStore.scan(k -> true).stream()
                .filter(set -> marker == null || set.id().compareTo(marker) >= 0)
                .sorted(Comparator.comparing(DelegationSet::id)).toList();
        return Route53Pagination.page(sets, null, pageSize, DelegationSet::id);
    }

    private List<String> assignedNameServers(HostedZone zone) {
        if (zone.getDelegationSetId() != null) {
            return getReusableDelegationSet(zone.getDelegationSetId()).nameServers();
        }
        if (!zone.getDelegationNameServers().isEmpty()) {
            return zone.getDelegationNameServers();
        }
        // Older zones did not store their assignment separately from the apex NS records.
        List<String> stored = recordStore.get(zone.getId()).orElse(List.of()).stream()
                .filter(record -> "NS".equals(record.getType()) && isApexSoaOrNs(record, zone.getName()))
                .flatMap(record -> record.getRecords().stream()).map(ResourceRecord::getValue)
                .map(Route53Service::delegationName).toList();
        return stored.size() == 4 ? stored : nameServers;
    }

    private static String delegationSetId(String id) {
        String cleanId = id == null ? "" : id.startsWith(("/" + Route53ResourceType.DELEGATION_SET.prefix())) ? id.substring(1 + Route53ResourceType.DELEGATION_SET.prefix().length()) : id;
        if (cleanId.isEmpty() || cleanId.length() > 32) {
            throw new AwsException("InvalidInput", "DelegationSetId must contain between 1 and 32 characters.", 400);
        }
        return cleanId;
    }

    // ── Hosted Zones ──────────────────────────────────────────────────────────

    public synchronized CreateZoneResult createHostedZone(String name, String callerReference,
                                                           String comment, VpcAssociation vpcAssociation) {
        return createHostedZone(name, callerReference, comment, vpcAssociation, null);
    }

    public synchronized CreateZoneResult createHostedZone(String name, String callerReference, String comment,
                                                           VpcAssociation vpcAssociation, String delegationSetId) {
        return createHostedZone(name, callerReference, comment, vpcAssociation, delegationSetId, null,
                Route53ZoneFeatures.Change.NONE);
    }

    /**
     * Creates a zone of a tier and with features that are off by default.
     *
     * @param tier null for the {@code STANDARD} tier
     */
    public synchronized CreateZoneResult createHostedZone(String name, String callerReference, String comment,
                                                           VpcAssociation vpcAssociation, String delegationSetId,
                                                           String tier, Route53ZoneFeatures.Change features) {
        HostedZoneFeatures inTier = tier == null ? HostedZoneFeatures.DEFAULT
                : Route53ZoneFeatures.inTier(HostedZoneFeatures.DEFAULT, tier, now());
        return createHostedZone(name, callerReference, comment, vpcAssociation, delegationSetId, DEFAULT_SOA_TTL,
                Route53ZoneFeatures.changed(inTier, vpcAssociation != null, features));
    }

    /** Creates a zone for a service that sets the time to live of the zone's SOA record itself. */
    public synchronized CreateZoneResult createHostedZoneWithSoaTtl(String name, String callerReference,
                                                                     String comment, VpcAssociation vpcAssociation,
                                                                     long soaTtl) {
        return createHostedZone(name, callerReference, comment, vpcAssociation, null, soaTtl,
                HostedZoneFeatures.DEFAULT);
    }

    private CreateZoneResult createHostedZone(String name, String callerReference, String comment,
                                              VpcAssociation vpcAssociation, String delegationSetId, long soaTtl,
                                              HostedZoneFeatures features) {
        // Route 53 stores alphabetic characters of a domain name lowercased
        String normalizedName = lowerName(name);

        for (HostedZone existing : zoneStore.scan(k -> true)) {
            if (existing.getCallerReference().equals(callerReference)) {
                throw new AwsException("HostedZoneAlreadyExists",
                        "A hosted zone with caller reference " + callerReference + " already exists.", 409);
            }
        }

        DelegationSet set = null;
        if (delegationSetId != null) {
            if (vpcAssociation != null) {
                throw new AwsException("InvalidInput", "A private hosted zone cannot use a reusable delegation set.", 400);
            }
            set = getReusableDelegationSet(delegationSetId);
            validateDelegationSetForZone(set, normalizedName);
        }
        String id = generateZoneId();
        String callerAccountId = callerAccountId();
        validateVpcOwnershipIfKnown(vpcAssociation, callerAccountId);
        HostedZone zone = new HostedZone(id, normalizedName, callerReference, comment, vpcAssociation);
        zone.setOwnerAccountId(callerAccountId);
        zone.setFeatures(features.equals(HostedZoneFeatures.DEFAULT) ? null : features);
        zone.setDelegationSetId(set == null ? null : set.id());
        zone.setDelegationNameServers(set != null ? set.nameServers()
                : vpcAssociation != null ? nameServers : newNameServers(id));
        if (vpcAssociation != null) {
            vpcAssociation.setOwnerAccountId(callerAccountId);
        }
        zoneNameCounts(zone.isPrivateZone()).merge(normalizedName, 1, Integer::sum);
        zoneStore.put(id, zone);
        List<ResourceRecordSet> records = buildDefaultRecords(normalizedName, zone.getDelegationNameServers(),
                soaTtl);
        recordStore.put(id, records);
        indexPublicAliases(zone, callerAccountId, records);
        ChangeInfo change = newChange(null);
        return new CreateZoneResult(zone, change);
    }

    private void validateDelegationSetForZone(DelegationSet set, String name) {
        String accountId = callerAccountId();
        List<HostedZone> zones = allHostedZonesAcrossAccounts().stream()
                .filter(owned -> accountId.equals(owned.accountId()) && accountId.equals(ownerAccountId(owned.zone())))
                .map(OwnedZone::zone).toList();
        if (zones.stream().filter(zone -> set.id().equals(zone.getDelegationSetId())).count() >= 100) {
            throw new AwsException("TooManyHostedZones", "The hosted zone limit for this reusable delegation set has been reached.", 400);
        }
        String normalizedName = normalizeRecordName(name);
        for (HostedZone existing : zones) {
            if (existing.isPrivateZone()) {
                continue;
            }
            String existingName = normalizeRecordName(existing.getName());
            boolean related = DomainNames.isWithin(normalizedName, existingName)
                    || DomainNames.isWithin(existingName, normalizedName);
            if (related && assignedNameServers(existing).stream().anyMatch(ns ->
                    set.nameServers().stream().anyMatch(candidate -> ns.equalsIgnoreCase(candidate)))) {
                throw new AwsException("ConflictingDomainExists",
                        "The domain overlaps a public hosted zone that uses the same name servers.", 400);
            }
        }
    }

    public HostedZone getHostedZone(String id) {
        HostedZone zone = getHostedZoneOwnedByCaller(id);
        zone.setResourceRecordSetCount(recordCount(id));
        return zone;
    }

    /** Refuses a hosted zone that is not empty, so that a caller can ask before it readies the zone for deletion. */
    public synchronized void requireEmptyZone(String id) {
        HostedZone zone = getHostedZone(id);
        List<ResourceRecordSet> records = recordStore.get(id).orElse(List.of());
        long nonDefault = records.stream()
                .filter(r -> !isApexSoaOrNs(r, zone.getName()))
                .count();
        if (nonDefault > 0) {
            throw new AwsException("HostedZoneNotEmpty",
                    "The hosted zone contains resource record sets in addition to the default NS and SOA records.", 400);
        }
        if (signingOf(zone).enabled()) {
            throw new AwsException("HostedZoneNotEmpty",
                    "The hosted zone has DNSSEC signing enabled. Disable it before you delete the hosted zone.", 400);
        }
    }

    public synchronized ChangeInfo deleteHostedZone(String id) {
        HostedZone zone = getHostedZone(id);
        requireEmptyZone(id);
        if (featuresOf(zone).acceleratedRecovery()) {
            throw new AwsException("InvalidInput", "The hosted zone has accelerated recovery enabled. "
                    + "Disable it before you delete the hosted zone.", 400);
        }
        zoneStore.delete(id);
        recordStore.delete(id);
        tagStore.delete(Route53ResourceType.HOSTED_ZONE.prefix() + id);
        vpcAuthorizationStore.delete(id);
        findQueryLoggingConfig(id).ifPresent(config -> queryLoggingStore.delete(config.getId()));
        zoneNameCounts(zone.isPrivateZone()).computeIfPresent(lowerName(zone.getName()),
                (k, v) -> v > 1 ? v - 1 : null);
        unindexPublicAliases(zone, ownerAccountId(zone));
        queryActivity.forget(id);
        return newChange(null);
    }

    /**
     * The comment is cleared when the request carries none, which is what AWS does rather than
     * leaving the previous comment in place.
     */
    public synchronized HostedZone updateHostedZoneComment(String id, String comment) {
        HostedZone zone = getHostedZoneOwnedByCaller(id);
        zone.setComment(comment);
        zoneStore.put(id, zone);
        return zone;
    }

    // ── Tier and features ─────────────────────────────────────────────────────

    public static HostedZoneFeatures featuresOf(HostedZone zone) {
        return zone.getFeatures() == null ? HostedZoneFeatures.DEFAULT : zone.getFeatures();
    }

    /** Turns features of a hosted zone on or off, all or none. A dry run is refused alike and changes nothing. */
    public void updateHostedZoneFeatures(String id, Route53ZoneFeatures.Change change, boolean dryRun) {
        changeFeatures(id, dryRun, zone -> Route53ZoneFeatures.changed(featuresOf(zone), zone.isPrivateZone(), change));
    }

    /** Moves a hosted zone to another tier. A dry run is refused alike and changes nothing. */
    public void updateHostedZoneTier(String id, String tier, boolean dryRun) {
        changeFeatures(id, dryRun, zone -> Route53ZoneFeatures.inTier(featuresOf(zone), tier, now()));
    }

    /** Gives a hosted zone back the tier and features it had, for the rollback of a stack. */
    public void restoreHostedZoneFeatures(String id, HostedZoneFeatures features) {
        changeFeatures(id, false, zone -> features);
    }

    private synchronized void changeFeatures(String id, boolean dryRun,
                                             Function<HostedZone, HostedZoneFeatures> change) {
        HostedZone zone = getHostedZoneOwnedByCaller(id);
        HostedZoneFeatures changed = change.apply(zone);
        if (!dryRun) {
            zone.setFeatures(changed);
            zoneStore.put(id, zone);
        }
    }

    private String now() {
        return clock.instant().truncatedTo(ChronoUnit.MILLIS).toString();
    }

    /** The public hosted zones with exactly this name, of every account, for the Change Guardrails. */
    private List<Route53ChangeGuardrails.ServedZone> servedZones(String name) {
        String asked = normalizeRecordName(name);
        return allHostedZonesAcrossAccounts().stream()
                .filter(owned -> !owned.zone().isPrivateZone()
                        && asked.equals(normalizeRecordName(owned.zone().getName())))
                .map(owned -> new Route53ChangeGuardrails.ServedZone(owned.zone().getId(), storedNameServers(owned)))
                .toList();
    }

    /** The name servers of a zone of any account; an older one has them in its NS record at the apex alone. */
    private List<String> storedNameServers(OwnedZone owned) {
        List<String> assigned = owned.zone().getDelegationNameServers();
        return !assigned.isEmpty() ? assigned
                : getRecordsForZoneAcrossAccounts(owned.accountId(), owned.zone().getId()).stream()
                .filter(record -> "NS".equals(record.getType()) && isApexSoaOrNs(record, owned.zone().getName()))
                .flatMap(record -> record.getRecords().stream()).map(ResourceRecord::getValue).toList();
    }

    /** Notes a DNS query for a name of a public hosted zone and which of the zone's records answered it. */
    void noteQuery(PublicDnsZone zone, String recordType) {
        queryActivity.asked(zone.id());
        noteAnswer(zone.id(), zone.matchingRecords(), recordType);
    }

    /** Notes that a public hosted zone does not answer for {@code name} because it delegates a name above it. */
    void noteReferral(PublicDnsZone zone, String name) {
        queryActivity.asked(zone.id());
        delegations(zone, name).forEach(record -> queryActivity.answered(zone.id(), record.getName(), "NS"));
    }

    /** As {@link #noteQuery} for the private hosted zones that answer for a name in a VPC. */
    void notePrivateQuery(String name, String recordType, ClientVpc origin) {
        for (OwnedZone owned : privateDnsZones(name, origin)) {
            String id = owned.zone().getId();
            queryActivity.asked(id);
            noteAnswer(id, findRecordsForName(lowerName(name),
                    List.of(getRecordsForZoneAcrossAccounts(owned.accountId(), id))), recordType);
        }
    }

    private void noteAnswer(String zoneId, List<ResourceRecordSet> matching, String recordType) {
        matching.stream().filter(record -> recordType.equals(record.getType()) || "CNAME".equals(record.getType()))
                .forEach(record -> queryActivity.answered(zoneId, record.getName(), record.getType()));
    }

    public List<HostedZone> listHostedZones(String marker, int maxItems) {
        return pageHostedZones(marker, maxItems).items();
    }

    Route53Pagination.Page<HostedZone> pageHostedZones(String marker, int maxItems) {
        return pageHostedZones(marker, maxItems, null);
    }

    Route53Pagination.Page<HostedZone> pageHostedZones(String marker, int maxItems, String delegationSetId) {
        String selected = delegationSetId == null ? null : getReusableDelegationSet(delegationSetId).id();
        List<HostedZone> all = new ArrayList<>(zoneStore.scan(k -> true));
        if (selected != null) {
            all.removeIf(zone -> !selected.equals(zone.getDelegationSetId()));
        }
        all.sort(Comparator.comparing(HostedZone::getName).thenComparing(HostedZone::getId));
        for (HostedZone zone : all) {
            zone.setResourceRecordSetCount(recordCount(zone.getId()));
        }
        return Route53Pagination.page(all, marker, maxItems, HostedZone::getId);
    }

    public List<HostedZone> listHostedZonesByName(String dnsName, int maxItems) {
        return pageHostedZonesByName(dnsName, null, maxItems).items();
    }

    Route53Pagination.Page<HostedZone> pageHostedZonesByName(String dnsName, String hostedZoneId, int maxItems) {
        List<HostedZone> all = new ArrayList<>(zoneStore.scan(k -> true));
        all.sort(Comparator.comparing((HostedZone zone) -> reversedDnsName(zone.getName()))
                .thenComparing(HostedZone::getId));
        for (HostedZone zone : all) {
            zone.setResourceRecordSetCount(recordCount(zone.getId()));
        }
        if (dnsName != null && !dnsName.isEmpty()) {
            String startName = reversedDnsName(dnsName);
            all.removeIf(zone -> {
                int comparison = reversedDnsName(zone.getName()).compareTo(startName);
                return comparison < 0 || (comparison == 0 && hostedZoneId != null && !hostedZoneId.isEmpty()
                        && zone.getId().compareTo(hostedZoneId) < 0);
            });
        }
        int pageSize = maxItems <= 0 ? maxItems : Math.min(maxItems, 100);
        return Route53Pagination.page(all, null, pageSize, HostedZone::getId);
    }

    static String reversedDnsName(String name) {
        String normalized = lowerName(name);
        List<String> labels = new ArrayList<>();
        int labelStart = 0;
        boolean escaped = false;
        for (int i = 0; i < normalized.length(); i++) {
            char character = normalized.charAt(i);
            if (character == '.' && !escaped) {
                if (i > labelStart) {
                    labels.add(normalized.substring(labelStart, i));
                }
                labelStart = i + 1;
            }
            if (character == '\\' && !escaped) {
                escaped = true;
            } else {
                escaped = false;
            }
        }
        StringBuilder reversed = new StringBuilder(normalized.length());
        for (int i = labels.size() - 1; i >= 0; i--) {
            reversed.append(labels.get(i)).append('.');
        }
        return reversed.toString();
    }

    public long getHostedZoneCount() {
        return zoneStore.keys().size();
    }

    // ── VPC Associations ──────────────────────────────────────────────────────

    public synchronized VpcAssociation createVpcAssociationAuthorization(String zoneId, VpcAssociation vpc) {
        getHostedZoneOwnedByCaller(zoneId);
        rejectAuthorizationMutationOverlap(zoneId);
        resolveVpcOwnerAccount(vpc).ifPresent(vpc::setOwnerAccountId);
        List<VpcAssociation> authorizations = new ArrayList<>(vpcAuthorizationStore.get(zoneId).orElse(List.of()));
        if (findAssociation(authorizations, vpc) == null) {
            if (authorizations.size() >= MAX_VPC_ASSOCIATION_AUTHORIZATIONS) {
                throw new AwsException("TooManyVPCAssociationAuthorizations",
                        "The maximum number of VPC association authorizations has been reached for hosted zone " + zoneId + ".", 400);
            }
            authorizations.add(vpc);
            vpcAuthorizationStore.put(zoneId, authorizations);
            markMutationBusy(authorizationMutationBusyUntilNanos, zoneId);
        }
        return vpc;
    }

    public synchronized void deleteVpcAssociationAuthorization(String zoneId, VpcAssociation vpc) {
        getHostedZoneOwnedByCaller(zoneId);
        rejectAuthorizationMutationOverlap(zoneId);
        List<VpcAssociation> authorizations = new ArrayList<>(vpcAuthorizationStore.get(zoneId).orElse(List.of()));
        VpcAssociation existing = findAssociation(authorizations, vpc);
        if (existing == null) {
            throw new AwsException("VPCAssociationAuthorizationNotFound",
                    "The VPC that you specified is not authorized to be associated with the hosted zone.", 404);
        }
        authorizations.remove(existing);
        if (authorizations.isEmpty()) {
            vpcAuthorizationStore.delete(zoneId);
        } else {
            vpcAuthorizationStore.put(zoneId, authorizations);
        }
        markMutationBusy(authorizationMutationBusyUntilNanos, zoneId);
    }

    public List<VpcAssociation> listVpcAssociationAuthorizations(String zoneId) {
        getHostedZoneOwnedByCaller(zoneId);
        List<VpcAssociation> authorizations = new ArrayList<>(vpcAuthorizationStore.get(zoneId).orElse(List.of()));
        authorizations.sort((a, b) -> {
            int id = a.getVpcId().compareTo(b.getVpcId());
            return id != 0 ? id : a.getVpcRegion().compareTo(b.getVpcRegion());
        });
        return authorizations;
    }

    /** Associates a VPC with a private hosted zone. */
    public synchronized ChangeInfo associateVpcWithHostedZone(String zoneId, VpcAssociation vpc,
                                                              String comment) {
        OwnedZone ownedZone = getHostedZoneAcrossAccounts(zoneId);
        HostedZone zone = ownedZone.zone();
        if (!zone.isPrivateZone()) {
            throw new AwsException("PublicZoneVPCAssociation",
                    "You're trying to associate a VPC with a public hosted zone. "
                            + "Public hosted zones can't be associated with a VPC.", 400);
        }
        rejectHostedZoneMutationOverlap(zoneId);
        if (findAssociation(zone, vpc) == null) {
            String callerAccountId = callerAccountId();
            validateVpcOwnershipIfKnown(vpc, callerAccountId);
            List<VpcAssociation> authorizations = new ArrayList<>(
                    getVpcAuthorizationsForAccount(ownedZone.accountId(), zoneId));
            VpcAssociation authorization = findAssociation(authorizations, vpc);
            boolean crossAccount = !callerAccountId.equals(ownerAccountId(zone));
            if (crossAccount && authorization == null) {
                throw new AwsException("NotAuthorizedException",
                        "Associating the specified VPC with the specified hosted zone has not been authorized.", 401);
            }
            if (crossAccount && authorization.getOwnerAccountId() == null) {
                String resolvedOwner = resolveVpcOwnerAccount(vpc).orElseThrow(() ->
                        new AwsException("InvalidVPCId",
                                "The VPC ID that you specified either isn't a valid ID or the current account is not authorized to access this VPC.",
                                400));
                authorization.setOwnerAccountId(resolvedOwner);
                putVpcAuthorizationsForAccount(ownedZone.accountId(), zoneId, authorizations);
            }
            if (authorization != null && authorization.getOwnerAccountId() != null
                    && !authorization.getOwnerAccountId().equals(callerAccountId)) {
                throw new AwsException("NotAuthorizedException",
                        "Associating the specified VPC with the specified hosted zone has not been authorized.", 401);
            }
            if (zone.getVpcAssociations().size() >= MAX_VPC_ASSOCIATIONS_PER_ZONE) {
                throw new AwsException("LimitsExceeded",
                        "The maximum number of VPCs that can be associated with this hosted zone has been reached.", 400);
            }
            for (HostedZone other : listHostedZonesByVpc(vpc.getVpcId(), vpc.getVpcRegion())) {
                if (!other.getId().equals(zoneId) && other.getName().equals(zone.getName())) {
                    throw new AwsException("ConflictingDomainExists",
                            "The VPC that you chose, " + vpc.getVpcId() + " in region " + vpc.getVpcRegion()
                                    + ", is already associated with another hosted zone that has the same name.",
                            400);
                }
            }
            vpc.setOwnerAccountId(resolveVpcOwnerAccount(vpc).orElse(callerAccountId));
            zone.getVpcAssociations().add(vpc);
            putZoneForAccount(ownedZone.accountId(), zoneId, zone);
            markMutationBusy(hostedZoneMutationBusyUntilNanos, zoneId);
        }
        return newChange(comment);
    }

    /**
     * Disassociates a VPC from a private hosted zone. AWS refuses to remove the
     * only remaining association — the zone would become unresolvable.
     */
    public synchronized ChangeInfo disassociateVpcFromHostedZone(String zoneId, VpcAssociation vpc,
                                                                 String comment) {
        OwnedZone ownedZone = getHostedZoneAcrossAccounts(zoneId);
        HostedZone zone = ownedZone.zone();
        VpcAssociation existing = findAssociation(zone, vpc);
        if (existing == null) {
            throw new AwsException("VPCAssociationNotFound",
                    "The VPC " + vpc.getVpcId() + " in region " + vpc.getVpcRegion()
                            + " is not associated with hosted zone " + zoneId + ".", 404);
        }
        String associationOwner = existing.getOwnerAccountId();
        String callerAccountId = callerAccountId();
        String zoneOwner = ownerAccountId(zone);
        if (associationOwner == null && !zoneOwner.equals(callerAccountId)) {
            associationOwner = resolveVpcOwnerAccount(existing).orElseThrow(() ->
                    new AwsException("InvalidVPCId",
                            "The VPC ID that you specified either isn't a valid ID or the current account is not authorized to access this VPC.",
                            400));
            if (!associationOwner.equals(callerAccountId)) {
                throw new AwsException("InvalidVPCId",
                        "The VPC ID that you specified either isn't a valid ID or the current account is not authorized to access this VPC.",
                        400);
            }
            existing.setOwnerAccountId(associationOwner);
            putZoneForAccount(ownedZone.accountId(), zoneId, zone);
        }
        if (associationOwner != null
                && !associationOwner.equals(callerAccountId)
                && !zoneOwner.equals(callerAccountId)) {
            throw new AwsException("InvalidVPCId",
                    "The VPC ID that you specified either isn't a valid ID or the current account is not authorized to access this VPC.",
                    400);
        }
        if (zone.getVpcAssociations().size() == 1) {
            throw new AwsException("LastVPCAssociation",
                    "The VPC that you chose, " + vpc.getVpcId() + " in region " + vpc.getVpcRegion()
                            + ", is the last VPC that is associated with the hosted zone.", 400);
        }
        zone.getVpcAssociations().remove(existing);
        putZoneForAccount(ownedZone.accountId(), zoneId, zone);
        markMutationBusy(hostedZoneMutationBusyUntilNanos, zoneId);
        return newChange(comment);
    }

    /**
     * Returns every hosted zone associated with the given VPC, regardless of the
     * account that created the zone.
     */
    public List<HostedZone> listHostedZonesByVpc(String vpcId, String vpcRegion) {
        List<HostedZone> matches = new ArrayList<>();
        for (OwnedZone owned : allHostedZonesAcrossAccounts()) {
            HostedZone zone = owned.zone();
            if (findAssociation(zone, new VpcAssociation(vpcId, vpcRegion)) != null) {
                if (zone.getOwnerAccountId() == null) {
                    zone.setOwnerAccountId(owned.accountId());
                }
                matches.add(zone);
            }
        }
        // Tie-break by id: name alone leaves equal-named zones ordered by the backing store's
        // own iteration, which can differ between the page-1 and page-2 scans and desync the
        // id-based NextToken continuation point (skipping or repeating an entry).
        matches.sort((a, b) -> {
            int cmp = a.getName().compareTo(b.getName());
            return cmp != 0 ? cmp : a.getId().compareTo(b.getId());
        });
        return matches;
    }

    /**
     * {@link VpcAssociation} has no value equality, so associations are matched on
     * their ID and region rather than by object identity.
     */
    private static VpcAssociation findAssociation(HostedZone zone, VpcAssociation vpc) {
        if (zone.getVpcAssociations() == null) {
            return null;
        }
        return findAssociation(zone.getVpcAssociations(), vpc);
    }

    private static VpcAssociation findAssociation(List<VpcAssociation> associations, VpcAssociation vpc) {
        for (VpcAssociation candidate : associations) {
            if (vpc.getVpcId().equals(candidate.getVpcId())
                    && vpc.getVpcRegion().equals(candidate.getVpcRegion())) {
                return candidate;
            }
        }
        return null;
    }

    // ── Resource Record Sets ──────────────────────────────────────────────────

    public synchronized ChangeInfo changeResourceRecordSets(String zoneId,
                                                             List<Map<String, Object>> changes,
                                                             String comment) {
        return changeResourceRecordSets(zoneId, changes, comment, false);
    }

    /**
     * Changes the records of a zone back as a stack's rollback does, in the reverse order of the update: a record may
     * route to a location of a CIDR collection that the rollback gives back only after it. What was there before is
     * held against no change guardrail and no rule on records beside each other.
     */
    public synchronized ChangeInfo restoreResourceRecordSets(String zoneId, List<Map<String, Object>> changes,
                                                             String comment) {
        return changeResourceRecordSets(zoneId, changes, comment, true);
    }

    private ChangeInfo changeResourceRecordSets(String zoneId, List<Map<String, Object>> changes, String comment,
                                                boolean restores) {
        HostedZone zone = getHostedZone(zoneId);
        List<ResourceRecordSet> current = new ArrayList<>(
                recordStore.get(zoneId).orElse(new ArrayList<>()));

        for (Map<String, Object> change : changes) {
            String action = (String) change.get("action");
            ResourceRecordSet rrs = (ResourceRecordSet) change.get("rrs");
            validateChange(action, rrs, current, zone.getName());
            applyChange(action, rrs, current);
        }
        // Against what the whole batch leaves, so that it can take the records of a name to another collection.
        for (Map<String, Object> change : changes) {
            if (!"DELETE".equals(change.get("action"))) {
                ResourceRecordSet changed = (ResourceRecordSet) change.get("rrs");
                validateCidrRouting(changed, current, zone, restores);
                Route53AzAffinityRouting.requireValid(changed);
                if (!restores) {
                    requireOneKindBesideAzAffinity(changed, current);
                }
            }
        }

        if (!restores) {
            guardrails.check(zone, recordStore.get(zoneId).orElse(List.of()), current, changes.stream()
                    .filter(change -> !"DELETE".equals(change.get("action")))
                    .map(change -> (ResourceRecordSet) change.get("rrs")).toList());
        }

        zone.setResourceRecordSetCount(current.size());
        zoneStore.put(zoneId, zone);
        recordStore.put(zoneId, current);
        indexPublicAliases(zone, ownerAccountId(zone), current);
        return newChange(comment);
    }

    public List<ResourceRecordSet> listResourceRecordSets(String zoneId, String startName,
                                                           String startType, int maxItems) {
        return listResourceRecordSets(zoneId, startName, startType, null, maxItems);
    }

    /**
     * Record sets in the order the listing returns them: the name lowercased and decoded, then the type, then the
     * routing set identifier, because one name and type can hold several weighted, latency, failover or geolocation
     * record sets. A page that ends inside such a group can only name where the next one starts through
     * {@code NextRecordIdentifier}, so the identifier joins the order and the start filter alike.
     */
    public List<ResourceRecordSet> listResourceRecordSets(String zoneId, String startName, String startType,
                                                          String startIdentifier, int maxItems) {
        getHostedZone(zoneId);
        List<ResourceRecordSet> records = new ArrayList<>(
                recordStore.get(zoneId).orElse(List.of()));

        records.sort((a, b) -> {
            int cmp = Route53RecordName.sortKey(a.getName()).compareTo(Route53RecordName.sortKey(b.getName()));
            if (cmp != 0) return cmp;
            cmp = a.getType().compareTo(b.getType());
            if (cmp != 0) {
                return cmp;
            }
            return identifierSortKey(a.getSetIdentifier()).compareTo(identifierSortKey(b.getSetIdentifier()));
        });

        if (startName != null && !startName.isEmpty()) {
            String startKey = Route53RecordName.sortKey(startName);
            String startId = blankToNull(startIdentifier);
            final String finalStartType = startType;
            records = records.stream()
                    .filter(r -> {
                        int cmp = Route53RecordName.sortKey(r.getName()).compareTo(startKey);
                        if (cmp == 0 && finalStartType != null && !finalStartType.isEmpty()) {
                            cmp = r.getType().compareTo(finalStartType);
                            if (cmp == 0 && startId != null) {
                                return identifierSortKey(r.getSetIdentifier()).compareTo(startId) >= 0;
                            }
                        }
                        return cmp >= 0;
                    })
                    .toList();
            records = new ArrayList<>(records);
        }

        if (maxItems > 0 && records.size() > maxItems) {
            return records.subList(0, maxItems);
        }
        return records;
    }

    /** The routing set identifier as listed: an absent or blank one holds the first place in its group. */
    private static String identifierSortKey(String setIdentifier) {
        return blankToNull(setIdentifier) == null ? "" : setIdentifier;
    }

    // ── Changes ───────────────────────────────────────────────────────────────

    public ChangeInfo getChange(String changeId) {
        return changeStore.get(changeId).orElseThrow(() ->
                new AwsException("NoSuchChange",
                        "No change found with ID: " + changeId, 404));
    }

    // ── Health Checks ─────────────────────────────────────────────────────────

    /**
     * A caller reference makes the create safe to retry: the same reference with the same settings
     * (the request's canonical {@code requestSettings}) returns the health check it already created,
     * and different settings are refused.
     */
    public synchronized HealthCheck createHealthCheck(String callerReference, HealthCheckConfig cfg,
                                                      String requestSettings) {
        for (HealthCheck existing : healthCheckStore.scan(k -> true)) {
            if (existing.getCallerReference().equals(callerReference)) {
                if (requestSettings.equals(existing.getRequestSettings())) {
                    return existing;
                }
                throw new AwsException("HealthCheckAlreadyExists",
                        "A health check with caller reference " + callerReference + " already exists.", 409);
            }
        }
        String id = UUID.randomUUID().toString();
        HealthCheck hc = new HealthCheck(id, callerReference, cfg, requestSettings);
        healthCheckStore.put(id, hc);
        return hc;
    }

    public long getHealthCheckCount() {
        return healthCheckStore.keys().size();
    }

    public HealthCheck getHealthCheck(String id) {
        return healthCheckStore.get(id).orElseThrow(() ->
                new AwsException("NoSuchHealthCheck",
                        "No health check found with ID: " + id, 404));
    }

    public void deleteHealthCheck(String id) {
        getHealthCheck(id);
        healthCheckStore.delete(id);
        tagStore.delete(Route53ResourceType.HEALTH_CHECK.prefix() + id);
    }

    public List<HealthCheck> listHealthChecks(String marker, int maxItems) {
        return pageHealthChecks(marker, maxItems).items();
    }

    Route53Pagination.Page<HealthCheck> pageHealthChecks(String marker, int maxItems) {
        List<HealthCheck> all = new ArrayList<>(healthCheckStore.scan(k -> true));
        all.sort(Comparator.comparing(HealthCheck::getId));
        return Route53Pagination.page(all, marker, maxItems, HealthCheck::getId);
    }

    public HealthCheck updateHealthCheck(String id, HealthCheckConfig cfg) {
        HealthCheck hc = getHealthCheck(id);
        hc.setConfig(cfg);
        hc.setHealthCheckVersion(hc.getHealthCheckVersion() + 1);
        healthCheckStore.put(id, hc);
        return hc;
    }

    // ── Query logging ─────────────────────────────────────────────────────────

    /**
     * Starts sending the DNS queries of a hosted zone to a CloudWatch Logs log group. A zone has at most one
     * configuration ({@code QueryLoggingConfigAlreadyExists}), and the log group must be one Route 53 can write to
     * ({@link Route53QueryLogDestinations}).
     */
    public synchronized QueryLoggingConfig createQueryLoggingConfig(String hostedZoneId, String logGroupArn) {
        getHostedZoneOwnedByCaller(hostedZoneId);
        if (findQueryLoggingConfig(hostedZoneId).isPresent()) {
            throw new AwsException("QueryLoggingConfigAlreadyExists",
                    "A query logging configuration already exists for the hosted zone " + hostedZoneId + ".", 409);
        }
        queryLogDestinations.requireDeliverable(logGroupArn, hostedZoneId);
        QueryLoggingConfig config = new QueryLoggingConfig(UUID.randomUUID().toString(), hostedZoneId, logGroupArn);
        queryLoggingStore.put(config.getId(), config);
        return config;
    }

    public QueryLoggingConfig getQueryLoggingConfig(String id) {
        return queryLoggingStore.get(id).orElseThrow(() ->
                new AwsException("NoSuchQueryLoggingConfig",
                        "No query logging configuration found with ID: " + id, 404));
    }

    /** The query logging configuration of a hosted zone, empty while it has none. */
    public Optional<QueryLoggingConfig> findQueryLoggingConfig(String hostedZoneId) {
        return queryLoggingStore.scan(k -> true).stream()
                .filter(config -> hostedZoneId.equals(config.getHostedZoneId()))
                .findFirst();
    }

    /** Stores {@code config}, which a stack deleted to make another for its zone and puts back. */
    public synchronized void restoreQueryLoggingConfig(QueryLoggingConfig config) {
        findQueryLoggingConfig(config.getHostedZoneId()).ifPresent(other -> queryLoggingStore.delete(other.getId()));
        queryLoggingStore.put(config.getId(), config);
    }

    public synchronized void deleteQueryLoggingConfig(String id) {
        getQueryLoggingConfig(id);
        queryLoggingStore.delete(id);
    }

    /** One page of the configurations, those of one hosted zone when {@code hostedZoneId} names it. */
    Route53Pagination.Page<QueryLoggingConfig> pageQueryLoggingConfigs(String hostedZoneId, String nextToken,
                                                                       int maxResults) {
        if (hostedZoneId != null && !hostedZoneId.isEmpty()) {
            getHostedZoneOwnedByCaller(hostedZoneId);
        }
        List<QueryLoggingConfig> all = new ArrayList<>(queryLoggingStore.scan(k -> true).stream()
                .filter(config -> hostedZoneId == null || hostedZoneId.isEmpty()
                        || hostedZoneId.equals(config.getHostedZoneId()))
                .toList());
        all.sort(Comparator.comparing(QueryLoggingConfig::getId));
        return Route53Pagination.page(all, nextToken, maxResults, QueryLoggingConfig::getId);
    }

    // ── DNSSEC signing ────────────────────────────────────────────────────────

    static HostedZoneSigning signingOf(HostedZone zone) {
        return zone.getSigning() == null ? new HostedZoneSigning(false, List.of()) : zone.getSigning();
    }

    /** Stores what {@code change} makes of the signing of a hosted zone; one it refuses changes nothing. */
    synchronized ChangeInfo changeSigning(String hostedZoneId, UnaryOperator<HostedZoneSigning> change) {
        HostedZone zone = getHostedZoneOwnedByCaller(hostedZoneId);
        zone.setSigning(change.apply(signingOf(zone)));
        zoneStore.put(hostedZoneId, zone);
        return newChange(null);
    }

    /** The values of the DS records that the public hosted zone above {@code zoneName} has for it, in any account. */
    List<String> parentDsRecords(String zoneName) {
        String name = normalizeRecordName(zoneName);
        List<PublicDnsZone> parents = publicDnsZones(name.substring(name.indexOf('.') + 1));
        return parents.size() != 1 ? List.of() : parents.getFirst().records().stream()
                .filter(record -> "DS".equals(record.getType()) && record.getRecords() != null
                        && name.equals(normalizeRecordName(record.getName())))
                .flatMap(record -> record.getRecords().stream())
                .map(ResourceRecord::getValue)
                .toList();
    }

    // ── Tags ──────────────────────────────────────────────────────────────────

    public Map<String, String> listTagsForResource(String resourceType, String resourceId) {
        requireTaggedResource(resourceType, resourceId);
        return tagStore.get(resourceType + "/" + resourceId).orElse(Collections.emptyMap());
    }

    /** The tags of each of {@code resourceIds}, in the order given; one that does not exist fails them all. */
    public Map<String, Map<String, String>> listTagsForResources(String resourceType, List<String> resourceIds) {
        Map<String, Map<String, String>> tags = new LinkedHashMap<>();
        for (String resourceId : resourceIds) {
            if ("healthcheck".equals(resourceType)) {
                Route53RequestShapes.requireLength("healthCheckId", resourceId, MAX_HEALTH_CHECK_ID_LENGTH);
            }
            tags.put(resourceId, listTagsForResource(resourceType, resourceId));
        }
        return tags;
    }

    public void changeTagsForResource(String resourceType, String resourceId,
                                      List<Map<String, String>> addTags, List<String> removeTagKeys) {
        requireTaggedResource(resourceType, resourceId);
        String key = resourceType + "/" + resourceId;
        Map<String, String> tags = new LinkedHashMap<>(tagStore.get(key).orElse(new LinkedHashMap<>()));
        if (removeTagKeys != null) {
            removeTagKeys.forEach(tags::remove);
        }
        if (addTags != null) {
            addTags.forEach(t -> {
                if (t.get("Key") != null) {
                    tags.put(t.get("Key"), t.getOrDefault("Value", ""));
                }
            });
        }
        tagStore.put(key, tags);
    }

    /**
     * A hosted zone or health check the tag operations name must exist, as {@code NoSuchHostedZone} and
     * {@code NoSuchHealthCheck} in the API reference of {@code ChangeTagsForResource} and {@code ListTagsForResource}.
     * Any other resource type keeps its tags unchecked.
     */
    private void requireTaggedResource(String resourceType, String resourceId) {
        Object ignored = switch (resourceType) {
            case "hostedzone" -> getHostedZoneOwnedByCaller(resourceId);
            case "healthcheck" -> getHealthCheck(resourceId);
            default -> null;
        };
    }

    /**
     * The tags Route 53 keeps on the resource of {@code accountId} an ARN names as {@code <type>/<id>}, the key
     * {@code ChangeTagsForResource} keeps them under, read in place; empty for a type Route 53 holds no resource of, or
     * an id naming none. {@code ChangeTagsForResource} keeps tags under any other type, a resource behind it or
     * not, so they count only for a resource this service holds: a hosted zone or a health check. A health check
     * source, a type the tag operations already take, has its tags read here once this service holds one.
     */
    public Map<String, String> heldTags(String type, String id, String accountId) {
        Objects.requireNonNull(type);
        boolean held;
        if (Route53ResourceType.HOSTED_ZONE.stem().equals(type)) {
            held = AccountAwareStorageBackend.readInAccount(zoneStore, accountId, id).isPresent();
        } else if (Route53ResourceType.HEALTH_CHECK.stem().equals(type)) {
            held = AccountAwareStorageBackend.readInAccount(healthCheckStore, accountId, id).isPresent();
        } else {
            held = false;
        }
        if (!held) {
            return Map.of();
        }
        return AccountAwareStorageBackend.readInAccount(tagStore, accountId, type + "/" + id)
                .<Map<String, String>>map(LinkedHashMap::new)
                .orElse(Map.of());
    }

    // ── CIDR collections ──────────────────────────────────────────────────────

    public synchronized CidrCollection createCidrCollection(String name, String callerReference) {
        return cidrCollections.create(name, callerReference);
    }

    public CidrCollection getCidrCollection(String id) {
        return cidrCollections.require(id);
    }

    public String cidrCollectionArn(String id) {
        return cidrCollections.arn(id);
    }

    synchronized ChangeInfo changeCidrCollection(String id, Long version, List<CidrCollections.Change> changes) {
        cidrCollections.change(id, version, changes);
        return newChange(null);
    }

    /** Leaves the collection with the CIDR blocks of {@code locations} and no others. */
    public synchronized void replaceCidrLocations(String id, List<CidrCollections.Change> locations) {
        cidrCollections.replace(id, locations);
    }

    /** @param withBlocks whether the collection goes with its CIDR blocks, which the API wants to be gone first */
    public synchronized void deleteCidrCollection(String id, boolean withBlocks) {
        cidrCollections.delete(id, recordStore.scan(zoneId -> true).stream()
                .flatMap(List::stream)
                .map(ResourceRecordSet::getCidrRoutingConfig)
                .anyMatch(routing -> routing != null && id.equals(routing.collectionId())), withBlocks);
    }

    /** The location, in a collection of the hosted zone's account, of a query that comes from {@code clientAddress}. */
    Optional<String> cidrLocation(String zoneId, String collectionId, String clientAddress) {
        return cidrCollections.locationOf(getHostedZoneAcrossAccounts(zoneId).accountId(), collectionId,
                CidrCollections.client(clientAddress, null));
    }

    PaginatedResult<CidrCollection> listCidrCollections(String maxResults, String nextToken) {
        return cidrCollections.list(maxResults, nextToken);
    }

    PaginatedResult<String> listCidrLocations(String id, String maxResults, String nextToken) {
        return cidrCollections.locations(id, maxResults, nextToken);
    }

    PaginatedResult<CidrCollections.Block> listCidrBlocks(String id, String locationName, String maxResults,
                                                          String nextToken) {
        return cidrCollections.blocks(id, locationName, maxResults, nextToken);
    }

    /**
     * A record set routed by CIDR names a location of a collection, the one its siblings, the record sets of the same
     * name and type, name. They are all routed by CIDR or none is, and a private hosted zone cannot route by CIDR.
     */
    private void validateCidrRouting(ResourceRecordSet rrs, List<ResourceRecordSet> current, HostedZone zone,
                                     boolean restores) {
        CidrRoutingConfig routing = rrs.getCidrRoutingConfig();
        String name = normalizeRecordName(rrs.getName());
        List<ResourceRecordSet> siblings = current.stream()
                .filter(sibling -> !sameRecord(sibling, rrs) && rrs.getType().equals(sibling.getType())
                        && name.equals(normalizeRecordName(sibling.getName())))
                .toList();
        if (siblings.stream().anyMatch(sibling -> (sibling.getCidrRoutingConfig() == null) != (routing == null))) {
            throw refusedRecordSet(name, rrs, " cannot be created because IP-based and other RRSets cannot have the "
                    + "same name and type");
        }
        if (routing == null) {
            return;
        }
        if (blankToNull(rrs.getSetIdentifier()) == null) {
            throw refusedRecordSet(name, rrs, " has a CidrRoutingConfig and requires a SetIdentifier");
        }
        if (zone.isPrivateZone()) {
            throw refusedRecordSet(name, rrs, " cannot use IP-based routing in a private hosted zone");
        }
        for (ResourceRecordSet sibling : siblings) {
            CidrRoutingConfig held = sibling.getCidrRoutingConfig();
            if (!routing.collectionId().equals(held.collectionId())) {
                throw refusedRecordSet(name, rrs, ", SetIdentifier " + sibling.getSetIdentifier()
                        + ", and routing to CidrCollectionId=" + routing.collectionId() + " CidrLocationId="
                        + routing.locationName() + " cannot be created because a CIDR RRSets with a different "
                        + "collection id (" + held.collectionId() + ") already exist");
            }
        }
        if (!restores && !cidrCollections.holds(routing)) {
            throw refusedRecordSet(name, rrs, " routes to CidrCollectionId=" + routing.collectionId()
                    + " CidrLocationId=" + routing.locationName() + ", which does not exist");
        }
    }

    private static AwsException refusedRecordSet(String name, ResourceRecordSet rrs, String reason) {
        return new AwsException("InvalidChangeBatch",
                "[RRSet with DNS name " + name + ", type " + rrs.getType() + reason + "]", 400);
    }

    // ── Helpers ───────────────────────────────────────────────────────────────

    public List<String> getNameServers() {
        return nameServers;
    }

    public List<String> getAssignedNameServers(String hostedZoneId) {
        return getDelegationSet(getHostedZone(hostedZoneId)).nameServers();
    }

    public String getDefaultAccountId() {
        return defaultAccountId;
    }

    public String ownerAccountId(HostedZone zone) {
        return zone.getOwnerAccountId() != null ? zone.getOwnerAccountId() : defaultAccountId;
    }

    private OwnedZone getHostedZoneAcrossAccounts(String zoneId) {
        if (zoneStore instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<HostedZone> accountAware =
                    (AccountAwareStorageBackend<HostedZone>) rawAccountAware;
            AccountAwareStorageBackend.OwnedEntry<HostedZone> entry = accountAware.findAnyAccountEntry(zoneId)
                    .orElseThrow(() -> new AwsException("NoSuchHostedZone",
                            "No hosted zone found with ID: " + zoneId, 404));
            if (entry.value().getOwnerAccountId() == null) {
                entry.value().setOwnerAccountId(entry.account());
            }
            return new OwnedZone(entry.account(), entry.value());
        }
        HostedZone zone = getHostedZone(zoneId);
        return new OwnedZone(ownerAccountId(zone), zone);
    }

    private List<OwnedZone> allHostedZonesAcrossAccounts() {
        if (zoneStore instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<HostedZone> accountAware =
                    (AccountAwareStorageBackend<HostedZone>) rawAccountAware;
            return accountAware.scanAllAccountEntries(k -> true).stream()
                    .map(entry -> new OwnedZone(entry.accountId(), entry.value()))
                    .toList();
        }
        return zoneStore.scan(k -> true).stream()
                .map(zone -> new OwnedZone(ownerAccountId(zone), zone))
                .toList();
    }

    public boolean isCoveredByPrivateZone(String qname, ClientVpc origin) {
        return !privateDnsZones(qname, origin).isEmpty();
    }

    /** Includes only the most specific private zones associated with the querying VPC. */
    public Set<String> privateDnsZoneIds(String qname, ClientVpc origin) {
        return privateDnsZones(qname, origin).stream()
                .map(owned -> owned.zone().getId()).collect(Collectors.toSet());
    }

    public List<ResourceRecordSet> findPrivateRecordsForName(String qname, ClientVpc origin) {
        List<OwnedZone> zones = privateDnsZones(qname, origin);
        return zones.isEmpty() ? List.of() : findRecordsForName(lowerName(qname),
                zones.stream().map(owned -> getRecordsForZoneAcrossAccounts(
                        owned.accountId(), owned.zone().getId())).toList());
    }

    public boolean hasPrivateRecordsBeneath(String qname, ClientVpc origin) {
        List<OwnedZone> zones = privateDnsZones(qname, origin);
        if (zones.isEmpty()) {
            return false;
        }
        String suffix = "." + lowerName(qname);
        return zones.stream().flatMap(owned -> getRecordsForZoneAcrossAccounts(
                        owned.accountId(), owned.zone().getId()).stream())
                .anyMatch(record -> lowerName(record.getName()).endsWith(suffix));
    }

    private List<OwnedZone> privateDnsZones(String qname, ClientVpc origin) {
        if (origin == null || qname == null || qname.isBlank()) {
            return List.of();
        }
        String name = lowerName(qname);
        List<OwnedZone> zones = mostSpecificZones(name, true, owned ->
                owned.zone().getVpcAssociations().stream().anyMatch(association ->
                        origin.vpcId().equals(association.getVpcId())
                                && origin.region().equals(association.getVpcRegion())
                                && origin.accountId().equals(association.getOwnerAccountId() != null
                                ? association.getOwnerAccountId()
                                : resolveVpcOwnerAccount(association).orElse(owned.accountId()))));
        return !zones.isEmpty() && zones.stream().allMatch(owned -> fallsBackToPublicDns(owned, name))
                ? List.of() : zones;
    }

    /**
     * Whether a private hosted zone leaves {@code name} to public DNS: it has no records of the name or beneath it, and
     * "fallback does not occur when the name exists but has no record of the requested type"
     * (https://docs.aws.amazon.com/Route53/latest/APIReference/API_UpdateHostedZoneFeatures.html). A name it delegates
     * is not one it knows to be missing.
     */
    private boolean fallsBackToPublicDns(OwnedZone owned, String name) {
        if (!featuresOf(owned.zone()).publicDnsFallback()) {
            return false;
        }
        String asked = normalizeRecordName(name);
        List<ResourceRecordSet> records = getRecordsForZoneAcrossAccounts(owned.accountId(), owned.zone().getId());
        return findRecordsForName(name, List.of(records)).isEmpty() && records.stream().noneMatch(record -> {
            String recordName = normalizeRecordName(record.getName());
            return recordName.endsWith("." + asked) || "NS".equals(record.getType())
                    && !isApexSoaOrNs(record, owned.zone().getName()) && DomainNames.isWithin(asked, recordName);
        });
    }

    static List<ResourceRecordSet> findRecordsForName(String normalizedQname,
                                                              List<List<ResourceRecordSet>> zoneRecords) {
        // Stored names are compared by their decoded spelling, as the zone's records are named in the API: a name
        // persisted with octal escape codes (\127 for W, \052 for *) is the record its letters name. Stored data is
        // not rewritten.
        String qname = normalizeRecordName(normalizedQname);
        List<ResourceRecordSet> nameMatches = new ArrayList<>();
        List<ResourceRecordSet> wildcardMatches = new ArrayList<>();

        for (List<ResourceRecordSet> records : zoneRecords) {
            List<ResourceRecordSet> zoneWildcards = new ArrayList<>();
            for (ResourceRecordSet rrs : records) {
                String rName = normalizeRecordName(rrs.getName());
                if (rName.equals(qname)) {
                    nameMatches.add(rrs);
                } else if (wildcardSuffix(rName) != null) {
                    zoneWildcards.add(rrs);
                }
            }
            if (nameMatches.isEmpty()) {
                for (ResourceRecordSet rrs : zoneWildcards) {
                    String rName = normalizeRecordName(rrs.getName());
                    String wildcardSuffix = wildcardSuffix(rName); // e.g. "corp.internal."
                    if (qname.endsWith("." + wildcardSuffix)) {
                        // A wildcard cannot match when the name or an ancestor closer than the wildcard's
                        // parent exists, and a name with records only beneath it exists too (RFC 4592 2.2)
                        boolean closerNameExists = records.stream()
                                .map(r -> normalizeRecordName(r.getName()))
                                .anyMatch(n -> sharedSuffixLength(n, qname) > wildcardSuffix.length());
                        if (!closerNameExists) {
                            wildcardMatches.add(rrs);
                        }
                    }
                }
            }
        }
        return !nameMatches.isEmpty() ? nameMatches : wildcardMatches;
    }

    /** Parent domain of a wildcard record name, accepting both Route 53's {@code \052.} and legacy {@code *.} forms. */
    private static String wildcardSuffix(String rName) {
        if (rName.startsWith("\\052.")) {
            return rName.substring(5);
        }
        if (rName.startsWith("*.")) {
            return rName.substring(2);
        }
        return null;
    }

    /** Length of the longest whole-label suffix two normalized names share, trailing dot included. */
    private static int sharedSuffixLength(String a, String b) {
        int i = a.length();
        int j = b.length();
        int shared = 0;
        while (i > 0 && j > 0 && a.charAt(i - 1) == b.charAt(j - 1)) {
            i--;
            j--;
            boolean labelStart = (i == 0 || a.charAt(i - 1) == '.') && (j == 0 || b.charAt(j - 1) == '.');
            if (labelStart) {
                shared = a.length() - i;
            }
        }
        return shared;
    }

    record PublicDnsZone(String id, String name, List<ResourceRecordSet> matchingRecords,
                         List<ResourceRecordSet> records) {

        /** The name of the record of this zone that {@code alias} leads to, or empty when it leads elsewhere. */
        Optional<String> recordNamedBy(AliasTarget alias) {
            if (alias.getDnsName() == null || !id.equals(hostedZoneId(alias))) {
                return Optional.empty();
            }
            String target = normalizeRecordName(alias.getDnsName());
            return DomainNames.isWithin(target, normalizeRecordName(name)) ? Optional.of(target) : Optional.empty();
        }
    }

    /** The ID of an alias target's hosted zone, which a request may give with its resource type in front. */
    static String hostedZoneId(AliasTarget alias) {
        String prefix = "/" + Route53ResourceType.HOSTED_ZONE.prefix();
        String id = alias.getHostedZoneId();
        return id != null && id.startsWith(prefix) ? id.substring(prefix.length()) : id;
    }

    /** A service registration can fill a missing record only inside one undelegated public zone. */
    public Optional<String> publicDnsRegistrationZoneId(String qname, String recordType) {
        if (qname == null || qname.isBlank()) {
            return Optional.empty();
        }
        String normalized = normalizeName(qname).toLowerCase(Locale.ROOT);
        List<OwnedZone> zones = mostSpecificZones(normalized, false);
        if (zones.size() != 1) {
            return Optional.empty();
        }
        OwnedZone owned = zones.getFirst();
        String apex = normalizeName(owned.zone().getName()).toLowerCase(Locale.ROOT);
        List<ResourceRecordSet> records = getRecordsForZoneAcrossAccounts(
                owned.accountId(), owned.zone().getId());
        boolean delegated = records.stream().anyMatch(record -> "NS".equals(record.getType())
                && !normalizeName(record.getName()).equalsIgnoreCase(apex)
                && DomainNames.isWithin(normalized, normalizeName(record.getName())));
        boolean stored = findRecordsForName(normalized, List.of(records)).stream()
                .anyMatch(record -> "CNAME".equals(record.getType()) || record.getType().equals(recordType));
        return delegated || stored ? Optional.empty() : Optional.of(owned.zone().getId());
    }

    List<PublicDnsZone> publicDnsZones(String qname) {
        String normalized = lowerName(qname);
        return mostSpecificZones(normalized, false).stream()
                .map(owned -> {
                    List<ResourceRecordSet> records = getRecordsForZoneAcrossAccounts(
                            owned.accountId(), owned.zone().getId());
                    return new PublicDnsZone(owned.zone().getId(), owned.zone().getName(),
                            findRecordsForName(normalized, List.of(records)), records);
                })
                .toList();
    }

    /**
     * A configured public DNS answer. A null target means that DNS claims the name but its
     * answer cannot select a service, so consumers must not fall back to an unrelated listener.
     */
    public record PublicAlias(String dnsName, String hostedZoneId) {}

    private static final PublicAlias UNRESOLVED_PUBLIC_ALIAS = new PublicAlias(null, null);

    private record PublicAliasZone(String accountId, String id, String name,
                                   Map<String, PublicAlias> targets, Map<String, List<ResourceRecordSet>> weighted,
                                   Set<String> names, Set<String> delegations) {
        boolean ownedBy(String account, String zoneId) {
            return accountId.equals(account) && id.equals(zoneId);
        }

        PublicAlias lookup(String qname, LongUnaryOperator weightedDraw) {
            for (String ancestor = qname; !ancestor.equals(name); ancestor = parentName(ancestor)) {
                if (delegations.contains(ancestor)) {
                    return UNRESOLVED_PUBLIC_ALIAS;
                }
            }
            if (names.contains(qname)) {
                return answer(qname, weightedDraw);
            }
            for (String ancestor = parentName(qname); !ancestor.isEmpty(); ancestor = parentName(ancestor)) {
                if (names.contains(ancestor)) {
                    String wildcard = normalizeRecordName("*." + ancestor);
                    return names.contains(wildcard) ? answer(wildcard, weightedDraw) : null;
                }
            }
            return null;
        }

        private PublicAlias answer(String recordName, LongUnaryOperator weightedDraw) {
            PublicAlias only = targets.getOrDefault(recordName, UNRESOLVED_PUBLIC_ALIAS);
            List<ResourceRecordSet> group = weightedDraw == null ? null : weighted.get(recordName);
            // With one target for all records there is nothing to draw, whatever else they ask for.
            if (group == null || !UNRESOLVED_PUBLIC_ALIAS.equals(only)) {
                return only;
            }
            try {
                return publicAliasTarget(Route53RecordSelection.select(group, group.getFirst().getType(), weightedDraw,
                        collection -> Optional.empty(), null).getFirst());
            } catch (IllegalArgumentException unsupported) {
                // DNS refuses such a group, too.
                return UNRESOLVED_PUBLIC_ALIAS;
            }
        }
    }

    /** Derived, immutable DNS indexes are published on writes, never built on the HTTP event loop. */
    private void indexPublicAliases(HostedZone zone, String accountId, List<ResourceRecordSet> records) {
        if (zone.isPrivateZone()) {
            return;
        }
        String zoneName = normalizeRecordName(zone.getName());
        Map<String, PublicAlias> targets = new LinkedHashMap<>();
        Map<String, List<ResourceRecordSet>> answers = new LinkedHashMap<>();
        Set<String> names = new HashSet<>();
        Set<String> delegations = new HashSet<>();
        for (ResourceRecordSet record : records) {
            String name = normalizeRecordName(record.getName());
            for (String ancestor = name; DomainNames.isWithin(ancestor, zoneName); ancestor = parentName(ancestor)) {
                names.add(ancestor);
                if (ancestor.equals(zoneName)) {
                    break;
                }
            }
            if ("NS".equals(record.getType()) && !name.equals(zoneName)) {
                delegations.add(name);
            }
            if ("A".equals(record.getType()) || "AAAA".equals(record.getType()) || "CNAME".equals(record.getType())) {
                PublicAlias target = publicAliasTarget(record);
                targets.merge(name, target, (left, right) -> left.equals(right) ? left : UNRESOLVED_PUBLIC_ALIAS);
                answers.computeIfAbsent(name, ignored -> new ArrayList<>()).add(record);
            }
        }
        // Only one type with nothing but weighted records has an answer to draw. Any other conflict stays unresolved.
        answers.values().removeIf(group -> group.stream().anyMatch(record -> record.getWeight() == null
                || !record.getType().equals(group.getFirst().getType())));
        answers.replaceAll((name, group) -> List.copyOf(group));
        PublicAliasZone indexed = new PublicAliasZone(accountId, zone.getId(), zoneName,
                Map.copyOf(targets), Map.copyOf(answers), Set.copyOf(names), Set.copyOf(delegations));
        publicAliasZones.compute(zoneName, (name, previous) -> {
            List<PublicAliasZone> updated = new ArrayList<>();
            if (previous != null) {
                previous.stream().filter(candidate -> !candidate.ownedBy(accountId, zone.getId())).forEach(updated::add);
            }
            updated.add(indexed);
            return List.copyOf(updated);
        });
    }

    private void unindexPublicAliases(HostedZone zone, String accountId) {
        publicAliasZones.computeIfPresent(normalizeRecordName(zone.getName()), (name, zones) -> {
            List<PublicAliasZone> remaining = zones.stream()
                    .filter(candidate -> !candidate.ownedBy(accountId, zone.getId())).toList();
            return remaining.isEmpty() ? null : remaining;
        });
    }

    private static PublicAlias publicAliasTarget(ResourceRecordSet record) {
        if (record.getRegion() != null || record.getFailover() != null || record.getHealthCheckId() != null
                || record.getGeoLocation() != null || record.getCidrRoutingConfig() != null
                || record.getAzAffinity() != null) {
            return UNRESOLVED_PUBLIC_ALIAS;
        }
        AliasTarget alias = record.getAliasTarget();
        if (("A".equals(record.getType()) || "AAAA".equals(record.getType())) && alias != null
                && alias.getDnsName() != null && !alias.getDnsName().isBlank()) {
            return new PublicAlias(normalizeRecordName(alias.getDnsName()), hostedZoneId(alias));
        }
        if ("CNAME".equals(record.getType()) && record.getRecords() != null && record.getRecords().size() == 1) {
            String target = record.getRecords().getFirst().getValue();
            if (target != null && !target.isBlank()) {
                return new PublicAlias(normalizeRecordName(target), null);
            }
        }
        return UNRESOLVED_PUBLIC_ALIAS;
    }

    private static String parentName(String name) {
        int dot = name.indexOf('.');
        return dot < 0 ? "" : name.substring(dot + 1);
    }

    private List<PublicAliasZone> publicAliasZonesFor(String name) {
        for (String ancestor = name; !ancestor.isEmpty(); ancestor = parentName(ancestor)) {
            List<PublicAliasZone> zones = publicAliasZones.get(ancestor);
            if (zones != null) {
                return zones;
            }
        }
        return List.of();
    }

    /**
     * Follows unambiguous public A/AAAA aliases and CNAMEs without upstream DNS or storage scans.
     * Null means no configured answer claims the name. An unresolved configured answer has a
     * null DNS target. Consumers must match a resolved target to their own resource before routing.
     */
    public PublicAlias lookupPublicAlias(String name) {
        return lookupPublicAlias(name, null);
    }

    /**
     * As {@link #lookupPublicAlias(String)}, but of weighted records with different targets it draws one in proportion
     * to their weights, as a DNS lookup does. Each call draws anew, so a consumer asks once for each request. One that
     * asks more than once, for a TLS server name and again for the request inside, could get two load balancers.
     */
    public PublicAlias drawPublicAlias(String name) {
        return lookupPublicAlias(name, bound -> ThreadLocalRandom.current().nextLong(bound));
    }

    PublicAlias lookupPublicAlias(String name, LongUnaryOperator weightedDraw) {
        String current = normalizeRecordName(name);
        Set<String> visited = new HashSet<>();
        String targetZoneId = null;
        boolean followed = false;
        // One more than the names whose records are followed: the last can lead to a load balancer.
        for (int depth = 0; depth <= MAX_ALIAS_NAMES; depth++) {
            if (!visited.add(current)) {
                break;
            }
            List<PublicAliasZone> zones = publicAliasZonesFor(current);
            if (zones.isEmpty()) {
                return followed ? new PublicAlias(current, targetZoneId) : null;
            }
            if (zones.size() != 1) {
                break;
            }
            PublicAliasZone zone = zones.getFirst();
            if (targetZoneId != null && !zone.id().equals(targetZoneId)) {
                break;
            }
            PublicAlias next = zone.lookup(current, weightedDraw);
            if (next == null) {
                return followed ? UNRESOLVED_PUBLIC_ALIAS : null;
            }
            if (next.dnsName() == null) {
                break;
            }
            followed = true;
            current = next.dnsName();
            targetZoneId = next.hostedZoneId();
        }
        return UNRESOLVED_PUBLIC_ALIAS;
    }

    /**
     * The record sets of {@code type} that answer for {@code name} in the public hosted zone authoritative for
     * it, whichever account holds that zone: what Floci's DNS server answers a public lookup of the name from.
     * Empty when no zone is: none contains the name, two equally specific ones do, or the name lies at or below
     * a delegation in the zone, which the DNS server refuses to answer for as well.
     */
    public List<ResourceRecordSet> publicRecordSets(String name, String type) {
        return authoritativePublicZone(name)
                .map(zone -> zone.matchingRecords().stream()
                        .filter(record -> type.equalsIgnoreCase(record.getType()))
                        .toList())
                .orElse(List.of());
    }

    /** Whether {@code name} is the apex of the public hosted zone authoritative for it. */
    public boolean isPublicZoneApex(String name) {
        String normalized = normalizeName(name).toLowerCase(Locale.ROOT);
        return authoritativePublicZone(name)
                .filter(zone -> normalizeName(zone.name()).toLowerCase(Locale.ROOT).equals(normalized))
                .isPresent();
    }

    /** Whether a public hosted zone is authoritative for {@code name}: the zone {@link #publicRecordSets} reads. */
    public boolean hasAuthoritativePublicZone(String name) {
        return authoritativePublicZone(name).isPresent();
    }

    /**
     * The name servers that the closest public hosted zone above {@code name} delegates it to, none when it does not.
     * Empty when no public zone is authoritative there.
     */
    public Optional<List<String>> delegatedNameServers(String name) {
        String normalized = normalizeName(name).toLowerCase(Locale.ROOT);
        return authoritativePublicZone(normalized.substring(normalized.indexOf('.') + 1))
                .map(zone -> zone.records().stream()
                        .filter(record -> "NS".equals(record.getType())
                                && normalizeName(record.getName()).equalsIgnoreCase(normalized))
                        .flatMap(record -> Stream.ofNullable(record.getRecords()).flatMap(List::stream))
                        .map(ResourceRecord::getValue).toList());
    }

    private Optional<PublicDnsZone> authoritativePublicZone(String name) {
        List<PublicDnsZone> zones = publicDnsZones(name);
        if (zones.size() != 1 || isDelegated(zones.getFirst(), name)) {
            return Optional.empty();
        }
        return Optional.of(zones.getFirst());
    }

    /**
     * Whether {@code name} lies at or below an NS record set of {@code zone} other than the apex one: a delegation
     * that ends the zone's authority for the name.
     */
    static boolean isDelegated(PublicDnsZone zone, String name) {
        return delegations(zone, name).findAny().isPresent();
    }

    private static Stream<ResourceRecordSet> delegations(PublicDnsZone zone, String name) {
        String normalized = normalizeName(name).toLowerCase(Locale.ROOT);
        String apex = normalizeName(zone.name());
        return zone.records().stream().filter(record -> "NS".equals(record.getType())
                && !normalizeName(record.getName()).equalsIgnoreCase(apex)
                && DomainNames.isWithin(normalized, normalizeName(record.getName())));
    }

    private Map<String, Integer> zoneNameCounts(boolean privateZone) {
        return privateZone ? privateZoneNameCounts : publicZoneNameCounts;
    }

    /** The longest containing zones, so a parent never answers for a more specific child. */
    private List<OwnedZone> mostSpecificZones(String normalizedQname, boolean privateZone) {
        return mostSpecificZones(normalizedQname, privateZone, owned -> true);
    }

    private List<OwnedZone> mostSpecificZones(String normalizedQname, boolean privateZone,
                                             Predicate<OwnedZone> visible) {
        Map<String, Integer> names = zoneNameCounts(privateZone);
        if (names.isEmpty() || names.keySet().stream().noneMatch(z -> DomainNames.isWithin(normalizedQname, z))) {
            return List.of();
        }
        List<OwnedZone> matchingZones = new ArrayList<>();
        int maxZoneLength = -1;
        for (OwnedZone owned : allHostedZonesAcrossAccounts()) {
            HostedZone zone = owned.zone();
            if (zone.isPrivateZone() != privateZone || !visible.test(owned)) {
                continue;
            }
            String zoneName = lowerName(zone.getName());
            if (!DomainNames.isWithin(normalizedQname, zoneName)) {
                continue;
            }
            if (zoneName.length() > maxZoneLength) {
                matchingZones.clear();
                maxZoneLength = zoneName.length();
            }
            if (zoneName.length() == maxZoneLength) {
                matchingZones.add(owned);
            }
        }
        return matchingZones;
    }

    private List<ResourceRecordSet> getRecordsForZoneAcrossAccounts(String accountId, String zoneId) {
        if (recordStore instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<List<ResourceRecordSet>> accountAware =
                    (AccountAwareStorageBackend<List<ResourceRecordSet>>) rawAccountAware;
            return accountAware.getForAccount(accountId, zoneId)
                    .or(() -> accountAware.findAnyAccount(zoneId))
                    .orElse(List.of());
        }
        return recordStore.get(zoneId).orElse(List.of());
    }

    private void putZoneForAccount(String accountId, String zoneId, HostedZone zone) {
        if (zoneStore instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<HostedZone> accountAware =
                    (AccountAwareStorageBackend<HostedZone>) rawAccountAware;
            accountAware.putForAccount(accountId, zoneId, zone);
            return;
        }
        zoneStore.put(zoneId, zone);
    }

    private List<VpcAssociation> getVpcAuthorizationsForAccount(String accountId, String zoneId) {
        if (vpcAuthorizationStore instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<List<VpcAssociation>> accountAware =
                    (AccountAwareStorageBackend<List<VpcAssociation>>) rawAccountAware;
            return accountAware.getForAccount(accountId, zoneId).orElse(List.of());
        }
        return vpcAuthorizationStore.get(zoneId).orElse(List.of());
    }

    private void putVpcAuthorizationsForAccount(String accountId, String zoneId,
                                                        List<VpcAssociation> authorizations) {
        if (vpcAuthorizationStore instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<List<VpcAssociation>> accountAware =
                    (AccountAwareStorageBackend<List<VpcAssociation>>) rawAccountAware;
            accountAware.putForAccount(accountId, zoneId, authorizations);
            return;
        }
        vpcAuthorizationStore.put(zoneId, authorizations);
    }

    private HostedZone getHostedZoneOwnedByCaller(String zoneId) {
        String callerAccountId = callerAccountId();
        if (zoneStore instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<HostedZone> accountAware =
                    (AccountAwareStorageBackend<HostedZone>) rawAccountAware;
            HostedZone zone = accountAware.getForAccount(callerAccountId, zoneId).orElse(null);
            if (zone == null && callerAccountId.equals(defaultAccountId)) {
                // Only the configured default account can claim pre-account-isolation unscoped data.
                // AccountAwareStorageBackend#get migrates that legacy shape into the caller partition.
                zone = accountAware.get(zoneId).orElse(null);
            }
            if (zone == null) {
                throw new AwsException("NoSuchHostedZone",
                        "No hosted zone found with ID: " + zoneId, 404);
            }
            if (zone.getOwnerAccountId() == null) {
                zone.setOwnerAccountId(callerAccountId);
                accountAware.putForAccount(callerAccountId, zoneId, zone);
            }
            if (!callerAccountId.equals(zone.getOwnerAccountId())) {
                throw new AwsException("NoSuchHostedZone",
                        "No hosted zone found with ID: " + zoneId, 404);
            }
            return zone;
        }

        HostedZone zone = zoneStore.get(zoneId).orElseThrow(() ->
                new AwsException("NoSuchHostedZone", "No hosted zone found with ID: " + zoneId, 404));
        if (!ownerAccountId(zone).equals(callerAccountId)) {
            throw new AwsException("NoSuchHostedZone",
                    "No hosted zone found with ID: " + zoneId, 404);
        }
        return zone;
    }

    private String callerAccountId() {
        return regionResolver != null ? regionResolver.getAccountId() : defaultAccountId;
    }

    private Optional<String> resolveVpcOwnerAccount(VpcAssociation vpc) {
        if (vpc == null || ec2Service == null) {
            return Optional.empty();
        }
        return ec2Service.findVpcOwnerAccount(vpc.getVpcRegion(), vpc.getVpcId());
    }

    private void validateVpcOwnershipIfKnown(VpcAssociation vpc, String callerAccountId) {
        if (vpc == null) {
            return;
        }
        Optional<String> owner = resolveVpcOwnerAccount(vpc);
        if (owner.isPresent() && !owner.get().equals(callerAccountId)) {
            throw new AwsException("InvalidVPCId",
                    "The VPC ID that you specified either isn't a valid ID or the current account is not authorized to access this VPC.",
                    400);
        }
    }

    private void rejectHostedZoneMutationOverlap(String zoneId) {
        if (isMutationBusy(hostedZoneMutationBusyUntilNanos, zoneId)) {
            throw new AwsException("PriorRequestNotComplete",
                    "A previous request for this hosted zone is still being processed.", 400);
        }
    }

    private void rejectAuthorizationMutationOverlap(String zoneId) {
        if (isMutationBusy(authorizationMutationBusyUntilNanos, zoneId)) {
            throw new AwsException("ConcurrentModification",
                    "Another VPC association authorization mutation is still being processed.", 400);
        }
    }

    private boolean isMutationBusy(Map<String, Long> busyUntilNanos, String zoneId) {
        if (vpcAssociationControlPlaneDelayMs <= 0) {
            return false;
        }
        Long deadline = busyUntilNanos.get(zoneId);
        if (deadline == null) {
            return false;
        }
        if (mutationTimeNanos() >= deadline) {
            busyUntilNanos.remove(zoneId, deadline);
            return false;
        }
        return true;
    }

    private void markMutationBusy(Map<String, Long> busyUntilNanos, String zoneId) {
        if (vpcAssociationControlPlaneDelayMs <= 0) {
            return;
        }
        busyUntilNanos.put(zoneId, mutationTimeNanos()
                + TimeUnit.MILLISECONDS.toNanos(vpcAssociationControlPlaneDelayMs));
    }

    long mutationTimeNanos() {
        return System.nanoTime();
    }

    public static String normalizeName(String name) {
        if (name == null || name.isEmpty()) return name;
        return name.endsWith(".") ? name : name + ".";
    }

    /**
     * A configured nameserver as the delegation set lists it: without surrounding whitespace, which
     * the config does not trim, and without the final dot, as Route 53 lists it. {@code strip()}
     * also removes the Unicode spaces that {@code trim()} keeps.
     */
    private static String delegationName(String configured) {
        return DnsLookupHelper.normalizeTarget(configured.strip());
    }

    public static String normalizeRecordName(String name) {
        return Route53RecordName.recordName(name);
    }

    private static String generateZoneId() {
        StringBuilder sb = new StringBuilder("Z");
        for (int i = 0; i < 14; i++) {
            sb.append(CHARS.charAt(RANDOM.nextInt(CHARS.length())));
        }
        return sb.toString();
    }

    private static String generateChangeId() {
        StringBuilder sb = new StringBuilder("C");
        for (int i = 0; i < 13; i++) {
            sb.append(CHARS.charAt(RANDOM.nextInt(CHARS.length())));
        }
        return sb.toString();
    }

    private ChangeInfo newChange(String comment) {
        String id = generateChangeId();
        ChangeInfo change = new ChangeInfo(id, Instant.now().toString(), comment);
        changeStore.put(id, change);
        return change;
    }

    private List<ResourceRecordSet> buildDefaultRecords(String zoneName, List<String> zoneNameServers, long soaTtl) {
        List<ResourceRecordSet> records = new ArrayList<>();

        ResourceRecordSet soa = new ResourceRecordSet();
        soa.setName(zoneName);
        soa.setType("SOA");
        soa.setTtl(soaTtl);
        soa.setRecords(List.of(new ResourceRecord(
                normalizeName(zoneNameServers.get(0)) + " awsdns-hostmaster.amazon.com. 1 7200 900 1209600 86400")));
        records.add(soa);

        ResourceRecordSet ns = new ResourceRecordSet();
        ns.setName(zoneName);
        ns.setType("NS");
        ns.setTtl(172800L);
        ns.setRecords(zoneNameServers.stream()
                .map(n -> new ResourceRecord(normalizeName(n)))
                .toList());
        records.add(ns);

        return records;
    }

    private boolean isApexSoaOrNs(ResourceRecordSet rrs, String zoneName) {
        return normalizeRecordName(rrs.getName()).equals(normalizeRecordName(zoneName)) &&
                ("SOA".equals(rrs.getType()) || "NS".equals(rrs.getType()));
    }

    private int recordCount(String zoneId) {
        return recordStore.get(zoneId).map(List::size).orElse(0);
    }

    private void validateChange(String action, ResourceRecordSet rrs,
                                List<ResourceRecordSet> current, String zoneName) {
        String recordName = normalizeRecordName(rrs.getName());
        String zone = normalizeRecordName(zoneName);
        if (!".".equals(zone) && !DomainNames.isWithin(recordName, zone)) {
            throw new AwsException("InvalidChangeBatch",
                    "RRSet with DNS name " + normalizeName(rrs.getName()) + " is not permitted in zone "
                            + normalizeName(zoneName), 400);
        }
        if ("DELETE".equals(action) && isApexSoaOrNs(rrs, zoneName)) {
            throw new AwsException("InvalidChangeBatch",
                    "Invalid resource record set: Deleting the SOA or NS record at the zone apex is not permitted.", 400);
        }
        if ("CREATE".equals(action)) {
            boolean exists = current.stream().anyMatch(r -> sameRecord(r, rrs));
            if (exists) {
                throw new AwsException("InvalidChangeBatch",
                        "Tried to create resource record set [name='" + rrs.getName() +
                        "', type='" + rrs.getType() + "'] but it already exists.", 400);
            }
        }
        if ("DELETE".equals(action)) {
            List<ResourceRecordSet> existing = current.stream().filter(r -> sameRecord(r, rrs)).toList();
            if (existing.isEmpty()) {
                throw new AwsException("InvalidChangeBatch",
                        "Tried to delete resource record set " + deleteTargetDescription(rrs)
                                + " but it was not found", 400);
            }
            if (existing.stream().noneMatch(r -> recordSetsMatch(r, rrs))) {
                throw new AwsException("InvalidChangeBatch",
                        "Tried to delete resource record set " + deleteTargetDescription(rrs)
                                + " but the values provided do not match the current values", 400);
            }
        }
    }

    /**
     * "You can't create non-AZ-affinity records that have the same values for Record name and Record type as
     * AZ-affinity records"
     * (https://docs.aws.amazon.com/Route53/latest/DeveloperGuide/resource-record-sets-values-azaffinity.html).
     * A record with a set identifier and no routing policy is of neither kind: AZ-affinity records were stored without
     * their location before it was kept, and are given it one by one.
     */
    private static void requireOneKindBesideAzAffinity(ResourceRecordSet changed, List<ResourceRecordSet> current) {
        String name = normalizeRecordName(changed.getName());
        boolean routed = Route53AzAffinityRouting.isRouted(changed);
        if (current.stream().anyMatch(other -> Route53AzAffinityRouting.isRouted(other) != routed
                && !lacksItsPolicy(routed ? other : changed)
                && other.getType().equals(changed.getType()) && normalizeRecordName(other.getName()).equals(name))) {
            throw refusedRecordSet(name, changed, " cannot be created because " + (routed ? "a non AZ-affinity"
                    : "an AZ-affinity") + " RRSet exists with the same name and type");
        }
    }

    private static boolean lacksItsPolicy(ResourceRecordSet record) {
        return record.getSetIdentifier() != null && !record.getSetIdentifier().isBlank()
                && record.getWeight() == null && record.getRegion() == null && record.getFailover() == null
                && record.getMultiValueAnswer() == null && record.getGeoLocation() == null
                && record.getCidrRoutingConfig() == null && record.getAzAffinity() == null;
    }

    private void applyChange(String action, ResourceRecordSet rrs, List<ResourceRecordSet> current) {
        switch (action) {
            case "CREATE" -> {
                ResourceRecordSet normalized = new ResourceRecordSet(rrs);
                normalized.setName(normalizeRecordName(rrs.getName()));
                current.add(normalized);
            }
            case "DELETE" -> current.remove(deleteTarget(current, rrs));
            case "UPSERT" -> {
                current.removeIf(r -> sameRecord(r, rrs));
                ResourceRecordSet normalized = new ResourceRecordSet(rrs);
                normalized.setName(normalizeRecordName(rrs.getName()));
                current.add(normalized);
            }
        }
    }

    /**
     * Whether two record sets share an identity: name, type and set identifier. Route 53 treats a
     * name with ASCII case differences or without the trailing dot as the same, and requires a set identifier of at least one
     * character, so a blank one is none. That also matches a record an earlier CloudFormation
     * provisioner stored with the template's undotted Name or empty SetIdentifier.
     */
    public static boolean sameRecord(ResourceRecordSet a, ResourceRecordSet b) {
        return normalizeRecordName(a.getName()).equals(normalizeRecordName(b.getName()))
                && a.getType().equals(b.getType())
                && Objects.equals(blankToNull(a.getSetIdentifier()), blankToNull(b.getSetIdentifier()));
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /**
     * One DELETE removes one record. An earlier version could store the same record both undotted and
     * dotted, possibly for two owners, so prefer the copy named exactly as the request names it.
     */
    private static ResourceRecordSet deleteTarget(List<ResourceRecordSet> current, ResourceRecordSet rrs) {
        List<ResourceRecordSet> matches = current.stream().filter(r -> recordSetsMatch(r, rrs)).toList();
        return matches.stream().filter(r -> r.getName().equals(rrs.getName())).findFirst().orElse(matches.get(0));
    }

    private static String deleteTargetDescription(ResourceRecordSet rrs) {
        String description = "[name='" + rrs.getName() + "', type='" + rrs.getType() + "'";
        if (rrs.getSetIdentifier() != null) {
            description += ", set-identifier='" + rrs.getSetIdentifier() + "'";
        }
        return description + "]";
    }

    private static boolean recordSetsMatch(ResourceRecordSet a, ResourceRecordSet b) {
        return sameRecord(a, b)
                && Objects.equals(a.getTtl(), b.getTtl())
                && Objects.equals(a.getWeight(), b.getWeight())
                && Objects.equals(a.getRegion(), b.getRegion())
                && Objects.equals(a.getFailover(), b.getFailover())
                && Objects.equals(a.getHealthCheckId(), b.getHealthCheckId())
                && Objects.equals(a.getMultiValueAnswer(), b.getMultiValueAnswer())
                && geoLocationsMatch(a.getGeoLocation(), b.getGeoLocation())
                && Objects.equals(a.getCidrRoutingConfig(), b.getCidrRoutingConfig())
                && azAffinitiesMatch(a.getAzAffinity(), b.getAzAffinity())
                && aliasTargetsMatch(a.getAliasTarget(), b.getAliasTarget())
                && recordValuesMatch(a.getRecords(), b.getRecords());
    }

    private static boolean geoLocationsMatch(GeoLocation a, GeoLocation b) {
        return a == null || b == null ? a == b : a.sameAs(b);
    }

    private static boolean azAffinitiesMatch(AzAffinity a, AzAffinity b) {
        return a == null || b == null ? a == b : a.sameAs(b);
    }

    private static boolean aliasTargetsMatch(AliasTarget a, AliasTarget b) {
        if (a == null || b == null) {
            return a == b;
        }
        return Objects.equals(a.getHostedZoneId(), b.getHostedZoneId())
                && aliasDnsNamesMatch(a.getDnsName(), b.getDnsName())
                && a.isEvaluateTargetHealth() == b.isEvaluateTargetHealth();
    }

    private static boolean aliasDnsNamesMatch(String a, String b) {
        return Objects.equals(normalizeRecordName(a), normalizeRecordName(b));
    }

    /** Lowercase only: {@code normalizeRecordName} would escape characters such as {@code ~} and a backslash. */
    private static String lowerName(String name) {
        String normalized = normalizeName(name);
        if (normalized == null) {
            return null;
        }
        return DomainNames.asciiLowerCase(normalized);
    }

    private static boolean recordValuesMatch(List<ResourceRecord> a, List<ResourceRecord> b) {
        List<String> av = a == null ? List.of() : a.stream().map(ResourceRecord::getValue).sorted().toList();
        List<String> bv = b == null ? List.of() : b.stream().map(ResourceRecord::getValue).sorted().toList();
        return av.equals(bv);
    }

    @Override
    public void clear() {
        hostedZoneMutationBusyUntilNanos.clear();
        authorizationMutationBusyUntilNanos.clear();
        privateZoneNameCounts.clear();
        publicZoneNameCounts.clear();
        publicAliasZones.clear();
        queryActivity.clear();
    }

    /**
     * Forgets the account's zones: they leave the aliases Floci follows and the counts of zone names. A name's count is
     * taken again from the other accounts' zones rather than lowered, so a repeated purge leaves it right.
     */
    @Override
    public synchronized void purgeAccount(String accountId) {
        List<OwnedZone> zones = allHostedZonesAcrossAccounts();
        for (OwnedZone purged : zones) {
            if (!accountId.equals(purged.accountId())) {
                continue;
            }
            HostedZone zone = purged.zone();
            String name = lowerName(zone.getName());
            int others = (int) zones.stream()
                    .filter(other -> !accountId.equals(other.accountId())
                            && other.zone().isPrivateZone() == zone.isPrivateZone()
                            && name.equals(lowerName(other.zone().getName())))
                    .count();
            zoneNameCounts(zone.isPrivateZone()).compute(name, (key, count) -> others == 0 ? null : others);
            unindexPublicAliases(zone, accountId);
            hostedZoneMutationBusyUntilNanos.remove(zone.getId());
            authorizationMutationBusyUntilNanos.remove(zone.getId());
            queryActivity.forget(zone.getId());
        }
    }

    /** The namespace whose request members this spells, as the generated condition key table names it. */
    @Override
    public String namespace() {
        return "route53";
    }

    /** A {@code DNSName} as a record name is spelled for a condition key; a member of any other shape as given. */
    @Override
    public String spell(String shape, String value) {
        return "DNSName".equals(shape) ? Route53RecordName.conditionName(value) : value;
    }
}
