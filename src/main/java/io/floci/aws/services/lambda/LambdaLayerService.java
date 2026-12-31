package io.floci.aws.services.lambda;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountPurgeable;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.FileTrees;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.core.storage.MemoryRunDirectory;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.LambdaLayerVersion;
import io.floci.aws.services.lambda.zip.CodeStore;
import io.floci.aws.services.lambda.zip.DeploymentPackage;
import io.floci.aws.services.lambda.zip.ZipExtractor;
import io.floci.aws.services.s3.S3Service;
import io.floci.core.storage.StorageSettings;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Path;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Business logic for Lambda Layer management.
 */
@ApplicationScoped
public class LambdaLayerService implements AccountPurgeable {

    private static final Logger LOG = Logger.getLogger(LambdaLayerService.class);

    private static final Pattern LAYER_VERSION_ARN = Pattern.compile(LambdaArnUtils.LAYER_VERSION_ARN_PATTERN);
    private static final int MAX_LAYER_VERSION_ARN_LENGTH = 140;
    private static final int MAX_ITEMS_LIMIT = 50;

    /** Signs pagination markers for both layer listing operations. */
    private final SignedMarkers markers = new SignedMarkers();

    private static final List<String> COMPATIBLE_ARCHITECTURES = List.of("x86_64", "arm64");

    /**
     * Runtime identifiers accepted for CompatibleRuntime, taken from the live service's own
     * ValidationException rather than the API reference: it accepts values the reference omits
     * (java8.al2023, java17.al2023, python3.15, nodejs26.x, the greengrass runtime ARNs) and
     * rejects everything else, case-sensitively. Rendered into the error message as-is, so the
     * order is fixed here; the live service's own ordering varies between responses.
     */
    private static final List<String> COMPATIBLE_RUNTIMES = List.of(
            "nodejs", "nodejs4.3", "nodejs4.3-edge", "nodejs6.10", "nodejs8.9", "nodejs8.10",
            "nodejs8.x", "nodejs10.x", "nodejs12.x", "nodejs14.x", "nodejs16.x", "nodejs18.x",
            "nodejs20.x", "nodejs22.x", "nodejs24.x", "nodejs26.x",
            "java8", "java8.al2", "java8.al2023", "java11", "java11.al2023", "java17",
            "java17.al2023", "java21", "java25",
            "python2.7", "python2.7-greengrass", "python3.4", "python3.6", "python3.7",
            "python3.8", "python3.9", "python3.10", "python3.11", "python3.12", "python3.13",
            "python3.14", "python3.15",
            "dotnetcore1.0", "dotnetcore2.0", "dotnetcore2.1", "dotnetcore3.1", "dotnet6",
            "dotnet8", "dotnet10",
            "ruby2.5", "ruby2.6", "ruby2.7", "ruby3.2", "ruby3.3", "ruby3.4", "ruby4.0",
            "go1.x", "go1.9", "provided", "provided.al2", "provided.al2023",
            "byol", "custom", "nasa",
            "arn:aws:greengrass:::runtime/function/executable", // partition-literal: the Runtime enum lists these three ids verbatim
            "arn:aws-cn:greengrass:::runtime/function/executable", // partition-literal: the Runtime enum lists these three ids verbatim
            "arn:aws-us-gov:greengrass:::runtime/function/executable"); // partition-literal: the Runtime enum lists these three ids verbatim

    private final LambdaLayerStore layerStore;
    private final LambdaFunctionStore functionStore;
    /** The lock of each layer version, keyed by its ARN ({@link #versionLock}), and of each layer that is published. */
    private final Map<String, Object> versionLocks = new ConcurrentHashMap<>();
    private final ZipExtractor zipExtractor;
    private final EmulatorConfig config;
    private final RegionResolver regionResolver;
    private final S3Service s3Service;
    private final LambdaPackageAccess packageAccess;
    /** Decides which layers of other accounts are shared with a caller; null shares none. */
    private final LambdaSharedLayers sharedLayers;
    /** Whether the layers' records are in memory. */
    private final boolean inMemory;

    public LambdaLayerService(LambdaLayerStore layerStore,
                              ZipExtractor zipExtractor,
                              EmulatorConfig config,
                              RegionResolver regionResolver,
                              S3Service s3Service,
                              LambdaPackageAccess packageAccess) {
        this(layerStore, null, zipExtractor, config, regionResolver, s3Service, packageAccess);
    }

    LambdaLayerService(LambdaLayerStore layerStore,
                       LambdaFunctionStore functionStore,
                       ZipExtractor zipExtractor,
                       EmulatorConfig config,
                       RegionResolver regionResolver,
                       S3Service s3Service,
                       LambdaPackageAccess packageAccess) {
        this(layerStore, functionStore, zipExtractor, config, regionResolver, s3Service, packageAccess, null, false);
    }

