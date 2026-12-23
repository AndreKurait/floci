package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Map;

/** The body of AssociateIdentityProviderConfig. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record AssociateIdentityProviderConfigRequest(
        OidcIdentityProviderConfig oidc,
        Map<String, String> tags,
        String clientRequestToken
) {}
