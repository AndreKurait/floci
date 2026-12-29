package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.ChosenResourceId;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.ec2.model.Address;
import io.floci.aws.services.ec2.model.AsnAssociation;
import io.floci.aws.services.ec2.model.Ipam;
import io.floci.aws.services.ec2.model.IpamPool;
import io.floci.aws.services.ec2.model.IpamPoolAllocation;
import io.floci.aws.services.ec2.model.IpamPoolCidr;
import io.floci.aws.services.ec2.model.IpamPoolSourceResource;
import io.floci.aws.services.ec2.model.IpamScope;
import io.floci.aws.services.ec2.model.Subnet;
import io.floci.aws.services.ec2.model.Tag;
import io.floci.aws.services.ec2.model.Vpc;
import io.floci.aws.services.ec2.model.VpcCidrBlockAssociation;
import io.floci.aws.services.ec2.model.VpcIpv6CidrBlockAssociation;
import io.floci.aws.services.ec2.net.VpcRoutes;
import io.floci.aws.services.ram.RamService;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.enterprise.context.ContextNotActiveException;
import jakarta.enterprise.inject.Instance;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

import static io.floci.aws.services.ec2.Ec2Ids.randomHex;

/**
 * Amazon VPC IP Address Manager (IPAM) emulation: organization admin
 * delegation, IPAMs with default scopes, hierarchical pools with provisioned
 * CIDRs, and CIDR allocations.
 *
 * <p>This is what LZA needs end to end: the Organization stage delegates the
 * IPAM admin ({@code Custom::EnableIpamOrganizationAdminAccount}), the Network
 * stages create the IPAM + pool hierarchy through CloudFormation, and the
 * {@code get-ipam-subnet-cidr} custom-resource Lambda allocates subnet CIDRs
 * from pools at Deploy time. Pool lookups fall back to an id-only scan so
 * RAM-shared pools resolve from workload accounts/regions.</p>
 */
@ApplicationScoped
public class Ec2IpamService {

    private static final Logger LOG = Logger.getLogger(Ec2IpamService.class);

    private static final String ADMIN_ACCOUNT_KEY = "ipam-organization-admin-account";

    /**
     * Partition the delegated-admin setting is stored under. The management account delegates it
     * once and every member account must read the same value, so it cannot live in the ordinary
     * account-prefixed namespace. The literal is not a valid 12-digit account id precisely so it
     * can never collide with a real account's partition.
     */
    private static final String ORGANIZATION_PARTITION = "organization";

    private final EmulatorConfig config;
    // key(region, ipamId) -> Ipam
    private final StorageBackend<String, Ipam> ipams;
    // key(region, ipamPoolId) -> IpamPool
    private final StorageBackend<String, IpamPool> pools;
    // org-wide settings, e.g. the delegated admin account
    private final StorageBackend<String, String> settings;
    private final StorageBackend<String, AsnAssociation> asnAssociations;
    // The tags live in EC2's tag store, so CreateTags, DeleteTags and DescribeTags see them.
    private final Ec2Service ec2;
    private final Instance<RequestContext> requestContextInstance;
    // Whether a pool of another account is shared with the caller; null on the hand-built constructors, with which only
    // the account's own pools are found.
    @Inject
    Instance<RamService> ramServices;

    @Inject
    public Ec2IpamService(EmulatorConfig config, StorageFactory storageFactory, Ec2Service ec2,
                          Instance<RequestContext> requestContextInstance) {
        this(config,
                storageFactory.create("ec2", "ec2-ipams.json", new TypeReference<Map<String, Ipam>>() {}),
                storageFactory.create("ec2", "ec2-ipam-pools.json", new TypeReference<Map<String, IpamPool>>() {}),
                storageFactory.create("ec2", "ec2-ipam-settings.json", new TypeReference<Map<String, String>>() {}),
                storageFactory.create("ec2", "ec2-ipam-asn-associations.json", new TypeReference<Map<String, AsnAssociation>>() {}),
                ec2, requestContextInstance);
    }

    // Package-private for hermetic tests (pass in-memory StorageBackends directly).
    Ec2IpamService(EmulatorConfig config,
                   StorageBackend<String, Ipam> ipams,
                   StorageBackend<String, IpamPool> pools,
                   StorageBackend<String, String> settings,
                   StorageBackend<String, AsnAssociation> asnAssociations,
                   Ec2Service ec2) {
        this(config, ipams, pools, settings, asnAssociations, ec2, null);
    }

    Ec2IpamService(EmulatorConfig config,
                   StorageBackend<String, Ipam> ipams,
                   StorageBackend<String, IpamPool> pools,
                   StorageBackend<String, String> settings,
                   StorageBackend<String, AsnAssociation> asnAssociations,
                   Ec2Service ec2,
                   Instance<RequestContext> requestContextInstance) {
        this.config = config;
        this.ipams = ipams;
        this.pools = pools;
        this.settings = settings;
        this.asnAssociations = asnAssociations;
        this.ec2 = ec2;
        this.requestContextInstance = requestContextInstance;
        moveTagsToTheTagStore();
    }

    /** An IPAM saved before its tags lived in EC2's tag store still holds them. */
    private void moveTagsToTheTagStore() {
        for (AccountAwareStorageBackend.AccountEntry<Ipam> entry : AccountAwareStorageBackend.entriesInEveryAccount(
                ipams, config.defaultAccountId(), key -> true)) {
            Ipam ipam = entry.value();
            if (ipam.getTags() != null && !ipam.getTags().isEmpty()) {
                ec2.adoptTags(entry.accountId(), ipam.getRegion(), ipam.getIpamId(), ipam.getTags());
                ipam.setTags(new ArrayList<>());
                AccountAwareStorageBackend.putInAccount(ipams, entry.accountId(), entry.key(), ipam);
            }
        }
    }

    /**
     * The account making the current request, resolved the same way
     * {@code AccountAwareStorageBackend} derives its key prefix, so an ownership comparison
     * against a resolved entry's partition is meaningful both in and out of a request scope.
     */
    private String callerAccountId() {
        if (requestContextInstance != null) {
            try {
                String accountId = requestContextInstance.get().getAccountId();
                if (accountId != null) {
                    return accountId;
                }
            } catch (ContextNotActiveException e) {
                // Tolerated: callers outside a request scope (startup, internal provisioning)
                // legitimately fall through to the default account. Logged so an unexpected
                // context loss inside a request doesn't produce silent wrong-owner decisions.
                LOG.debugv("No active request context — resolving caller as default account {0}",
                        config.defaultAccountId());
            }
        }
        return config.defaultAccountId();
    }

    /**
     * Only the organization's management account may enable/disable the IPAM delegated
     * administrator (real AWS: a non-management member calling either op is denied). This
     * emulator has no cross-service organization membership to resolve the true management
     * account from, so the configured default account stands in for it — the same account
     * launched Lambdas resolve to when they call without an assumed role, which is how LZA's
     * Organization-stage custom resource invokes these operations.
     *
     * <p>{@code UnauthorizedOperation} is EC2 Query's permission-denied code: both operations
     * model a {@code DryRun} member documented as returning {@code DryRunOperation} when the
     * caller has permission and {@code UnauthorizedOperation} when it does not.</p>
     */
    private void requireManagementAccount() {
        String caller = callerAccountId();
        if (!caller.equals(config.defaultAccountId())) {
            throw new AwsException("UnauthorizedOperation",
                    "Account " + caller + " is not authorized to modify the IPAM organization "
                            + "delegated administrator; only the organization's management account may.", 403);
        }
    }

    // ─── Organization admin delegation ──────────────────────────────────────

    public boolean enableIpamOrganizationAdminAccount(String delegatedAdminAccountId) {
        requireManagementAccount();
        if (delegatedAdminAccountId == null || delegatedAdminAccountId.isBlank()) {
            throw new AwsException("MissingParameter", "DelegatedAdminAccountId is required.", 400);
        }
        Optional<String> existing = organizationAdmin();
        if (existing.isPresent() && !existing.get().equals(delegatedAdminAccountId)) {
            throw new AwsException("InvalidParameterValue",
                    "Account " + existing.get() + " is already the IPAM delegated administrator.", 400);
        }
        putOrganizationAdmin(delegatedAdminAccountId);
        LOG.infov("IPAM organization admin delegated to {0}", delegatedAdminAccountId);
        return true;
    }

    public Optional<String> getIpamOrganizationAdminAccount() {
        return organizationAdmin();
    }

    public boolean disableIpamOrganizationAdminAccount(String delegatedAdminAccountId) {
        requireManagementAccount();
        Optional<String> existing = organizationAdmin();
        if (existing.isEmpty() || !existing.get().equals(delegatedAdminAccountId)) {
            throw new AwsException("InvalidParameterValue",
                    "Account " + delegatedAdminAccountId + " is not the IPAM delegated administrator.", 400);
        }
        deleteOrganizationAdmin();
        LOG.infov("IPAM organization admin delegation removed from {0}", delegatedAdminAccountId);
        return true;
    }

    private Optional<String> organizationAdmin() {
        if (settings instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<String> accountAware =
                    (AccountAwareStorageBackend<String>) rawAccountAware;
            return accountAware.getForAccount(ORGANIZATION_PARTITION, ADMIN_ACCOUNT_KEY);
        }
        return settings.get(ADMIN_ACCOUNT_KEY);
    }

    private void putOrganizationAdmin(String delegatedAdminAccountId) {
        if (settings instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<String> accountAware =
                    (AccountAwareStorageBackend<String>) rawAccountAware;
            accountAware.putForAccount(ORGANIZATION_PARTITION, ADMIN_ACCOUNT_KEY, delegatedAdminAccountId);
            return;
        }
        settings.put(ADMIN_ACCOUNT_KEY, delegatedAdminAccountId);
    }

    private void deleteOrganizationAdmin() {
        if (settings instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<String> accountAware =
                    (AccountAwareStorageBackend<String>) rawAccountAware;
            accountAware.deleteForAccount(ORGANIZATION_PARTITION, ADMIN_ACCOUNT_KEY);
            return;
        }
        settings.delete(ADMIN_ACCOUNT_KEY);
    }

    // ─── IPAMs + default scopes ─────────────────────────────────────────────

    /** {@code IpamTier}. Stored on the IPAM and echoed back by DescribeIpams. */
    private static final Set<String> TIERS = Set.of("free", "advanced");

    /** {@code IpamMeteredAccount}. Stored on the IPAM and echoed back by DescribeIpams. */
    private static final Set<String> METERED_ACCOUNTS = Set.of("ipam-owner", "resource-owner");

    /** {@code IpamPoolPublicIpSource}. Stored on the pool and echoed back by DescribeIpamPools. */
    private static final Set<String> PUBLIC_IP_SOURCES = Set.of("amazon", "byoip");

    /** {@code IpamPoolAwsService}. Stored on the pool and echoed back by DescribeIpamPools. */
    private static final Set<String> AWS_SERVICES = Set.of("ec2", "global-services", "virtual-edge-network");

    /** {@code AddressFamily}. Decides how a pool's CIDRs are parsed, so a wrong one is not cosmetic. */
    private static final Set<String> ADDRESS_FAMILIES = Set.of(IpamCidrs.IPV4, IpamCidrs.IPV6);

