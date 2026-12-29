package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsException;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Catalog of OpenSearch / Elasticsearch engine versions Floci can advertise on
 * {@code ListVersions} and validate against on {@code CreateDomain} /
 * {@code UpdateDomainConfig} / {@code UpgradeDomain}.
 *
 * <p>Each entry maps an AWS-shaped engine version (e.g. {@code OpenSearch_3.0})
 * to the Docker image tag that {@link OpenSearchDomainManager} pulls when the
 * service runs in real-container mode. Without this map, every domain would
 * boot whatever {@code opensearchproject/opensearch:2} resolved to at pull
 * time, regardless of the user-requested {@code EngineVersion} — a footgun for
 * anyone testing version-specific behavior (mapping changes between OS 2 and
 * 3, plugin compatibility, removed APIs, etc.).
 *
 * <p>The Elasticsearch 7.10 entry deliberately points at the last
 * Apache-2-licensed image ({@code elasticsearch-oss:7.10.2}). Newer
 * Elasticsearch releases ship under the Elastic License v2 / SSPL and are
 * intentionally out of scope.
 */
public final class OpenSearchVersions {

    /**
     * Default engine version when {@code CreateDomain} omits {@code EngineVersion}.
     * Tracks the latest 2.x LTS-style line that's broadly compatible with
     * Elasticsearch 7.10 client SDKs (the most common reason users still use
     * Floci's OpenSearch surface).
     */
    public static final String DEFAULT_VERSION = "OpenSearch_2.19";

    private static final Map<String, String> VERSION_TO_IMAGE = new LinkedHashMap<>();
    private static final Map<String, List<String>> COMPAT_MATRIX = new LinkedHashMap<>();

