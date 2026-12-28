package io.floci.aws.services.batch;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.batch.model.BatchJobDependency;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;

/**
 * The jobs that a job waits for, which its {@code dependsOn} names.
 *
 * @see <a href="https://docs.aws.amazon.com/batch/latest/userguide/job_dependencies.html">Job dependencies</a>
 * @see <a href="https://docs.aws.amazon.com/batch/latest/userguide/array_jobs.html">Array jobs</a>
 */
final class BatchJobDependencies {

    /** "A job can depend upon a maximum of 20 jobs." */
    private static final int MAX_DEPENDENCIES = 20;
    private static final String N_TO_N = "N_TO_N";
    private static final String SEQUENTIAL = "SEQUENTIAL";

    private BatchJobDependencies() {
    }

    /**
     * Reads the {@code dependsOn} of a SubmitJob request.
     *
     * @param arraySize the size of the job that is submitted, null for one that is no array
     * @param jobs the job of an ID, empty for one that the caller's account and Region do not have
     */
    static List<BatchJobDependency> read(JsonNode listed, Integer arraySize,
                                         Function<String, Optional<BatchJob>> jobs) {
        if (listed.isMissingNode() || listed.isNull()) {
            return List.of();
        }
        if (!listed.isArray()) {
            throw refused("dependsOn must be a list");
        }
        if (listed.size() > MAX_DEPENDENCIES) {
            throw refused("dependsOn can have at most " + MAX_DEPENDENCIES + " jobs");
        }
        List<BatchJobDependency> read = new ArrayList<>(listed.size());
        for (JsonNode entry : listed) {
            BatchJobDependency dependency = new BatchJobDependency(text(entry, "jobId"), text(entry, "type"));
            require(dependency, arraySize, jobs);
            read.add(dependency);
        }
        return read;
    }

    private static void require(BatchJobDependency dependency, Integer arraySize,
                                Function<String, Optional<BatchJob>> jobs) {
        String type = dependency.getType();
        if (type != null && !Set.of(N_TO_N, SEQUENTIAL).contains(type)) {
            throw refused("dependsOn.type must be N_TO_N or SEQUENTIAL: " + type);
        }
        if (dependency.getJobId() == null) {
            if (!SEQUENTIAL.equals(type)) {
                throw refused("dependsOn.jobId is required without the type SEQUENTIAL");
            }
            if (arraySize == null) {
                throw refused("A dependency of type SEQUENTIAL without a jobId is for array jobs");
            }
            return;
        }
        BatchJob awaited = jobs.apply(dependency.getJobId())
                .orElseThrow(() -> refused("Job in dependsOn not found: " + dependency.getJobId()));
        if (N_TO_N.equals(type) && (arraySize == null || awaited.getArraySize() == null
                || awaited.getArraySize() < arraySize)) {
            throw refused("A dependency of type N_TO_N is for an array job on another one with a child for each of its "
                    + "own: " + dependency.getJobId());
        }
    }

    /**
     * The IDs of the jobs that {@code job} itself waits for. The child of an array waits for the job a dependency
     * names, for the child with its own index of an {@code N_TO_N} one, and for the child before it with a
     * {@code SEQUENTIAL} one that names no job.
     */
    static List<String> awaitedBy(BatchJob job) {
        List<String> awaited = new ArrayList<>();
        for (BatchJobDependency dependency : job.getDependsOn()) {
            if (dependency.getJobId() == null) {
                if (job.getArrayIndex() > 0) {
                    awaited.add(childId(job.getArrayJobId(), job.getArrayIndex() - 1));
                }
            } else {
                awaited.add(N_TO_N.equals(dependency.getType())
                        ? childId(dependency.getJobId(), job.getArrayIndex()) : dependency.getJobId());
            }
        }
        return awaited;
    }

    /** "The array index for the child job is appended to the end of the parent ID". */
    static String childId(String arrayJobId, int index) {
        return arrayJobId + ":" + index;
    }

    private static String text(JsonNode entry, String member) {
        return entry.hasNonNull(member) ? entry.path(member).asString() : null;
    }

    private static AwsException refused(String message) {
        return new AwsException("ClientException", message, 400);
    }
}
