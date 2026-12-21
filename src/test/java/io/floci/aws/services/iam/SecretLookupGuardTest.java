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
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A session Floci mints for its own backends' S3 calls has a secret only for S3's own signature checks
 * ({@link IamService#findSecretKeyForS3Verification}); every other lookup answers it as a key IAM does not know, so no
 * other verifier takes it for its holder's identity. Ordinary keys and sessions are found by every lookup.
 */
class SecretLookupGuardTest {

    /**
     * Every class outside IAM that looks up a secret, and which lookup it may use. A verifier of another service
     * uses the general lookups, which refuse the S3-only sessions; only S3's own signature checks use the S3 lookup.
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
            Map.entry("services/s3/PreSignedUrlFilter.java", "s3"),
            Map.entry("services/s3/PreSignedUrlGenerator.java", "s3"),
            Map.entry("services/s3/S3PostPolicySigner.java", "s3"),
            Map.entry("services/s3/S3Service.java", "s3"),
            Map.entry("services/ssm/SsmChannelAuthentication.java", "general"),
            Map.entry("services/ssmmessages/ChannelAuthentication.java", "general")));

    private static final Pattern GENERAL = Pattern.compile("\\.findSecretKey(InAnyAccount)?\\(");
    private static final Pattern S3_ONLY = Pattern.compile("\\.findSecretKeyForS3Verification\\(");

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
            assertEquals(credential.secretAccessKey(), iam.findSecretKeyForS3Verification(credential.accessKeyId(),
                    credential.sessionToken()).orElseThrow(), credential.name());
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
            assertEquals(credential.secretAccessKey(), iam.findSecretKeyForS3Verification(credential.accessKeyId(),
                    credential.sessionToken()).orElseThrow());
        }
        assertEquals(fixture.roleSession().secretAccessKey(),
                iam.findSecretKey(fixture.roleSession().accessKeyId()).orElseThrow());
    }

    /**
     * A new caller of a secret lookup has to be classified here, so that a later verifier cannot take an S3-only
     * session for an identity unnoticed, and only S3's own checks may use the S3 lookup.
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
                boolean s3 = calls(S3_ONLY, text);
                if (general || s3) {
                    found.put(relative, general && s3 ? "both" : s3 ? "s3" : "general");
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