    @Inject
    public LambdaLayerService(LambdaLayerStore layerStore,
                              LambdaFunctionStore functionStore,
                              ZipExtractor zipExtractor,
                              EmulatorConfig config,
                              RegionResolver regionResolver,
                              S3Service s3Service,
                              LambdaPackageAccess packageAccess,
                              LambdaSharedLayers sharedLayers,
                              ServiceConfigAccess serviceConfigAccess) {
        this(layerStore, functionStore, zipExtractor, config, regionResolver, s3Service, packageAccess, sharedLayers,
                StorageSettings.MEMORY.equals(serviceConfigAccess.storageMode("lambda")));
    }

    LambdaLayerService(LambdaLayerStore layerStore,
                       LambdaFunctionStore functionStore,
                       ZipExtractor zipExtractor,
                       EmulatorConfig config,
                       RegionResolver regionResolver,
                       S3Service s3Service,
                       LambdaPackageAccess packageAccess,
                       LambdaSharedLayers sharedLayers,
                       boolean inMemory) {
        this.layerStore = layerStore;
        this.functionStore = functionStore;
        this.zipExtractor = zipExtractor;
        this.config = config;
        this.regionResolver = regionResolver;
        this.s3Service = s3Service;
        this.packageAccess = packageAccess;
        this.sharedLayers = sharedLayers;
        this.inMemory = inMemory;
    }

    /** The caller's stored layer version a layer version ARN selects; empty for another ARN or no such version. */
    public Optional<String> storedLayerVersionArn(String arn) {
        if (!LAYER_VERSION_ARN.matcher(arn).matches()) {
            return Optional.empty();
        }
        LambdaLayerVersion layer = resolveLayerByArn(arn);
        return layer == null ? Optional.empty() : Optional.of(layer.getLayerVersionArn());
    }

    /**
     * Publishes a new layer version. Each call with the same layer name creates a new version. {@code caller}, null
     * only with IAM enforcement off, is who Lambda reads an archive in S3 as ({@link LambdaPackageAccess}).
     */
    @SuppressWarnings("unchecked")
    public LambdaLayerVersion publishLayerVersion(String region, String layerName, Map<String, Object> request,
                                                  Caller caller) {
        if (layerName == null || layerName.isBlank()) {
            throw new AwsException("InvalidParameterValueException", "LayerName is required", 400);
        }

        Map<String, Object> content = (Map<String, Object>) request.get("Content");
        if (content == null) {
            throw new AwsException("InvalidParameterValueException", "Content is required", 400);
        }

        String description = (String) request.get("Description");
        String licenseInfo = (String) request.get("LicenseInfo");
        LambdaService.validateMaxLength(licenseInfo, "licenseInfo", 512);

        LambdaService.validateEnumList(request.get("CompatibleRuntimes"), "compatibleRuntimes",
                LambdaService.RUNTIME_VALUES, 15);
        LambdaService.validateEnumList(request.get("CompatibleArchitectures"), "compatibleArchitectures",
                LambdaService.ARCHITECTURE_VALUES, 2);
        List<String> compatibleRuntimes = request.get("CompatibleRuntimes") instanceof List
                ? (List<String>) request.get("CompatibleRuntimes") : null;
        List<String> compatibleArchitectures = request.get("CompatibleArchitectures") instanceof List
                ? (List<String>) request.get("CompatibleArchitectures") : null;

        // Resolve the zip content
        try (DeploymentPackage zip = resolveLayerContent(content, layersRoot(), region, caller)) {
            if (content.get("ZipFile") != null
                    && zip.size() > ZipExtractor.DIRECT_UPLOAD_MAX_COMPRESSED_BYTES) {
                throw new AwsException("RequestEntityTooLargeException",
                        "Request must be smaller than 52428800 bytes.", 413);
            }

            String accountId = regionResolver.getAccountId();

            // Build the layer version
            String layerArn = AwsArnUtils.Arn.of("lambda", region, accountId, LambdaResourceType.LAYER.prefix() + layerName).toString();

            LambdaLayerVersion layerVersion = new LambdaLayerVersion();
            layerVersion.setLayerName(layerName);
            layerVersion.setLayerArn(layerArn);
            layerVersion.setDescription(description);
            layerVersion.setLicenseInfo(licenseInfo);
            layerVersion.setCompatibleRuntimes(compatibleRuntimes != null ? new ArrayList<>(compatibleRuntimes) : null);
            layerVersion.setCompatibleArchitectures(compatibleArchitectures != null ? new ArrayList<>(compatibleArchitectures) : null);
            layerVersion.setCreatedDate(DateTimeFormatter.ISO_INSTANT.format(Instant.now().atOffset(ZoneOffset.UTC)));
            layerVersion.setCodeSizeBytes(zip.size());
            layerVersion.setCodeSha256(zip.sha256());
            // Another publish of the layer waits for this one's number, which a failed one leaves to the next.
            synchronized (versionLock(layerArn)) {
                publishAs(layerStore.nextVersion(region, layerName), layerVersion, zip, accountId, region);
            }
            LOG.infov("Published layer version: {0} v{1} in region {2}", layerName, layerVersion.getVersion(), region);
            return layerVersion;
        }
    }

