package io.floci.aws.services.sagemaker.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** What SageMaker keeps of the resources a name of the caller's choosing tells apart in an account and Region. */
@RegisterForReflection
public final class SageMakerNamedEntities {
    private SageMakerNamedEntities() {
    }

    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public static class NamedResource {
        public String name;
        public String arn;
        public long creationTime;
        public long lastModifiedTime;
        public Map<String, String> tags = new LinkedHashMap<>();
    }

    @RegisterForReflection
    public static class NotebookInstance extends NamedResource {
        public String status;
        public String networkInterfaceId;
        /** What the request gave or the service defaulted, under the names DescribeNotebookInstance gives it. */
        public Map<String, Object> settings = new LinkedHashMap<>();
    }

    @RegisterForReflection
    public static class NotebookLifecycleConfig extends NamedResource {
        public List<Map<String, Object>> onCreate;
        public List<Map<String, Object>> onStart;
    }

    @RegisterForReflection
    public static class CodeRepository extends NamedResource {
        public Map<String, Object> gitConfig = new LinkedHashMap<>();
    }

    @RegisterForReflection
    public static class ModelPackageGroup extends NamedResource {
        public String description;
        public Map<String, Object> managedConfiguration;
        /** The resource policy, as it was given. */
        public String policy;
    }
}
