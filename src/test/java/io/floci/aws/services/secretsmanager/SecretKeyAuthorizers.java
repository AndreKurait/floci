package io.floci.aws.services.secretsmanager;

import io.floci.aws.services.secretsmanager.model.Secret;
import org.mockito.ArgumentMatchers;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@link SecretKeyAuthorizer}s for tests of the services that read secrets through one. */
public final class SecretKeyAuthorizers {

    private SecretKeyAuthorizers() {
    }

    /** A mock describing every secret asked for as the one with that ARN. */
    public static SecretsManagerService describedSecrets() {
        SecretsManagerService secrets = mock(SecretsManagerService.class);
        when(secrets.describeSecret(ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(described -> {
            Secret secret = new Secret();
            secret.setArn(described.getArgument(0));
            return secret;
        });
        return secrets;
    }

    /** One that reads the secrets of {@code secrets}, a mock or not, for any caller. */
    public static SecretKeyAuthorizer unchecked(SecretsManagerService secrets) {
        SecretKeyAuthorizer keys = mock(SecretKeyAuthorizer.class);
        when(keys.getSecretValue(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(),
                ArgumentMatchers.any(), ArgumentMatchers.any())).thenAnswer(read -> secrets.getSecretValue(
                        read.getArgument(1), read.getArgument(2), read.getArgument(3), read.getArgument(4)));
        return keys;
    }
}