    private void publishAs(long version, LambdaLayerVersion layerVersion, DeploymentPackage zip, String accountId,
                           String region) {
        String layerName = layerVersion.getLayerName();
        // Extract the layer zip to disk
        Path layerPath = getLayerCodePath(accountId, region, layerName, version);
        try {
            zip.extractTo(zipExtractor, layerPath, configuredZipMaxEntries(), null);
        } catch (IOException e) {
            throw new AwsException("InvalidParameterValueException",
                    "Failed to extract layer archive: " + e.getMessage(), 400);
        }
        layerVersion.setVersion(version);
        layerVersion.setLayerVersionArn(layerVersion.getLayerArn() + ":" + version);
        layerVersion.setCodeLocalPath(layerPath.toAbsolutePath().normalize().toString());

        // Store the archive before persisting the version so a load-bearing store failure
        // (kubernetes executor) fails the publish instead of leaving a version pods cannot use.
        boolean stored = storeLayerArchive(region, accountId, layerName, version, zip);
        if (!stored && LambdaService.requiresStoredTasksObject(config)) {
            throw new AwsException("ServiceException",
                    "Could not store the layer archive for '" + layerName + "' v" + version
                            + " in Floci's S3, which the kubernetes Lambda executor needs. The "
                            + "layer version was not published.", 500);
        }
        layerVersion.setArchiveStored(stored);
        layerStore.save(region, layerVersion);
    }

    private int configuredZipMaxEntries() {
        int configured = config.services().lambda().zipMaxEntries();
        if (configured < 1) {
            LOG.warnv("Ignoring invalid Lambda ZIP entry limit {0}; using {1}",
                    configured, ZipExtractor.DEFAULT_MAX_ENTRIES);
            return ZipExtractor.DEFAULT_MAX_ENTRIES;
        }
        return configured;
    }

    /**
     * Keeps the exact layer archive in Floci's S3 so GetLayerVersion can serve a real
     * Content.Location and the kubernetes executor's init container can download it.
     * Best-effort unless the active Lambda executor requires stored tasks-bucket objects.
     */
    private boolean storeLayerArchive(String region, String accountId, String layerName,
                                      long version, DeploymentPackage zip) {
        return LambdaService.putTasksObjectQuietly(s3Service, region,
                LambdaService.layerObjectKey(accountId, layerName, version), zip,
                "layer archive for " + layerName + " v" + version);
    }

    /**
     * Returns information about a specific layer version: the caller's own, or, named by its ARN, one of another
     * account its policy shares with the caller ({@link LambdaSharedLayers}).
     */
    public LambdaLayerVersion getLayerVersion(String region, String layerName, long versionNumber) {
        if (AwsArnUtils.looksLikeArn(layerName)) {
            return getLayerVersionByArn(layerName + ":" + versionNumber);
        }
        return layerStore.get(region, layerName, versionNumber)
                .orElseThrow(() -> new AwsException("ResourceNotFoundException",
                        "Layer version " + versionNumber + " for layer " + layerName + " not found.", 404));
    }

    /**
     * The caller's own layer version, found as {@link #getLayerVersion} finds it but never one shared by another
     * account: what changes or reads a layer version's policy, which only the account that owns it may do.
     */
    public LambdaLayerVersion getOwnLayerVersion(String region, String layerName, long versionNumber) {
        if (AwsArnUtils.looksLikeArn(layerName)) {
            LambdaLayerVersion own = findOwnLayerVersionByArn(layerName + ":" + versionNumber);
            if (own == null) {
                throw new AwsException("ResourceNotFoundException", "The resource you requested does not exist.", 404);
            }
            return own;
        }
        return getLayerVersion(region, layerName, versionNumber);
    }

    /**
     * Lists the versions of a layer, honouring the documented CompatibleRuntime,
     * CompatibleArchitecture, MaxItems and Marker parameters. An unknown layer name is an
     * empty page, not a 404 — the live service answers 200 for a layer that never existed.
     */
    public PaginatedResult<LambdaLayerVersion> listLayerVersions(String region, String layerName,
                                                                 String compatibleRuntime,
                                                                 String compatibleArchitecture,
                                                                 String maxItems, String marker) {
        Integer limit = validateListParameters(maxItems, compatibleRuntime, compatibleArchitecture);
        List<LambdaLayerVersion> versions = layerStore.listVersions(region, layerName).stream()
                .filter(lv -> matchesFilters(lv, compatibleRuntime, compatibleArchitecture))
                .toList();
        // Zero-padded so the cursor's string ordering matches the numeric version ordering.
        return LambdaPagination.paginate(versions, lv -> String.format("%019d", lv.getVersion()),
                limit, MAX_ITEMS_LIMIT, marker, markers, "");
    }

