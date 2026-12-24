package io.floci.aws.services.elbv2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.elbv2.ElbV2ClientTrust.UnusableFileException;
import io.floci.aws.services.elbv2.model.TrustStore;
import io.floci.aws.services.elbv2.model.TrustStoreRevocation;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/**
 * The trust stores of each account, by ARN. A change and the start of a listener that names a trust store run one at a
 * time, so no listener ends up with a trust store that was deleted meanwhile. {@link ElbV2Service} knows the listeners.
 */
@ApplicationScoped
public class ElbV2TrustStores {

    public static final String CRL = "CRL";
    private static final int MAX_NAME_LENGTH = 32;
    private static final Pattern NAME = Pattern.compile("([a-zA-Z0-9]+-)*[a-zA-Z0-9]+");

    private record Compiled(String version, ElbV2ClientTrust trust) {}

    private final AccountAwareStorageBackend<TrustStore> stores;
    private final RegionResolver regionResolver;
    private final Map<String, Compiled> compiled = new ConcurrentHashMap<>();

    @Inject
    public ElbV2TrustStores(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory.create("elbv2", "elbv2-trust-stores.json", new TypeReference<Map<String, TrustStore>>() {}),
                regionResolver);
    }

    ElbV2TrustStores(AccountAwareStorageBackend<TrustStore> stores, RegionResolver regionResolver) {
        this.stores = stores;
        this.regionResolver = regionResolver;
    }

    /** Refuses a name no trust store may have, or one that another of the Region has. */
    public void requireNewName(String region, String name) {
        if (name == null || name.length() > MAX_NAME_LENGTH || !NAME.matcher(name).matches()) {
            throw new AwsException("ValidationError", "The name of a trust store must have 1 to 32 letters, digits and "
                    + "single hyphens, and must not begin or end with a hyphen.", 400);
        }
        if (inRegion(region).stream().anyMatch(store -> store.name().equals(name))) {
            throw new AwsException("DuplicateTrustStoreName", "A trust store with the specified name already exists.", 400);
        }
    }

    synchronized TrustStore create(String region, String name, String bundle) {
        requireNewName(region, name);
        int certificates = authoritiesOf(bundle);
        String arn = AwsArnUtils.Arn.of("elasticloadbalancing", region, regionResolver.getAccountId(),
                ElbResourceType.TRUST_STORE.prefix() + name + "/" + newId().substring(0, 16)).toString();
        TrustStore created = new TrustStore(arn, name, bundle, certificates, List.of(), 0, newId());
        stores.put(arn, created);
        return created;
    }

    public synchronized TrustStore replaceBundle(String region, String arn, String bundle) {
        TrustStore store = require(region, arn);
        int certificates = authoritiesOf(bundle);
        TrustStore changed = store.withBundle(bundle, certificates, newId());
        stores.put(arn, changed);
        return changed;
    }

    /** Adds a revocation list for each of {@code files}, all or none, and gives those it added. */
    public synchronized List<TrustStoreRevocation> addRevocations(String region, String arn, List<String> files) {
        TrustStore store = require(region, arn);
        List<TrustStoreRevocation> added = new ArrayList<>();
        long id = store.lastRevocationId();
        for (String file : files) {
            added.add(new TrustStoreRevocation(++id, CRL, entriesOf(file), file));
        }
        stores.put(arn, store.withRevocations(added, newId()));
        return added;
    }

    public synchronized void removeRevocations(String region, String arn, List<Long> ids) {
        TrustStore store = require(region, arn);
        ids.forEach(id -> revocation(store, id));
        stores.put(arn, store.withoutRevocations(ids, newId()));
    }

    /** Deletes the trust store, unless {@code requireUnused} refuses it. */
    synchronized void delete(String region, String arn, Runnable requireUnused) {
        require(region, arn);
        requireUnused.run();
        stores.delete(arn);
        compiled.remove(arn);
    }

    /** Runs {@code action}, which has a listener name the trust store, while it exists; null names none. */
    <T> T held(String region, String arn, Supplier<T> action) {
        if (arn == null) {
            return action.get();
        }
        synchronized (this) {
            require(region, arn);
            return action.get();
        }
    }

    /** The trust store {@code arn} of the account and Region: one of another is not found, shared or not. */
    public TrustStore require(String region, String arn) {
        return Optional.ofNullable(arn).flatMap(stores::get).filter(store -> region.equals(regionOf(store)))
                .orElseThrow(() -> new AwsException("TrustStoreNotFound",
                        "The specified trust store does not exist.", 400));
    }

    public static TrustStoreRevocation revocation(TrustStore store, long id) {
        return store.revocations().stream().filter(revocation -> revocation.revocationId() == id).findFirst()
                .orElseThrow(() -> new AwsException("RevocationIdNotFound",
                        "The specified revocation ID does not exist.", 400));
    }

    /** All trust stores of the Region, or the ones named by {@code arns} and {@code names}. */
    List<TrustStore> describe(String region, List<String> arns, List<String> names) {
        arns.forEach(arn -> require(region, arn));
        List<TrustStore> found = inRegion(region).stream()
                .filter(store -> arns.isEmpty() || arns.contains(store.trustStoreArn()))
                .filter(store -> names.isEmpty() || names.contains(store.name()))
                .sorted(Comparator.comparing(TrustStore::trustStoreArn)).toList();
        for (String name : names) {
            if (found.stream().noneMatch(store -> store.name().equals(name))) {
                throw new AwsException("TrustStoreNotFound", "The specified trust store does not exist.", 400);
            }
        }
        return found;
    }

    /** What the trust store of any account trusts now, for its listener's connections; empty when there is none. */
    Optional<ElbV2ClientTrust> trust(String arn) {
        if (arn == null || !AwsArnUtils.isArn(arn)) {
            return Optional.empty();
        }
        return AccountAwareStorageBackend.readInAccount(stores, AwsArnUtils.parse(arn).accountId(), arn)
                .map(store -> compiled.compute(arn, (key, held) ->
                        held != null && held.version().equals(store.version()) ? held : compile(store)).trust());
    }

    private static Compiled compile(TrustStore store) {
        try {
            return new Compiled(store.version(), ElbV2ClientTrust.of(store));
        } catch (UnusableFileException e) {
            throw new IllegalStateException("Trust store " + store.trustStoreArn() + ": " + e.getMessage(), e);
        }
    }

    private List<TrustStore> inRegion(String region) {
        return stores.scan(arn -> true).stream().filter(store -> region.equals(regionOf(store))).toList();
    }

    private static String regionOf(TrustStore store) {
        return AwsArnUtils.parse(store.trustStoreArn()).region();
    }

    private static int authoritiesOf(String bundle) {
        try {
            return ElbV2ClientTrust.readAuthorities(bundle).size();
        } catch (UnusableFileException e) {
            throw new AwsException("InvalidCaCertificatesBundle",
                    "The specified ca certificate bundle is in an invalid format, or corrupt. " + e.getMessage(), 400);
        }
    }

    private static long entriesOf(String file) {
        try {
            return ElbV2ClientTrust.readRevocationLists(file).stream().map(list -> list.getRevokedCertificates())
                    .mapToLong(entries -> entries == null ? 0 : entries.size()).sum();
        } catch (UnusableFileException e) {
            throw new AwsException("InvalidRevocationContent", "The provided revocation file is an invalid format, "
                    + "or uses an incorrect algorithm. " + e.getMessage(), 400);
        }
    }

    private static String newId() {
        return UUID.randomUUID().toString().replace("-", "");
    }
}
