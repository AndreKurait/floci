package io.floci.aws.services.sagemaker.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

@RegisterForReflection
public final class SageMakerEntities {
    private SageMakerEntities() {
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ModelResource {
        public String modelName;
        public String modelArn;
        public Map<String, Object> primaryContainer = new LinkedHashMap<>();
        public List<Map<String, Object>> containers = new ArrayList<>();
        public String executionRoleArn;
        /** The {@code VpcConfig} the request gave; null for none. */
        public Map<String, Object> vpcConfig;
        /** The other members the request gave, which change nothing for the endpoint's container. */
        public Map<String, Object> settings = new LinkedHashMap<>();
        public long creationTime;
        public String region;
        public String accountId;
        public Map<String, String> tags = new LinkedHashMap<>();
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class EndpointConfigResource {
        public String endpointConfigName;
        public String endpointConfigArn;
        public List<Map<String, Object>> productionVariants = new ArrayList<>();
        /** The other members the request gave, which change nothing for the endpoint's container. */
        public Map<String, Object> settings = new LinkedHashMap<>();
        public long creationTime;
        public String region;
        public String accountId;
        public Map<String, String> tags = new LinkedHashMap<>();
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class EndpointResource {
        public String endpointName;
        public String endpointArn;
        public String endpointConfigName;
        public String endpointStatus;
        public String failureReason;
        public long creationTime;
        public long lastModifiedTime;
        public String region;
        public String accountId;
        public String containerId;
        public String invokeHost;
        public int invokePort;
        // Bumped every time a start (create or update) is kicked off; a start worker only
        // persists its result while it is still the current one for this endpoint, so a
        // superseding update or a delete does not get overwritten by a stale worker finishing
        // late.
        public long generation;
        public Map<String, String> tags = new LinkedHashMap<>();
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class TrainingJobResource {
        public String trainingJobName;
        public String trainingJobArn;
        /** The execution role the job was created with, the identity its image is pulled with. */
        public String roleArn;
        public String trainingJobStatus;
        public String secondaryStatus;
        public String failureReason;
        public long creationTime;
        public long trainingStartTime;
        public long trainingEndTime;
        public String region;
        public String accountId;
        public Map<String, Object> algorithmSpecification = new LinkedHashMap<>();
        public List<Map<String, Object>> inputDataConfig = new ArrayList<>();
        public Map<String, Object> outputDataConfig = new LinkedHashMap<>();
        public Map<String, Object> resourceConfig = new LinkedHashMap<>();
        public Map<String, Object> stoppingCondition = new LinkedHashMap<>();
        /** The {@code VpcConfig} the request gave; null for none. */
        public Map<String, Object> vpcConfig;
        public Map<String, String> hyperParameters = new LinkedHashMap<>();
        public String modelArtifactsS3ModelArtifacts;
        public String containerId;
        public Map<String, String> tags = new LinkedHashMap<>();
    }
}
