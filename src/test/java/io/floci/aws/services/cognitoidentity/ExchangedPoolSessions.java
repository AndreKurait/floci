package io.floci.aws.services.cognitoidentity;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IdentityPoolSessions;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

/** Opens identities' sessions by the exchange STS routes a pool's token to, without STS's handler around it. */
public final class ExchangedPoolSessions implements IdentityPoolSessions {

    private final Supplier<CognitoIdentityCredentials> credentials;

    public ExchangedPoolSessions(Supplier<CognitoIdentityCredentials> credentials) {
        this.credentials = credentials;
    }

    @Override
    public Optional<Session> open(String roleArn, String token, boolean guest) {
        try {
            CognitoIdentityCredentials.Credentials issued = credentials.get().assumeRole(token, roleArn,
                    "CognitoIdentityCredentials", 3600, null, List.of(), 0, Map.of(), true);
            return Optional.of(new Session(issued.accessKeyId(), issued.secretKey(), issued.sessionToken(),
                    issued.expiration()));
        } catch (AwsException refused) {
            return Optional.empty();
        }
    }

    @Override
    public boolean opened(String accessKeyId) {
        return false;
    }
}