    /**
     * Lists the layers in a region, honouring the same four parameters. Under a filter,
     * LatestMatchingVersion is the newest version that matches rather than the newest overall,
     * and a layer with no matching version drops out of the list entirely.
     */
    public PaginatedResult<LambdaLayerVersion> listLayers(String region, String compatibleRuntime,
                                                          String compatibleArchitecture,
                                                          String maxItems, String marker) {
        Integer limit = validateListParameters(maxItems, compatibleRuntime, compatibleArchitecture);
        List<LambdaLayerVersion> latestMatching = layerStore.listAllVersions(region).stream()
                .filter(lv -> matchesFilters(lv, compatibleRuntime, compatibleArchitecture))
                .collect(Collectors.groupingBy(LambdaLayerVersion::getLayerName))
                .values().stream()
                .map(versions -> versions.stream()
                        .max(Comparator.comparingLong(LambdaLayerVersion::getVersion))
                        .orElseThrow())
                .sorted(Comparator.comparing(LambdaLayerVersion::getLayerName))
                .toList();
        return LambdaPagination.paginate(latestMatching, LambdaLayerVersion::getLayerName,
                limit, MAX_ITEMS_LIMIT, marker, markers, "");
    }

    /**
     * A layer version matches a filter only by listing the value explicitly: one published
     * without CompatibleArchitectures is absent from both x86_64 and arm64 results rather than
     * defaulting to x86_64 the way a function's Architectures does.
     */
    private static boolean matchesFilters(LambdaLayerVersion lv, String compatibleRuntime,
                                          String compatibleArchitecture) {
        if (compatibleRuntime != null) {
            List<String> runtimes = lv.getCompatibleRuntimes();
            if (runtimes == null || !runtimes.contains(compatibleRuntime)) {
                return false;
            }
        }
        if (compatibleArchitecture != null) {
            List<String> architectures = lv.getCompatibleArchitectures();
            if (architectures == null || !architectures.contains(compatibleArchitecture)) {
                return false;
            }
        }
        return true;
    }

    /**
     * Validates the three parseable list parameters and returns the effective MaxItems.
     *
     * <p>Mirrors the live service's ordering, measured rather than documented: a MaxItems that
     * is not an integer is a SerializationException that short-circuits everything else, while
     * range and enum failures accumulate into one ValidationException in a fixed member order
     * (maxItems, compatibleRuntime, compatibleArchitecture) regardless of query-string order.
     * An empty MaxItems is treated as omitted; a blank one is not.
     */
    private static Integer validateListParameters(String maxItems, String compatibleRuntime,
                                                  String compatibleArchitecture) {
        List<String> errors = new ArrayList<>();
        Integer parsed = LambdaPagination.parseMaxItems(maxItems, MAX_ITEMS_LIMIT, errors);
        if (compatibleRuntime != null && !COMPATIBLE_RUNTIMES.contains(compatibleRuntime)) {
            errors.add(constraintFailure(compatibleRuntime, "compatibleRuntime",
                    "Member must satisfy enum value set: " + COMPATIBLE_RUNTIMES));
        }
        if (compatibleArchitecture != null
                && !COMPATIBLE_ARCHITECTURES.contains(compatibleArchitecture)) {
            errors.add(constraintFailure(compatibleArchitecture, "compatibleArchitecture",
                    "Member must satisfy enum value set: " + COMPATIBLE_ARCHITECTURES));
        }
        if (!errors.isEmpty()) {
            throw SmithyValidationErrors.validationException(errors);
        }
        return parsed;
    }

    private static String constraintFailure(String value, String member, String requirement) {
        return "Value '" + value + "' at '" + member + "' failed to satisfy constraint: "
                + requirement;
    }

    /**
     * The lock a layer version's deletion and the changes and reads of its resource-based policy
     * ({@link LambdaLayerPolicyService}) share: a permission added while the version is deleted cannot save it back,
     * and a policy is read with the revision it was written with.
     */
    public Object versionLock(String layerVersionArn) {
        return versionLocks.computeIfAbsent(layerVersionArn, key -> new Object());
    }

    /**
     * Deletes a specific layer version, holding its lock ({@link #versionLock}) while it goes. Functions and published
     * versions that have it keep its content: "any Event Function that already references the deleted layer version
     * continues to run with that layer content" (Lambda Developer Guide, "Deleting a layer version").
     */
    public void deleteLayerVersion(String region, String layerName, long versionNumber) {
        LambdaLayerVersion lv = AwsArnUtils.looksLikeArn(layerName)
                ? findOwnLayerVersionByArn(layerName + ":" + versionNumber)
                : layerStore.get(region, layerName, versionNumber).orElse(null);
        if (lv == null) {
            // AWS returns 204 even if the layer version doesn't exist
            return;
        }
        String layerRegion = AwsArnUtils.parse(lv.getLayerVersionArn()).region();
        synchronized (versionLock(lv.getLayerVersionArn())) {
            if (isInUse(lv, null)) {
                keepForHolders(lv);
                lv.setDeleted(true);
                layerStore.save(layerRegion, lv);
            } else {
                remove(layerRegion, lv);
            }
        }
        LOG.infov("Deleted layer version: {0} v{1} in region {2}", lv.getLayerName(), versionNumber, layerRegion);
    }