    /** {@code IpamPoolAllocationResourceType} of the block of a VPC. */
    private static final String VPC = Ec2ResourceType.VPC.typeName();

    /** {@code IpamPoolAllocationResourceType} of the block of a subnet. */
    private static final String SUBNET = Ec2ResourceType.SUBNET.typeName();

    /** "Any Elastic IP addresses allocated from the IPAM pool have a Resource Type of eip". */
    private static final String EIP = "eip";

    /**
     * Rejects a value outside a modelled enum. An absent value is left to the caller's default:
     * every one of these members is optional, and the defaults applied below are AWS's own.
     */
    private static void requireEnum(String value, Set<String> allowed, String parameter) {
        if (value != null && !allowed.contains(value)) {
            throw new AwsException("InvalidParameterValue",
                    "Value (" + value + ") for parameter " + parameter + " is invalid. "
                            + "Valid values are: " + String.join(", ", new TreeSet<>(allowed)) + ".", 400);
        }
    }

    public Ipam createIpam(String region, String description, List<String> operatingRegions) {
        return createIpam(region, description, operatingRegions, config.defaultAccountId());
    }

    /** Overload for callers (e.g. CloudFormation provisioning) that already have the real
     *  owning account resolved, instead of falling back to this service's ambient default. */
    public Ipam createIpam(String region, String description, List<String> operatingRegions,
                           String ownerId) {
        return createIpam(region, description, operatingRegions, ownerId,
                false, "ipam-owner", "free", null, List.of());
    }

    public synchronized Ipam createIpam(String region, String description, List<String> operatingRegions,
                           String requestedOwnerId, Boolean enablePrivateGua, String meteredAccount,
                           String tier, String clientToken, List<Tag> tags) {
        // A null owner means "whoever is calling": resolve it the same way account-aware
        // storage picks its partition, so the recorded owner and the partition always agree.
        String ownerId = requestedOwnerId != null ? requestedOwnerId : callerAccountId();
        requireEnum(tier, TIERS, "Tier");
        requireEnum(meteredAccount, METERED_ACCOUNTS, "MeteredAccount");
        Optional<Ipam> replay = Ec2ClientTokens.replay(clientToken,
                () -> ipams.scan(k -> true).stream().filter(existing -> region.equals(existing.getRegion())),
                Ipam::getClientToken);
        if (replay.isPresent()) {
            return replay.get();
        }
        List<Tag> newTags = tags != null ? tags : List.of();
        Ec2Service.validateNewResourceTags(newTags);
        Ipam ipam = new Ipam();
        ipam.setIpamId("ipam-" + randomHex(17));
        ipam.setIpamArn(AwsArnUtils.Arn.global(AwsRegions.partitionFor(region), "ec2", ownerId,
                Ec2ResourceType.IPAM.prefix() + ipam.getIpamId()).toString());
        ipam.setOwnerId(ownerId);
        ipam.setRegion(region);
        ipam.setDescription(description);
        ipam.setState("create-complete");
        ipam.setEnablePrivateGua(enablePrivateGua != null ? enablePrivateGua : false);
        ipam.setMeteredAccount(meteredAccount != null ? meteredAccount : "ipam-owner");
        ipam.setTier(tier != null ? tier : "free");
        ipam.setClientToken(clientToken != null && !clientToken.isBlank() ? clientToken : null);
        ipam.setOperatingRegions(operatingRegions != null ? new ArrayList<>(operatingRegions) : new ArrayList<>());
        ipam.getScopes().add(defaultScope(ipam, ownerId, "private"));
        ipam.getScopes().add(defaultScope(ipam, ownerId, "public"));
        ipam.setPrivateDefaultScopeId(ipam.getScopes().get(0).getIpamScopeId());
        ipam.setPublicDefaultScopeId(ipam.getScopes().get(1).getIpamScopeId());
        ipams.put(key(region, ipam.getIpamId()), ipam);
        if (!newTags.isEmpty()) {
            ec2.createTags(region, List.of(ipam.getIpamId()), newTags);
        }
        LOG.infov("Created IPAM {0} in {1}", ipam.getIpamId(), region);
        return ipam;
    }

    private static IpamScope defaultScope(Ipam ipam, String ownerId, String scopeType) {
        IpamScope scope = new IpamScope();
        scope.setIpamScopeId("ipam-scope-" + randomHex(17));
        scope.setIpamScopeArn(AwsArnUtils.Arn.global(AwsRegions.partitionFor(ipam.getRegion()), "ec2", ownerId,
                Ec2ResourceType.IPAM_SCOPE.prefix() + scope.getIpamScopeId()).toString());
        scope.setIpamId(ipam.getIpamId());
        scope.setScopeType(scopeType);
        scope.setDefault(true);
        scope.setState("create-complete");
        return scope;
    }

    public List<Ipam> describeIpams(String region, List<String> ipamIds) {
        List<Ipam> result = new ArrayList<>();
        for (Ipam ipam : ipams.scan(k -> true)) {
            if (region != null && ipam.getRegion() != null && !region.equals(ipam.getRegion())) {
                continue;
            }
            if (ipamIds != null && !ipamIds.isEmpty() && !ipamIds.contains(ipam.getIpamId())) {
                continue;
            }
            result.add(ipam);
        }
        return result;
    }

    /** A scope with the IPAM that owns it; {@link IpamScope} itself carries no ARN, region or owner. */
    public record ScopeOfIpam(Ipam ipam, IpamScope scope) {}

    public List<ScopeOfIpam> describeIpamScopes(String region, List<String> ipamScopeIds) {
        List<ScopeOfIpam> result = new ArrayList<>();
        for (Ipam ipam : describeIpams(region, null)) {
            for (IpamScope scope : ipam.getScopes()) {
                if (ipamScopeIds == null || ipamScopeIds.isEmpty() || ipamScopeIds.contains(scope.getIpamScopeId())) {
                    result.add(new ScopeOfIpam(ipam, scope));
                }
            }
        }
        if (ipamScopeIds != null) {
            for (String id : ipamScopeIds) {
                if (result.stream().noneMatch(s -> id.equals(s.scope().getIpamScopeId()))) {
                    throw scopeNotFound(id);
                }
            }
        }
        return result;
    }

    /** The scope and its IPAM, or empty when the scope is not visible (e.g. its IPAM was deleted). */
    public Optional<ScopeOfIpam> findScope(String ipamScopeId) {
        for (Ipam ipam : ipams.scan(k -> true)) {
            for (IpamScope scope : ipam.getScopes()) {
                if (scope.getIpamScopeId().equals(ipamScopeId)) {
                    return Optional.of(new ScopeOfIpam(ipam, scope));
                }
            }
        }
        return Optional.empty();
    }

    /** Pool count per scope id, from a single pass over the pool store. */
    public Map<String, Long> poolCountsByScope() {
        return pools.scan(k -> true).stream()
                .collect(Collectors.groupingBy(IpamPool::getIpamScopeId, Collectors.counting()));
    }

    public AsnAssociation associateIpamByoasn(String region, String asn, String cidr) {
        if (asn == null || asn.isBlank()) {
            throw new AwsException("MissingParameter", "Asn is required.", 400);
        }
        if (cidr == null || cidr.isBlank()) {
            throw new AwsException("MissingParameter", "Cidr is required.", 400);
        }
        String key = key(region, asn + "|" + cidr);
        String ipamId = null;
        for (Ipam ipam : ipams.scan(k -> true)) {
            if (region != null && ipam.getRegion() != null && region.equals(ipam.getRegion())) {
                ipamId = ipam.getIpamId();
                break;
            }
        }
        AsnAssociation association = new AsnAssociation();
        association.setAsn(asn);
        association.setCidr(cidr);
        association.setIpamId(ipamId);
        association.setState("associated");
        association.setStatusMessage("");
        asnAssociations.put(key, association);
        return association;
    }

    public boolean hasAsnAssociation(String region, String asn, String cidr) {
        String key = key(region, asn + "|" + cidr);
        return asnAssociations.get(key).isPresent();
    }

    public List<AsnAssociation> describeIpamByoasn(String region) {
        List<AsnAssociation> result = new ArrayList<>();
        String prefix = region + "|";
        result.addAll(asnAssociations.scan(k -> k.startsWith(prefix)));
        return result;
    }

    public AsnAssociation disassociateIpamByoasn(String region, String asn, String cidr) {
        if (asn == null || asn.isBlank()) {
            throw new AwsException("MissingParameter", "Asn is required.", 400);
        }
        if (cidr == null || cidr.isBlank()) {
            throw new AwsException("MissingParameter", "Cidr is required.", 400);
        }
        String storageKey = key(region, asn + "|" + cidr);
        AsnAssociation association = asnAssociations.get(storageKey)
                .orElseThrow(() -> new AwsException("InvalidParameterValue", "BYOASN association was not found.", 400));
        asnAssociations.delete(storageKey);
        association.setState("disassociated");
        return association;
    }

    /** The IPAM {@code ipamId}, refused when there is none. */
    public Ipam requireIpam(String region, String ipamId) {
        return requireOwnedIpam(region, ipamId).ipam();
    }

    /**
     * Deletes an IPAM and, with {@code cascade}, its pools; without, one that still has pools is refused, as
     * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/ec2/ipam-trajwire-teardown-order-mistakes.json">
     * recorded</a>. A pool in the public scope stays with {@code cascade} too, by the page of
     * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DeleteIpam.html">DeleteIpam</a>.
     */
    public synchronized Ipam deleteIpam(String region, String ipamId, boolean cascade) {
        OwnedIpam ownedIpam = requireOwnedIpamForMutation(region, ipamId);
        Ipam ipam = ownedIpam.ipam();
        for (IpamPool pool : allPools()) {
            if (ipamId.equals(pool.getIpamId()) && !(cascade && isPrivate(pool))) {
                throw inUse(pool.getIpamScopeId(), "The scope is either default scope or there are one or more pools"
                        + " attached to the scope.");
            }
        }
        deleteIpamEntry(ownedIpam);
        ec2.removeTags(ownedIpam.accountId(), ipam.getRegion(), ipamId);
        for (IpamPool pool : pools.scan(k -> true)) {
            if (ipamId.equals(pool.getIpamId())) {
                pools.delete(key(pool.getRegion(), pool.getIpamPoolId()));
                deletePoolTags(ownedIpam.accountId(), pool);
            }
        }
        ipam.setState("delete-complete");
        return ipam;
    }

    public Ipam modifyIpam(String region, String ipamId, String description,
                           List<String> addOperatingRegions, List<String> removeOperatingRegions) {
        return modifyIpam(region, ipamId, description, addOperatingRegions, removeOperatingRegions,
                null, null, null);
    }

