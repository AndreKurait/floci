package io.floci.aws.services.configservice.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;
import tools.jackson.databind.JsonNode;

/** What remediates the resources that don't comply with a rule. It is kept, and nothing runs its document. */
@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record RemediationConfiguration(
        @JsonProperty("ConfigRuleName") String configRuleName,
        @JsonProperty("TargetType") String targetType,
        @JsonProperty("TargetId") String targetId,
        @JsonProperty("TargetVersion") String targetVersion,
        @JsonProperty("Parameters") JsonNode parameters,
        @JsonProperty("ResourceType") String resourceType,
        @JsonProperty("Automatic") Boolean automatic,
        @JsonProperty("ExecutionControls") JsonNode executionControls,
        @JsonProperty("MaximumAutomaticAttempts") Integer maximumAutomaticAttempts,
        @JsonProperty("RetryAttemptSeconds") Long retryAttemptSeconds,
        @JsonProperty("Arn") String arn) {

    public RemediationConfiguration withArn(String storedArn) {
        return new RemediationConfiguration(configRuleName, targetType, targetId, targetVersion, parameters,
                resourceType, automatic, executionControls, maximumAutomaticAttempts, retryAttemptSeconds, storedArn);
    }
}
