package io.floci.aws.services.s3;

import io.floci.aws.testutil.S3OnlySessions;
import io.floci.aws.testutil.S3OnlySessions.Credential;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * S3's own signature checks, the header signature and POST policy checks, still verify a session Floci minted for its
 * backends' S3 calls, which IamEnforcementFilter then holds to its scope; and every ordinary key and session.
 */
class S3VerificationSecretLookupTest {

    @Test
    void s3sOwnSignatureCheckVerifiesEveryKindOfSession() {
        S3OnlySessions.Fixture fixture = S3OnlySessions.create();
        for (Credential credential : fixture.s3Only()) {
            assertEquals(credential.secretAccessKey(), S3PostPolicySigner.resolveSecretKey(fixture.iam(),
                    credential.accessKeyId(), credential.sessionToken()).orElseThrow(), credential.name());
        }
        for (Credential credential : fixture.ordinary()) {
            assertEquals(credential.secretAccessKey(), S3PostPolicySigner.resolveSecretKey(fixture.iam(),
                    credential.accessKeyId(), credential.sessionToken()).orElseThrow(), credential.name());
        }
    }
}
