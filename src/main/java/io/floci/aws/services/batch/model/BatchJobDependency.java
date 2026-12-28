package io.floci.aws.services.batch.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** An entry of a job's {@code dependsOn}: another job, by its ID, and for array jobs how the two arrays relate. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public class BatchJobDependency {
    private String jobId;
    private String type;

    public BatchJobDependency() {
    }

    public BatchJobDependency(String jobId, String type) {
        this.jobId = jobId;
        this.type = type;
    }

    public String getJobId() {
        return jobId;
    }

    public void setJobId(String jobId) {
        this.jobId = jobId;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }
}