    static {
        // OpenSearch 3.x line — pinned to a concrete image tag rather than the
        // floating "3" alias so test runs are reproducible.
        VERSION_TO_IMAGE.put("OpenSearch_3.7", "opensearchproject/opensearch:3.7.0@sha256:44ba7ea58a319adf61c33ab16873f9ef5dbb30b291a832d375172f0b2d24e3c9");
        VERSION_TO_IMAGE.put("OpenSearch_3.6", "opensearchproject/opensearch:3.6.0@sha256:b5dd1512af2a99748c942cfbbd7f32162623336b210667d0fc6333c6321f171d");
        VERSION_TO_IMAGE.put("OpenSearch_3.5", "opensearchproject/opensearch:3.5.0@sha256:dbb01641baadae5104e18acd888bf05e8fdd9af3567fd30624a76ba3e5a31dec");
        VERSION_TO_IMAGE.put("OpenSearch_3.4", "opensearchproject/opensearch:3.4.0@sha256:1647ce2e07371f1ac8bbad28890a64ef77c5a694a61f656120f0ace09e66bf48");
        VERSION_TO_IMAGE.put("OpenSearch_3.3", "opensearchproject/opensearch:3.3.2@sha256:798cf28e226a32f5c928dd1ed9478dd3a33d2212176aad3679020088ad3afa1a");
        VERSION_TO_IMAGE.put("OpenSearch_3.2", "opensearchproject/opensearch:3.2.0@sha256:23297b8d8545e129dd58c254ed08d786dc552410ba772983ad2af31048d2f04b");
        VERSION_TO_IMAGE.put("OpenSearch_3.1", "opensearchproject/opensearch:3.1.0@sha256:474ea3fdf25d229e103018b14c8a0d5bb858113f919bc3f0652a3c2e98f16f1e");
        VERSION_TO_IMAGE.put("OpenSearch_3.0", "opensearchproject/opensearch:3.0.0@sha256:00565f63fa1aa1643d5a2cf61cb5f09b4aeddee2f12703f01c534f051bff1a99");

        // OpenSearch 2.x — keep the historical entries Floci already accepted,
        // bump the head to 2.19.5 (current latest 2.x as of 2026-05).
        VERSION_TO_IMAGE.put("OpenSearch_2.19", "opensearchproject/opensearch:2.19.5@sha256:4ee82ecb35d837a6186c81aaa64c8a5bce71aa956edbd87f1f684ab56af52c44");
        VERSION_TO_IMAGE.put("OpenSearch_2.17", "opensearchproject/opensearch:2.17.1@sha256:1193b7c29c5d63028523728243cc4da047ac49f697a8f8105e5aeee2f89bcc4c");
        VERSION_TO_IMAGE.put("OpenSearch_2.15", "opensearchproject/opensearch:2.15.0@sha256:1963b3ece46dfe1a17cd633fb2e9cea22bd20753a295f39c2f513ce0070cad42");
        VERSION_TO_IMAGE.put("OpenSearch_2.13", "opensearchproject/opensearch:2.13.0@sha256:2e954ff0e8c9d0f4868b4818150b3aecc92fbb0cc4a24d00dace38ada227291d");
        VERSION_TO_IMAGE.put("OpenSearch_2.11", "opensearchproject/opensearch:2.11.1@sha256:cbca8e35fb333af938289ac0f370abdcbde46dbe7629acc1af0cd4219da85b62");
        VERSION_TO_IMAGE.put("OpenSearch_2.9", "opensearchproject/opensearch:2.9.0@sha256:6d1155e3913305e208a9e190afc8643bec71047242c366a6dbfe4219eafc5ea0");
        VERSION_TO_IMAGE.put("OpenSearch_2.7", "opensearchproject/opensearch:2.7.0@sha256:98827fd1cf7157688912407f2211006166ed6dbaec385d5ac038886961b77fe1");
        VERSION_TO_IMAGE.put("OpenSearch_2.5", "opensearchproject/opensearch:2.5.0@sha256:1c95ae7ddfe51d272873cfe9a82178e9778f45b47cc5d7a407b59a2b50f759ab");
        VERSION_TO_IMAGE.put("OpenSearch_2.3", "opensearchproject/opensearch:2.3.0@sha256:ed2f42861daedd95d7c52ac67b88bec40904d31bd55ff730d5158db8d0cb3f33");

        // OpenSearch 1.x — kept for legacy upgrade paths (1.x → 2.x).
        VERSION_TO_IMAGE.put("OpenSearch_1.3", "opensearchproject/opensearch:1.3.20@sha256:0ecf20d1ec1b682fa1cf36c74900b547bd1d7da5817a14edf4236472e110863e");
        VERSION_TO_IMAGE.put("OpenSearch_1.2", "opensearchproject/opensearch:1.2.4@sha256:accb4ae2a4d80cbcaa89d194901a160cada76fb3ab362874a35394c3764bd002");
        VERSION_TO_IMAGE.put("OpenSearch_1.1", "opensearchproject/opensearch:1.1.0@sha256:967d7f57f72f5df159380159b7eb63fe0b4a1cf860d92dd44d359e2db448a8f9");
        VERSION_TO_IMAGE.put("OpenSearch_1.0", "opensearchproject/opensearch:1.0.0@sha256:405edc708d0f019a3e1224c34029edb9633b79b496bf04e7da4fc3e8b003bcda");

        // Elasticsearch 7.x — last Apache-2 OSS line. Image is on Elastic's
        // registry, not Docker Hub; image string includes the host so the
        // Docker daemon doesn't try to resolve it under {@code library/}.
        VERSION_TO_IMAGE.put("Elasticsearch_7.10", "docker.elastic.co/elasticsearch/elasticsearch-oss:7.10.2@sha256:2c257b68f361872e13bdd476cba152e232a314ec61b0eedfc1f71b628ba39432");
        VERSION_TO_IMAGE.put("Elasticsearch_7.9", "docker.elastic.co/elasticsearch/elasticsearch-oss:7.9.3@sha256:580ab57fdd7de1ce108b4c4b872bf51a16048b1061b4a7dc68249971ec961164");
        VERSION_TO_IMAGE.put("Elasticsearch_7.8", "docker.elastic.co/elasticsearch/elasticsearch-oss:7.8.1@sha256:b004e1138653a919216b0ac33d27fb6650dc6b2a0873c46c4a3a8391ffc7f04e");
        VERSION_TO_IMAGE.put("Elasticsearch_7.7", "docker.elastic.co/elasticsearch/elasticsearch-oss:7.7.1@sha256:04f0a377e55fcc41f3467e8a222357a7a5ef0b1e3ec026b6d63a59465870bd8e");
        VERSION_TO_IMAGE.put("Elasticsearch_7.4", "docker.elastic.co/elasticsearch/elasticsearch-oss:7.4.2@sha256:0604c2e56343cdbb09a165292a5dfd4607694b29207924fbd38e56722a6d81a9");
        VERSION_TO_IMAGE.put("Elasticsearch_7.1", "docker.elastic.co/elasticsearch/elasticsearch-oss:7.1.1@sha256:060075f4eee623d7997ef27cb5b40a73971d507fc5a7612e464fa8850c304f79");

        // Compatibility matrix — mirrors AWS OpenSearch's allowed in-place
        // upgrade hops. Source versions that are still on the supported list
        // but that AWS no longer lets you upgrade out of are intentionally
        // omitted.
        //
        // Per AWS's version-migration guide, OpenSearch 1.3 / 2.x domains must
        // first upgrade to OpenSearch_2.19 before they can hop to the 3.x
        // line, so non-2.19 2.x sources do NOT list any 3.x targets directly.
        // https://docs.aws.amazon.com/opensearch-service/latest/developerguide/version-migration.html
        COMPAT_MATRIX.put("Elasticsearch_7.10", List.of("OpenSearch_1.0", "OpenSearch_1.1",
                "OpenSearch_1.2", "OpenSearch_1.3"));
        COMPAT_MATRIX.put("Elasticsearch_7.1", List.of("Elasticsearch_7.4", "Elasticsearch_7.7",
                "Elasticsearch_7.8", "Elasticsearch_7.9", "Elasticsearch_7.10",
                "OpenSearch_1.0", "OpenSearch_1.1", "OpenSearch_1.2", "OpenSearch_1.3"));
        COMPAT_MATRIX.put("Elasticsearch_7.4", List.of("Elasticsearch_7.7", "Elasticsearch_7.8",
                "Elasticsearch_7.9", "Elasticsearch_7.10",
                "OpenSearch_1.0", "OpenSearch_1.1", "OpenSearch_1.2", "OpenSearch_1.3"));
        COMPAT_MATRIX.put("Elasticsearch_7.7", List.of("Elasticsearch_7.8", "Elasticsearch_7.9", "Elasticsearch_7.10",
                "OpenSearch_1.0", "OpenSearch_1.1", "OpenSearch_1.2", "OpenSearch_1.3"));
        COMPAT_MATRIX.put("Elasticsearch_7.8", List.of("Elasticsearch_7.9", "Elasticsearch_7.10",
                "OpenSearch_1.0", "OpenSearch_1.1", "OpenSearch_1.2", "OpenSearch_1.3"));
        COMPAT_MATRIX.put("Elasticsearch_7.9", List.of("Elasticsearch_7.10",
                "OpenSearch_1.0", "OpenSearch_1.1", "OpenSearch_1.2", "OpenSearch_1.3"));
        // The GetCompatibleVersions API example lists every later minor within
        // a major version. Derive those paths from the supported engine list so
        // newly added OpenSearch versions also become upgrade targets.
        // https://docs.aws.amazon.com/opensearch-service/latest/APIReference/API_GetCompatibleVersions.html
        List<String> openSearchVersions = VERSION_TO_IMAGE.keySet().stream()
                .filter(version -> version.startsWith("OpenSearch_"))
                .sorted(Comparator.comparingInt(OpenSearchVersions::majorVersion)
                        .thenComparingInt(OpenSearchVersions::minorVersion))
                .toList();
        for (String source : openSearchVersions) {
            int sourceMajor = majorVersion(source);
            int sourceMinor = minorVersion(source);
            List<String> targets = openSearchVersions.stream()
                    .filter(target -> majorVersion(target) == sourceMajor
                            && minorVersion(target) > sourceMinor)
                    .toList();
            if (!targets.isEmpty()) {
                COMPAT_MATRIX.put(source, targets);
            }
        }

        // Cross-major bridges use every supported target in the next major.
        COMPAT_MATRIX.put("OpenSearch_1.3", openSearchVersions.stream()
                .filter(version -> majorVersion(version) == 2)
                .toList());
        COMPAT_MATRIX.put("OpenSearch_2.19", openSearchVersions.stream()
                .filter(version -> majorVersion(version) == 3)
                .toList());
    }

