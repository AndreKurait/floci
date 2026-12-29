package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Per-service handler for the REST tag endpoints that share the {@code /tags/{resourceArn}}
 * path (API Gateway, EventBridge Scheduler, EKS, etc.).
 *
 * <p>A single {@code SharedTagsController} routes all {@code /tags/{arn}} requests and
 * dispatches to the implementation whose {@link #serviceKey()} matches the {@code service}
 * segment of the request ARN ({@code arn:aws:<service>:<region>:<account>:<resource>}).
 *
 * <p>AWS services on this path are not internally consistent in their wire format. Three
 * shape choices are independent:
 * <ul>
 *   <li>{@link #tagsBodyKey()} — the JSON key for the tag payload ({@code "tags"} or
 *       {@code "Tags"}).
 *   <li>{@link #tagsBodyIsList()} — whether the body holds a list of {@code {Key, Value}}
 *       objects rather than a string-to-string map.
 *   <li>{@link #tagKeysQueryName()} — the query parameter name for {@code UntagResource}
 *       ({@code "tagKeys"} or {@code "TagKeys"}). Surprisingly, most services that use
 *       capitalized {@code "Tags"} in the body still use lowercase {@code "tagKeys"} here.
 * </ul>
 * The defaults match the most common AWS shape (lowercase {@code "tags"} map +
 * lowercase {@code "tagKeys"} + POST), which covers ~73 services. EKS and Pipes can use
 * the defaults unmodified; API Gateway shares the same body shape but must override
 * {@link #tagResourceUsesPut()} because AWS defines it with PUT. Handlers whose service
 * deviates on any axis override the relevant method(s) only.
 *
 * <p>Implementations are responsible for parsing their own ARN resource format and raising
 * {@link io.floci.aws.core.common.AwsException} on invalid input.
 */
public interface TagHandler {

    /** The answer AWS is recorded to give a {@code resourceArn} that is no ARN, for the services that name it. */
    String BAD_ARN_SYNTAX = "Invalid input resource arn: bad syntax";

    /**
     * The ARN {@code service} segment this handler responds to (e.g. {@code "apigateway"},
     * {@code "scheduler"}, {@code "eks"}). The {@code SharedTagsController} dispatcher
     * extracts the third colon-separated component of the request ARN and looks up the
     * handler whose {@code serviceKey()} equals that value.
     */
    String serviceKey();

    /**
     * Whether the Resource Groups Tagging API hands this handler every ARN of its service, one the service does not
     * list as a resource included. The service then refuses a resource it doesn't hold with its own error, as on AWS.
     * Defaults to {@code false}: the tagging API keeps the tags of an unlisted ARN itself, which a service needs that
     * holds resources it does not list. A handler that answers {@code true} has to refuse what it doesn't hold.
     */
    default boolean answersForEveryArn() {
        return false;
    }

    /**
     * The message that refuses a {@code resourceArn} which is no ARN, in a request signed for this service. Such a
     * value names no service, so the signature has to. A service overrides it only with an answer AWS is recorded to
     * give, as {@link #BAD_ARN_SYNTAX}.
     */
    default String malformedArnMessage(String value) {
        return "Invalid resource ARN: " + value;
    }

    /**
     * JSON key for the tag payload on {@code TagResource} and {@code ListTagsForResource}.
     * Defaults to lowercase {@code "tags"}. Override to {@code "Tags"} for services whose
     * AWS spec capitalizes the key. EventBridge Scheduler is the only floci-registered
     * handler that overrides today; ~40 other AWS services share the same AWS spec and
     * would also need to override if they were added.
     */
    default String tagsBodyKey() {
        return "tags";
    }

    /**
     * Whether the {@code TagResource} body and {@code ListTagsForResource} response hold a
     * list of {@code {Key, Value}} objects rather than a string-to-string map. Defaults to
     * {@code false} (map). Override to {@code true} for services that use the list shape
     * (EventBridge Scheduler, NetworkManager, Recycle Bin).
     */
    default boolean tagsBodyIsList() {
        return false;
    }

    /**
     * Whether the dispatcher should reject malformed {@code TagResource} and
     * {@code UntagResource} payloads with {@code ValidationException} instead of silently
     * coercing them to a no-op. Defaults to {@code false} for back-compat with the looser
     * parsing that pre-existing handlers have always relied on. AWS-spec-strict services
     * (notably EventBridge Scheduler) override to {@code true}.
     *
     * <p>This is independent of {@link #tagsBodyIsList()}: a future map-shaped handler
     * that needs strict validation can opt in here without flipping the body shape.
     */
    default boolean strictTagValidation() {
        return false;
    }

    /**
     * Checks a {@code TagResource} body as sent, before it is parsed into tags, for a service that refuses a
     * malformed body in words the parsed tags no longer carry (a number given as a tag value, a null value).
     * Throws the service's own error; does nothing by default.
     */
    default void checkTagRequest(String arn, JsonNode request) {
    }

    /** AWS error code used when strict tag payload validation fails. */
    default String tagValidationErrorCode() {
        return "ValidationException";
    }

    /**
     * Whether an {@code UntagResource} request may omit the tag-key query parameter.
     * Defaults to {@code false} so strict handlers retain their existing validation.
     */
    default boolean allowEmptyTagKeys() {
        return false;
    }

    /**
     * Query parameter name for {@code UntagResource}. Defaults to lowercase
     * {@code "tagKeys"}, which matches the great majority of AWS services — including
     * most that use capitalized {@code "Tags"} in the body. Override to {@code "TagKeys"}
     * only for services that capitalize the query parameter as well (EventBridge Scheduler
     * is the lone such service in floci today).
     */
    default String tagKeysQueryName() {
        return "tagKeys";
    }

    /**
     * Whether {@code TagResource} uses {@code PUT /tags/{arn}}. Defaults to {@code false}
     * (POST), matching the great majority of AWS services. Override to {@code true} for
     * services that AWS defines with PUT (notably API Gateway, plus a handful of others).
     * The dispatcher rejects the unused HTTP method with
     * {@code 405 MethodNotAllowedException}.
     */
    default boolean tagResourceUsesPut() {
        return false;
    }

    /**
     * JSON member name for a tag entry's key when {@link #tagsBodyIsList()} is {@code true}.
     * Defaults to {@code "Key"}, matching the great majority of list-shaped AWS services.
     * Override to {@code "key"} for services that lowercase entry members (CodeArtifact).
     */
    default String tagEntryKeyName() {
        return "Key";
    }

    /**
     * JSON member name for a tag entry's value when {@link #tagsBodyIsList()} is {@code true}.
     * Defaults to {@code "Value"}, matching the great majority of list-shaped AWS services.
     * Override to {@code "value"} for services that lowercase entry members (CodeArtifact).
     */
    default String tagEntryValueName() {
        return "Value";
    }

    /** HTTP status for successful path-based TagResource requests. */
    default int tagResourceSuccessStatus() {
        return 204;
    }

    /** HTTP status for successful path-based UntagResource requests. */
    default int untagResourceSuccessStatus() {
        return 204;
    }

    /**
     * Optionally parses the original TagResource body for this exact ARN before the shared
     * parser changes its shape. Empty selects the existing parser; a present empty map is an
     * accepted empty payload. Implementations must be read-only and throw AwsException for
     * their own validation failures. Other resource kinds must return Optional.empty().
     */
    default Optional<Map<String, String>> parseTagResourceBody(String arn, String body) {
        return Optional.empty();
    }

    /** Whether ListTagsForResource answers with the {@code ResourceArn} beside the tags. CloudWatch RUM does. */
    default boolean listsResourceArn() {
        return false;
    }

    /**
     * Whether a successful path-based TagResource or UntagResource answers with the body {@code {}} in place of
     * none. EventBridge Scheduler does. A 204 has no body either way.
     */
    default boolean emptyObjectOnSuccess() {
        return false;
    }

    Map<String, String> listTags(String region, String arn);

    void tagResource(String region, String arn, Map<String, String> tags);

    void untagResource(String region, String arn, List<String> tagKeys);
}
