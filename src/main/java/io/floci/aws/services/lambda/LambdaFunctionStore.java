package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.AccountAwareStorageBackend.AccountEntry;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaRuntimeManagementConfig;
import io.floci.core.lifecycle.Resettable;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;

/**
 * Wraps the storage backend for Lambda functions with region-aware key logic.
 */
@ApplicationScoped
public class LambdaFunctionStore implements Resettable, AccountPurgeable {

    private final StorageBackend<String, LambdaFunction> backend;
    private final ConcurrentHashMap<String, LambdaFunction> urlIdIndex = new ConcurrentHashMap<>();
    // Retain locks across deletion and reset so a queued operation cannot race a newly created lock.
    private final ConcurrentHashMap<String, Object> concurrencyOpLocks = new ConcurrentHashMap<>();
    // Narrower than concurrencyOpLocks: GetFunction reads ImageUri/ResolvedImageUri as a pair under
    // this lock, held only across the two setters that write them, not UpdateFunctionCode's whole
    // locked body (S3 extraction, warm-container drain), so a concurrent read is never held up by
    // the rest of an update.
    private final ConcurrentHashMap<String, Object> imageUriPairLocks = new ConcurrentHashMap<>();

    @Inject
    public LambdaFunctionStore(StorageFactory storageFactory) {
        AccountAwareStorageBackend<LambdaFunction> functions = storageFactory.create("lambda", "lambda-functions.json",
                new TypeReference<>() {
                });
        moveRuntimeManagement(storageFactory.create("lambda", "lambda-runtime-management.json",
                new TypeReference<>() {
                }), functions);
        this.backend = functions;
        loadIndex();
    }

    LambdaFunctionStore(StorageBackend<String, LambdaFunction> backend) {
        this.backend = backend;
        loadIndex();
    }

    /**
     * Writes the runtime update modes an earlier Floci version kept in a file of their own, under the generation of
     * their function, into the records of the function's versions, and empties that file.
     */
    static void moveRuntimeManagement(AccountAwareStorageBackend<LambdaRuntimeManagementConfig> earlier,
                                      AccountAwareStorageBackend<LambdaFunction> functions) {
        List<AccountEntry<LambdaRuntimeManagementConfig>> settings = earlier.scanAllAccountEntries(key -> true);
        if (settings.isEmpty()) {
            return;
        }
        LambdaFunctionStore store = new LambdaFunctionStore(functions);
        for (AccountEntry<LambdaFunction> latest : functions.scanAllAccountEntries(key -> key.endsWith("::$LATEST"))) {
            String account = latest.accountId();
            String name = latest.value().getFunctionName();
            String region = latest.key().split("::")[1];
            String prefix = "runtime::" + region + "::" + latest.value().getRuntimeManagementGeneration() + "::";
            Map<String, LambdaFunction> moved = new HashMap<>();
            settings.stream()
                    .filter(entry -> account.equals(entry.accountId()) && entry.key().startsWith(prefix))
                    .forEach(entry -> {
                        String version = entry.key().substring(prefix.length());
                        store.getForAccount(account, region, name, version).ifPresent(function -> {
                            function.setUpdateRuntimeOn(entry.value().updateRuntimeOn());
                            function.setRuntimeVersionArn(entry.value().runtimeVersionArn());
                            moved.put(regionKey(region, name, version), function);
                        });
                    });
            if (!moved.isEmpty()) {
                functions.putAllDurablyForAccount(account, moved);
            }
        }
        earlier.deleteAllAccountsMatching(setting -> true);
    }

    Object lockForConcurrencyOp(String functionArn) {
        return concurrencyOpLocks.computeIfAbsent(functionArn, key -> new Object());
    }

    private Object lockForSave(String accountId, String region, LambdaFunction function) {
        String arn = function.getFunctionArn();
        String key = arn == null || arn.isBlank()
                ? "legacy::" + Objects.toString(accountId, "") + "::"
                        + regionKey(region, function.getFunctionName(), function.getVersion())
                : arn;
        return lockForConcurrencyOp(key);
    }

