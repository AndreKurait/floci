package io.floci.aws.services.s3;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Requests to a bucket with metrics configurations reach AWS/S3 in CloudWatch, one sample each, under the
 * configuration whose filter selects them: the whole bucket, a prefix, or an object tag.
 */
@QuarkusTest
class S3RequestMetricsIntegrationTest {

    private static final String BUCKET = "request-metrics-int-test";

    @Inject
    S3RequestMetricsPublisher publisher;

    @Inject
    CloudWatchMetricsService cloudWatch;

    @Inject
    RegionResolver regionResolver;

    @AfterAll
    static void deleteTheBucket() {
        for (String key : List.of("images/a.txt", "t/blue.txt", "t/plain.txt")) {
            given().delete("/" + BUCKET + "/" + key);
        }
        given().delete("/" + BUCKET);
    }

    @Test
    void eachConfigurationCountsTheRequestsItsFilterSelects() {
        given().put("/" + BUCKET).then().statusCode(200);
        putConfiguration("images", "<Filter><Prefix>images/</Prefix></Filter>");
        putConfiguration("blue", "<Filter><Tag><Key>team</Key><Value>blue</Value></Tag></Filter>");
        // Last, so that none of the calls above is counted by it.
        putConfiguration("EntireBucket", "");

        given().body("hello").put("/" + BUCKET + "/images/a.txt").then().statusCode(200);
        given().get("/" + BUCKET + "/images/a.txt").then().statusCode(200);
        given().get("/" + BUCKET + "/docs/missing.txt").then().statusCode(404);
        given().queryParam("list-type", "2").get("/" + BUCKET).then().statusCode(200);
        given().header("x-amz-tagging", "team=blue").body("blue").put("/" + BUCKET + "/t/blue.txt")
                .then().statusCode(200);
        given().body("plain").put("/" + BUCKET + "/t/plain.txt").then().statusCode(200);
        given().get("/" + BUCKET + "/t/blue.txt").then().statusCode(200);

        publishUntilCounted(Map.of("EntireBucket", 7, "images", 2, "blue", 2));

        assertEquals(7, sum("EntireBucket", "AllRequests"));
        assertEquals(3, sum("EntireBucket", "GetRequests"));
        assertEquals(3, sum("EntireBucket", "PutRequests"));
        assertEquals(1, sum("EntireBucket", "ListRequests"));
        assertEquals(1, sum("EntireBucket", "4xxErrors"));
        assertEquals(0, sum("EntireBucket", "5xxErrors"));
        assertEquals(14, sum("EntireBucket", "BytesUploaded"));
        assertTrue(sum("EntireBucket", "BytesDownloaded") >= 10);
        assertEquals(7, count("EntireBucket", "TotalRequestLatency"));

        assertEquals(2, sum("images", "AllRequests"));
        assertEquals(1, sum("images", "GetRequests"));
        assertEquals(1, sum("images", "PutRequests"));
        assertEquals(0, sum("images", "ListRequests"));
        assertEquals(5, sum("images", "BytesDownloaded"));

        assertEquals(2, sum("blue", "AllRequests"));
        assertEquals(1, sum("blue", "GetRequests"));
        assertEquals(1, sum("blue", "PutRequests"));
    }

    /**
     * Publishes until each filter has at least its number of requests. A request is counted once its response has
     * ended, which its client can see first, so the first publish can come before the last request is counted. Each
     * minute is published once, so every further publish is of the next one.
     */
    private void publishUntilCounted(Map<String, Integer> requestsByFilter) {
        AtomicReference<Instant> tick = new AtomicReference<>(Instant.now().plusSeconds(90));
        await().pollInSameThread().pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(200))
                .atMost(Duration.ofSeconds(10)).until(() -> {
                    publisher.publish(tick.getAndUpdate(published -> published.plusSeconds(60)));
                    return requestsByFilter.entrySet().stream()
                            .allMatch(expected -> sum(expected.getKey(), "AllRequests") >= expected.getValue());
                });
    }

    private void putConfiguration(String id, String filter) {
        given().body("<MetricsConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Id>" + id + "</Id>"
                        + filter + "</MetricsConfiguration>")
                .put("/" + BUCKET + "?metrics&id=" + id)
                .then().statusCode(204);
    }

    // Summed over every datapoint near now: a scheduled tick may have published the first requests a minute earlier,
    // and publishUntilCounted publishes the last ones up to an hour ahead.
    private double sum(String filterId, String metric) {
        return datapoints(filterId, metric).stream().mapToDouble(Datapoint::sum).sum();
    }

    private double count(String filterId, String metric) {
        return datapoints(filterId, metric).stream().mapToDouble(Datapoint::sampleCount).sum();
    }

    private List<Datapoint> datapoints(String filterId, String metric) {
        Instant now = Instant.now();
        return cloudWatch.getMetricStatistics("AWS/S3", metric,
                List.of(new Dimension("BucketName", BUCKET), new Dimension("FilterId", filterId)),
                now.minusSeconds(600), now.plusSeconds(3600), 60, List.of("Sum"), null,
                regionResolver.getDefaultRegion());
    }
}
