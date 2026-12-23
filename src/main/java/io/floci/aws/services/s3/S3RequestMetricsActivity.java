package io.floci.aws.services.s3;

import jakarta.enterprise.context.ApplicationScoped;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the requests that a bucket's metrics configurations select did since the last AWS/S3 metrics tick, as the
 * samples of each request metric per bucket and filter.
 */
@ApplicationScoped
public class S3RequestMetricsActivity {

    static final String ALL_REQUESTS = "AllRequests";
    static final String GET_REQUESTS = "GetRequests";
    static final String PUT_REQUESTS = "PutRequests";
    static final String DELETE_REQUESTS = "DeleteRequests";
    static final String HEAD_REQUESTS = "HeadRequests";
    static final String POST_REQUESTS = "PostRequests";
    static final String LIST_REQUESTS = "ListRequests";
    static final String SELECT_REQUESTS = "SelectRequests";
    static final String BYTES_DOWNLOADED = "BytesDownloaded";
    static final String BYTES_UPLOADED = "BytesUploaded";
    static final String CLIENT_ERRORS = "4xxErrors";
    static final String SERVER_ERRORS = "5xxErrors";
    static final String FIRST_BYTE_LATENCY = "FirstByteLatency";
    static final String TOTAL_REQUEST_LATENCY = "TotalRequestLatency";

    /** The samples of one metric within one tick. */
    record Samples(long count, double sum, double minimum, double maximum) {

        static final Samples NONE = new Samples(0, 0, 0, 0);

        Samples add(double value) {
            if (count == 0) {
                return new Samples(1, value, value, value);
            }
            return new Samples(count + 1, sum + value, Math.min(minimum, value), Math.max(maximum, value));
        }
    }

    /** A bucket's filter, and what the metrics it vends are attached to. */
    record Target(String accountId, String region, String bucket, String filterId, String arn,
                  Map<String, String> tags) {
    }

    /** One request that a filter selected. {@code operationMetric} is the request-count metric it adds one to. */
    record Request(String operationMetric, long downloadedBytes, long uploadedBytes, int status,
                   double firstByteMillis, double totalMillis) {
    }

    /** What one filter gathered since the previous drain, the samples of each metric by name. */
    record Drained(Target target, Map<String, Samples> samples) {
    }

    private record Key(String accountId, String bucket, String filterId) {
    }

    private record Entry(Target target, Map<String, Samples> samples) {
    }

    private final Map<Key, Entry> pending = new HashMap<>();

    synchronized void record(Target target, Request request) {
        Entry entry = pending.computeIfAbsent(new Key(target.accountId(), target.bucket(), target.filterId()),
                key -> new Entry(target, new LinkedHashMap<>()));
        Map<String, Samples> samples = entry.samples();
        add(samples, ALL_REQUESTS, 1);
        add(samples, request.operationMetric(), 1);
        if (request.downloadedBytes() > 0) {
            add(samples, BYTES_DOWNLOADED, request.downloadedBytes());
        }
        if (request.uploadedBytes() > 0) {
            add(samples, BYTES_UPLOADED, request.uploadedBytes());
        }
        add(samples, CLIENT_ERRORS, request.status() / 100 == 4 ? 1 : 0);
        add(samples, SERVER_ERRORS, request.status() / 100 == 5 ? 1 : 0);
        add(samples, FIRST_BYTE_LATENCY, request.firstByteMillis());
        add(samples, TOTAL_REQUEST_LATENCY, request.totalMillis());
    }

    private static void add(Map<String, Samples> samples, String metric, double value) {
        samples.merge(metric, Samples.NONE.add(value), (held, ignored) -> held.add(value));
    }

    /** Hands over the filters that gathered samples since the previous call and starts the next tick empty. */
    synchronized List<Drained> drain() {
        List<Drained> drained = new ArrayList<>();
        for (Entry entry : pending.values()) {
            drained.add(new Drained(entry.target(), entry.samples()));
        }
        pending.clear();
        return drained;
    }
}
