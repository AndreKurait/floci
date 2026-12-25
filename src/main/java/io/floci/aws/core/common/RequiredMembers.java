package io.floci.aws.core.common;

import io.floci.aws.core.common.SmithyValidationErrors.Violations;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.function.Predicate;

/**
 * Refuses a request that leaves out a member its operation requires, or gives it as null, as AWS's validation layer
 * does before the operation runs: "1 validation error detected: Value null at 'applicationName' failed to satisfy
 * constraint: Member must not be null". The members come from {@link AwsSdkActions}, which reads them from AWS's models.
 *
 * @param service   the service as {@link AwsSdkActions} names it, such as {@code kinesisanalyticsv2}
 * @param errorCode the code the service answers a validation error with
 * @param form      whether the service writes the value, {@code null}, beside the member
 * @param camelCase whether the service's requests spell a member with a lower first letter
 */
public record RequiredMembers(String service, String errorCode, Violations form, boolean camelCase) {

    /** {@code request}, once it has every member {@code operation} requires. */
    public JsonNode checked(String operation, JsonNode request) {
        check(operation, request::hasNonNull);
        return request;
    }

    /** Refuses a request to {@code operation} when {@code given} lacks a required member, naming every one it lacks. */
    public void check(String operation, Predicate<String> given) {
        List<String> members = AwsSdkActions.requiredMembers(service, ApiShapeConverter.lowerFirst(operation));
        if (members == null) {
            throw new IllegalArgumentException(service + " has no operation " + operation);
        }
        List<String> violations = members.stream()
                .filter(member -> !given.test(camelCase ? ApiShapeConverter.lowerFirst(member) : member))
                .map(member -> form.notNull(ApiShapeConverter.lowerFirst(member)))
                .toList();
        if (!violations.isEmpty()) {
            throw SmithyValidationErrors.exception(errorCode, violations);
        }
    }
}
