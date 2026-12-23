package io.floci.aws.services.apigateway.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.List;
import java.util.regex.Pattern;
import java.util.regex.PatternSyntaxException;

@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Authorizer {
    private String id;
    private String name;
    private String type; // TOKEN, REQUEST, COGNITO_USER_POOLS
    private String authorizerUri;
    private String authorizerCredentials;
    private String identitySource;
    private String identityValidationExpression;
    private String authType; // customer-defined, carried by OpenAPI imports and exports
    private String authorizerResultTtlInSeconds;
    private List<String> providerARNs; // COGNITO_USER_POOLS

    public Authorizer() {}

    public String getId() { return id; }
    public void setId(String id) { this.id = id; }

    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    public String getAuthorizerUri() { return authorizerUri; }
    public void setAuthorizerUri(String authorizerUri) { this.authorizerUri = authorizerUri; }

    public String getAuthorizerCredentials() { return authorizerCredentials; }
    public void setAuthorizerCredentials(String credentials) { this.authorizerCredentials = credentials; }

    public String getIdentitySource() { return identitySource; }
    public void setIdentitySource(String identitySource) { this.identitySource = identitySource; }

    public String getIdentityValidationExpression() { return identityValidationExpression; }
    public void setIdentityValidationExpression(String expression) { this.identityValidationExpression = expression; }

    /** Whether {@code identity} matches the validation expression, if there is one: a token, or a user pool's audience. */
    public boolean acceptsIdentity(String identity) {
        if (identityValidationExpression == null || identityValidationExpression.isEmpty()) {
            return true;
        }
        try {
            return identity != null && Pattern.matches(identityValidationExpression, identity);
        } catch (PatternSyntaxException e) {
            return false;
        }
    }

    public String getAuthType() { return authType; }
    public void setAuthType(String authType) { this.authType = authType; }

    public String getAuthorizerResultTtlInSeconds() { return authorizerResultTtlInSeconds; }
    public void setAuthorizerResultTtlInSeconds(String ttl) { this.authorizerResultTtlInSeconds = ttl; }

    public List<String> getProviderARNs() { return providerARNs; }
    public void setProviderARNs(List<String> providerARNs) { this.providerARNs = providerARNs; }
}