    public synchronized Ipam modifyIpam(String region, String ipamId, String description,
                           List<String> addOperatingRegions, List<String> removeOperatingRegions,
                           Boolean enablePrivateGua, String meteredAccount, String tier) {
        requireEnum(tier, TIERS, "Tier");
        requireEnum(meteredAccount, METERED_ACCOUNTS, "MeteredAccount");
        OwnedIpam ownedIpam = requireOwnedIpamForMutation(region, ipamId);
        Ipam ipam = ownedIpam.ipam();
        if (description != null) {
            ipam.setDescription(description);
        }
        if (enablePrivateGua != null) {
            ipam.setEnablePrivateGua(enablePrivateGua);
        }
        if (meteredAccount != null) {
            ipam.setMeteredAccount(meteredAccount);
        }
        if (tier != null) {
            ipam.setTier(tier);
        }
        if (addOperatingRegions != null) {
            for (String operatingRegion : addOperatingRegions) {
                if (operatingRegion != null
                        && !operatingRegion.isBlank()
                        && !ipam.getOperatingRegions().contains(operatingRegion)) {
                    ipam.getOperatingRegions().add(operatingRegion);
                }
            }
        }
        if (removeOperatingRegions != null) {
            ipam.getOperatingRegions().removeIf(removeOperatingRegions::contains);
        }
        saveIpam(ownedIpam);
        return ipam;
    }

    /** Gives an IPAM the settings it had {@code before} a change. */
    public synchronized void restoreSettings(String region, Ipam before) {
        OwnedIpam ownedIpam = requireOwnedIpamForMutation(region, before.getIpamId());
        Ipam ipam = ownedIpam.ipam();
        ipam.setDescription(before.getDescription());
        ipam.setEnablePrivateGua(before.getEnablePrivateGua());
        ipam.setMeteredAccount(before.getMeteredAccount());
        ipam.setTier(before.getTier());
        ipam.setOperatingRegions(new ArrayList<>(before.getOperatingRegions()));
        saveIpam(ownedIpam);
    }

    // ─── Pools + provisioned CIDRs ──────────────────────────────────────────

    /** What a new pool is given besides its place, address family and description; each may be null. */
    public record PoolSettings(Boolean autoImport, Integer allocationMinNetmaskLength,
                               Integer allocationMaxNetmaskLength, Integer allocationDefaultNetmaskLength,
                               List<Tag> allocationResourceTags, Boolean publiclyAdvertisable,
                               String publicIpSource, String awsService, IpamPoolSourceResource sourceResource) {

        static final PoolSettings NONE = new PoolSettings(null, null, null, null, null, null, null, null, null);
    }

    public IpamPool createIpamPool(String region, String ipamScopeId, String locale,
                                   String sourceIpamPoolId, String addressFamily, String description) {
        return createIpamPool(region, ipamScopeId, locale, sourceIpamPoolId, addressFamily,
                description, config.defaultAccountId());
    }

    /** Overload for callers (e.g. CloudFormation provisioning) that already have the real
     *  owning account resolved, instead of falling back to this service's ambient default. */
    public IpamPool createIpamPool(String region, String ipamScopeId, String locale,
                                   String sourceIpamPoolId, String addressFamily, String description,
                                   String ownerId) {
        return createIpamPool(region, ipamScopeId, locale, sourceIpamPoolId, addressFamily,
                description, ownerId, null, List.of());
    }

    public IpamPool createIpamPool(String region, String ipamScopeId, String locale,
                                   String sourceIpamPoolId, String addressFamily, String description,
                                   String requestedOwnerId, String clientToken, List<Tag> tags) {
        return createIpamPool(region, ipamScopeId, locale, sourceIpamPoolId, addressFamily, description,
                requestedOwnerId, PoolSettings.NONE, clientToken, tags);
    }

    /**
     * Creates a pool, honouring {@code ClientToken}: a replay returns the pool the first call
     * created rather than minting a second one. Parameter differences on a replay are ignored,
     * as {@link #createIpam} already does.
     */
    public synchronized IpamPool createIpamPool(String region, String ipamScopeId, String locale,
                                   String sourceIpamPoolId, String addressFamily, String description,
                                   String requestedOwnerId, PoolSettings settings, String clientToken,
                                   List<Tag> tags) {
        // Same null-means-caller resolution as createIpam.
        String ownerId = requestedOwnerId != null ? requestedOwnerId : callerAccountId();
        if (ipamScopeId == null || ipamScopeId.isBlank()) {
            throw new AwsException("MissingParameter", "IpamScopeId is required.", 400);
        }
        requireEnum(addressFamily, ADDRESS_FAMILIES, "AddressFamily");
        requireEnum(settings.publicIpSource(), PUBLIC_IP_SOURCES, "PublicIpSource");
        requireEnum(settings.awsService(), AWS_SERVICES, "AwsService");
        Ec2Service.validateNewResourceTags(tags);
        if (sourceIpamPoolId != null && sourceIpamPoolId.isBlank()) {
            throw new AwsException("MissingParameter", "SourceIpamPoolId is required.", 400);
        }
        // Caller-partition scan: an idempotency token is scoped to the account that used it.
        Optional<IpamPool> replay = Ec2ClientTokens.replay(clientToken,
                () -> pools.scan(k -> true).stream().filter(existing -> region.equals(existing.getRegion())),
                IpamPool::getClientToken);
        if (replay.isPresent()) {
            return replay.get();
        }
        IpamPool source = sourceIpamPoolId == null ? null
                : requireOwnedPoolForMutation(region, sourceIpamPoolId).pool();
        IpamPoolSourceResource planned = plannedResource(source, settings.sourceResource());
        IpamPool pool = new IpamPool();
        pool.setIpamPoolId("ipam-pool-" + randomHex(17));
        pool.setIpamPoolArn(AwsArnUtils.Arn.global(AwsRegions.partitionFor(region), "ec2", ownerId,
                Ec2ResourceType.IPAM_POOL.prefix() + pool.getIpamPoolId()).toString());
        pool.setIpamId(ipamIdOfScope(ipamScopeId));
        pool.setIpamScopeId(ipamScopeId);
        pool.setOwnerId(ownerId);
        pool.setRegion(region);
        pool.setLocale(locale != null || planned == null ? locale
                : source != null ? source.getLocale() : planned.resourceRegion());
        pool.setSourceIpamPoolId(sourceIpamPoolId);
        pool.setSourceResource(planned);
        pool.setAddressFamily(addressFamily != null ? addressFamily
                : source != null ? source.getAddressFamily() : IpamCidrs.IPV4);
        pool.setDescription(description);
        pool.setAutoImport(Boolean.TRUE.equals(settings.autoImport()));
        pool.setAllocationMinNetmaskLength(settings.allocationMinNetmaskLength());
        pool.setAllocationMaxNetmaskLength(settings.allocationMaxNetmaskLength());
        pool.setAllocationDefaultNetmaskLength(settings.allocationDefaultNetmaskLength());
        if (settings.allocationResourceTags() != null) {
            pool.setAllocationResourceTags(new ArrayList<>(settings.allocationResourceTags()));
        }
        pool.setPubliclyAdvertisable(settings.publiclyAdvertisable());
        pool.setPublicIpSource(settings.publicIpSource());
        pool.setAwsService(settings.awsService());
        pool.setState("create-complete");
        pool.setClientToken(clientToken != null && !clientToken.isBlank() ? clientToken : null);
        pools.put(key(region, pool.getIpamPoolId()), pool);
        if (!tags.isEmpty()) {
            ec2.createTags(region, List.of(pool.getIpamPoolId()), tags);
        }
        LOG.infov("Created IPAM pool {0} (scope {1}, source {2})",
                pool.getIpamPoolId(), ipamScopeId, sourceIpamPoolId);
        return pool;
    }

    /**
     * The VPC a new pool plans the space of. In a pool within a planning pool "the address family, Resource planning
     * configuration, and Locale are automatically inherited from the source pool":
     * https://docs.aws.amazon.com/vpc/latest/ipam/tutorials-subnet-planning.html
     */
    private IpamPoolSourceResource plannedResource(IpamPool source, IpamPoolSourceResource wanted) {
        if (wanted == null) {
            return source == null ? null : source.getSourceResource();
        }
        if (source != null) {
            if (!wanted.equals(source.getSourceResource())) {
                throw new AwsException("InvalidParameterCombination", "A pool with a source pool has the "
                        + "SourceResource of pool " + source.getIpamPoolId() + ", and can't name another.", 400);
            }
            return wanted;
        }
        requireMember(wanted.resourceId(), "SourceResource.ResourceId");
        requireMember(wanted.resourceType(), "SourceResource.ResourceType");
        requireMember(wanted.resourceRegion(), "SourceResource.ResourceRegion");
        requireMember(wanted.resourceOwner(), "SourceResource.ResourceOwner");
        requireEnum(wanted.resourceType(), Set.of(VPC), "SourceResource.ResourceType");
        if (!wanted.resourceOwner().equals(callerAccountId())) {
            throw new AwsException("InvalidVpcID.NotFound", "The vpc ID '" + wanted.resourceId() + "' of account "
                    + wanted.resourceOwner() + " does not exist", 400);
        }
        ec2.getRequiredVpc(wanted.resourceRegion(), wanted.resourceId());
        return wanted;
    }

    private static void requireMember(String value, String member) {
        if (value == null || value.isBlank()) {
            throw new AwsException("MissingParameter", "The request must contain the parameter " + member, 400);
        }
    }

    public IpamPool modifyIpamPool(String region, String ipamPoolId, String description,
                                   Boolean autoImport, Integer allocationMinNetmaskLength,
                                   Integer allocationMaxNetmaskLength, Integer allocationDefaultNetmaskLength,
                                   boolean clearAllocationDefaultNetmaskLength) {
        return modifyIpamPool(region, ipamPoolId, description, autoImport, allocationMinNetmaskLength,
                allocationMaxNetmaskLength, allocationDefaultNetmaskLength, clearAllocationDefaultNetmaskLength,
                List.of(), List.of());
    }

    public synchronized IpamPool modifyIpamPool(String region, String ipamPoolId, String description,
                                   Boolean autoImport, Integer allocationMinNetmaskLength,
                                   Integer allocationMaxNetmaskLength, Integer allocationDefaultNetmaskLength,
                                   boolean clearAllocationDefaultNetmaskLength,
                                   List<Tag> addAllocationResourceTags, List<Tag> removeAllocationResourceTags) {
        OwnedPool ownedPool = requireOwnedPoolForMutation(region, ipamPoolId);
        IpamPool pool = ownedPool.pool();
        if (description != null) {
            pool.setDescription(description);
        }
        if (autoImport != null) {
            pool.setAutoImport(autoImport);
        }
        if (allocationMinNetmaskLength != null) {
            pool.setAllocationMinNetmaskLength(allocationMinNetmaskLength);
        }
        if (allocationMaxNetmaskLength != null) {
            pool.setAllocationMaxNetmaskLength(allocationMaxNetmaskLength);
        }
        if (clearAllocationDefaultNetmaskLength) {
            pool.setAllocationDefaultNetmaskLength(null);
        } else if (allocationDefaultNetmaskLength != null) {
            pool.setAllocationDefaultNetmaskLength(allocationDefaultNetmaskLength);
        }
        List<Tag> resourceTags = new ArrayList<>(pool.getAllocationResourceTags());
        resourceTags.removeIf(tag -> hasKeyOf(removeAllocationResourceTags, tag)
                || hasKeyOf(addAllocationResourceTags, tag));
        resourceTags.addAll(addAllocationResourceTags);
        pool.setAllocationResourceTags(resourceTags);
        savePool(ownedPool);
        return pool;
    }

