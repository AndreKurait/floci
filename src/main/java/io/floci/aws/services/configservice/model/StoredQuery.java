package io.floci.aws.services.configservice.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import io.quarkus.runtime.annotations.RegisterForReflection;

@RegisterForReflection
@JsonInclude(JsonInclude.Include.NON_NULL)
@JsonIgnoreProperties(ignoreUnknown = true)
public record StoredQuery(
        @JsonProperty("QueryId") String queryId,
        @JsonProperty("QueryArn") String queryArn,
        @JsonProperty("QueryName") String queryName,
        @JsonProperty("Description") String description,
        @JsonProperty("Expression") String expression) {

    /** As ListStoredQueries gives it, whose StoredQueryMetadata has no expression. */
    public StoredQuery withoutExpression() {
        return new StoredQuery(queryId, queryArn, queryName, description, null);
    }
}
