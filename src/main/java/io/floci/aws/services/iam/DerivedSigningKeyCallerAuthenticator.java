package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.auth.CredentialScope;
import io.floci.aws.core.common.auth.SigV4AuthorizationHeader;
import io.floci.aws.core.common.auth.SigV4Canonicalization;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.format.ResolverStyle;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import java.util.regex.Pattern;

/**
 * Verifies that a request to the derived signing key endpoint is SigV4-signed by a caller the settings
 * name, byte for byte, whatever the global signature setting says: by the one configured caller key, or
 * by a current session of a caller role, whose token the request carries and signs. Canonicalization is
 * {@link SigV4Canonicalization}, shared with the global signature filter; the rules here are stricter:
 * Authorization header only, fixed signing name {@code floci}, the body hash always enforced, and
 * each accepted signature usable once.
 */
final class DerivedSigningKeyCallerAuthenticator {

    /** {@code BUSY}: the replay set is full of live signatures, so no new one can be remembered. */
    enum Outcome { ACCEPTED, REFUSED, REPLAYED, BUSY }

    static final String SIGNING_NAME = "floci";
    private static final String ALGORITHM = "AWS4-HMAC-SHA256";
    private static final Duration MAX_SKEW = Duration.ofMinutes(15);
    static final int REPLAY_CAPACITY = 10_000;
    private static final DateTimeFormatter AMZ_DATE = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'")
            .withResolverStyle(ResolverStyle.STRICT).withZone(ZoneOffset.UTC);
    private static final Pattern DATE = Pattern.compile("[0-9]{8}");
    private static final Pattern SIGNATURE = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern LOWER_HEX_SHA256 = Pattern.compile("[0-9a-f]{64}");
    private static final Pattern SIGNED_HEADERS = Pattern.compile("[a-z0-9-]+(;[a-z0-9-]+)*");
    private static final Pattern SESSION_KEY = Pattern.compile("ASIA[A-Z0-9]{16}");
    private static final String TOKEN_HEADER = "x-amz-security-token";
    private static final List<String> SINGLE_HEADERS = List.of("authorization", "x-amz-date", "host", TOKEN_HEADER);

    private final IamService iam;
    private final IssuedSessionVerifier sessions;
    /** signature -> when it may be forgotten. */
    private final Map<String, Instant> seen = new HashMap<>();

    DerivedSigningKeyCallerAuthenticator(IamService iam, IssuedSessionVerifier sessions) {
        this.iam = iam;
        this.sessions = sessions;
    }

    /**
     * @param headers every value of a header, looked up case-insensitively by lowercase name; an empty
     *                list when absent
     */
    Outcome authenticate(DerivedSigningKeySettings settings, String method, String rawPath, String rawQuery,
                         Function<String, List<String>> headers, byte[] body, Instant now) {
        try {
            if (!verified(settings, method, rawPath, rawQuery, headers, body, now)) {
                return Outcome.REFUSED;
            }
        } catch (Exception error) {
            return Outcome.REFUSED;
        }
        // The caller ID must never name a Floci credential; a key minted under it later refuses the call.
        if (settings.callerAccessKeyId() != null && iam.isKnownAccessKey(settings.callerAccessKeyId())) {
            return Outcome.REFUSED;
        }
        Instant signedAt = Instant.from(AMZ_DATE.parse(headerValue(headers, "x-amz-date")));
        return remember(headerValue(headers, "authorization"), signedAt, now);
    }