    private static boolean hasKeyOf(List<Tag> tags, Tag tag) {
        return tags.stream().anyMatch(other -> other.getKey().equals(tag.getKey()));
    }

    /**
     * Gives a pool the settings it had {@code before} a change, and undoes what the change did to {@code cidrs}. One
     * it provisioned stays when something was allocated from it since.
     */
    public synchronized void restoreSettings(String region, IpamPool before, List<String> cidrs) {
        OwnedPool ownedPool = requireOwnedPoolForMutation(region, before.getIpamPoolId());
        IpamPool pool = ownedPool.pool();
        pool.setDescription(before.getDescription());
        pool.setAutoImport(before.isAutoImport());
        pool.setAllocationMinNetmaskLength(before.getAllocationMinNetmaskLength());
        pool.setAllocationMaxNetmaskLength(before.getAllocationMaxNetmaskLength());
        pool.setAllocationDefaultNetmaskLength(before.getAllocationDefaultNetmaskLength());
        pool.setAllocationResourceTags(new ArrayList<>(before.getAllocationResourceTags()));
        List<String> occupied = occupiedSpace(pool);
        List<IpamPoolCidr> kept = new ArrayList<>(pool.getProvisionedCidrs());
        kept.removeIf(now -> cidrs.contains(now.getCidr())
                && provisioned(before, now.getCidr()).isEmpty()
                && occupied.stream().noneMatch(used -> IpamCidrs.overlaps(used, now.getCidr())));
        pool.setProvisionedCidrs(kept);
        for (String cidr : cidrs) {
            Optional<IpamPoolCidr> had = provisioned(before, cidr);
            if (had.isPresent() && provisioned(pool, cidr).isEmpty()) {
                requireProvisionable(region, pool, cidr);
                addProvisioned(pool, had.get());
            }
        }
        savePool(ownedPool);
    }

    private static Optional<IpamPoolCidr> provisioned(IpamPool pool, String cidr) {
        return pool.getProvisionedCidrs().stream().filter(held -> held.getCidr().equals(cidr)).findFirst();
    }

    /** Resolves the IPAM owning a scope. {@code IpamScopeId} is a required member of
     *  CreateIpamPool, so an unknown scope is an error rather than a null {@code ipamId}. */
    private String ipamIdOfScope(String ipamScopeId) {
        return findScope(ipamScopeId).orElseThrow(() -> scopeNotFound(ipamScopeId)).ipam().getIpamId();
    }

    /** DescribeIpamPools filter names, tag:&lt;key&gt; being admitted through tag-key. The names for
     *  fields a pool was not given (aws-service, publicly-advertisable) match no pool for a
     *  concrete value, rather than every pool. */
    private static final Set<String> POOL_FILTERS = Set.of(
            "address-family", "allocation-default-netmask-length", "allocation-max-netmask-length",
            "allocation-min-netmask-length", "auto-import", "aws-service", "description", "ipam-arn",
            "ipam-pool-id", "ipam-region", "ipam-scope-arn", "ipam-scope-id", "ipam-scope-type",
            "locale", "pool-depth", "publicly-advertisable", "source-ipam-pool-id", "state", "tag-key");

    public List<IpamPool> describeIpamPools(String region, List<String> ipamPoolIds,
                                            List<Map.Entry<String, List<String>>> filters) {
        Ec2Service.requireSupportedFilters(filters.stream().map(Map.Entry::getKey).toList(), POOL_FILTERS);
        List<IpamPool> candidates;
        if (ipamPoolIds != null && !ipamPoolIds.isEmpty()) {
            candidates = new ArrayList<>();
            for (String id : ipamPoolIds) {
                candidates.add(describedPool(region, id));
            }
        } else {
            candidates = new ArrayList<>();
            for (IpamPool pool : pools.scan(k -> true)) {
                if (region == null || pool.getRegion() == null || region.equals(pool.getRegion())) {
                    candidates.add(pool);
                }
            }
        }
        // scope/IPAM looked up only for the filters that need it, once per scope per request
        Map<String, Optional<ScopeOfIpam>> scopes = new HashMap<>();
        return candidates.stream()
                .filter(pool -> filters.stream().allMatch(f -> matchesPoolFilter(pool, f.getKey(), f.getValue(),
                        () -> scopes.computeIfAbsent(pool.getIpamScopeId(), id -> scopeOfPool(pool)))))
                .toList();
    }

    /** The pool's scope, resolved from the IPAM that owns the pool, which for a RAM-shared pool
     *  lives in another account's partition than the caller's. Empty when that IPAM is gone. */
    private Optional<ScopeOfIpam> scopeOfPool(IpamPool pool) {
        Ipam ipam;
        try {
            ipam = requireOwnedIpam(pool.getRegion(), pool.getIpamId()).ipam();
        } catch (AwsException e) {
            LOG.debugv("IPAM {0} of pool {1} not found; scope filters match nothing: {2}",
                    pool.getIpamId(), pool.getIpamPoolId(), e.getErrorCode());
            return Optional.empty();
        }
        return ipam.getScopes().stream()
                .filter(s -> s.getIpamScopeId().equals(pool.getIpamScopeId()))
                .findFirst().map(s -> new ScopeOfIpam(ipam, s));
    }

    private boolean matchesPoolFilter(IpamPool pool, String name, List<String> values,
                                      Supplier<Optional<ScopeOfIpam>> scopeLookup) {
        if (name.startsWith("tag:") || "tag-key".equals(name)) {
            return Ec2Service.matchesTagFilter(ec2.resourceTags(pool.getRegion(), pool.getIpamPoolId()), name, values,
                    Ec2Service::matchesFilterValue);
        }
        String value = switch (name) {
            case "address-family" -> pool.getAddressFamily();
            case "allocation-default-netmask-length" -> str(pool.getAllocationDefaultNetmaskLength());
            case "allocation-max-netmask-length" -> str(pool.getAllocationMaxNetmaskLength());
            case "allocation-min-netmask-length" -> str(pool.getAllocationMinNetmaskLength());
            case "auto-import" -> String.valueOf(pool.isAutoImport());
            case "description" -> pool.getDescription();
            case "ipam-arn" -> scopeLookup.get().map(s -> s.ipam().getIpamArn()).orElse(null);
            case "ipam-pool-id" -> pool.getIpamPoolId();
            case "ipam-region" -> scopeLookup.get().map(s -> s.ipam().getRegion()).orElse(null);
            case "ipam-scope-arn" -> scopeLookup.get().map(s -> s.scope().getIpamScopeArn()).orElse(null);
            case "ipam-scope-id" -> pool.getIpamScopeId();
            case "ipam-scope-type" -> scopeLookup.get().map(s -> s.scope().getScopeType()).orElse(null);
            case "locale" -> pool.getLocale();
            case "pool-depth" -> String.valueOf(poolDepth(pool));
            case "source-ipam-pool-id" -> pool.getSourceIpamPoolId();
            case "state" -> pool.getState();
            case "aws-service" -> pool.getAwsService();
            case "publicly-advertisable" -> pool.getPubliclyAdvertisable() == null ? null
                    : pool.getPubliclyAdvertisable().toString();
            default -> null;
        };
        return Ec2Service.matchesFilterValue(values, value);
    }

    private static String str(Integer n) {
        return n == null ? null : String.valueOf(n);
    }

    /** 1 for a top-level pool, the source pool's depth + 1 otherwise. DeleteIpamPool can remove a
     *  parent that still has children, so the chain stops at a missing ancestor: an orphan counts
     *  as top-level rather than failing the whole DescribeIpamPools request. */
    public int poolDepth(IpamPool pool) {
        int depth = 1;
        for (IpamPool p = pool; p.getSourceIpamPoolId() != null && depth < 20; depth++) {
            try {
                p = requireOwnedPool(p.getRegion(), p.getSourceIpamPoolId()).pool();
            } catch (AwsException e) {
                LOG.debugv("Source pool {0} of {1} not found; treating {1} as top-level: {2}",
                        p.getSourceIpamPoolId(), p.getIpamPoolId(), e.getErrorCode());
                break;
            }
        }
        return depth;
    }

    /**
     * Deletes a pool, and with {@code cascade} its CIDRs, its allocations and the pools it is the source of. Without,
     * one that still has any of them is refused, as
     * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/ec2/ipam-trajwire-teardown-order-mistakes.json">
     * recorded</a>. By the page of
     * <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DeleteIpamPool.html">DeleteIpamPool</a>,
     * {@code cascade} is for a pool in the private scope or one with a source resource; for another one it counts as
     * not given.
     */
    public synchronized IpamPool deleteIpamPool(String region, String ipamPoolId, boolean cascade) {
        OwnedPool ownedPool = requireOwnedPoolForMutation(region, ipamPoolId);
        IpamPool pool = ownedPool.pool();
        if (!cascade || !isPrivate(pool) && pool.getSourceResource() == null) {
            requireNoSourcedPools(pool);
            if (!pool.getProvisionedCidrs().isEmpty() || !liveAllocations(pool).isEmpty()) {
                throw inUse(ipamPoolId, "There are one or more pool cidrs provisioned in the pool.");
            }
        }
        return deleteWithSourcedPools(ownedPool);
    }

    private IpamPool deleteWithSourcedPools(OwnedPool ownedPool) {
        IpamPool pool = ownedPool.pool();
        deletePool(ownedPool);
        deletePoolTags(ownedPool.accountId(), pool);
        for (IpamPool sourced : sourcedFrom(pool)) {
            deleteWithSourcedPools(new OwnedPool(ownedPool.accountId(), sourced));
        }
        pool.setState("delete-complete");
        return pool;
    }

    private List<IpamPool> sourcedFrom(IpamPool pool) {
        return allPools().stream().filter(other -> pool.getIpamPoolId().equals(other.getSourceIpamPoolId())).toList();
    }

    private void requireNoSourcedPools(IpamPool pool) {
        if (!sourcedFrom(pool).isEmpty()) {
            throw inUse(pool.getIpamPoolId(), "There are one or more pools that use the pool as a source.");
        }
    }

    /** Refuses a pool with allocations or pools of its own, which giving up its CIDRs does not make free to delete. */
    public void requireUnused(IpamPool pool) {
        requireNoSourcedPools(pool);
        if (!liveAllocations(pool).isEmpty()) {
            throw inUse("IPAM pool " + pool.getIpamPoolId() + " still has allocations.");
        }
    }

    /** A pool's tags go with it, and so do those of the allocations it still held. */
    private void deletePoolTags(String ownerAccountId, IpamPool pool) {
        ec2.removeTags(ownerAccountId, pool.getRegion(), pool.getIpamPoolId());
        for (IpamPoolAllocation allocation : pool.getAllocations()) {
            deleteAllocationTags(ownerAccountId, pool.getRegion(), allocation);
        }
    }