    /**
     * Records the accounts whose functions have {@code lv} and that its policy shares it with now, so that they keep
     * it once the owner takes the permission back or deletes the version: "Event Functions that already use the layer
     * version can continue to use it" (Lambda Developer Guide, "Providing access to layers"). Called, holding the
     * lock of the version ({@link #versionLock}), before the policy statement goes or the version is marked deleted,
     * and saved by the caller. A function that only has the ARN, as one created with an unresolved external layer
     * ARN does, is not recorded: the layer was never shared with it.
     */
    void keepForHolders(LambdaLayerVersion lv) {
        if (sharedLayers == null || functionStore == null) {
            return;
        }
        String owner = AwsArnUtils.accountOrDefault(lv.getLayerVersionArn(), "");
        List<String> kept = new ArrayList<>(lv.getKeptForAccounts() == null ? List.of() : lv.getKeptForAccounts());
        for (LambdaFunction fn : functionStore.listAll()) {
            String account = LambdaService.ownerAccount(fn);
            if (!holds(fn, lv.getLayerVersionArn()) || account.equals(owner) || kept.contains(account)) {
                continue;
            }
            String functionRegion = AwsArnUtils.regionOrDefault(fn.getFunctionArn(), regionResolver.getRegion());
            if (sharedLayers.sharedWithAccount(lv.getLayerVersionArn(), account, functionRegion).isPresent()) {
                kept.add(account);
            }
        }
        if (!kept.isEmpty()) {
            lv.setKeptForAccounts(kept);
        }
    }

    /**
     * Removes those of {@code layerVersionArns} that are deleted and that no function has any more, in the account
     * that owns each. Called once a function or version of {@code accountId} that had them is gone, or has other
     * layers. A version that is not deleted, which {@code accountId} had the owner's permission to keep, stops being
     * kept for the account with its last function there.
     */
    void release(List<String> layerVersionArns, String accountId, String functionRegion) {
        for (String arn : layerVersionArns) {
            // Also for one that is not deleted: its deletion may be under way and have seen the function still.
            synchronized (versionLock(arn)) {
                LambdaLayerVersion lv = storedVersion(arn, functionRegion);
                if (lv == null) {
                    continue;
                }
                if (lv.isDeleted() && !isInUse(lv, null)) {
                    remove(AwsArnUtils.parse(arn).region(), lv);
                } else if (!isInUseBy(lv, accountId)) {
                    stopKeeping(lv, accountId);
                }
            }
        }
    }

    /**
     * Whether a function of an account other than {@code ignoredAccount} has the version, in any of its versions of
     * the function. Functions of every account count: a layer version is kept for the functions that have it wherever
     * they are, and one of another account has it through the permission its owner gave.
     */
    private boolean isInUse(LambdaLayerVersion lv, String ignoredAccount) {
        return functionStore != null && functionStore.listAll().stream()
                .anyMatch(fn -> holds(fn, lv.getLayerVersionArn())
                        && !LambdaService.ownerAccount(fn).equals(ignoredAccount));
    }

    private static boolean holds(LambdaFunction fn, String layerVersionArn) {
        return fn.getLayers() != null && fn.getLayers().contains(layerVersionArn);
    }

    private boolean isInUseBy(LambdaLayerVersion lv, String accountId) {
        return functionStore == null || functionStore.listAll().stream()
                .anyMatch(fn -> holds(fn, lv.getLayerVersionArn()) && LambdaService.ownerAccount(fn).equals(accountId));
    }

    /** Drops {@code accountId} from the accounts {@code lv} is kept for, in the account that owns the version. */
    private void stopKeeping(LambdaLayerVersion lv, String accountId) {
        if (lv.getKeptForAccounts() == null || !lv.getKeptForAccounts().contains(accountId)) {
            return;
        }
        List<String> remaining = new ArrayList<>(lv.getKeptForAccounts());
        remaining.remove(accountId);
        lv.setKeptForAccounts(remaining);
        AwsArnUtils.Arn arn = AwsArnUtils.parse(lv.getLayerVersionArn());
        layerStore.saveForAccount(arn.accountId(), arn.region(), lv);
    }

    private void remove(String layerRegion, LambdaLayerVersion lv) {
        // Delete the extracted code from disk
        if (lv.getCodeLocalPath() != null) {
            Path codePath = Path.of(lv.getCodeLocalPath()).toAbsolutePath().normalize();
            // In memory mode a seeded record names what another run kept.
            if (!inMemory || codePath.startsWith(layersRoot().toAbsolutePath().normalize())) {
                deleteDirectory(codePath);
            }
        }

        layerStore.deleteForAccount(AwsArnUtils.parse(lv.getLayerVersionArn()).accountId(), layerRegion,
                lv.getLayerName(), lv.getVersion());
        deleteLayerArchive(layerRegion, lv);
    }

