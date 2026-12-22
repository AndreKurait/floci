package io.floci.aws.services.eks;

import io.floci.aws.testutil.S3OnlySessions;
import io.floci.aws.testutil.S3OnlySessions.Credential;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The EKS token webhook verifies a token's signature with the key's secret and then maps the key to a Kubernetes
 * identity itself. A session Floci minted for its backends' S3 calls is no identity here: its token is refused, as
 * one of a key IAM does not know, while an ordinary key's and role session's are accepted.
 */
class EksTokenValidatorS3OnlySessionTest {

    @Test
    void aTokenSignedWithAnS3OnlySessionIsRefusedAndAnOrdinaryOneAccepted() throws Exception {
        S3OnlySessions.Fixture fixture = S3OnlySessions.create();
        EksTokenValidator validator = new EksTokenValidator(fixture.iam());
        for (Credential credential : fixture.restricted()) {
            assertFalse(validator.validate(token(credential), "demo"), credential.name());
        }
        for (Credential credential : fixture.ordinary()) {
            assertTrue(validator.validate(token(credential), "demo"), credential.name());
        }
    }

    private static String token(Credential credential) throws Exception {
        return SigV4TokenTestHelper.createEksToken("demo", credential.accessKeyId(), credential.secretAccessKey(),
                Instant.now(), 60, credential.sessionToken());
    }
}
