package io.floci.aws.core.common.auth;

import io.floci.aws.core.common.Digests;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testutil.IamServiceTestHelper;
import io.floci.aws.testutil.SigV4TokenTestHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Pins the shared SigV4 crypto primitives against AWS's own published test vector, independent
 * of any one caller's canonical-request shape. SigV4Validator, RdsSigV4Validator, and S3's
 * PreSignedUrlFilter/S3HeaderSignatureFilter each exercise these indirectly through their own
 * request flows; this targets the primitives themselves at their one shared source, and how
 * {@code validate} reads a presigned token's query string: each parameter decoded once, and the
 * canonical query string rebuilt from the decoded values.
 */
class SigV4RequestValidatorTest {

    private static final String SESSION_ACCESS_KEY_ID = "ASIAEXAMPLESESSION01";
    private static final String SESSION_SECRET = "session-secret-key";
    private static final String DSQL_HOST = "abc.dsql.eu-west-1.localhost.floci.io";

    /**
     * Signing-key derivation for AWS's well-known example secret key
     * ("wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLE", date 20150830, us-east-1, iam), the same
     * inputs AWS uses throughout its SigV4 documentation. Expected value cross-checked
     * independently with Python's hmac/hashlib, not derived from this code.
     */
    @Test
    void deriveSigningKeyMatchesAnIndependentlyComputedValue() throws Exception {
        byte[] signingKey = SigV4RequestValidator.deriveSigningKey(
                "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLE", "20150830", "us-east-1", "iam");

        assertEquals("93c91b7c5da17c72120bd321a9833353b5dd75355fe396cc91abc149ad9755b5",
                SigV4RequestValidator.hexEncode(signingKey));
    }

