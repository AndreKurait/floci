package io.floci.aws.core.common;

import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Spells a value a request member carries the way its service spells the member's botocore shape, for the condition
 * keys IAM reads from request members (Route 53 spells a {@code DNSName} as its record names are spelled, so
 * {@code route53:ChangeResourceRecordSetsNormalizedRecordNames} carries the name as AWS normalizes it).
 *
 * <p>Implemented by the service whose shapes have a spelling of their own; looked up lazily by
 * {@code IamConditionContextResolver} through {@code Instance<RequestConditionSpelling>} for the namespace a request
 * is of, so IAM never depends on that service directly. Which keys an action takes, which members carry them and the
 * members' shapes all come from the generated {@code request-condition-keys.json}: a spelling only answers for the
 * shape the table gives, never for a key or an action. A service can also supply the execution defaults it applies
 * to request members through {@link #requestBody}, without changing another namespace's null handling.</p>
 */
public interface RequestConditionSpelling {

    /** The namespace of the requests whose members it spells, as the table names it ({@code route53}). */
    String namespace();

    /** {@code value} as the service spells a member of {@code shape}; {@code value} itself for a shape it does not. */
    String spell(String shape, String value);

    /**
     * The request body with service-owned defaults used during execution. Implementations must preserve the
     * supplied body, returning a copy when a default changes it. The generated table still selects condition keys.
     */
    default JsonNode requestBody(JsonNode body) {
        return body;
    }

    /**
     * What the service takes for {@code member} where a request for {@code action} with the {@code values}, by member,
     * leaves it out, beside what it gives, where it makes a resource with a value the request does not name: a load
     * balancer's listener without a {@code Protocol} is an HTTP one, so it is checked as one, and of several launch
     * templates each named without a {@code Version} is taken in its default one. Empty where the request leaves none
     * out, or the service takes none either.
     */
    default List<String> omitted(String action, String member, Function<String, List<String>> values) {
        return List.of();
    }

    /**
     * The keys a request for {@code action} with {@code body} holds of what the service makes from the whole of it,
     * where no member holds their value: AWS Private CA's describe the certificate it is asked to sign, which its
     * template and its validity decide on besides the signing request. A key a member gives keeps that value.
     */
    default Map<String, List<String>> made(String action, JsonNode body, String partition) {
        return Map.of();
    }

    /**
     * As {@link #made}, for a request sent as a Query form, whose {@code parameters} are read only for an action the
     * service makes keys for: IAM's of an identity provider say who issues what the provider takes.
     */
    default Map<String, List<String>> madeOfForm(String action, Supplier<Map<String, String>> parameters) {
        return Map.of();
    }

    /**
     * The document a member of {@code shape} holds as {@code text}, for a key the table reads from a field of it, where
     * the service encodes that shape its own way (the signed attestation document KMS takes): a missing node for a
     * document the service refuses, which gives no key a value, and empty for any other shape, whose document is JSON.
     */
    default Optional<JsonNode> document(String shape, String text) {
        return Optional.empty();
    }
}