    private boolean verified(DerivedSigningKeySettings settings, String method, String rawPath, String rawQuery,
                             Function<String, List<String>> headers, byte[] body, Instant now) throws Exception {
        for (String name : SINGLE_HEADERS) {
            if (headers.apply(name).size() > 1) {
                return false;
            }
        }
        if (!headers.apply("content-encoding").isEmpty()) {
            return false;
        }
        if (rawQuery != null && (rawQuery.contains("X-Amz-Credential") || rawQuery.contains("X-Amz-Signature"))) {
            return false;
        }
        String authorization = headerValue(headers, "authorization");
        if (authorization == null || !authorization.startsWith(ALGORITHM + " ")) {
            return false;
        }
        SigV4AuthorizationHeader signed = SigV4AuthorizationHeader.parse(authorization);
        if (signed == null || signed.missingEqualSign() || signed.credential() == null
                || signed.signedHeaders() == null || signed.signature() == null
                || !SIGNATURE.matcher(signed.signature()).matches()
                || !SIGNED_HEADERS.matcher(signed.signedHeaders()).matches()) {
            return false;
        }
        List<String> signedNames = Arrays.asList(signed.signedHeaders().split(";"));
        if (!signedNames.contains("host") || !signedNames.contains("x-amz-date")) {
            return false;
        }
        // Parsed byte for byte: CredentialScope.parse would lowercase the service.
        String[] credential = signed.credential().split("/", -1);
        String amzDate = headerValue(headers, "x-amz-date");
        if (credential.length != 5 || amzDate == null
                || !DATE.matcher(credential[1]).matches() || !amzDate.startsWith(credential[1])
                || !isRealRegion(credential[2])
                || !SIGNING_NAME.equals(credential[3]) || !"aws4_request".equals(credential[4])) {
            return false;
        }
        Instant signedAt;
        try {
            signedAt = Instant.from(AMZ_DATE.parse(amzDate));
        } catch (DateTimeParseException error) {
            return false;
        }
        if (signedAt.isBefore(now.minus(MAX_SKEW)) || signedAt.isAfter(now.plus(MAX_SKEW))) {
            return false;
        }
        String bodyHash = Digests.sha256Hex(body);
        String declared = headerValue(headers, "x-amz-content-sha256");
        // Checked before canonicalization: payloadHash would sign a non-hex declared value verbatim.
        if (declared != null && (!LOWER_HEX_SHA256.matcher(declared).matches() || !declared.equals(bodyHash))) {
            return false;
        }
        String canonicalHeaders = SigV4Canonicalization.canonicalHeaders(signed.signedHeaders(),
                name -> String.join(",", headers.apply(name)));
        CredentialScope scope = new CredentialScope(credential[0], credential[1], credential[2], credential[3]);
        Optional<String> secret = callerSecret(settings, credential[0], headerValue(headers, TOKEN_HEADER), signedNames);
        return secret.isPresent() && SigV4Canonicalization.signatureMatches(method, rawPath,
                SigV4Canonicalization.canonicalQueryString(rawQuery, false), canonicalHeaders,
                signed.signedHeaders(), bodyHash, amzDate, scope, secret.get(), signed.signature());
    }

    /**
     * The secret a caller with this key has to have signed with, none for a key that may not call. The configured
     * caller sends no session token. Any other key has to be the one of a current session of a caller role, and the
     * request has to carry that session's token and sign it. A session with a session policy may not call: nothing here
     * evaluates what the policy leaves of the role's permissions.
     */
    private Optional<String> callerSecret(DerivedSigningKeySettings settings, String accessKeyId, String token,
                                          List<String> signedNames) {
        if (settings.callerAccessKeyId() != null && sameText(settings.callerAccessKeyId(), accessKeyId)) {
            return token == null ? Optional.of(settings.callerSecret()) : Optional.empty();
        }
        if (settings.callerRoles().isEmpty() || token == null || !signedNames.contains(TOKEN_HEADER)
                || !SESSION_KEY.matcher(accessKeyId).matches()) {
            return Optional.empty();
        }
        List<IssuedSessionVerifier.Snapshot> found = sessions.current(accessKeyId);
        return found.size() != 1 ? Optional.empty() : Optional.of(found.getFirst())
                .filter(session -> !session.policyPresent() && sessions.carries(token, session))
                .filter(session -> settings.callerRoles().stream()
                        .anyMatch(role -> role.matcher(session.roleArn()).matches()))
                .map(IssuedSessionVerifier.Snapshot::secret);
    }

    private static boolean sameText(String expected, String actual) {
        return MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8), actual.getBytes(StandardCharsets.UTF_8));
    }

    /** A known region named as itself: a {@code <partition>-global} pseudo-region is refused. */
    static boolean isRealRegion(String region) {
        return region.matches("[a-z0-9-]{1,64}") && RegionResolver.isKnownRegion(region)
                && region.equals(AwsPartitions.normalizeRegion(region));
    }

    /**
     * Remembers a signature until just after the last instant the skew check could still accept it
     * ({@code x-amz-date + 15 min}), so an entry is never forgotten while it is still acceptable.
     */
    private synchronized Outcome remember(String authorization, Instant signedAt, Instant now) {
        SigV4AuthorizationHeader signed = SigV4AuthorizationHeader.parse(authorization);
        String signature = signed.signature();
        for (Iterator<Map.Entry<String, Instant>> entries = seen.entrySet().iterator(); entries.hasNext(); ) {
            if (!entries.next().getValue().isAfter(now)) {
                entries.remove();
            }
        }
        if (seen.containsKey(signature)) {
            return Outcome.REPLAYED;
        }
        if (seen.size() >= REPLAY_CAPACITY) {
            return Outcome.BUSY;
        }
        seen.put(signature, signedAt.plus(MAX_SKEW).plusNanos(1));
        return Outcome.ACCEPTED;
    }

    private static String headerValue(Function<String, List<String>> headers, String name) {
        List<String> values = headers.apply(name);
        return values.isEmpty() ? null : values.getFirst();
    }

    /** Header values as received, joined as SigV4 joins repeated values. Package-private for tests. */
    static Function<String, List<String>> headerLookup(Map<String, List<String>> raw) {
        Map<String, List<String>> lower = new HashMap<>();
        raw.forEach((name, values) -> lower.computeIfAbsent(name.toLowerCase(Locale.ROOT),
                ignored -> new ArrayList<>()).addAll(values));
        return name -> lower.getOrDefault(name, List.of());
    }
}
