package io.floci.aws.services.s3;

import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The request classification and tag header the request metrics filter reads. */
class S3RequestMetricsFilterTest {

    @Test
    void anObjectRequestIsCountedByItsHttpMethod() {
        assertEquals("GetRequests", S3RequestMetricsFilter.requestMetric("GET", "GetObject"));
        assertEquals("PutRequests", S3RequestMetricsFilter.requestMetric("PUT", "PutObject"));
        assertEquals("PutRequests", S3RequestMetricsFilter.requestMetric("PUT", "CopyObject"));
        assertEquals("DeleteRequests", S3RequestMetricsFilter.requestMetric("DELETE", "DeleteObject"));
        assertEquals("HeadRequests", S3RequestMetricsFilter.requestMetric("HEAD", "HeadObject"));
        assertEquals("PostRequests", S3RequestMetricsFilter.requestMetric("POST", "CompleteMultipartUpload"));
    }

    @Test
    void listingsAreListRequestsWhateverTheirMethod() {
        assertEquals("ListRequests", S3RequestMetricsFilter.requestMetric("GET", "ListObjectsV2"));
        assertEquals("ListRequests", S3RequestMetricsFilter.requestMetric("GET", "ListObjectVersions"));
        assertEquals("ListRequests", S3RequestMetricsFilter.requestMetric("GET", "ListMultipartUploads"));
    }

    @Test
    void aBatchDeleteIsADeleteAndASelectIsASelectNotAPost() {
        assertEquals("DeleteRequests", S3RequestMetricsFilter.requestMetric("POST", "DeleteObjects"));
        assertEquals("SelectRequests", S3RequestMetricsFilter.requestMetric("POST", "SelectObjectContent"));
    }

    @Test
    void aRequestWithNoOperationNameFallsBackToItsMethod() {
        assertEquals("GetRequests", S3RequestMetricsFilter.requestMetric("GET", null));
        assertEquals("PostRequests", S3RequestMetricsFilter.requestMetric(null, null));
    }

    @Test
    void theTaggingHeaderIsAUrlEncodedQueryString() {
        assertEquals(Map.of("team", "blue", "cost center", "a&b", "empty", ""),
                S3RequestMetricsFilter.taggingHeader("team=blue&cost%20center=a%26b&empty="));
        assertEquals(Map.of("bare", ""), S3RequestMetricsFilter.taggingHeader("bare"));
        assertEquals(Map.of(), S3RequestMetricsFilter.taggingHeader(""));
    }
}
