package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.docker.ContainerReachableEndpoint;
import io.floci.aws.services.cloudformation.WaitConditionSignals;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.math.BigInteger;
import java.net.URI;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/** Consumes real, versioned S3 signals written to a CloudFormation wait handle. */
final class S3WaitCondition implements CfnResourceProvisioner {
    private static final Logger LOG = Logger.getLogger(S3WaitCondition.class);
    private static final String TYPE = "AWS::CloudFormation::WaitCondition";
    private static final String SETTINGS = "__FlociWaitConditionSettings";
    private static final Set<String> PROPERTIES = Set.of("Count", "Handle", "Timeout");
    private static final String BUCKET_PREFIX = S3Service.INTERNAL_BUCKET_PREFIX + "cfn-wait-";

    private final S3Service s3;
    private final ObjectMapper mapper;
    private final ContainerReachableEndpoint endpoint;
    private final LongSupplier nanoTime;
    private final Sleeper sleeper;
    private final WaitConditionSignals signals;

    public S3WaitCondition(S3Service s3, ObjectMapper mapper, ContainerReachableEndpoint endpoint) {
        this(s3, mapper, endpoint, System::nanoTime, Thread::sleep, new WaitConditionSignals());
    }

    S3WaitCondition(S3Service s3, ObjectMapper mapper, ContainerReachableEndpoint endpoint,
                                LongSupplier nanoTime, Sleeper sleeper, WaitConditionSignals signals) {
        this.s3 = s3;
        this.mapper = mapper;
        this.endpoint = endpoint;
        this.nanoTime = nanoTime;
        this.sleeper = sleeper;
        this.signals = signals;
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration delay) throws InterruptedException;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode properties, ProvisionContext context) {
        if (properties == null || !properties.isObject()) {
            throw invalid("WaitCondition requires Handle and Timeout properties.");
        }
        properties.properties().stream().map(Map.Entry::getKey).forEach(name -> {
            if (!PROPERTIES.contains(name)) {
                throw invalid("WaitCondition does not support property " + name + ".");
            }
        });
        Integer suppliedCount = context.resolveOptionalInt(properties, "Count");
        int count = suppliedCount == null ? 1 : suppliedCount;
        Integer timeout = context.resolveOptionalInt(properties, "Timeout");
        if (count < 0 || timeout == null || timeout < 1 || timeout > 43200) {
            throw invalid("WaitCondition Count must be nonnegative and Timeout must be from 1 to 43200 seconds.");
        }
        String handle = context.resolveOptional(properties, "Handle");
        String settings = mapper.valueToTree(List.of(count, timeout, handle == null ? "" : handle)).toString();
        if (context.isUpdate()) {
            if (!settings.equals(resource.getAttributes().get(SETTINGS))) {
                throw invalid("WaitCondition properties cannot be updated; create a new logical resource and handle.");
            }
            resource.setPhysicalId(context.priorPhysicalId());
            resource.getAttributes().put("Id", context.priorPhysicalId());
            return;
        }
        String bucket = signalBucket(handle, context);
        resource.setPhysicalId(context.generatePhysicalName(resource.getLogicalId(), 128, false));
        resource.getAttributes().put("Id", resource.getPhysicalId());
        resource.getAttributes().put(SETTINGS, settings);
        Map<String, String> data = signals.duringExternalWait(context.engine().stackId(),
                () -> awaitSignals(bucket, count, timeout, context.engine().stackId()));
        // CloudFormation GetAtt returns this attribute as a JSON string.
        resource.getAttributes().put("Data", mapper.valueToTree(data).toString());
    }

    private String signalBucket(String handle, ProvisionContext context) {
        if (handle == null || handle.isBlank()) {
            throw invalid("WaitCondition requires a Handle; CreationPolicy resource signals are not supported.");
        }
        URI uri;
        try {
            uri = URI.create(handle);
        } catch (IllegalArgumentException failure) {
            throw invalid("WaitCondition Handle must be a local CloudFormation wait handle.");
        }
        URI reachable = URI.create(endpoint.baseUrl(false));
        String path = uri.getRawPath();
        if (!reachable.getScheme().equals(uri.getScheme())
                || !reachable.getRawAuthority().equals(uri.getRawAuthority())
                || uri.getRawQuery() == null || uri.getRawFragment() != null
                || path == null || !path.startsWith("/" + BUCKET_PREFIX) || !path.endsWith("/signals")) {
            throw invalid("WaitCondition Handle must be a local CloudFormation wait handle.");
        }
        String bucket = path.substring(1, path.length() - "/signals".length());
        if (bucket.contains("/") || !s3.isServiceOwnedBucket(bucket)
                || !context.accountId().equals(s3.getBucketOwnerAccountId(bucket))
                || !context.region().equals(s3.getBucketRegion(bucket))) {
            throw invalid("WaitCondition Handle must belong to this account and Region.");
        }
        return bucket;
    }

    private Map<String, String> awaitSignals(String bucket, int count, int timeout, String stackId) {
        Map<String, String> data = new LinkedHashMap<>();
        Set<String> observed = new HashSet<>();
        long deadline = nanoTime.getAsLong() + Duration.ofSeconds(timeout).toNanos();
        while (data.size() < count) {
            if (signals.isCancelled(stackId)) {
                throw new AwsException("WaitConditionFailed", "Resource creation cancelled", 400);
            }
            if (nanoTime.getAsLong() >= deadline) {
                throw timedOut(timeout, count, data.size());
            }
            for (S3Object version : signalVersions(bucket)) {
                if (version.isDeleteMarker() || !observed.add(version.getVersionId())) {
                    continue;
                }
                JsonNode signal;
                try {
                    signal = mapper.readTree(s3.getObject(bucket, "signals", version.getVersionId()).getData());
                } catch (JacksonException failure) {
                    LOG.debugv("Ignoring malformed wait-condition signal version {0}", version.getVersionId());
                    continue;
                }
                if (!validSignal(signal)) {
                    LOG.debugv("Ignoring invalid wait-condition signal version {0}", version.getVersionId());
                    continue;
                }
                String id = signal.get("UniqueId").textValue();
                if (data.containsKey(id)) {
                    continue;
                }
                if ("FAILURE".equals(signal.get("Status").textValue())) {
                    throw invalid("WaitCondition received FAILURE for " + id
                            + ": " + signal.get("Reason").textValue());
                }
                data.put(id, signal.get("Data").textValue());
                if (data.size() >= count) {
                    return data;
                }
            }
            long remaining = deadline - nanoTime.getAsLong();
            if (remaining <= 0) {
                throw timedOut(timeout, count, data.size());
            }
            try {
                sleeper.sleep(Duration.ofNanos(Math.min(remaining, Duration.ofMillis(50).toNanos())));
            } catch (InterruptedException failure) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted while waiting for CloudFormation signals", failure);
            }
        }
        return data;
    }

    private List<S3Object> signalVersions(String bucket) {
        List<S3Object> versions = new ArrayList<>();
        S3Service.ListVersionsResult page;
        String keyMarker = null;
        String versionMarker = null;
        do {
            page = s3.listObjectVersions(bucket, "signals", null, 1000, keyMarker, versionMarker);
            page.versions().stream().filter(object -> "signals".equals(object.getKey())).forEach(versions::add);
            keyMarker = page.nextKeyMarker();
            versionMarker = page.nextVersionIdMarker();
        } while (page.isTruncated());
        // The persisted S3 sequencer orders writes even within one timestamp millisecond.
        versions.sort(Comparator.comparing(object -> object.getEventSequencer() == null
                ? BigInteger.ZERO : new BigInteger(object.getEventSequencer(), 16)));
        return versions;
    }

    private static boolean validSignal(JsonNode signal) {
        return signal != null && signal.isObject()
                && List.of("Status", "UniqueId", "Data", "Reason").stream()
                .allMatch(name -> signal.has(name) && signal.get(name).isTextual())
                && !signal.get("UniqueId").textValue().isEmpty()
                && Set.of("SUCCESS", "FAILURE").contains(signal.get("Status").textValue());
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        // Changed properties fail before mutation; unchanged properties retain their result.
        return true;
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    private static AwsException timedOut(int timeout, int required, int observed) {
        return invalid("WaitCondition timed out after " + timeout + " seconds: received "
                + observed + " of " + required + " required unique success signals.");
    }
}