    /** The pool's owner and the account that made the allocation each keep their own tags on it; both go. */
    private void deleteAllocationTags(String ownerAccountId, String region, IpamPoolAllocation allocation) {
        String id = allocation.getIpamPoolAllocationId();
        ec2.removeTags(ownerAccountId, region, id);
        String maker = allocation.getResourceOwner();
        if (maker != null && !maker.equals(ownerAccountId)) {
            ec2.removeTags(maker, region, id);
        }
    }

    public IpamPoolCidr provisionIpamPoolCidr(String region, String ipamPoolId, String cidr) {
        return provisionIpamPoolCidr(region, ipamPoolId, cidr, null);
    }

    public IpamPoolCidr provisionIpamPoolCidr(String region, String ipamPoolId, String cidr,
                                              String clientToken) {
        return provisionIpamPoolCidr(region, ipamPoolId, cidr, null, clientToken);
    }

    /**
     * Provisions a CIDR onto a pool, honouring {@code ClientToken}: a replay returns the CIDR the
     * first call provisioned instead of adding a duplicate entry. A pool with a source pool, and a pool of
     * Amazon's addresses, can ask for a {@code netmaskLength} instead of a CIDR.
     */
    public synchronized IpamPoolCidr provisionIpamPoolCidr(String region, String ipamPoolId, String cidr,
                                              Integer netmaskLength, String clientToken) {
        OwnedPool ownedPool = requireOwnedPoolForMutation(region, ipamPoolId);
        IpamPool pool = ownedPool.pool();
        Optional<IpamPoolCidr> replay = Ec2ClientTokens.replay(clientToken, () -> pool.getProvisionedCidrs().stream(),
                IpamPoolCidr::getClientToken);
        if (replay.isPresent()) {
            return replay.get();
        }
        // No address of a block of Amazon's IPv4 addresses is given out between its choice and its place in the pool.
        return isAmazonOwnedIpv4(pool)
                ? ec2.withPublicAddressesHeld(() -> provision(region, ownedPool, cidr, netmaskLength, clientToken))
                : provision(region, ownedPool, cidr, netmaskLength, clientToken);
    }

    private IpamPoolCidr provision(String region, OwnedPool ownedPool, String cidr, Integer netmaskLength,
                                   String clientToken) {
        IpamPool pool = ownedPool.pool();
        String chosen = cidr == null || cidr.isBlank() ? freeBlockFor(region, pool, netmaskLength) : cidr;
        requireProvisionable(region, pool, chosen);
        IpamPoolCidr poolCidr = new IpamPoolCidr(chosen, "provisioned");
        poolCidr.setIpamPoolCidrId("ipam-pool-cidr-" + randomHex(17));
        poolCidr.setClientToken(clientToken != null && !clientToken.isBlank() ? clientToken : null);
        addProvisioned(pool, poolCidr);
        savePool(ownedPool);
        return poolCidr;
    }

    /** In a new list, as {@link #publicIpv4Blocks} reads the one there is without this service's lock. */
    private static void addProvisioned(IpamPool pool, IpamPoolCidr cidr) {
        List<IpamPoolCidr> cidrs = new ArrayList<>(pool.getProvisionedCidrs());
        cidrs.add(cidr);
        pool.setProvisionedCidrs(cidrs);
    }

    private static boolean isAmazonOwnedIpv4(IpamPool pool) {
        return pool.getSourceIpamPoolId() == null && IpamCidrs.IPV4.equals(pool.getAddressFamily())
                && "amazon".equals(pool.getPublicIpSource());
    }

    /**
     * The blocks of every account's pools of public IPv4 addresses, whose addresses only the pool gives out. Not
     * synchronized: {@link Ec2Service} asks with its allocation lock held, which this service takes after its own.
     */
    List<String> publicIpv4Blocks() {
        return allPools().stream().filter(pool -> IpamCidrs.IPV4.equals(pool.getAddressFamily()) && !isPrivate(pool))
                .flatMap(pool -> pool.getProvisionedCidrs().stream()).map(IpamPoolCidr::getCidr).toList();
    }

    private String freeBlockFor(String region, IpamPool pool, Integer netmaskLength) {
        if (netmaskLength == null) {
            throw new AwsException("MissingParameter", "Either NetmaskLength or Cidr is required.", 400);
        }
        IpamCidrs.requireNetmaskLength(netmaskLength, pool.getAddressFamily());
        if (pool.getSourceIpamPoolId() == null) {
            if ("amazon".equals(pool.getPublicIpSource())) {
                return isAmazonOwnedIpv4(pool) ? amazonOwnedIpv4Block(pool, netmaskLength)
                        : amazonOwnedBlock(pool, netmaskLength);
            }
            throw new AwsException("InvalidParameterValue",
                    "A pool without a source pool needs a Cidr, not a NetmaskLength.", 400);
        }
        IpamPool source = requireOwnedPool(region, pool.getSourceIpamPoolId()).pool();
        List<String> space = source.getProvisionedCidrs().stream().map(IpamPoolCidr::getCidr).toList();
        String block = IpamCidrs.firstFreeBlock(space, occupiedSpace(source), netmaskLength);
        if (block == null) {
            throw new AwsException("InsufficientCidrBlocks",
                    "Pool " + source.getIpamPoolId() + " has no free /" + netmaskLength + " block.", 400);
        }
        return block;
    }

    /**
     * A block of Amazon's IPv6 addresses no pool of this deployment has. AWS gives such blocks to a pool with a locale,
     * in a "netmask size between /40 and /52":
     * https://docs.aws.amazon.com/vpc/latest/ipam/create-ipv6-reg-pool.html. They are not of the range the blocks of
     * VPCs with AmazonProvidedIpv6CidrBlock are of.
     */
    private String amazonOwnedBlock(IpamPool pool, int netmaskLength) {
        if (netmaskLength < 40 || netmaskLength > 52) {
            throw new AwsException("InvalidParameterValue",
                    "The netmask length of an Amazon-provided IPv6 CIDR is between /40 and /52.", 400);
        }
        if (pool.getLocale() == null) {
            throw new AwsException("InvalidParameterValue",
                    "An Amazon-provided IPv6 CIDR can only be provisioned to a pool with a locale.", 400);
        }
        // A VPC keeps its block when the pool it is from is deleted.
        List<String> held = new ArrayList<>(ec2.ipv6BlocksOfAllVpcs());
        allPools().stream().flatMap(other -> other.getProvisionedCidrs().stream()).map(IpamPoolCidr::getCidr)
                .forEach(held::add);
        String block = IpamCidrs.firstFreeBlock(List.of("2600:1f26::/32"), held, netmaskLength);
        if (block == null) {
            throw new AwsException("InsufficientCidrBlocks",
                    "No Amazon-provided IPv6 CIDR of /" + netmaskLength + " is available.", 400);
        }
        return block;
    }

    /**
     * A block "between /28 (16 IP addresses) and /30 (4 IP addresses)" of the range Floci's other Elastic IPs are of,
     * none of whose addresses is in use: https://docs.aws.amazon.com/vpc/latest/ipam/tutorials-eip-pool.html
     */
    private String amazonOwnedIpv4Block(IpamPool pool, int netmaskLength) {
        if (netmaskLength < 28 || netmaskLength > 30) {
            throw new AwsException("InvalidParameterValue",
                    "The netmask length of an Amazon-provided IPv4 CIDR is between /28 and /30.", 400);
        }
        if (pool.getLocale() == null) {
            throw new AwsException("InvalidParameterValue",
                    "An Amazon-provided IPv4 CIDR can only be provisioned to a pool with a locale.", 400);
        }
        List<String> held = hosts(ec2.keptPublicAddresses());
        allPools().stream().flatMap(other -> other.getProvisionedCidrs().stream()).map(IpamPoolCidr::getCidr)
                .forEach(held::add);
        String block = IpamCidrs.firstFreeBlock(List.of("203.0.113.0/24"), held, netmaskLength);
        if (block == null) {
            throw new AwsException("InsufficientCidrBlocks",
                    "No Amazon-provided IPv4 CIDR of /" + netmaskLength + " is available.", 400);
        }
        return block;
    }

    /** The IPv4 ones of {@code addresses} as blocks. */
    private static List<String> hosts(Set<String> addresses) {
        return addresses.stream().filter(VpcRoutes::isValidIpv4Address).map(address -> address + "/32")
                .collect(Collectors.toCollection(ArrayList::new));
    }

    private void requireProvisionable(String region, IpamPool pool, String cidr) {
        IpamCidrs.require(cidr, pool.getAddressFamily());
        if (pool.getProvisionedCidrs().stream().anyMatch(held -> IpamCidrs.overlaps(held.getCidr(), cidr))) {
            throw new AwsException("InvalidParameterValue",
                    "CIDR " + cidr + " overlaps a CIDR already provisioned to pool " + pool.getIpamPoolId() + ".", 400);
        }
        if (pool.getSourceIpamPoolId() == null) {
            if (pool.getSourceResource() != null) {
                requireBlockToPlan(pool, cidr);
            }
            return;
        }
        IpamPool source = requireOwnedPool(region, pool.getSourceIpamPoolId()).pool();
        boolean inSource = source.getProvisionedCidrs().stream()
                .anyMatch(provisioned -> IpamCidrs.contains(provisioned.getCidr(), cidr));
        if (!inSource) {
            throw new AwsException("InvalidParameterValue",
                    "CIDR " + cidr + " is not within the provisioned CIDRs of source pool "
                            + pool.getSourceIpamPoolId() + ".", 400);
        }
        // Space the source already gave away, to an allocation or to any pool drawing on it,
        // cannot be given a second time.
        if (occupiedSpace(source).stream().anyMatch(occupied -> IpamCidrs.overlaps(occupied, cidr))) {
            throw new AwsException("InvalidParameterValue",
                    "CIDR " + cidr + " overlaps space already in use in source pool "
                            + pool.getSourceIpamPoolId() + ".", 400);
        }
    }

    /**
     * "The CIDR you provision to the resource planning pool must match the CIDR provisioned to the VPC", and "each CIDR
     * can be assigned to one pool at a time":
     * https://docs.aws.amazon.com/vpc/latest/ipam/tutorials-subnet-planning.html
     */
    private void requireBlockToPlan(IpamPool pool, String cidr) {
        IpamPoolSourceResource vpc = pool.getSourceResource();
        if (!ec2.vpcHasCidrBlock(vpc.resourceOwner(), vpc.resourceRegion(), vpc.resourceId(), cidr)) {
            throw new AwsException("InvalidParameterValue",
                    "CIDR " + cidr + " is not a CIDR block of VPC " + vpc.resourceId() + ".", 400);
        }
        for (IpamPool other : allPools()) {
            if (other.getSourceIpamPoolId() == null && vpc.equals(other.getSourceResource())
                    && !other.getIpamPoolId().equals(pool.getIpamPoolId())
                    && other.getProvisionedCidrs().stream()
                            .anyMatch(held -> CidrCanonicalizer.sameBlock(held.getCidr(), cidr))) {
                throw new AwsException("InvalidParameterValue", "CIDR " + cidr + " of VPC " + vpc.resourceId()
                        + " is already provisioned to pool " + other.getIpamPoolId() + ".", 400);
            }
        }
    }