    private void deleteLayerArchive(String region, LambdaLayerVersion lv) {
        if (s3Service == null) {
            return;
        }
        String account = AwsArnUtils.accountOrDefault(lv.getLayerVersionArn(), "000000000000");
        try {
            // The archive is in the tasks bucket of the account that owns the version, whoever releases it.
            RequestScopes.callInAccount(account, region, () -> {
                s3Service.deleteObject(LambdaService.tasksBucketName(region),
                        LambdaService.layerObjectKey(account, lv.getLayerName(), lv.getVersion()));
                return null;
            });
        } catch (Exception e) {
            LOG.debugv("Could not delete stored layer archive for {0} v{1}: {2}",
                    lv.getLayerName(), lv.getVersion(), e.getMessage());
        }
    }

    /**
     * GetLayerVersionByArn. Arn is validated before lookup, so a malformed value is a 400
     * ValidationException and a well-formed but absent one a 404 — both as the live service
     * answers them.
     */
    public LambdaLayerVersion getLayerVersionByArn(String layerVersionArn) {
        LambdaLayerVersion lv = findLayerVersionByArn(layerVersionArn);
        if (lv == null) {
            throw new AwsException("ResourceNotFoundException",
                    "The resource you requested does not exist.", 404);
        }
        return lv;
    }

    private LambdaLayerVersion findLayerVersionByArn(String layerVersionArn) {
        LambdaLayerVersion own = findOwnLayerVersionByArn(layerVersionArn);
        if (own != null || sharedLayers == null) {
            return own;
        }
        return sharedLayers.sharedWithCaller(layerVersionArn).orElse(null);
    }