    @Test
    void sha256HexOfEmptyStringIsTheWellKnownConstant() throws Exception {
        // This exact value is also hardcoded in validate()'s canonical request for the empty
        // body ElastiCache/RDS presigned tokens always carry; this pins it independently.
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                Digests.sha256Hex(""));
    }

    @Test
    void hmacSha256IsDeterministicForTheSameKeyAndData() throws Exception {
        byte[] key = "a-secret-key".getBytes(StandardCharsets.UTF_8);

        byte[] first = SigV4RequestValidator.hmacSha256(key, "some data");
        byte[] second = SigV4RequestValidator.hmacSha256(key, "some data");

        assertEquals(SigV4RequestValidator.hexEncode(first), SigV4RequestValidator.hexEncode(second));
    }

    @Test
    void hexEncodeLowercasesAndZeroPadsEachByte() {
        assertEquals("00ff0a", SigV4RequestValidator.hexEncode(new byte[]{0x00, (byte) 0xFF, 0x0A}));
    }

    @Test
    void containsHeaderMatchesAnyOfTheSemicolonSeparatedNames() {
        assertTrue(SigV4RequestValidator.containsHeader("host;x-amz-date;x-amz-content-sha256", "host"));
        assertTrue(SigV4RequestValidator.containsHeader("host;x-amz-date", "x-amz-date"));
        assertFalse(SigV4RequestValidator.containsHeader("host;x-amz-date", "authorization"));
    }

    @Test
    void isSha256HexRequiresExactlySixtyFourHexCharacters() {
        assertTrue(SigV4RequestValidator.isSha256Hex(
                "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"));
        assertFalse(SigV4RequestValidator.isSha256Hex("UNSIGNED-PAYLOAD"));
        assertFalse(SigV4RequestValidator.isSha256Hex("e3b0c442"));
    }

    /**
     * Session tokens are drawn from an alphabet that includes {@code +}, {@code /} and {@code =}
     * (Lambda's execution-role tokens always are), and a presigner writes each of them
     * percent-encoded once. The token has to be decoded exactly once: a second pass turns every
     * {@code +} into a space, and a literal {@code %2B} into a {@code +}, so the issued session no
     * longer matches what the client signed with.
     */
    @ParameterizedTest
    @ValueSource(strings = {
            "IQoJb3JpZ2luX2VjEJr+abc/def+ghi/jkl==",
            "a+b",
            "a/b",
            "a=b",
            "a%2Bb",
            "+/=%2B"
    })
    void validateAcceptsASessionTokenThatTheSignerPercentEncoded(String sessionToken) throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(
                SESSION_ACCESS_KEY_ID, SESSION_SECRET, sessionToken, Instant.now().plusSeconds(3600));
        String token = SigV4TokenTestHelper.createRdsToken("db.example.local", 5432, "app_user",
                SESSION_ACCESS_KEY_ID, SESSION_SECRET, Instant.now().minusSeconds(60), 900, sessionToken);

        assertTrue(validate(iamService, token));
    }

    /**
     * Decoding once also means a token only names the session it carries: one that decodes to the
     * issued session token only after a second pass, or that differs from it by a space where the
     * issued one has a {@code +}, is not that session's token.
     */
    @ParameterizedTest
    @CsvSource({
            "a+b, a b",
            "a+b, a%2Bb",
            "a%2Bb, a+b"
    })
    void validateRefusesASessionTokenOtherThanTheIssuedOne(String issued, String presented) throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithSessionCredential(
                SESSION_ACCESS_KEY_ID, SESSION_SECRET, issued, Instant.now().plusSeconds(3600));
        String token = SigV4TokenTestHelper.createRdsToken("db.example.local", 5432, "app_user",
                SESSION_ACCESS_KEY_ID, SESSION_SECRET, Instant.now().minusSeconds(60), 900, presented);

        assertFalse(validate(iamService, token));
    }

    /**
     * The canonical query string is built from the decoded parameters, each name and value
     * URI-encoded again as SigV4 defines it, not from the bytes on the wire: a credential that
     * travels with literal slashes, or with lowercase hex, is still the credential that was signed.
     */
    @ParameterizedTest
    @ValueSource(strings = {"/", "%2f"})
    void validateBuildsTheCanonicalQueryFromTheDecodedParameters(String slashOnTheWire) throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");
        String token = SigV4TokenTestHelper.createRdsToken("db.example.local", 5432, "app_user",
                "AKIDRDS", "secret-rds", Instant.now().minusSeconds(60), 900);
        String credential = token.replaceFirst("(?s).*(X-Amz-Credential=[^&]*).*", "$1");
        String rewritten = token.replace(credential, credential.replace("%2F", slashOnTheWire));

        assertTrue(validate(iamService, rewritten));
    }

    @Test
    void validateRefusesATokenWhoseParameterValueChangedAfterSigning() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");
        String token = SigV4TokenTestHelper.createRdsToken("db.example.local", 5432, "app user",
                "AKIDRDS", "secret-rds", Instant.now().minusSeconds(60), 900);

        assertFalse(validate(iamService, token.replace("DBUser=app%20user", "DBUser=app%2Buser")));
    }

    @Test
    void validateRefusesATokenSignedForATimeLaterThanTheClockSkewAllows() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDRDS", "secret-rds");
        String later = SigV4TokenTestHelper.createRdsToken("db.example.local", 5432, "app_user",
                "AKIDRDS", "secret-rds", Instant.now().plus(Duration.ofDays(30)), 900);
        String withinSkew = SigV4TokenTestHelper.createRdsToken("db.example.local", 5432, "app_user",
                "AKIDRDS", "secret-rds", Instant.now().plus(Duration.ofMinutes(10)), 900);

        assertFalse(validate(iamService, later));
        assertTrue(validate(iamService, withinSkew));
    }

    @Test
    void validateTakesAnExpiredTokenOnlyWithinTheGraceItIsGiven() throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDDSQL", "secret-dsql");
        String token = SigV4TokenTestHelper.createDsqlToken(DSQL_HOST, "eu-west-1",
                "DbConnectAdmin", "AKIDDSQL", "secret-dsql", Instant.now().minusSeconds(63), 60, null);
        String rawQuery = token.substring(token.indexOf('?') + 1);
        SigV4RequestValidator validator = new SigV4RequestValidator(iamService);

        assertTrue(validateDsql(validator, rawQuery, "DbConnectAdmin", Duration.ofSeconds(5)));
        assertFalse(validateDsql(validator, rawQuery, "DbConnectAdmin", Duration.ZERO));
        assertFalse(validateDsql(validator, rawQuery, "DbConnect", Duration.ofSeconds(5)));
    }

    @Test
    void expiryIsTheTokensDatePlusItsExpiresSeconds() throws Exception {
        Instant signedAt = Instant.parse("2026-10-22T10:15:30Z");
        String token = SigV4TokenTestHelper.createDsqlToken(DSQL_HOST, "eu-west-1",
                "DbConnectAdmin", "AKIDDSQL", "secret-dsql", signedAt, 900, null);

        assertEquals(Optional.of(signedAt.plusSeconds(900)),
                SigV4RequestValidator.expiry(token.substring(token.indexOf('?') + 1)));
    }

    /** A token without a date and an expiry that both parse has no expiry. */
    @ParameterizedTest
    @ValueSource(strings = {
            "X-Amz-Date=20261022T101530Z",
            "X-Amz-Expires=900",
            "X-Amz-Date=20261022T101530Z&X-Amz-Expires=soon",
            "X-Amz-Date=yesterday&X-Amz-Expires=900",
            "X-Amz-Date=20261022T101530Z&X-Amz-Expires=2147483648",
            "X-Amz-Date=20261022T101530Z&X-Amz-Expires=9223372036854775807"})
    void expiryIsEmptyWithoutADateAndAnExpiryThatParse(String rawQuery) {
        assertEquals(Optional.empty(), SigV4RequestValidator.expiry(rawQuery));
    }

    /**
     * "The maximum duration is 604,800 seconds, which is one week" (Aurora DSQL user guide): a signed token presigned
     * for longer is refused, one whose expiry is more seconds than an int holds included.
     */
    @ParameterizedTest
    @CsvSource({"604800, true", "604801, false", "2147483647, false", "2147483648, false", "0, false"})
    void validateRefusesASignedTokenPresignedForLongerThanItsServiceAllows(long expires, boolean taken)
            throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDDSQL", "secret-dsql");
        String token = SigV4TokenTestHelper.createDsqlToken(DSQL_HOST, "eu-west-1", "DbConnectAdmin", "AKIDDSQL",
                "secret-dsql", Instant.now(), expires, null);

        assertEquals(taken, validateDsql(new SigV4RequestValidator(iamService),
                token.substring(token.indexOf('?') + 1), "DbConnectAdmin", Duration.ofSeconds(5)));
    }

    /**
     * The credential scope of a token names the date it was signed on, the Region and the service of what it signs in
     * to, and ends in {@code aws4_request}, as that of a signed request does: {@code today} and {@code yesterday} stand
     * for those dates, and each of these is otherwise signed as it says.
     */
    @ParameterizedTest
    @CsvSource({
            "today/eu-west-1/dsql/aws4_request, true",
            "today/eu-west-1/s3/aws4_request, false",
            "today/us-east-1/dsql/aws4_request, false",
            "yesterday/eu-west-1/dsql/aws4_request, false",
            "today/eu-west-1/dsql/aws4, false",
            "today/eu-west-1/dsql/aws4_request/, false",
            "today/eu-west-1/dsql/aws4_request/extra, false",
            "today/eu-west-1/dsql, false"
    })
    void validateTakesOnlyATokenSignedForItsDateRegionAndService(String scope, boolean taken) throws Exception {
        IamService iamService = IamServiceTestHelper.iamServiceWithAccessKey("AKIDDSQL", "secret-dsql");
        Instant now = Instant.now();
        DateTimeFormatter date = DateTimeFormatter.ofPattern("yyyyMMdd").withZone(ZoneOffset.UTC);
        String token = SigV4TokenTestHelper.createTokenWithScope(DSQL_HOST, Map.of("Action", "DbConnectAdmin"),
                "AKIDDSQL", "secret-dsql", scope.replace("today", date.format(now))
                        .replace("yesterday", date.format(now.minus(Duration.ofDays(1)))), now, 900);

        assertEquals(taken, validateDsql(new SigV4RequestValidator(iamService),
                token.substring(token.indexOf('?') + 1), "DbConnectAdmin", Duration.ZERO));
    }

    private static boolean validateDsql(SigV4RequestValidator validator, String rawQuery, String action,
                                        Duration expiryGrace) {
        return validator.validate(rawQuery, new SigV4RequestValidator.PresignedRequest("GET", DSQL_HOST, action, "dsql",
                Duration.ofDays(7)), "eu-west-1", "DBUser", false, null, "DSQL IAM token", null, expiryGrace);
    }

    private static boolean validate(IamService iamService, String token) {
        String rawQuery = token.substring(token.indexOf('?') + 1);
        return new SigV4RequestValidator(iamService).validate(rawQuery,
                new SigV4RequestValidator.PresignedRequest("GET", "db.example.local:5432", "connect", "rds-db",
                        SigV4RequestValidator.TOKEN_LIFETIME),
                "us-east-1", "DBUser", true, null, "RDS IAM token", null, Duration.ZERO);
    }

    @Test
    void sanitizeForLogStripsControlCharacters() {
        assertEquals("AKIDINJECTEDLINE", SigV4RequestValidator.sanitizeForLog("AKID\r\nINJECTEDLINE\r\n\u0000\u0085"));
    }

    @Test
    void sanitizeForLogStripsUnicodeLineSeparatorsAndFormatCharacters() {
        assertEquals("AKIDraj.tegdiw",
                SigV4RequestValidator.sanitizeForLog("AKID\u2028\u2029\u202Eraj.tegdiw\u202C\u200B\uFEFF"));
    }

    @Test
    void sanitizeForLogKeepsPrintableTextAndNull() {
        assertEquals("com/example/wid get-1.0.jar \u00e9\u65e5",
                SigV4RequestValidator.sanitizeForLog("com/example/wid get-1.0.jar \u00e9\u65e5"));
        assertNull(SigV4RequestValidator.sanitizeForLog(null));
    }
}
