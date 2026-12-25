package io.floci.aws.services.opensearch;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.iam.ResourcePolicyProvider;
import io.floci.aws.services.opensearch.model.Domain;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Supplies a domain's access policy, its {@code AccessPolicies}, to IAM policy evaluation, for the domain's
 * subresources alone: "resource-based policies only apply to the domain's subresources, not the domain itself", and
 * "Accessing the configuration API requires an identity-based policy" (OpenSearch Service developer guide, Identity
 * and Access Management). A subresource is what the domain's own host serves, named by the domain's ARN and the
 * request's path; a request to the configuration API names the domain's ARN alone.
 *
 * <p>An Allow grants nothing where the guide says the service does not read what it names: {@code NotPrincipal}, a
 * condition on {@code aws:PrincipalTag}, and on {@code aws:SourceIp} for a domain in a VPC ("If you enabled VPC access
 * for your domain, you can't configure an IP-based policy"). A Deny that names one is evaluated as it is written.
 */
@ApplicationScoped
public class OpenSearchResourcePolicyProvider implements ResourcePolicyProvider {

    private static final String SERVICE = "es";
    private static final String PRINCIPAL_TAG = "aws:principaltag/";
    private static final String SOURCE_IP = "aws:sourceip";

    private final OpenSearchService domains;
    private final ObjectMapper objectMapper;

    @Inject
    public OpenSearchResourcePolicyProvider(OpenSearchService domains, ObjectMapper objectMapper) {
        this.domains = domains;
        this.objectMapper = objectMapper;
    }

    @Override
    public List<ResourcePolicy> getResourcePolicies(String credentialScope, String resourceArn) {
        return domainOfSubresource(resourceArn).map(domainArn -> {
            String owner = AwsArnUtils.parse(domainArn).accountId();
            return List.of(new ResourcePolicy(domains.findDomainForAccount(owner, domainArn).map(this::policyOf)
                    .orElse(null), owner));
        }).orElse(List.of());
    }

    /** The ARN of the domain {@code resourceArn} is a subresource of; empty for a domain itself and anything else. */
    private static Optional<String> domainOfSubresource(String resourceArn) {
        return ResourcePolicyProvider.regionalArn(resourceArn, SERVICE)
                .map(AwsArnUtils.Arn::resource)
                .filter(resource -> resource.startsWith(OpenSearchResourceType.DOMAIN.prefix()))
                .map(resource -> resource.indexOf('/', OpenSearchResourceType.DOMAIN.prefix().length()))
                .filter(path -> path > 0)
                .map(path -> resourceArn.substring(0, resourceArn.length()
                        - AwsArnUtils.parse(resourceArn).resource().length() + path));
    }

    /**
     * The domain's policy without the statements that grant nothing; null for a domain that has none. A policy that
     * can't be read is thrown: it could deny the request.
     */
    private String policyOf(Domain domain) {
        String document = domain.getAccessPolicies();
        if (document == null || document.isBlank()) {
            return null;
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(document);
        } catch (JacksonException e) {
            throw new IllegalStateException("The access policy of " + domain.getArn() + " is not JSON", e);
        }
        if (!(root instanceof ObjectNode policy)) {
            throw new IllegalStateException("The access policy of " + domain.getArn() + " is not a JSON object");
        }
        JsonNode statements = policy.path("Statement");
        ArrayNode kept = objectMapper.createArrayNode();
        for (JsonNode statement : statements.isArray() ? statements : List.of(statements)) {
            if (statement.isObject() && !grantsNothing(statement, domain.getVpcOptions() != null)) {
                kept.add(statement);
            }
        }
        policy.set("Statement", kept);
        return objectMapper.writeValueAsString(policy);
    }

    private static boolean grantsNothing(JsonNode statement, boolean inVpc) {
        if (!"Allow".equals(statement.path("Effect").asString(null))) {
            return false;
        }
        return statement.has("NotPrincipal") || statement.path("Condition").values().stream()
                .flatMap(compared -> compared.propertyNames().stream())
                .map(key -> key.toLowerCase(Locale.ROOT))
                .anyMatch(key -> key.startsWith(PRINCIPAL_TAG) || inVpc && key.equals(SOURCE_IP));
    }
}