    Object lockForImageUriPair(String functionArn) {
        return imageUriPairLocks.computeIfAbsent(functionArn, key -> new Object());
    }

    /** A function's ImageUri and the reference by digest that was recorded with it, each null for none. */
    public record DeployedImage(String imageUri, String resolvedImageUri) {}

    /** Both values of one deployment, also while UpdateFunctionCode writes those of the next. */
    public DeployedImage deployedImage(LambdaFunction function) {
        synchronized (lockForImageUriPair(Objects.toString(function.getFunctionArn(), ""))) {
            return new DeployedImage(function.getImageUri(), function.getResolvedImageUri());
        }
    }

    private void loadIndex() {
        List<LambdaFunction> all = backend instanceof AccountAwareStorageBackend<LambdaFunction> aware
                ? aware.scanAllAccounts()
                : backend.scan(key -> true);
        all.forEach(this::indexFunction);
    }

    public void clear() {
        urlIdIndex.clear();
    }

    /** Forgets the function URLs of the account. */
    @Override
    public void purgeAccount(String accountId) {
        urlIdIndex.values().removeIf(fn -> accountId.equals(AwsArnUtils.accountOrDefault(fn.getFunctionArn(), null)));
    }

    private void indexFunction(LambdaFunction fn) {
        if (fn.getUrlConfig() != null && fn.getUrlConfig().getFunctionUrl() != null) {
            String urlId = extractUrlId(fn.getUrlConfig().getFunctionUrl());
            if (urlId != null) {
                urlIdIndex.put(urlId, fn);
            }
        }
    }

    /**
     * Drops every URL id that still points at {@code fn}. A backend that hands out the stored instance
     * itself gives callers the object they then change and save, so by the time of the save the stored
     * copy no longer says which URL it used to have.
     */
    private void deindexInstance(LambdaFunction fn) {
        urlIdIndex.values().removeIf(indexed -> indexed == fn);
    }

    private void deindexFunction(LambdaFunction fn) {
        if (fn.getUrlConfig() != null && fn.getUrlConfig().getFunctionUrl() != null) {
            String urlId = extractUrlId(fn.getUrlConfig().getFunctionUrl());
            if (urlId != null) {
                urlIdIndex.remove(urlId);
            }
        }
    }

    private String extractUrlId(String url) {
        // http://urlId.lambda-url.region.baseHost/
        int start = url.indexOf("://");
        if (start < 0) return null;
        int end = url.indexOf(".", start + 3);
        if (end < 0) return null;
        return url.substring(start + 3, end);
    }

    public void save(String region, LambdaFunction fn) {
        String accountId = backend instanceof AccountAwareStorageBackend<LambdaFunction> aware
                ? aware.accountId() : fn.getAccountId();
        synchronized (lockForSave(accountId, region, fn)) {
            requireCurrentGeneration(get(region, fn.getFunctionName(), fn.getVersion()), fn);
            // Remove old index entry if URL changed or was removed
            get(region, fn.getFunctionName(), fn.getVersion()).ifPresent(this::deindexFunction);
            deindexInstance(fn);

            backend.put(regionKey(region, fn.getFunctionName(), fn.getVersion()), fn);
            indexFunction(fn);
        }
    }

    /** The final create commit shares the retained lock with updates and deletion. */
    public void create(String region, LambdaFunction fn) {
        synchronized (lockForConcurrencyOp(fn.getFunctionArn())) {
            if (get(region, fn.getFunctionName()).isPresent()) {
                throw new AwsException("ResourceConflictException",
                        "Function already exist: " + fn.getFunctionName(), 409);
            }
            fn.setRuntimeManagementGeneration(UUID.randomUUID().toString());
            backend.putAllAtomically(Map.of(regionKey(region, fn.getFunctionName(), fn.getVersion()), fn));
            indexFunction(fn);
        }
    }

