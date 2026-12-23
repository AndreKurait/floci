package io.floci.aws.services.kinesisanalytics;

import io.floci.aws.core.common.AwsException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Catalog of Managed Service for Apache Flink runtime environments Floci supports, mapping each
 * AWS-shaped {@code RuntimeEnvironment} (e.g. {@code FLINK-1_18}) to the Docker image tag that
 * {@link container.FlinkContainerManager} launches for the JobManager.
 *
 * <p>Modelled on {@code services/opensearch/OpenSearchVersions}: without this map every application
 * would boot whatever {@code apache/flink:1.18} resolved to regardless of the requested
 * {@code RuntimeEnvironment} — a footgun for anyone testing version-specific Flink behaviour. Images
 * are pinned to the {@code major.minor} tag (guaranteed to exist on Docker Hub; e.g.
 * {@code apache/flink:1.18} resolves to a concrete 1.18.x) and to the digest that tag had when it was
 * pinned, so a moved tag does not change the image a runtime starts.
 *
 * <p>Only the {@code FLINK-1_x} runtimes are in scope — they map to a plain Flink JobManager image.
 * The {@code SQL-1_0} and {@code ZEPPELIN-FLINK-*} (Studio) runtimes have no equivalent stock image
 * and are rejected by {@link #validate(String)}.
 */
public final class KinesisAnalyticsRuntimes {

    /** Default runtime when {@code CreateApplication} omits {@code RuntimeEnvironment}. AWS actually
     *  requires the field, so this is only a defensive fallback for {@link #imageFor(String)}. */
    public static final String DEFAULT_RUNTIME = "FLINK-1_20";

    private static final Map<String, String> RUNTIME_TO_IMAGE = new LinkedHashMap<>();

    static {
        // Pinned to major.minor tags — reproducible and guaranteed present on Docker Hub. The set
        // mirrors the runtimes AWS Managed Service for Apache Flink offers: the 2.x line, plus the
        // supported 1.x versions. AWS does not offer FLINK-1_16 / FLINK-1_17, so they are omitted.
        RUNTIME_TO_IMAGE.put("FLINK-2_3", "apache/flink:2.3@sha256:07fd50b9b0d64df6c76ce5144f7fada5ead6b671aea19f16403ab420fcf0765e");
        RUNTIME_TO_IMAGE.put("FLINK-2_2", "apache/flink:2.2@sha256:d0a14088cef3d7d20953145fc592f46660d542fa45b71cdbd8ba76ff49cebbaf");
        RUNTIME_TO_IMAGE.put("FLINK-2_1", "apache/flink:2.1@sha256:2dcc60959de43380aa7f7a47f19b5a352a0879417c098e53e0dc6b4fd517960a");
        RUNTIME_TO_IMAGE.put("FLINK-2_0", "apache/flink:2.0@sha256:81286469dbc9250620d102a04c229bacb1566bbd4079ce079a1edb9287d670ae");
        RUNTIME_TO_IMAGE.put("FLINK-1_20", "apache/flink:1.20@sha256:bd95b21807d755d91285fc704e500b4dc09a87dc1869f212a7a33b805ed9feb0");
        RUNTIME_TO_IMAGE.put("FLINK-1_19", "apache/flink:1.19@sha256:ef40cb959f840a5cdae99f778fa86ac5792bab3cc316556dc2a0a5c4592b2268");
        RUNTIME_TO_IMAGE.put("FLINK-1_18", "apache/flink:1.18@sha256:08c2b6c431e31aa7f019bc96418f97d4b1a17202dffc387bb6e839d29e5ec341");
        RUNTIME_TO_IMAGE.put("FLINK-1_15", "apache/flink:1.15@sha256:784ef6b2701d6ca6d7f83459bb1d6ff918d10364bb446aa2dae4bf7d43bb4507");
    }

    private KinesisAnalyticsRuntimes() {
    }

    /** Runtimes Floci supports, newest-first. */
    public static List<String> supportedRuntimes() {
        return List.copyOf(RUNTIME_TO_IMAGE.keySet());
    }

    /**
     * Pick the image for an application, honouring an optional operator-supplied override that
     * applies to every application regardless of {@code runtimeEnvironment} (private registry mirror,
     * pinned patch). When the override is absent this delegates to {@link #imageFor(String)}.
     */
    public static String resolveImage(Optional<String> override, String runtimeEnvironment) {
        return override.filter(o -> !o.isBlank()).orElseGet(() -> imageFor(runtimeEnvironment));
    }

    /**
     * Docker image to launch for {@code runtimeEnvironment}. Falls back to the default-runtime image
     * only when {@code runtimeEnvironment} is null/blank; unsupported runtimes throw — call
     * {@link #validate(String)} first.
     */
    public static String imageFor(String runtimeEnvironment) {
        if (runtimeEnvironment == null || runtimeEnvironment.isBlank()) {
            return RUNTIME_TO_IMAGE.get(DEFAULT_RUNTIME);
        }
        String image = RUNTIME_TO_IMAGE.get(runtimeEnvironment);
        if (image == null) {
            throw new AwsException("InvalidArgumentException",
                    "Unsupported RuntimeEnvironment: " + runtimeEnvironment
                            + ". Supported: " + RUNTIME_TO_IMAGE.keySet(), 400);
        }
        return image;
    }

    /**
     * Throws {@code InvalidArgumentException} when {@code runtimeEnvironment} is set but not supported.
     * A null/blank value is allowed — callers that accept an omitted value fall back to
     * {@link #DEFAULT_RUNTIME}. (Floci's service requires the field, so blanks are rejected upstream.)
     */
    public static void validate(String runtimeEnvironment) {
        if (runtimeEnvironment == null || runtimeEnvironment.isBlank()) {
            return;
        }
        if (!RUNTIME_TO_IMAGE.containsKey(runtimeEnvironment)) {
            throw new AwsException("InvalidArgumentException",
                    "Unsupported RuntimeEnvironment: " + runtimeEnvironment
                            + ". Supported: " + RUNTIME_TO_IMAGE.keySet(), 400);
        }
    }
}
