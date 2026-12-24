package io.floci.aws.services.cognito;

import java.util.List;
import java.util.Map;

/**
 * Access tokens of an authorization-code grant with the given scopes. The grant's own step mints them with
 * {@link CognitoService#accessAndIdTokens}; a test gets the same tokens without a browser sign-in, which
 * InitiateAuth never gives: its tokens carry no scopes.
 */
final class CognitoOpenIdTokens {

    private CognitoOpenIdTokens() {
    }

    static String accessToken(CognitoService service, String poolId, String clientId, String username,
                              List<String> scopes) {
        Map<String, Object> tokens = service.accessAndIdTokens(service.adminGetUser(poolId, username),
                service.describeUserPool(poolId), service.describeUserPoolClient(clientId), null, null, scopes,
                System.currentTimeMillis() / 1000L);
        return (String) tokens.get("AccessToken");
    }
}
