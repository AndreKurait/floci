package io.floci.aws.services.rds.proxy;

import io.floci.aws.core.common.auth.IamAuthTokenAuthorizer;
import io.floci.aws.testutil.S3OnlySessions;
import io.floci.aws.testutil.S3OnlySessions.Credential;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * An RDS IAM authentication token is verified with the signing key's secret. A session Floci minted for its backends'
 * S3 calls signs no database connection: its token is refused, while an ordinary key's and role session's verify.
 */
class RdsSigV4ValidatorS3OnlySessionTest {

    @Test
    void aTokenSignedWithAnS3OnlySessionIsRefusedAndAnOrdinaryOneAccepted() throws Exception {
        S3OnlySessions.Fixture fixture = S3OnlySessions.create();
        IamAuthTokenAuthorizer authorizer = mock(IamAuthTokenAuthorizer.class);
        when(authorizer.refusal(any(), any(), any(), any())).thenReturn(Optional.empty());
        RdsSigV4Validator validator = new RdsSigV4Validator(fixture.iam(), authorizer);
        RdsProxyBinding binding = new RdsProxyBinding("db.example.local", 3307, "us-east-1",
                S3OnlySessions.ACCOUNT, "db-ABCDEFGHIJKL01234", true);
        for (Credential credential : fixture.restricted()) {
            assertFalse(validator.validate(token(credential), "admin", binding), credential.name());
        }
        for (Credential credential : fixture.ordinary()) {
            assertTrue(validator.validate(token(credential), "admin", binding), credential.name());
        }
    }

    private static String token(Credential credential) throws Exception {
        return SigV4TokenTestHelper.createRdsToken("db.example.local", 3307, "admin", credential.accessKeyId(),
                credential.secretAccessKey(), Instant.now().minusSeconds(10), 900, credential.sessionToken());
    }
}