    private static void requireCurrentGeneration(Optional<LambdaFunction> stored, LambdaFunction candidate) {
        String generation = candidate.getRuntimeManagementGeneration();
        String current = stored.map(LambdaFunction::getRuntimeManagementGeneration).orElse(null);
        if (!Objects.equals(generation, current)) {
            throw new AwsException("ResourceConflictException", "Function generation has changed", 409);
        }
    }

    /**
     * Saves into {@code accountId}'s partition rather than the ambient caller's. Async
     * paths (CDI observers, pollers) run with no {@code RequestContext} and would
     * otherwise write every account's function into the default account's partition.
     */
    public void saveForAccount(String accountId, String region, LambdaFunction fn) {
        synchronized (lockForSave(accountId, region, fn)) {
            requireCurrentGeneration(getReadOnlyForAccount(accountId, region,
                    fn.getFunctionName(), fn.getVersion()), fn);
            Optional<LambdaFunction> previous = getForAccount(accountId, region, fn.getFunctionName(), fn.getVersion());
            if (backend instanceof AccountAwareStorageBackend<LambdaFunction> aware) {
                aware.putForAccount(accountId, regionKey(region, fn.getFunctionName(), fn.getVersion()), fn);
            } else {
                backend.put(regionKey(region, fn.getFunctionName(), fn.getVersion()), fn);
            }
            previous.ifPresent(this::deindexFunction);
            deindexInstance(fn);
            indexFunction(fn);
        }
    }

    public Optional<LambdaFunction> get(String region, String functionName) {
        return get(region, functionName, "$LATEST");
    }

    public Optional<LambdaFunction> get(String region, String functionName, String version) {
        return backend.get(regionKey(region, functionName, version));
    }

    public Optional<LambdaFunction> getForAccount(String accountId, String region, String functionName) {
        return getForAccount(accountId, region, functionName, "$LATEST");
    }

    public Optional<LambdaFunction> getForAccount(
            String accountId, String region, String functionName, String version) {
        if (backend instanceof AccountAwareStorageBackend<LambdaFunction> aware) {
            return aware.getForAccountMigratingLegacy(
                    accountId,
                    regionKey(region, functionName, version),
                    function -> belongsToAccount(function, accountId));
        }
        return backend.get(regionKey(region, functionName, version));
    }

    /** As {@link #getForAccount}, reading a pre-multi-account record in place instead of moving it. */
    public Optional<LambdaFunction> readForAccount(
            String accountId, String region, String functionName, String version) {
        return AccountAwareStorageBackend.readInAccount(backend, accountId, regionKey(region, functionName, version));
    }

    /** Scoped reads and default-account legacy visibility, without migration or initialization. */
    public Optional<LambdaFunction> getReadOnlyForAccount(
            String accountId, String region, String functionName, String version) {
        String key = regionKey(region, functionName, version);
        Optional<LambdaFunction> result;
        if (backend instanceof AccountAwareStorageBackend<LambdaFunction> aware) {
            result = aware.getForAccount(accountId, key)
                    .or(() -> aware.getLegacyForAccount(accountId, key));
        } else {
            result = backend.get(key);
        }
        return result.filter(fn -> belongsToAccount(fn, accountId))
                .filter(fn -> functionName.equals(fn.getFunctionName()) && version.equals(fn.getVersion()))
                .filter(fn -> {
                    String expected = AwsArnUtils.Arn.of("lambda", region, accountId,
                            LambdaResourceType.FUNCTION.prefix() + functionName).toString();
                    return ("$LATEST".equals(version) ? expected : expected + ":" + version)
                            .equals(fn.getFunctionArn());
                });
    }

