package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/**
 * An OIDC identity provider of a cluster, as DescribeIdentityProviderConfig returns it and its cluster keeps it. A
 * request to associate one gives the members from {@code issuerUrl} to {@code requiredClaims} and the name.
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record OidcIdentityProviderConfig(
        String identityProviderConfigName,
        String identityProviderConfigArn,
        String clusterName,
        String issuerUrl,
        String clientId,
        String usernameClaim,
        String usernamePrefix,
        String groupsClaim,
        String groupsPrefix,
        Map<String, String> requiredClaims,
        Map<String, String> tags,
        String status
) {

    /** This one, as a request gives it, associated with {@code cluster} under {@code arn}. */
    public OidcIdentityProviderConfig associated(String cluster, String arn, Map<String, String> tags) {
        return new OidcIdentityProviderConfig(identityProviderConfigName, arn, cluster, issuerUrl, clientId,
                usernameClaim, usernamePrefix, groupsClaim, groupsPrefix, requiredClaims,
                tags == null ? Map.of() : Map.copyOf(tags), "ACTIVE");
    }

    public OidcIdentityProviderConfig withTags(Map<String, String> tags) {
        return new OidcIdentityProviderConfig(identityProviderConfigName, identityProviderConfigArn, clusterName,
                issuerUrl, clientId, usernameClaim, usernamePrefix, groupsClaim, groupsPrefix, requiredClaims,
                Map.copyOf(tags), status);
    }
}
