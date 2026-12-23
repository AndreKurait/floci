package io.floci.aws.services.eks;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;

/**
 * When each Kubernetes version Floci serves leaves Amazon EKS standard support, from the Amazon EKS Kubernetes release
 * calendar, whose dates are UTC. 1.28 to 1.31 have left the calendar since; their dates are the ones it gave them. Its
 * other dates follow from this one: a version is in standard support for 14 months from its release on EKS and in
 * extended support for the 12 months after.
 */
final class EksVersionCalendar {

    static final String STANDARD_SUPPORT = "STANDARD_SUPPORT";
    static final String EXTENDED_SUPPORT = "EXTENDED_SUPPORT";
    static final String UNSUPPORTED = "UNSUPPORTED";
    /** The values of DescribeClusterVersions' versionStatus. */
    static final List<String> STATUSES = List.of(STANDARD_SUPPORT, EXTENDED_SUPPORT, UNSUPPORTED);

    private static final int STANDARD_SUPPORT_MONTHS = 14;
    private static final int EXTENDED_SUPPORT_MONTHS = 12;

    private static final Map<String, LocalDate> END_OF_STANDARD_SUPPORT = Map.of(
            "1.28", LocalDate.of(2024, 11, 26),
            "1.29", LocalDate.of(2025, 3, 23),
            "1.30", LocalDate.of(2025, 7, 23),
            "1.31", LocalDate.of(2025, 11, 26),
            "1.32", LocalDate.of(2026, 3, 23),
            "1.33", LocalDate.of(2026, 7, 29),
            "1.34", LocalDate.of(2026, 12, 2),
            "1.35", LocalDate.of(2027, 3, 27),
            "1.36", LocalDate.of(2027, 8, 2),
            "1.37", LocalDate.of(2027, 12, 1));

    private EksVersionCalendar() {
    }

    /** Whether {@code version} is in standard support at {@code now}. A version the calendar does not list yet is. */
    static boolean inStandardSupport(String version, Instant now) {
        return before(now, endOfStandardSupport(version));
    }

    /** The version's status at {@code now}, one of {@link #STATUSES}. */
    static String status(String version, Instant now) {
        if (inStandardSupport(version, now)) {
            return STANDARD_SUPPORT;
        }
        return before(now, endOfExtendedSupport(version)) ? EXTENDED_SUPPORT : UNSUPPORTED;
    }

    /** The day EKS released the version, or null for one the calendar does not list; so for the two dates below. */
    static LocalDate release(String version) {
        LocalDate end = endOfStandardSupport(version);
        return end == null ? null : end.minusMonths(STANDARD_SUPPORT_MONTHS);
    }

    static LocalDate endOfStandardSupport(String version) {
        return END_OF_STANDARD_SUPPORT.get(version);
    }

    static LocalDate endOfExtendedSupport(String version) {
        LocalDate end = endOfStandardSupport(version);
        return end == null ? null : end.plusMonths(EXTENDED_SUPPORT_MONTHS);
    }

    private static boolean before(Instant now, LocalDate end) {
        return end == null || now.isBefore(end.atStartOfDay(ZoneOffset.UTC).toInstant());
    }
}