    /**
     * Takes a CIDR out of a pool; one with a source pool gives the space back to it. As on AWS, it stays while the
     * pool has allocations, to which the CIDRs of the pools within it count.
     */
    public synchronized IpamPoolCidr deprovisionIpamPoolCidr(String region, String ipamPoolId, String cidr) {
        OwnedPool ownedPool = requireOwnedPoolForMutation(region, ipamPoolId);
        IpamPool pool = ownedPool.pool();
        if (cidr == null || cidr.isBlank()) {
            throw new AwsException("MissingParameter", "Cidr is required.", 400);
        }
        IpamPoolCidr poolCidr = provisioned(pool, cidr).orElseThrow(() -> new AwsException("InvalidParameterValue",
                "CIDR " + cidr + " is not provisioned to pool " + ipamPoolId + ".", 400));
        if (!occupiedSpace(pool).isEmpty()) {
            throw inUse("CIDR " + cidr + " can't be deprovisioned while pool " + ipamPoolId + " has allocations.");
        }
        pool.setProvisionedCidrs(new ArrayList<>(pool.getProvisionedCidrs().stream()
                .filter(held -> held != poolCidr).toList()));
        savePool(ownedPool);
        poolCidr.setState("deprovisioned");
        return poolCidr;
    }

    private static AwsException inUse(String id, String reason) {
        return inUse("The specified action is not valid for " + id + ". " + reason);
    }

    private static AwsException inUse(String message) {
        return new AwsException("DependencyViolation", message, 400);
    }

    public List<IpamPoolCidr> getIpamPoolCidrs(String region, String ipamPoolId) {
        return requirePool(region, ipamPoolId).getProvisionedCidrs();
    }

    // ─── Allocations ────────────────────────────────────────────────────────

    public IpamPoolAllocation allocateIpamPoolCidr(String region, String ipamPoolId,
                                                   Integer netmaskLength, String cidr,
                                                   String description) {
        return allocateIpamPoolCidr(region, ipamPoolId, netmaskLength, cidr, description, null, List.of());
    }

    /**
     * Allocates a CIDR from a pool, honouring {@code ClientToken}. LZA's
     * {@code get-ipam-subnet-cidr} custom resource retries this call, and without the replay
     * check each retry would burn another distinct CIDR out of the pool.
     */
    public synchronized IpamPoolAllocation allocateIpamPoolCidr(String region, String ipamPoolId,
                                                   Integer netmaskLength, String cidr,
                                                   String description, String clientToken, List<Tag> tags) {
        OwnedPool ownedPool = requireUsablePool(region, ipamPoolId);
        IpamPool pool = ownedPool.pool();
        Optional<IpamPoolAllocation> replay = Ec2ClientTokens.replay(clientToken, () -> pool.getAllocations().stream(),
                IpamPoolAllocation::getClientToken);
        if (replay.isPresent()) {
            return replay.get();
        }
        String chosen = freeBlock(pool, netmaskLength, cidr);
        IpamPoolAllocation allocation = newAllocation(chosen, "custom");
        allocation.setDescription(description);
        allocation.setClientToken(clientToken != null && !clientToken.isBlank() ? clientToken : null);
        store(ownedPool, allocation);
        if (!tags.isEmpty()) {
            ec2.createTags(pool.getRegion(), List.of(allocation.getIpamPoolAllocationId()), tags);
        }
        LOG.infov("Allocated {0} from IPAM pool {1}", chosen, ipamPoolId);
        return allocation;
    }

    private IpamPoolAllocation newAllocation(String cidr, String resourceType) {
        IpamPoolAllocation allocation = new IpamPoolAllocation();
        allocation.setIpamPoolAllocationId("ipam-pool-alloc-" + randomHex(17));
        allocation.setCidr(cidr);
        allocation.setResourceType(resourceType);
        allocation.setResourceOwner(callerAccountId());
        return allocation;
    }

    private void store(OwnedPool ownedPool, IpamPoolAllocation allocation) {
        List<IpamPoolAllocation> allocations = new ArrayList<>(liveAllocations(ownedPool.pool()));
        allocations.add(allocation);
        ownedPool.pool().setAllocations(allocations);
        savePool(ownedPool);
    }

    /**
     * The allocations of a pool without those of released addresses, and of VPCs and subnets that are gone or no
     * longer have the block: AWS "will
     * automatically release the allocation on your behalf" once the VPC is deleted
     * (https://docs.aws.amazon.com/vpc/latest/ipam/release-alloc-ipam.html), after some time; here it is free at once.
     */
    private List<IpamPoolAllocation> liveAllocations(IpamPool pool) {
        return pool.getAllocations().stream().filter(this::isLive).toList();
    }

    private boolean isLive(IpamPoolAllocation allocation) {
        String owner = allocation.getResourceOwner();
        String region = allocation.getResourceRegion();
        String id = allocation.getResourceId();
        if (VPC.equals(allocation.getResourceType())) {
            return ec2.vpcHasCidrBlock(owner, region, id, allocation.getCidr());
        }
        if (EIP.equals(allocation.getResourceType())) {
            return ec2.hasAddress(owner, region, id);
        }
        return !SUBNET.equals(allocation.getResourceType())
                || ec2.subnetHasCidrBlock(owner, region, id, allocation.getCidr());
    }

    // ─── Blocks of VPCs and subnets ─────────────────────────────────────────

    /**
     * What a VPC or subnet asks for: {@code cidr}, or a block of the pool {@code ipamPoolId}, which is {@code cidr} where that is
     * given too, or else the pool's first free one of {@code netmaskLength}.
     */
    public record WantedBlock(String cidr, String ipamPoolId, Integer netmaskLength) {

        public boolean ofPool() {
            return ipamPoolId != null && !ipamPoolId.isBlank();
        }
    }

    private record PoolBlock(OwnedPool pool, String cidr) {}

    /**
     * Creates a VPC with a block out of an IPAM pool for {@code ipv4}, {@code ipv6} or both. {@code tags} are those the
     * VPC is to have; the caller of this gives them to it.
     */
    public synchronized Vpc createVpc(String region, WantedBlock ipv4, WantedBlock ipv6,
                                      boolean amazonProvidedIpv6CidrBlock, String instanceTenancy, List<Tag> tags) {
        if (ipv6.ofPool() && amazonProvidedIpv6CidrBlock) {
            throw new AwsException("InvalidParameterCombination",
                    "A VPC is created with one IPv6 CIDR block: Ipv6IpamPoolId can't be used with "
                            + "AmazonProvidedIpv6CidrBlock.", 400);
        }
        PoolBlock ipv4Block = ipv4.ofPool() ? blockFor(region, ipv4, IpamCidrs.IPV4, tags) : null;
        PoolBlock ipv6Block = ipv6.ofPool() ? blockFor(region, ipv6, IpamCidrs.IPV6, tags) : null;
        Vpc vpc = ec2.createVpc(region, ipv4Block == null ? ipv4.cidr() : ipv4Block.cidr(), false,
                amazonProvidedIpv6CidrBlock, ipv6Block == null ? null : ipv6Association(region, ipv6Block),
                instanceTenancy);
        recordBlock(ipv4Block, VPC, region, vpc.getVpcId());
        recordBlock(ipv6Block, VPC, region, vpc.getVpcId());
        return vpc;
    }

    /** Gives a VPC a further IPv4 block, out of an IPAM pool. */
    public synchronized VpcCidrBlockAssociation associateVpcCidrBlock(String region, String vpcId, WantedBlock ipv4) {
        PoolBlock block = blockForVpc(region, vpcId, ipv4, IpamCidrs.IPV4);
        VpcCidrBlockAssociation association = ec2.associateVpcCidrBlock(region, vpcId, block.cidr());
        recordBlock(block, VPC, region, vpcId);
        return association;
    }

    /** Gives a VPC an IPv6 block out of an IPAM pool. */
    public synchronized VpcIpv6CidrBlockAssociation associateVpcIpv6CidrBlock(String region, String vpcId,
                                                                              WantedBlock ipv6) {
        PoolBlock block = blockForVpc(region, vpcId, ipv6, IpamCidrs.IPV6);
        VpcIpv6CidrBlockAssociation association = ec2.associateIpamIpv6CidrBlock(region, vpcId,
                ipv6Association(region, block));
        recordBlock(block, VPC, region, vpcId);
        return association;
    }

    /**
     * Creates a subnet with a block out of an IPAM pool for {@code ipv4}, {@code ipv6} or both. {@code tags} are those
     * the subnet is to have; the caller of this gives them to it.
     */
    public synchronized Subnet createSubnet(String region, String vpcId, WantedBlock ipv4, WantedBlock ipv6,
                                            String availabilityZone, String availabilityZoneId, boolean ipv6Native,
                                            String outpostArn, List<Tag> tags) {
        requireMember(vpcId, "VpcId");
        ec2.requireVpc(region, vpcId);
        PoolBlock ipv4Block = ipv4.ofPool() ? blockForSubnet(region, vpcId, ipv4, IpamCidrs.IPV4, tags) : null;
        PoolBlock ipv6Block = ipv6.ofPool() ? blockForSubnet(region, vpcId, ipv6, IpamCidrs.IPV6, tags) : null;
        Subnet subnet = ec2.createSubnet(region, vpcId, ipv4Block == null ? ipv4.cidr() : ipv4Block.cidr(),
                availabilityZone, availabilityZoneId, ipv6Block == null ? ipv6.cidr() : ipv6Block.cidr(),
                ipv6Block != null, ipv6Native, outpostArn);
        recordBlock(ipv4Block, SUBNET, region, subnet.getSubnetId());
        recordBlock(ipv6Block, SUBNET, region, subnet.getSubnetId());
        return subnet;
    }

    /** Gives a subnet that has no IPv6 block one out of an IPAM pool. */
    public synchronized VpcIpv6CidrBlockAssociation associateSubnetCidrBlock(String region, String subnetId,
                                                                             WantedBlock ipv6) {
        return giveSubnetBlock(region, subnetId, ipv6, cidr -> ec2.associateSubnetCidrBlock(region, subnetId, cidr));
    }

    /** Gives a subnet a block out of an IPAM pool instead of the IPv6 block it has. */
    public synchronized VpcIpv6CidrBlockAssociation replaceSubnetCidrBlock(String region, String subnetId,
                                                                           WantedBlock ipv6) {
        return giveSubnetBlock(region, subnetId, ipv6, cidr -> ec2.replaceSubnetCidrBlock(region, subnetId, cidr));
    }