    private OpenSearchVersions() {
    }

    private static int majorVersion(String version) {
        return Integer.parseInt(version.substring(version.indexOf('_') + 1, version.indexOf('.')));
    }

    private static int minorVersion(String version) {
        return Integer.parseInt(version.substring(version.indexOf('.') + 1));
    }

    /** Whether {@code engineVersion} is an OpenSearch version, {@code major.minor} or later. */
    static boolean isOpenSearchAtLeast(String engineVersion, int major, int minor) {
        if (!engineVersion.startsWith("OpenSearch_")) {
            return false;
        }
        int own = majorVersion(engineVersion);
        return own > major || own == major && minorVersion(engineVersion) >= minor;
    }

    /** Versions advertised on {@code ListVersions}, newest-first. */
    public static List<String> supportedVersions() {
        return List.copyOf(VERSION_TO_IMAGE.keySet());
    }

    /**
     * Pick the image for a domain, honoring an optional operator-supplied
     * override that applies to every domain regardless of
     * {@code engineVersion} (private registry mirror, pinned patch). When the
     * override is absent we delegate to {@link #imageFor(String)}.
     */
    public static String resolveImage(Optional<String> override, String engineVersion) {
        return override.orElseGet(() -> imageFor(engineVersion));
    }

    /**
     * Docker image to pull for {@code engineVersion}. Falls back to the
     * default-version image only when {@code engineVersion} is null/blank;
     * unknown versions throw — call {@link #validate(String)} first.
     */
    public static String imageFor(String engineVersion) {
        if (engineVersion == null || engineVersion.isBlank()) {
            return VERSION_TO_IMAGE.get(DEFAULT_VERSION);
        }
        String image = VERSION_TO_IMAGE.get(engineVersion);
        if (image == null) {
            throw new AwsException("ValidationException",
                    "Unsupported EngineVersion: " + engineVersion, 400);
        }
        return image;
    }