    private LambdaLayerVersion findOwnLayerVersionByArn(String layerVersionArn) {
        if (layerVersionArn == null || layerVersionArn.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                    SmithyValidationErrors.notNull("arn"));
        }
        if (layerVersionArn.length() > MAX_LAYER_VERSION_ARN_LENGTH
                || !LAYER_VERSION_ARN.matcher(layerVersionArn).matches()) {
            throw SmithyValidationErrors.validationException(
                    "Value '" + layerVersionArn + "' at 'arn' failed to satisfy"
                            + " constraint: Member must satisfy regular expression pattern: "
                            + LambdaArnUtils.LAYER_VERSION_ARN_PATTERN);
        }
        // The live service rejects a layer from another partition outright, and with a different
        // error than an unresolvable ARN, so this precedes the lookup.
        if (AwsArnUtils.isForeignPartition(AwsArnUtils.parse(layerVersionArn), regionResolver.getPartition())) {
            throw new AwsException("InvalidParameterValueException",
                    "Invalid layer version " + layerVersionArn, 400);
        }
        // A foreign account is a miss rather than a substitution: resolveLayerByArn scopes the
        // lookup to the caller's own account.
        return resolveLayerByArn(layerVersionArn);
    }

    /**
     * Resolves a layer version ARN to its local code path.
     * Used by the container launcher to copy layer content into /opt.
     */
    public LambdaLayerVersion resolveLayerByArn(String layerVersionArn) {
        // ARN format: arn:aws:lambda:{region}:{account}:layer:{name}:{version}
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(layerVersionArn);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String[] resourceParts = arn.resource().split(":");
        if (resourceParts.length < 3 || !LambdaResourceType.LAYER.stem().equals(resourceParts[0])) {
            return null;
        }
        if (isForeignLayerArn(arn)) {
            return null;
        }
        String region = arn.region();
        String layerName = resourceParts[1];
        long version;
        try {
            version = Long.parseLong(resourceParts[2]);
        } catch (NumberFormatException e) {
            return null;
        }
        return layerStore.get(region, layerName, version).orElse(null);
    }

    /**
     * Resolves initialization input against the stored function's scope. Provisioned workers
     * run outside a request; the ambient account must not select another account's layer. A layer of another
     * account resolves when its policy shares it with the root of {@code accountId}
     * ({@link LambdaSharedLayers#sharedWithAccount}), and when its owner keeps it for the account because a function
     * there had it when the permission was taken back or the version deleted
     * ({@link LambdaSharedLayers#keptForAccount}). Finds a version of the account's own that was deleted since the
     * function got it, too.
     */
    public LambdaLayerVersion resolveLayerByArnForAccount(
            String layerVersionArn, String accountId, String functionRegion) {
        if (accountId == null || accountId.isBlank()) {
            return null;
        }
        AwsArnUtils.Arn arn = layerVersionArnIn(layerVersionArn, functionRegion);
        if (arn == null) {
            return null;
        }
        if (AwsArnUtils.isForeignAccount(arn, accountId)) {
            return sharedLayers == null ? null
                    : sharedLayers.sharedWithAccount(layerVersionArn, accountId, functionRegion)
                            .or(() -> sharedLayers.keptForAccount(layerVersionArn, accountId, functionRegion))
                            .orElse(null);
        }
        return storedVersion(layerVersionArn, arn, accountId);
    }

    /**
     * The layer version a function in {@code functionRegion} has, in the account that owns it, deleted or not and
     * whoever it is shared with, for the bookkeeping of the functions that have it ({@link #release}); null for an ARN
     * that is not a layer version of the function's partition or a version that is not stored.
     */
    private LambdaLayerVersion storedVersion(String layerVersionArn, String functionRegion) {
        AwsArnUtils.Arn arn = layerVersionArnIn(layerVersionArn, functionRegion);
        return arn == null || arn.accountId().isEmpty() ? null
                : storedVersion(layerVersionArn, arn, arn.accountId());
    }

    private LambdaLayerVersion storedVersion(String layerVersionArn, AwsArnUtils.Arn arn, String accountId) {
        String[] resourceParts = arn.resource().split(":");
        if (resourceParts.length != 3) {
            return null;
        }
        long version;
        try {
            version = Long.parseLong(resourceParts[2]);
        } catch (NumberFormatException e) {
            return null;
        }
        return layerStore.getForFunction(accountId, arn.region(), resourceParts[1], version)
                .filter(layer -> layerVersionArn.equals(layer.getLayerVersionArn()))
                .orElse(null);
    }

    /** The parsed ARN of a layer version in the partition of {@code functionRegion}; null for any other value. */
    private AwsArnUtils.Arn layerVersionArnIn(String layerVersionArn, String functionRegion) {
        AwsArnUtils.Arn arn = parseLayerVersionArn(layerVersionArn);
        if (arn == null || functionRegion == null || functionRegion.isBlank()
                || !"lambda".equals(arn.service())
                || AwsArnUtils.isForeignPartition(arn, regionResolver.partitionForRegion(functionRegion))) {
            return null;
        }
        return arn;
    }

    /**
     * True when the ARN is a well-formed layer version ARN naming an account or partition other
     * than the caller's, so Floci cannot decide whether it exists. On the live service such a
     * layer resolves through its resource policy, measured against ap-southeast-1: an ARN in
     * another account whose name and version match a layer of the caller's own is
     * {@code AccessDeniedException}, never a substitution. Floci resolves such a layer only when its
     * owner shared it with the caller ({@link #isSharedWithCaller}), and treats every other foreign
     * ARN as unknowable rather than resolving it inside the caller's own partition.
     */
    public boolean isForeignLayerArn(String layerVersionArn) {
        AwsArnUtils.Arn arn = parseLayerVersionArn(layerVersionArn);
        if (arn == null) {
            return false;
        }
        return isForeignLayerArn(arn);
    }

    /**
     * Whether the layer version ARN names a layer of another account of the caller's partition whose
     * resource-based policy, added by its owner with AddLayerVersionPermission, allows the caller of the
     * current request {@code lambda:GetLayerVersion}: the layer a function may use and GetLayerVersion
     * returns. A layer with no policy, one that names other principals or a condition the caller does
     * not meet, and one that does not exist, are not shared.
     */
    public boolean isSharedWithCaller(String layerVersionArn) {
        return sharedLayers != null && sharedLayers.sharedWithCaller(layerVersionArn).isPresent();
    }

    /**
     * Whether the layer version ARN names a layer version of another account that its owner keeps for the functions of
     * the caller's account ({@link LambdaSharedLayers#keptForAccount}): a function there has it although the owner took
     * the permission back or deleted the version, so a function that is created or updated now must not get it too.
     */
    public boolean isKeptForCaller(String layerVersionArn) {
        return sharedLayers != null && sharedLayers.keptForAccount(layerVersionArn, regionResolver.getAccountId(),
                regionResolver.getRegion()).isPresent();
    }

    /**
     * True when the ARN is a well-formed layer version ARN outside the request's partition.
     * Partitions are isolated, so such a layer is unreachable rather than merely unreadable, and
     * {@link #getLayerVersionByArn} already rejects it outright. Attaching one to a function has
     * to reject too, or Floci would persist an ARN its own lookup path calls invalid.
     */
    public boolean isForeignPartitionLayerArn(String layerVersionArn) {
        return AwsArnUtils.isForeignPartition(parseLayerVersionArn(layerVersionArn), regionResolver.getPartition());
    }

    /**
     * Whether a layer version ARN names a layer of another account than {@code accountId}, which Lambda reads in that
     * account alone, through its owner's resource-based policy, and never as the caller's layer of that name ("an ARN
     * in another account whose name and version match a layer of the caller's own is AccessDeniedException, never a
     * substitution"), so IAM checks it on that ARN alone.
     */
    public boolean actsInItsAccount(String layerVersionArn, String accountId) {
        if (layerVersionArn == null || !LAYER_VERSION_ARN.matcher(layerVersionArn).matches()) {
            return false;
        }
        AwsArnUtils.Arn arn = AwsArnUtils.parse(layerVersionArn);
        return !arn.accountId().isEmpty() && !arn.accountId().equals(accountId);
    }

    private AwsArnUtils.Arn parseLayerVersionArn(String layerVersionArn) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(layerVersionArn);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String[] resourceParts = arn.resource().split(":");
        if (resourceParts.length < 3 || !LambdaResourceType.LAYER.stem().equals(resourceParts[0])) {
            return null;
        }
        return arn;
    }

    private boolean isForeignLayerArn(AwsArnUtils.Arn arn) {
        return AwsArnUtils.isForeignPartition(arn, regionResolver.getPartition())
                || AwsArnUtils.isForeignAccount(arn, regionResolver.getAccountId());
    }

    private DeploymentPackage resolveLayerContent(Map<String, Object> content, Path stagingDir, String region,
                                                  Caller caller) {
        String zipFileBase64 = (String) content.get("ZipFile");
        if (zipFileBase64 != null) {
            return DeploymentPackage.of(Base64.getDecoder().decode(zipFileBase64));
        }

        String s3Bucket = (String) content.get("S3Bucket");
        String s3Key = (String) content.get("S3Key");
        if (s3Bucket != null && s3Key != null) {
            if (s3Service == null) {
                throw new AwsException("ServiceUnavailableException", "S3 service not available", 503);
            }
            return packageAccess.read(caller, "layer content", s3Bucket, s3Key,
                    (String) content.get("S3ObjectVersion"), region,
                    object -> DeploymentPackage.read(object, stagingDir));
        }

        throw new AwsException("InvalidParameterValueException",
                "Layer content must include either ZipFile or S3Bucket/S3Key", 400);
    }

    private Path layersRoot() {
        return MemoryRunDirectory.of(Path.of(config.services().lambda().codePath()), inMemory)
                .resolve(CodeStore.LAYERS_DIR);
    }

    private Path getLayerCodePath(String accountId, String region, String layerName, long version) {
        return layersRoot()
                .resolve(pathSegment(accountId))
                .resolve(pathSegment(region))
                .resolve(pathSegment(layerName))
                .resolve(String.valueOf(version));
    }

    // Request region and configured account become path segments, so "." or ".." cannot navigate.
    private static String pathSegment(String value) {
        String sanitized = value.replaceAll("[^a-zA-Z0-9_\\-.]", "_");
        return sanitized.isEmpty() || sanitized.chars().allMatch(c -> c == '.') ? "_" : sanitized;
    }

    /**
     * Deletes the content of every layer version of the account, and lets go of the versions of other accounts that its
     * functions have ({@link #releaseUnheldVersions}): a version their owner deleted goes with the last function that
     * had it, and the account is no longer kept as one that may use a version that is not deleted. The records of the
     * account's own layer versions and of their deleted numbers go with the rest of its storage, once every purge hook
     * has run.
     */
    @Override
    public void purgeAccount(String accountId) {
        releaseUnheldVersions(accountId);
        try {
            FileTrees.delete(layersRoot().resolve(pathSegment(accountId)));
        } catch (IOException e) {
            throw new UncheckedIOException("Could not delete the layers of account " + accountId, e);
        }
    }

    /**
     * Lets go of what the stored layer versions of every account keep for functions that are not there: a deleted
     * version that no function has any more is removed, and an account that has no function with a version stops being
     * kept for it. It looks from the versions to the functions, not from the functions of an account to their layers,
     * because a purge that runs again after a restart finds the storage of the account purged and none of its
     * functions to start from. {@code closedAccount}, the account being purged, counts for no function, and its own
     * versions are left to its storage; null at a start, which lets go of what such a purge or a crash left.
     */
    public void releaseUnheldVersions(String closedAccount) {
        if (functionStore == null) {
            return;
        }
        for (LambdaLayerVersion candidate : layerStore.listKeptForFunctions()) {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(candidate.getLayerVersionArn());
            if (arn.accountId().equals(closedAccount)) {
                continue;
            }
            synchronized (versionLock(candidate.getLayerVersionArn())) {
                LambdaLayerVersion lv = storedVersion(candidate.getLayerVersionArn(), arn.region());
                if (lv == null) {
                    continue;
                }
                if (lv.isDeleted() && !isInUse(lv, closedAccount)) {
                    remove(arn.region(), lv);
                    continue;
                }
                for (String account : List.copyOf(lv.getKeptForAccounts() == null ? List.of()
                        : lv.getKeptForAccounts())) {
                    if (account.equals(closedAccount) || !isInUseBy(lv, account)) {
                        stopKeeping(lv, account);
                    }
                }
            }
        }
    }

    private void deleteDirectory(Path dir) {
        try {
            FileTrees.delete(dir);
        } catch (IOException e) {
            LOG.warnv("Failed to delete layer directory {0}: {1}", dir, e.getMessage());
        }
    }
}
