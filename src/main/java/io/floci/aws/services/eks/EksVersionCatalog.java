package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.eks.model.ClusterVersionInformation;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The Kubernetes versions DescribeClusterVersions lists: those Floci has a k3s image for, newest first. */
final class EksVersionCatalog {

    private static final String CLUSTER_TYPE = "eks";
    private static final Pattern IMAGE_VERSION = Pattern.compile(":v(\\d+\\.\\d+\\.\\d+)");
    private static final int MAX_PAGE_SIZE = 100;

    /** What a request asks for; a null or empty member filters nothing. */
    record Query(String clusterType, List<String> clusterVersions, boolean defaultOnly, boolean includeAll,
                 String status, String versionStatus) { }

    private EksVersionCatalog() {
    }

    /**
     * The versions {@code query} asks for. One past its extended support is listed when the request asks for all
     * versions, for its status, for it by name or for the default, which in Floci is such a version.
     */
    static PaginatedResult<ClusterVersionInformation> describe(Query query, Integer maxResults, String nextToken,
                                                               Instant now) {
        String wanted = status(query);
        boolean named = query.clusterVersions() != null && !query.clusterVersions().isEmpty();
        boolean unsupported = query.includeAll() || query.defaultOnly() || named || wanted != null;
        List<ClusterVersionInformation> versions = EksClusterManager.SUPPORTED_K8S_VERSIONS.keySet().stream()
                .map(version -> describe(version, now))
                .filter(version -> unsupported || !EksVersionCalendar.UNSUPPORTED.equals(version.versionStatus()))
                .filter(version -> !named || query.clusterVersions().contains(version.clusterVersion()))
                .filter(version -> !query.defaultOnly() || version.defaultVersion())
                .filter(version -> wanted == null || wanted.equals(version.versionStatus()))
                .filter(version -> query.clusterType() == null || query.clusterType().equals(version.clusterType()))
                .toList();
        int limit = Pagination.validatePageSize(maxResults, MAX_PAGE_SIZE, MAX_PAGE_SIZE, "InvalidParameterException");
        return Pagination.paginate(versions, ClusterVersionInformation::clusterVersion, limit, nextToken,
                "cluster-versions", EksVersionCatalog::invalidToken, Comparator.reverseOrder());
    }

    /** The status a request filters by, by {@code versionStatus} or the deprecated {@code status}, or null. */
    private static String status(Query query) {
        String deprecated = query.status() == null ? null
                : EksVersionCalendar.STATUSES.stream()
                        .filter(status -> status.toLowerCase(Locale.ROOT).replace('_', '-').equals(query.status()))
                        .findFirst().orElseThrow(() -> invalid("status", query.status()));
        if (query.versionStatus() == null) {
            return deprecated;
        }
        if (!EksVersionCalendar.STATUSES.contains(query.versionStatus())) {
            throw invalid("versionStatus", query.versionStatus());
        }
        return query.versionStatus();
    }

    private static ClusterVersionInformation describe(String version, Instant now) {
        String status = EksVersionCalendar.status(version, now);
        Matcher image = IMAGE_VERSION.matcher(EksClusterManager.SUPPORTED_K8S_VERSIONS.get(version));
        return new ClusterVersionInformation(version, CLUSTER_TYPE, EksService.PLATFORM_VERSION,
                EksService.DEFAULT_K8S_VERSION.equals(version), seconds(EksVersionCalendar.release(version)),
                seconds(EksVersionCalendar.endOfStandardSupport(version)),
                seconds(EksVersionCalendar.endOfExtendedSupport(version)), status, status,
                image.find() ? image.group(1) : null);
    }

    private static Long seconds(LocalDate date) {
        return date == null ? null : date.atStartOfDay(ZoneOffset.UTC).toEpochSecond();
    }

    private static AwsException invalid(String parameter, String value) {
        return new AwsException("InvalidParameterException", "Invalid " + parameter + ": " + value, 400);
    }

    private static AwsException invalidToken(String token) {
        return new AwsException("InvalidParameterException", "Invalid nextToken", 400);
    }
}