    /** Targets reachable from {@code sourceVersion}, empty if no upgrade path is defined. */
    public static List<String> compatibleTargets(String sourceVersion) {
        return COMPAT_MATRIX.getOrDefault(sourceVersion, List.of());
    }

    /** Every {@code (source, targets)} pair in the matrix, in declaration order. */
    public static Map<String, List<String>> compatibilityMatrix() {
        return Map.copyOf(COMPAT_MATRIX);
    }

    /** Why a domain of {@code local} cannot be connected to one of {@code remote}, empty when it can. */
    static Optional<String> connectionProblem(String local, String remote, boolean acrossRegions) {
        boolean elasticsearch = local.startsWith("Elasticsearch_");
        if (elasticsearch != remote.startsWith("Elasticsearch_")) {
            return Optional.of("An Elasticsearch domain cannot be connected to an OpenSearch domain.");
        }
        if (compare(local, remote) < 0) {
            return Optional.of("The local domain must be on the same version as the remote domain or a higher one.");
        }
        String oldest = acrossRegions ? "7.10" : "6.7";
        if (elasticsearch && compare(remote, "Elasticsearch_" + oldest) < 0) {
            return Optional.of("Both domains must be on Elasticsearch " + oldest + " or later.");
        }
        return Optional.empty();
    }

    private static int compare(String version, String other) {
        int major = Integer.compare(majorVersion(version), majorVersion(other));
        return major != 0 ? major : Integer.compare(minorVersion(version), minorVersion(other));
    }

    /**
     * Throws {@code ValidationException} when {@code engineVersion} is set but
     * not in the supported list. A null/blank value is allowed — callers that
     * accept an omitted {@code EngineVersion} fall back to {@link #DEFAULT_VERSION}.
     */
    public static void validate(String engineVersion) {
        if (engineVersion == null || engineVersion.isBlank()) {
            return;
        }
        if (!VERSION_TO_IMAGE.containsKey(engineVersion)) {
            throw new AwsException("ValidationException",
                    "Unsupported EngineVersion: " + engineVersion
                            + ". Supported: " + VERSION_TO_IMAGE.keySet(), 400);
        }
    }

    /**
     * Throws {@code ValidationException} when {@code targetVersion} is not in
     * the supported list, or not a documented upgrade target from {@code sourceVersion}.
     */
    public static void validateUpgrade(String sourceVersion, String targetVersion) {
        validate(targetVersion);
        List<String> allowed = compatibleTargets(sourceVersion);
        if (!allowed.contains(targetVersion)) {
            throw new AwsException("ValidationException",
                    "Cannot upgrade from " + sourceVersion + " to " + targetVersion
                            + ". Allowed targets: " + allowed, 400);
        }
    }
}
