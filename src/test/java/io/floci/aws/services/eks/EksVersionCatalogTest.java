package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.eks.model.ClusterVersionInformation;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class EksVersionCatalogTest {

    private static final Instant NOW = Instant.parse("2026-12-23T00:00:00Z");

    @Test
    void aVersionHasTheDatesOfTheReleaseCalendarAndTheStatusTheyGiveIt() {
        // Catches: a date a month or a time zone off, and a status that doesn't follow from the dates.
        assertEquals(new ClusterVersionInformation("1.33", "eks", "eks.1", false,
                        Instant.parse("2025-05-29T00:00:00Z").getEpochSecond(),
                        Instant.parse("2026-07-29T00:00:00Z").getEpochSecond(),
                        Instant.parse("2027-07-29T00:00:00Z").getEpochSecond(), "EXTENDED_SUPPORT", "EXTENDED_SUPPORT",
                        "1.33.1"),
                describe(query(null, List.of("1.33"), false, false, null)).items().getFirst());
        assertEquals("STANDARD_SUPPORT", EksVersionCalendar.status("1.33", Instant.parse("2026-07-28T23:59:59Z")));
        assertEquals("EXTENDED_SUPPORT", EksVersionCalendar.status("1.33", Instant.parse("2027-07-28T23:59:59Z")));
        assertEquals("UNSUPPORTED", EksVersionCalendar.status("1.33", Instant.parse("2027-07-29T00:00:00Z")));
        assertNull(EksVersionCalendar.release("1.99"));
    }

    @Test
    void aVersionPastItsSupportIsListedOnlyWhenTheRequestAsksForIt() {
        // Catches: versions AWS no longer offers in the plain list, and a default that can't be found.
        assertEquals(List.of("1.37", "1.36", "1.35", "1.34", "1.33", "1.32"),
                versions(query(null, List.of(), false, false, null)));
        assertEquals(List.of("1.37", "1.36", "1.35", "1.34", "1.33", "1.32", "1.31", "1.30", "1.29", "1.28"),
                versions(query("eks", null, false, true, null)));
        assertEquals(List.of("1.37", "1.36", "1.35"), versions(query(null, null, false, false, "STANDARD_SUPPORT")));
        assertEquals(List.of("1.31", "1.30", "1.29", "1.28"),
                versions(query(null, null, false, false, "UNSUPPORTED")));
        assertEquals(List.of("1.34", "1.33", "1.32"), versions(
                new EksVersionCatalog.Query(null, null, false, false, "extended-support", null)));
        assertEquals(List.of(EksService.DEFAULT_K8S_VERSION), versions(query(null, null, true, false, null)));
        assertEquals(List.of("1.36", "1.30"), versions(
                query(null, List.of("1.30", "1.36", "2.0"), false, false, null)));
        assertEquals(List.of(), versions(query("other", null, false, true, null)));
    }

    @Test
    void pagesGoOnWhereTheLastOneEndedAndAnUnknownFilterIsRefused() {
        // Catches: a page that starts over because the list runs from the newest version to the oldest.
        PaginatedResult<ClusterVersionInformation> first = EksVersionCatalog.describe(
                query(null, null, false, false, null), 4, null, NOW);
        assertEquals(List.of("1.37", "1.36", "1.35", "1.34"), names(first));
        PaginatedResult<ClusterVersionInformation> second = EksVersionCatalog.describe(
                query(null, null, false, false, null), 4, first.nextToken(), NOW);
        assertEquals(List.of("1.33", "1.32"), names(second));
        assertNull(second.nextToken());
        assertRefused(query(null, null, false, false, "SUPPORTED"), null, null);
        assertRefused(new EksVersionCatalog.Query(null, null, false, false, "STANDARD_SUPPORT", null), null, null);
        assertRefused(query(null, null, false, false, null), 101, null);
        assertRefused(query(null, null, false, false, null), null, "no-token");
    }

    private static void assertRefused(EksVersionCatalog.Query query, Integer maxResults, String nextToken) {
        assertEquals("InvalidParameterException", assertThrows(AwsException.class,
                () -> EksVersionCatalog.describe(query, maxResults, nextToken, NOW)).getErrorCode());
    }

    private static EksVersionCatalog.Query query(String type, List<String> versions, boolean defaultOnly,
                                                 boolean includeAll, String versionStatus) {
        return new EksVersionCatalog.Query(type, versions, defaultOnly, includeAll, null, versionStatus);
    }

    private static PaginatedResult<ClusterVersionInformation> describe(EksVersionCatalog.Query query) {
        return EksVersionCatalog.describe(query, null, null, NOW);
    }

    private static List<String> versions(EksVersionCatalog.Query query) {
        return names(describe(query));
    }

    private static List<String> names(PaginatedResult<ClusterVersionInformation> page) {
        return page.items().stream().map(ClusterVersionInformation::clusterVersion).toList();
    }
}