    private static boolean belongsToAccount(LambdaFunction function, String accountId) {
        if (function.getAccountId() != null && !function.getAccountId().isBlank()) {
            return accountId.equals(function.getAccountId());
        }
        return accountId.equals(AwsArnUtils.accountOrDefault(function.getFunctionArn(), ""));
    }

    public Optional<LambdaFunction> getByUrlId(String urlId) {
        return Optional.ofNullable(urlIdIndex.get(urlId));
    }

    public List<LambdaFunction> list(String region) {
        String prefix = "lambda::" + region + "::";
        return backend.scan(key -> key.startsWith(prefix) && key.endsWith("::$LATEST"));
    }

    /**
     * Lists an account's functions and their published versions without relying on request context, including one
     * stored before accounts were kept apart, which stays unprefixed until it is next read.
     */
    public List<LambdaFunction> listWithVersionsForAccount(String accountId, String region) {
        String prefix = "lambda::" + region + "::";
        if (backend instanceof AccountAwareStorageBackend<LambdaFunction> aware) {
            List<LambdaFunction> functions = new ArrayList<>(
                    aware.scanForAccount(accountId, key -> key.startsWith(prefix)));
            aware.scanRaw(rawKey -> rawKey.startsWith(prefix)).stream()
                    .filter(function -> belongsToAccount(function, accountId))
                    .forEach(functions::add);
            return functions;
        }
        return backend.scan(key -> key.startsWith(prefix)).stream()
                .filter(function -> belongsToAccount(function, accountId))
                .toList();
    }

    /** Lists the caller's {@code $LATEST} functions without relying on request context. */
    public List<LambdaFunction> listForAccount(String accountId, String region) {
        String prefix = "lambda::" + region + "::";
        if (backend instanceof AccountAwareStorageBackend<LambdaFunction> aware) {
            return aware.scanForAccount(accountId,
                    key -> key.startsWith(prefix) && key.endsWith("::$LATEST"));
        }
        return list(region).stream()
                .filter(function -> belongsToAccount(function, accountId))
                .toList();
    }

    public List<LambdaFunction> listVersions(String region, String functionName) {
        String prefix = "lambda::" + region + "::" + functionName + "::";
        List<LambdaFunction> versions = new ArrayList<>(backend.scan(key -> key.startsWith(prefix)));
        versions.sort(Comparator.comparingLong(LambdaFunctionStore::versionRank));
        return versions;
    }

    private static long versionRank(LambdaFunction fn) {
        String version = fn.getVersion();
        if (version == null || version.isEmpty() || !version.chars().allMatch(Character::isDigit)) {
            return -1L;
        }
        return Long.parseLong(version);
    }

    /**
     * Every function's {@code $LATEST}, across every Region and every account's partition. For
     * async callers that have no {@code RequestContext} and so would otherwise see only the
     * default account's functions in one Region.
     */
    public List<LambdaFunction> listAllAccounts() {
        Predicate<String> filter = key -> key.startsWith("lambda::") && key.endsWith("::$LATEST");
        return AccountAwareStorageBackend.valuesInEveryAccount(backend, filter);
    }

    public List<LambdaFunction> listAll() {
        return backend instanceof AccountAwareStorageBackend<LambdaFunction> aware
                ? aware.scanAllAccounts()
                : backend.scan(key -> true);
    }

    public void delete(String region, String functionName) {
        // Delete all versions
        listVersions(region, functionName).forEach(fn -> {
            deindexFunction(fn);
            backend.delete(regionKey(region, functionName, fn.getVersion()));
        });
    }

    /** Deletes one published version, leaving {@code $LATEST} and the other versions in place. */
    public void deleteVersion(String region, String functionName, String version) {
        get(region, functionName, version).ifPresent(fn -> {
            deindexFunction(fn);
            backend.delete(regionKey(region, functionName, version));
        });
    }

    private static String regionKey(String region, String functionName, String version) {
        return "lambda::" + region + "::" + functionName + "::" + (version != null ? version : "$LATEST");
    }
}
