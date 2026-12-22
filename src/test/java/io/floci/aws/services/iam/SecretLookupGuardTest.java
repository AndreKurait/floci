package io.floci.aws.services.iam;

import io.floci.aws.testutil.S3OnlySessions;
import io.floci.aws.testutil.S3OnlySessions.Credential;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A credential Floci mints for one service's calls alone has a secret only for that service's own signature checks
 * ({@link IamService#findSecretKeyForVerification}): a session for its backends' S3 calls for S3's, and a service-call
 * key for SNS's. Every other lookup answers it as a key IAM does not know, so no other verifier takes it for its
 * holder's identity. Ordinary keys and sessions are found by every lookup.
 */
class SecretLookupGuardTest {

    /**
     * Every class outside IAM that looks up a secret, and which lookup it may use. A verifier of another service
     * uses the general lookups, which refuse the credentials minted for one service alone; only a service's own
     * signature checks use the scoped lookup, naming the service a request is signed for.
     */
    private static final Map<String, String> CALLERS = new TreeMap<>(Map.ofEntries(
            Map.entry("core/common/SigV4HeaderSignatureFilter.java", "both"),
            Map.entry("core/common/auth/SigV4HttpRequestAuthenticator.java", "general"),
            Map.entry("core/common/auth/SigV4RequestValidator.java", "general"),
            Map.entry("services/apigateway/ExecuteApiSigV4Authorizer.java", "general"),
            Map.entry("services/appsync/graphql/auth/IamAuthValidator.java", "general"),
            Map.entry("services/ec2instanceconnect/InstanceConnectTunnelHandler.java", "general"),
            Map.entry("services/eks/EksTokenValidator.java", "general"),
            Map.entry("services/redshift/proxy/RedshiftRoleAccess.java", "general"),
            Map.entry("services/s3/PreSignedUrlFilter.java", "scoped"),
            Map.entry("services/s3/PreSignedUrlGenerator.java", "scoped"),
            Map.entry("services/s3/S3PostPolicySigner.java", "scoped"),
            Map.entry("services/s3/S3Service.java", "scoped"),
            Map.entry("services/ssm/SsmChannelAuthentication.java", "general"),
            Map.entry("services/ssmmessages/ChannelAuthentication.java", "general")));

    private static final Pattern GENERAL = Pattern.compile("\\.findSecretKey(InAnyAccount)?\\(");
    private static final Pattern SCOPED = Pattern.compile("\\.findSecretKeyForVerification\\(");

    @Test
    void aSessionMintedForABackendsS3CallsHasNoSecretOutsideS3sOwnChecks() {
        S3OnlySessions.Fixture fixture = S3OnlySessions.create();
        IamService iam = fixture.iam();
        for (Credential credential : fixture.s3Only()) {
            assertTrue(iam.findSecretKey(credential.accessKeyId()).isEmpty(), credential.name());
            assertTrue(iam.findSecretKey(credential.accessKeyId(), credential.sessionToken()).isEmpty(),
                    credential.name());
            assertTrue(iam.findSecretKeyInAnyAccount(credential.accessKeyId(), credential.sessionToken()).isEmpty(),
                    credential.name());
            assertEquals(credential.secretAccessKey(), iam.findSecretKeyForVerification(credential.accessKeyId(),
                    credential.sessionToken(), "s3").orElseThrow(), credential.name());
            // Still a credential IAM holds, which the filter decides as S3 alone.
            assertTrue(iam.isKnownAccessKey(credential.accessKeyId()), credential.name());
        }
    }

    @Test
    void anOrdinaryKeyOrSessionIsFoundByEveryLookup() {
        S3OnlySessions.Fixture fixture = S3OnlySessions.create();
        IamService iam = fixture.iam();
        for (Credential credential : fixture.ordinary()) {
            assertEquals(credential.secretAccessKey(),
                    iam.findSecretKey(credential.accessKeyId(), credential.sessionToken()).orElseThrow());
            assertEquals(credential.secretAccessKey(), iam.findSecretKeyInAnyAccount(credential.accessKeyId(),
                    credential.sessionToken()).orElseThrow().secretAccessKey());
            assertEquals(credential.secretAccessKey(), iam.findSecretKeyForVerification(credential.accessKeyId(),
                    credential.sessionToken(), "s3").orElseThrow());
        }
        assertEquals(fixture.roleSession().secretAccessKey(),
                iam.findSecretKey(fixture.roleSession().accessKeyId()).orElseThrow());
    }

    /**
     * A service-call key verifies only for the service its calls are signed for, with no session token: every general
     * lookup, and the scoped one for any other service or with a token, finds nothing. It is no key IAM holds either,
     * and once retired it verifies nowhere.
     */
    @Test
    void aServiceCallKeyVerifiesOnlyForTheServiceItCallsAndWithNoToken() {
        S3OnlySessions.Fixture fixture = S3OnlySessions.create();
        IamService iam = fixture.iam();
        Credential key = fixture.serviceCall();

        assertTrue(iam.findSecretKey(key.accessKeyId()).isEmpty());
        assertTrue(iam.findSecretKey(key.accessKeyId(), null).isEmpty());
        assertTrue(iam.findSecretKeyInAnyAccount(key.accessKeyId(), null).isEmpty());
        assertEquals(key.secretAccessKey(),
                iam.findSecretKeyForVerification(key.accessKeyId(), null, "sns").orElseThrow());
        assertTrue(iam.findSecretKeyForVerification(key.accessKeyId(), null, "s3").isEmpty());
        assertTrue(iam.findSecretKeyForVerification(key.accessKeyId(), null, "sts").isEmpty());
        assertTrue(iam.findSecretKeyForVerification(key.accessKeyId(), "a-token", "sns").isEmpty());
        assertTrue(iam.findSecretKeyForVerification(key.accessKeyId(), "", "sns").isEmpty());
        assertFalse(iam.isKnownAccessKey(key.accessKeyId()));

        iam.retireServiceCallKey(key.accessKeyId());

        assertTrue(iam.findSecretKeyForVerification(key.accessKeyId(), null, "sns").isEmpty());
    }

    /** A session minted for S3's checks alone verifies for no other service through the scoped lookup either. */
    @Test
    void aSessionMintedForS3VerifiesForNoOtherServiceThroughTheScopedLookup() {
        S3OnlySessions.Fixture fixture = S3OnlySessions.create();
        for (Credential credential : fixture.s3Only()) {
            assertTrue(fixture.iam().findSecretKeyForVerification(credential.accessKeyId(),
                    credential.sessionToken(), "sns").isEmpty(), credential.name());
        }
    }

    /**
     * A new caller of a secret lookup has to be classified here, so that a later verifier cannot take a credential
     * minted for one service's calls for an identity unnoticed, and only a service's own checks use the scoped lookup.
     */
    @Test
    void everySecretLookupCallerIsClassified() throws IOException {
        Path root = Path.of("src/main/java/io/floci/aws");
        Map<String, String> found = new TreeMap<>();
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(path -> path.toString().endsWith(".java")).toList()) {
                String relative = root.relativize(file).toString().replace('\\', '/');
                if (relative.equals("services/iam/IamService.java")) {
                    continue;
                }
                String text = Files.readString(file);
                boolean general = calls(GENERAL, text);
                boolean scoped = calls(SCOPED, text);
                if (general || scoped) {
                    found.put(relative, general && scoped ? "both" : scoped ? "scoped" : "general");
                }
            }
        }
        assertEquals(CALLERS, found);
    }

    /** Whether {@code text} calls the lookup outside a comment line. */
    private static boolean calls(Pattern lookup, String text) {
        for (String line : text.split("\n")) {
            String trimmed = line.trim();
            if (trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")) {
                continue;
            }
            Matcher matcher = lookup.matcher(line);
            if (matcher.find()) {
                return true;
            }
        }
        return false;
    }
}
