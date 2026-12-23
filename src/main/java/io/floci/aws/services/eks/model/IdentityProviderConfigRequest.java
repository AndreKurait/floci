package io.floci.aws.services.eks.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.quarkus.runtime.annotations.RegisterForReflection;

/** The body of DescribeIdentityProviderConfig and DisassociateIdentityProviderConfig. */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record IdentityProviderConfigRequest(IdentityProviderConfig identityProviderConfig, String clientRequestToken) {

    /** An identity provider of a cluster by its type, of which {@code oidc} is the only one, and its name. */
    @RegisterForReflection
    @JsonIgnoreProperties(ignoreUnknown = true)
    public record IdentityProviderConfig(String type, String name) {

        public static final String OIDC = "oidc";

        public static IdentityProviderConfig oidc(String name) {
            return new IdentityProviderConfig(OIDC, name);
        }
    }
}
