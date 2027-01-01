package io.floci.aws.services.s3;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService;
import io.floci.aws.services.cloudwatch.metrics.CloudWatchMetricsService.Datapoint;
import io.floci.aws.services.cloudwatch.metrics.model.Dimension;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static io.floci.aws.testing.EnforcementFixtures.auth;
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
    private static final String FORM_BUCKET = "request-metrics-form-test";
    private static final String FORM_ACCOUNT = "222233334444";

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
        given().delete("/" + FORM_BUCKET);
        given().header("Authorization", auth(FORM_ACCOUNT, "s3")).delete("/" + FORM_BUCKET + "/posted.txt");
        given().header("Authorization", auth(FORM_ACCOUNT, "s3")).delete("/" + FORM_BUCKET);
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

    /** A browser form is counted for the bucket it is written to, not for one of its name in the default account. */
    @Test
    void aFormIsCountedForTheBucketOfItsCredentialsAccount() {
        String configuration = "<MetricsConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\">"
                + "<Id>EntireBucket</Id></MetricsConfiguration>";
        for (String account : List.of(regionResolver.getDefaultAccountId(), FORM_ACCOUNT)) {
            String caller = auth(account, "s3");
            given().header("Authorization", caller).put("/" + FORM_BUCKET).then().statusCode(200);
            given().header("Authorization", caller).body(configuration)
                    .put("/" + FORM_BUCKET + "?metrics&id=EntireBucket").then().statusCode(204);
        }

        given().multiPart("key", "posted.txt")
                .multiPart("x-amz-credential", FORM_ACCOUNT + "/20260330/us-east-1/s3/aws4_request")
                .multiPart("file", "posted.txt", "posted".getBytes(StandardCharsets.UTF_8), "text/plain")
                .post("/" + FORM_BUCKET).then().statusCode(204);
        // One more request to each, so that both are published wherever the form is counted.
        given().get("/" + FORM_BUCKET + "/missing.txt").then().statusCode(404);
        given().header("Authorization", auth(FORM_ACCOUNT, "s3")).get("/" + FORM_BUCKET + "/missing.txt")
                .then().statusCode(404);

        publishUntil(() -> formBucketSum(regionResolver.getDefaultAccountId(), "AllRequests")
                + formBucketSum(FORM_ACCOUNT, "AllRequests") >= 3);

        assertEquals(1, formBucketSum(FORM_ACCOUNT, "PostRequests"));
        assertEquals(0, formBucketSum(regionResolver.getDefaultAccountId(), "PostRequests"));
    }

    private double formBucketSum(String account, String metric) {
        return RequestScopes.callAs(account, () -> datapoints(FORM_BUCKET, "EntireBucket", metric)).stream()
                .mapToDouble(Datapoint::sum).sum();
    }

    private void publishUntilCounted(Map<String, Integer> requestsByFilter) {
        publishUntil(() -> requestsByFilter.entrySet().stream()
                .allMatch(expected -> sum(expected.getKey(), "AllRequests") >= expected.getValue()));
    }

    /**
     * Publishes until the requests are counted. A request is counted once its response has
     * ended, which its client can see first, so the first publish can come before the last request is counted. Each
     * minute is published once, so every further publish is of the next one.
     */
    private void publishUntil(BooleanSupplier counted) {
        AtomicReference<Instant> tick = new AtomicReference<>(Instant.now().plusSeconds(90));
        await().pollInSameThread().pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(200))
                .atMost(Duration.ofSeconds(10)).until(() -> {
                    publisher.publish(tick.getAndUpdate(published -> published.plusSeconds(60)));
                    return counted.getAsBoolean();
                });
    }

    private void putConfiguration(String id, String filter) {
        given().body("<MetricsConfiguration xmlns=\"http://s3.amazonaws.com/doc/2006-03-01/\"><Id>" + id + "</Id>"
                        + filter + "</MetricsConfiguration>")
                .put("/" + BUCKET + "?metrics&id=" + id)
                .then().statusCode(204);
    }

    // Summed over every datapoint near now: a scheduled tick may have published the first requests a minute earlier,
    // and publishUntil publishes the last ones up to an hour ahead.
    private double sum(String filterId, String metric) {
        return datapoints(BUCKET, filterId, metric).stream().mapToDouble(Datapoint::sum).sum();
    }

    private double count(String filterId, String metric) {
        return datapoints(BUCKET, filterId, metric).stream().mapToDouble(Datapoint::sampleCount).sum();
    }

    private List<Datapoint> datapoints(String bucket, String filterId, String metric) {
        Instant now = Instant.now();
        return cloudWatch.getMetricStatistics("AWS/S3", metric,
                List.of(new Dimension("BucketName", bucket), new Dimension("FilterId", filterId)),
                now.minusSeconds(600), now.plusSeconds(3600), 60, List.of("Sum"), null,
                regionResolver.getDefaultRegion());
    }
}