    /**
     * Allocates an Elastic IP address out of an IPv4 pool of public addresses: {@code address}, or the pool's first
     * free one. {@code tags} are those the address is to have; the caller of this gives them to it.
     */
    public synchronized Address allocateAddress(String region, String ipamPoolId, String address,
                                                String networkBorderGroup, List<Tag> tags) {
        OwnedPool ownedPool = usablePool(region, ipamPoolId, IpamCidrs.IPV4, tags);
        IpamPool pool = ownedPool.pool();
        if (isPrivate(pool)) {
            throw new AwsException("InvalidParameterValue", "Pool " + ipamPoolId + " is not in a public scope.", 400);
        }
        String wanted = ChosenResourceId.orElse("", () -> address == null || address.isBlank() ? null : address);
        if (wanted != null) {
            Ec2Service.requireAddressForm(wanted);
        }
        List<String> occupied = occupiedSpace(pool);
        Address made = ec2.allocateFrom(region, ipamPoolId, networkBorderGroup, () -> {
            occupied.addAll(hosts(wanted == null ? ec2.keptPublicAddresses() : ec2.publicAddressesInUse()));
            String block = freeBlock(pool, occupied, 32, wanted == null ? null : wanted + "/32");
            String chosen = block.substring(0, block.indexOf('/'));
            if (!Ec2Service.mayBeElasticIp(chosen)) {
                throw new AwsException("InvalidParameterValue", "Address " + chosen + " of pool " + ipamPoolId
                        + " cannot be an Elastic IP address.", 400);
            }
            return chosen;
        });
        recordBlock(new PoolBlock(ownedPool, made.getPublicIp() + "/32"), EIP, region, made.getAllocationId());
        return made;
    }

    /**
     * Refuses a pool that the caller cannot take public IPv4 addresses of for a resource in {@code region}: another
     * account's that is not shared with it, one of private or of IPv6 addresses, and one of another locale.
     */
    public void requirePublicIpv4Pool(String region, String ipamPoolId, List<Tag> tags) {
        if (isPrivate(usablePool(region, ipamPoolId, IpamCidrs.IPV4, tags).pool())) {
            throw new AwsException("InvalidParameterValue", "Pool " + ipamPoolId + " is not in a public scope.", 400);
        }
    }

    private VpcIpv6CidrBlockAssociation giveSubnetBlock(String region, String subnetId, WantedBlock ipv6,
                                                        Function<String, VpcIpv6CidrBlockAssociation> give) {
        Subnet subnet = ec2.requireSubnet(region, subnetId);
        PoolBlock block = blockForSubnet(region, subnet.getVpcId(), ipv6, IpamCidrs.IPV6,
                ec2.resourceTags(region, subnetId));
        VpcIpv6CidrBlockAssociation association = give.apply(block.cidr());
        recordBlock(block, SUBNET, region, subnetId);
        return association;
    }

    /** A subnet's block is of a pool that plans the space of its VPC. */
    private PoolBlock blockForSubnet(String region, String vpcId, WantedBlock wanted, String addressFamily,
                                     List<Tag> tags) {
        OwnedPool pool = usablePool(region, wanted.ipamPoolId(), addressFamily, tags);
        if (!new IpamPoolSourceResource(vpcId, VPC, region, callerAccountId())
                .equals(pool.pool().getSourceResource())) {
            throw new AwsException("InvalidParameterValue", "Pool " + wanted.ipamPoolId()
                    + " is not a resource planning pool of VPC " + vpcId + ", or a pool within one.", 400);
        }
        return new PoolBlock(pool, freeBlock(pool.pool(), wanted.netmaskLength(), wanted.cidr()));
    }

    /**
     * A VPC's IPv6 blocks are "from /44 to /60 in increments of /4":
     * https://docs.aws.amazon.com/vpc/latest/userguide/vpc-cidr-blocks.html
     */
    private VpcIpv6CidrBlockAssociation ipv6Association(String region, PoolBlock block) {
        String cidr = block.cidr();
        int length = IpamCidrs.netmaskLength(cidr);
        if (length < 44 || length > 60 || length % 4 != 0) {
            throw new AwsException("InvalidVpc.Range", "The CIDR '" + cidr + "' is invalid.", 400);
        }
        VpcIpv6CidrBlockAssociation association = new VpcIpv6CidrBlockAssociation("vpc-cidr-assoc-" + randomHex(8),
                CidrCanonicalizer.canonicalOrSelf(cidr), region);
        association.setIpv6Pool("IPAM Managed");
        IpamPool pool = block.pool().pool();
        boolean privateSpace = isPrivate(pool);
        association.setIpSource(privateSpace ? "none" : publicIpSource(pool));
        association.setIpv6AddressAttribute(privateSpace ? "private" : "public");
        return association;
    }

    private boolean isPrivate(IpamPool pool) {
        return scopeOfPool(pool).map(of -> "private".equals(of.scope().getScopeType())).orElse(true);
    }

    /** Where the addresses of a pool in the public scope are from, which the pool at the top of its hierarchy says. */
    private String publicIpSource(IpamPool pool) {
        IpamPool top = pool;
        for (int depth = poolDepth(pool); depth > 1; depth--) {
            top = requireOwnedPool(top.getRegion(), top.getSourceIpamPoolId()).pool();
        }
        return top.getPublicIpSource() == null ? "byoip" : top.getPublicIpSource();
    }

    private PoolBlock blockForVpc(String region, String vpcId, WantedBlock wanted, String addressFamily) {
        ec2.requireVpc(region, vpcId);
        return blockFor(region, wanted, addressFamily, ec2.resourceTags(region, vpcId));
    }

    /** Recorded only now that the resource has the block, so that a refused request leaves nothing in the pool. */
    private void recordBlock(PoolBlock block, String resourceType, String region, String resourceId) {
        if (block == null) {
            return;
        }
        IpamPoolAllocation allocation = newAllocation(block.cidr(), resourceType);
        allocation.setResourceId(resourceId);
        allocation.setResourceRegion(region);
        store(block.pool(), allocation);
    }

    private PoolBlock blockFor(String region, WantedBlock wanted, String addressFamily, List<Tag> tags) {
        OwnedPool pool = usablePool(region, wanted.ipamPoolId(), addressFamily, tags);
        return new PoolBlock(pool, freeBlock(pool.pool(), wanted.netmaskLength(), wanted.cidr()));
    }

    /** A pool the caller may take blocks of, for a resource in {@code region} with {@code tags}. */
    private OwnedPool usablePool(String region, String ipamPoolId, String addressFamily, List<Tag> tags) {
        OwnedPool ownedPool = requireUsablePool(region, ipamPoolId);
        IpamPool pool = ownedPool.pool();
        String id = pool.getIpamPoolId();
        if (!addressFamily.equals(pool.getAddressFamily())) {
            throw new AwsException("InvalidParameterValue",
                    "The address family of pool " + id + " is not " + addressFamily + ".", 400);
        }
        // "you can only allocate a CIDR for a VPC from an IPAM pool that shares a locale with the VPC's Region"
        if (!region.equals(pool.getLocale())) {
            throw new AwsException("InvalidParameterValue", "The locale of pool " + id + " is "
                    + (pool.getLocale() == null ? "none" : pool.getLocale()) + ", not " + region + ".", 400);
        }
        for (Tag required : pool.getAllocationResourceTags()) {
            if (tags.stream().noneMatch(tag -> required.getKey().equals(tag.getKey())
                    && Objects.equals(required.getValue(), tag.getValue()))) {
                throw new AwsException("InvalidParameterValue", "Pool " + id + " only gives blocks to resources with "
                        + "the tag " + required.getKey() + " = " + required.getValue() + ".", 400);
            }
        }
        return ownedPool;
    }

    /**
     * A pool of the caller's account, or one its owner shares with it, which lets it "view the CIDRs and allocations in
     * the shared IPAM pool and allocate/release CIDRs in the pool":
     * https://docs.aws.amazon.com/vpc/latest/ipam/share-pool-ipam.html
     */
    private OwnedPool requireUsablePool(String region, String ipamPoolId) {
        OwnedPool ownedPool = requireOwnedPool(region, ipamPoolId);
        IpamPool pool = ownedPool.pool();
        String owner = ownedPool.accountId() != null ? ownedPool.accountId() : pool.getOwnerId();
        String caller = callerAccountId();
        boolean usable = caller.equals(owner) || ramServices != null && ramServices.isResolvable()
                && ramServices.get().canUseResource(pool.getIpamPoolArn(), owner, caller, pool.getRegion());
        if (!usable) {
            throw poolNotFound(ipamPoolId);
        }
        return ownedPool;
    }

    /**
     * {@code cidr}, if the pool has it free, or else its first free block of {@code netmaskLength}, by default of the
     * pool's own length. The pool's bounds are "the largest size CIDR block that can be allocated from the pool" and
     * "the smallest size": https://docs.aws.amazon.com/vpc/latest/ipam/create-top-ipam.html
     */
    private String freeBlock(IpamPool pool, Integer netmaskLength, String cidr) {
        return freeBlock(pool, occupiedSpace(pool), netmaskLength, cidr);
    }

    private String freeBlock(IpamPool pool, List<String> occupied, Integer netmaskLength, String cidr) {
        String id = pool.getIpamPoolId();
        List<String> provisioned = pool.getProvisionedCidrs().stream().map(IpamPoolCidr::getCidr).toList();
        if (cidr != null && !cidr.isBlank()) {
            IpamCidrs.require(cidr, pool.getAddressFamily());
            requireAllowedLength(pool, IpamCidrs.netmaskLength(cidr));
            if (provisioned.stream().noneMatch(p -> IpamCidrs.contains(p, cidr))) {
                throw new AwsException("InvalidParameterValue",
                        "CIDR " + cidr + " is not within pool " + id + ".", 400);
            }
            if (occupied.stream().anyMatch(o -> IpamCidrs.overlaps(o, cidr))) {
                throw new AwsException("InvalidParameterValue",
                        "CIDR " + cidr + " overlaps an existing allocation in pool " + id + ".", 400);
            }
            return cidr;
        }
        Integer length = netmaskLength != null ? netmaskLength : pool.getAllocationDefaultNetmaskLength();
        if (length == null) {
            throw new AwsException("MissingParameter", "Either NetmaskLength or Cidr is required.", 400);
        }
        IpamCidrs.requireNetmaskLength(length, pool.getAddressFamily());
        requireAllowedLength(pool, length);
        IpamPoolSourceResource vpc = pool.getSourceResource();
        if (vpc != null) {
            // A subnet whose block is not of a pool has its addresses all the same.
            occupied.addAll(ec2.cidrBlocksOfSubnets(vpc.resourceOwner(), vpc.resourceRegion(), vpc.resourceId()));
        }
        String block = IpamCidrs.firstFreeBlock(provisioned, occupied, length);
        if (block == null) {
            throw new AwsException("InsufficientCidrBlocks", "Pool " + id + " has no free /" + length + " block.", 400);
        }
        return block;
    }

    private static void requireAllowedLength(IpamPool pool, int netmaskLength) {
        Integer min = pool.getAllocationMinNetmaskLength();
        Integer max = pool.getAllocationMaxNetmaskLength();
        if (min != null && netmaskLength < min || max != null && netmaskLength > max) {
            throw new AwsException("InvalidParameterValue", "A /" + netmaskLength + " block is outside the netmask "
                    + "lengths that pool " + pool.getIpamPoolId() + " allows allocations of.", 400);
        }
    }

    /**
     * Gives the block of an allocation back to its pool. A VPC keeps the block it has when its allocation is released,
     * and the pool can give it out again; the VPC's deletion then has nothing more to release.
     */
    public synchronized void releaseIpamPoolAllocation(String region, String ipamPoolId,
                                                       String ipamPoolAllocationId, String cidr) {
        OwnedPool ownedPool = requireUsablePool(region, ipamPoolId);
        IpamPool pool = ownedPool.pool();
        IpamPoolAllocation released = liveAllocations(pool).stream()
                .filter(allocation -> allocation.getIpamPoolAllocationId().equals(ipamPoolAllocationId)
                        && CidrCanonicalizer.sameBlock(allocation.getCidr(), cidr))
                .findFirst().orElseThrow(() -> new AwsException("InvalidParameterCombination",
                        "No allocation found with ID " + ipamPoolAllocationId + " and CIDR " + cidr + ".", 400));
        if (released.getResourceId() != null && !VPC.equals(released.getResourceType())) {
            // "You can only use this action to release manual allocations."
            throw new AwsException("InvalidParameterValue", "The allocation of a subnet or Elastic IP address is "
                    + "released by deleting the subnet or releasing the address, not by ReleaseIpamPoolAllocation.",
                    400);
        }
        List<IpamPoolAllocation> kept = new ArrayList<>(pool.getAllocations());
        kept.remove(released);
        pool.setAllocations(kept);
        savePool(ownedPool);
        deleteAllocationTags(ownedPool.accountId(), pool.getRegion(), released);
    }

    public List<IpamPoolAllocation> getIpamPoolAllocations(String region, String ipamPoolId) {
        return liveAllocations(requirePool(region, ipamPoolId));
    }

    /** The pool's own region, where its tags and its allocations' tags live, whichever region the caller is in. */
    public String poolRegion(String region, String ipamPoolId) {
        return requirePool(region, ipamPoolId).getRegion();
    }

    /**
     * Space already unavailable in a pool: live allocations plus every CIDR
     * provisioned onward to child pools.
     */
    private List<String> occupiedSpace(IpamPool pool) {
        List<String> occupied = new ArrayList<>();
        for (IpamPoolAllocation allocation : liveAllocations(pool)) {
            occupied.add(allocation.getCidr());
        }
        for (IpamPool other : allPools()) {
            if (pool.getIpamPoolId().equals(other.getSourceIpamPoolId())) {
                for (IpamPoolCidr provisioned : other.getProvisionedCidrs()) {
                    occupied.add(provisioned.getCidr());
                }
            }
        }
        return occupied;
    }

    // ─── Lookup helpers ─────────────────────────────────────────────────────

    /**
     * Resolves an IPAM the way pools resolve — across every account's partition — and then rejects
     * a caller that does not own it. Modifying or deleting another account's IPAM is not an AWS
     * operation, and AWS reports an IPAM you cannot see as absent.
     */
    private OwnedIpam requireOwnedIpamForMutation(String region, String ipamId) {
        OwnedIpam ownedIpam = requireOwnedIpam(region, ipamId);
        if (ownedIpam.accountId() != null && !ownedIpam.accountId().equals(callerAccountId())) {
            throw ipamNotFound(ipamId);
        }
        return ownedIpam;
    }

    private OwnedIpam requireOwnedIpam(String region, String ipamId) {
        if (ipams instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<Ipam> accountAware =
                    (AccountAwareStorageBackend<Ipam>) rawAccountAware;
            Optional<AccountAwareStorageBackend.OwnedEntry<Ipam>> exact =
                    accountAware.findAnyAccountEntry(key(region, ipamId));
            if (exact.isPresent()) {
                AccountAwareStorageBackend.OwnedEntry<Ipam> entry = exact.get();
                return new OwnedIpam(entry.account(), entry.value());
            }
            for (Ipam ipam : accountAware.scanAllAccounts()) {
                if (ipam.getIpamId().equals(ipamId)) {
                    AccountAwareStorageBackend.OwnedEntry<Ipam> entry = accountAware.findAnyAccountEntry(
                            key(ipam.getRegion(), ipam.getIpamId())).orElseThrow();
                    return new OwnedIpam(entry.account(), entry.value());
                }
            }
            throw ipamNotFound(ipamId);
        }

        Optional<Ipam> direct = ipams.get(key(region, ipamId));
        if (direct.isPresent()) {
            return new OwnedIpam(null, direct.get());
        }
        for (Ipam ipam : ipams.scan(k -> true)) {
            if (ipam.getIpamId().equals(ipamId)) {
                return new OwnedIpam(null, ipam);
            }
        }
        throw ipamNotFound(ipamId);
    }

    private void saveIpam(OwnedIpam ownedIpam) {
        Ipam ipam = ownedIpam.ipam();
        String ipamKey = key(ipam.getRegion(), ipam.getIpamId());
        if (ownedIpam.accountId() != null
                && ipams instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<Ipam> accountAware =
                    (AccountAwareStorageBackend<Ipam>) rawAccountAware;
            accountAware.putForAccount(ownedIpam.accountId(), ipamKey, ipam);
            return;
        }
        ipams.put(ipamKey, ipam);
    }

    private void deleteIpamEntry(OwnedIpam ownedIpam) {
        Ipam ipam = ownedIpam.ipam();
        String ipamKey = key(ipam.getRegion(), ipam.getIpamId());
        if (ownedIpam.accountId() != null
                && ipams instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<Ipam> accountAware =
                    (AccountAwareStorageBackend<Ipam>) rawAccountAware;
            accountAware.deleteForAccount(ownedIpam.accountId(), ipamKey);
            return;
        }
        ipams.delete(ipamKey);
    }

    private static AwsException scopeNotFound(String ipamScopeId) {
        return new AwsException("InvalidIpamScopeId.NotFound",
                "The IPAM scope (" + ipamScopeId + ") does not exist.", 400);
    }

    private static AwsException ipamNotFound(String ipamId) {
        return new AwsException("InvalidIpamId.NotFound", "The IPAM (" + ipamId + ") does not exist.", 400);
    }

    /** As {@link #requirePool}, refused in the words of DescribeIpamPools, which the other actions don't use. */
    private IpamPool describedPool(String region, String ipamPoolId) {
        try {
            return requirePool(region, ipamPoolId);
        } catch (AwsException refusal) {
            if ("InvalidIpamPoolId.NotFound".equals(refusal.getErrorCode())) {
                throw new AwsException(refusal.getErrorCode(),
                        "The IPAM pool (" + ipamPoolId + ") does not exist.", 400);
            }
            throw refusal;
        }
    }

    /** The caller's pool {@code ipamPoolId}, or one that is shared with it; refused when there is none. */
    public IpamPool requirePool(String region, String ipamPoolId) {
        return requireUsablePool(region, ipamPoolId).pool();
    }

    /**
     * Resolves a pool for an operation on the pool itself. A RAM-shared pool permits cross-account
     * <em>allocation</em>, but Modify/Delete/Provision are owner-only in AWS, which reports a pool
     * you cannot act on as simply absent.
     */
    private OwnedPool requireOwnedPoolForMutation(String region, String ipamPoolId) {
        OwnedPool ownedPool = requireOwnedPool(region, ipamPoolId);
        if (ownedPool.accountId() != null && !ownedPool.accountId().equals(callerAccountId())) {
            throw poolNotFound(ipamPoolId);
        }
        return ownedPool;
    }

    /** The pool of any account, with the account it is of. */
    private OwnedPool requireOwnedPool(String region, String ipamPoolId) {
        if (ipamPoolId == null || ipamPoolId.isBlank()) {
            throw new AwsException("MissingParameter", "IpamPoolId is required.", 400);
        }
        if (pools instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<IpamPool> accountAware =
                    (AccountAwareStorageBackend<IpamPool>) rawAccountAware;
            Optional<AccountAwareStorageBackend.OwnedEntry<IpamPool>> exact =
                    accountAware.findAnyAccountEntry(key(region, ipamPoolId));
            if (exact.isPresent()) {
                AccountAwareStorageBackend.OwnedEntry<IpamPool> entry = exact.get();
                return new OwnedPool(entry.account(), entry.value());
            }
            for (IpamPool pool : accountAware.scanAllAccounts()) {
                if (pool.getIpamPoolId().equals(ipamPoolId)) {
                    AccountAwareStorageBackend.OwnedEntry<IpamPool> entry = accountAware.findAnyAccountEntry(
                            key(pool.getRegion(), pool.getIpamPoolId())).orElseThrow();
                    return new OwnedPool(entry.account(), entry.value());
                }
            }
            throw poolNotFound(ipamPoolId);
        }

        Optional<IpamPool> direct = pools.get(key(region, ipamPoolId));
        if (direct.isPresent()) {
            return new OwnedPool(null, direct.get());
        }
        // RAM-shared pools are resolved from other accounts/regions by id.
        for (IpamPool pool : pools.scan(k -> true)) {
            if (pool.getIpamPoolId().equals(ipamPoolId)) {
                return new OwnedPool(null, pool);
            }
        }
        throw poolNotFound(ipamPoolId);
    }

    /** The ARN of another account's pool that is shared with {@code accountId} ({@link Ec2Service#sharedArn}). */
    Optional<String> sharedPoolArn(String accountId, String ipamPoolId) {
        return allPools().stream().filter(pool -> ipamPoolId.equals(pool.getIpamPoolId())).findFirst()
                .flatMap(pool -> ec2.sharedArn(pools, accountId, pool.getRegion(), key(pool.getRegion(), ipamPoolId),
                        owner -> AwsArnUtils.Arn.global(AwsRegions.partitionFor(pool.getRegion()), "ec2", owner,
                                Ec2ResourceType.IPAM_POOL.prefix() + ipamPoolId).toString()));
    }

    private List<IpamPool> allPools() {
        if (pools instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<IpamPool> accountAware =
                    (AccountAwareStorageBackend<IpamPool>) rawAccountAware;
            return accountAware.scanAllAccounts();
        }
        return pools.scan(k -> true);
    }

    private void savePool(OwnedPool ownedPool) {
        IpamPool pool = ownedPool.pool();
        String poolKey = key(pool.getRegion(), pool.getIpamPoolId());
        if (ownedPool.accountId() != null
                && pools instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<IpamPool> accountAware =
                    (AccountAwareStorageBackend<IpamPool>) rawAccountAware;
            accountAware.putForAccount(ownedPool.accountId(), poolKey, pool);
            return;
        }
        pools.put(poolKey, pool);
    }

    private void deletePool(OwnedPool ownedPool) {
        IpamPool pool = ownedPool.pool();
        String poolKey = key(pool.getRegion(), pool.getIpamPoolId());
        if (ownedPool.accountId() != null
                && pools instanceof AccountAwareStorageBackend<?> rawAccountAware) {
            @SuppressWarnings("unchecked")
            AccountAwareStorageBackend<IpamPool> accountAware =
                    (AccountAwareStorageBackend<IpamPool>) rawAccountAware;
            accountAware.deleteForAccount(ownedPool.accountId(), poolKey);
            return;
        }
        pools.delete(poolKey);
    }

    private static AwsException poolNotFound(String ipamPoolId) {
        return new AwsException("InvalidIpamPoolId.NotFound",
                "The ipam-pool ID '" + ipamPoolId + "' does not exist", 400);
    }

    private record OwnedPool(String accountId, IpamPool pool) {}

    private record OwnedIpam(String accountId, Ipam ipam) {}

    private static String key(String region, String id) {
        return region + "|" + id;
    }

}
