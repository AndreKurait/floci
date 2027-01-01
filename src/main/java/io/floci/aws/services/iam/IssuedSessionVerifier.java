package io.floci.aws.services.iam;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.StsResourceType;
import io.floci.aws.core.common.auth.SigV4RequestValidator;
import io.floci.aws.core.common.auth.SigV4aSignature;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.ResolverStyle;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.regex.Pattern;

/** Verifies current issuer records without exporting credentials or granting permissions. */
@ApplicationScoped
public class IssuedSessionVerifier {
    private static final Pattern ACCESS_KEY = Pattern.compile("ASIA[A-Z0-9]{16}");
    private static final Pattern USER_KEY = Pattern.compile("AKIA[A-Z0-9]{16}");
    private static final Pattern PRINCIPAL_ID = Pattern.compile("AROA[A-Z0-9]+:[A-Za-z0-9_+=,.@-]{2,64}");
    private static final Pattern PRINCIPAL_ARN = Pattern.compile("arn:" + AwsArnUtils.PARTITION_REGEX
            + ":sts::[0-9]{12}:" + StsResourceType.ASSUMED_ROLE.prefix()
            + "[A-Za-z0-9_+=,.@-]{1,64}/[A-Za-z0-9_+=,.@-]{2,64}");
    private static final DateTimeFormatter SIGNED_TIME = DateTimeFormatter.ofPattern("uuuuMMdd'T'HHmmss'Z'")
            .withResolverStyle(ResolverStyle.STRICT);
    private final IamService iam;
    private final RunningTaskLookup tasks;
    private final Clock clock;

    @Inject
    public IssuedSessionVerifier(IamService iam, RunningTaskLookup tasks) {
        this(iam, tasks, Clock.systemUTC());
    }

    IssuedSessionVerifier(IamService iam, RunningTaskLookup tasks, Clock clock) {
        this.iam = iam;
        this.tasks = tasks;
        this.clock = clock;
    }

    /**
     * Safe response only. Lookup does not authenticate; Verify authenticates the supplied proof only.
     * {@code ecsServiceArn} is present only for the role session of a task an ECS service launched, and
     * {@code sessionPolicy}, {@code sessionPolicyArns} and {@code sessionTags} only in Verify, for a session issued
     * with them, without a managed policy that was deleted since; the tags with the transitive ones of the sessions
     * before it. {@code issuedAt} is what IAM evaluates
     * as the session's {@code aws:TokenIssueTime}, also only in Verify, and absent where the record has none. An IAM
     * user has no role, and its own access key no end and no issue time. {@code issuerArn} is only a federated user's:
     * the IAM user whose policies and permissions boundary bound the session beside its session policies.
     */
    @RegisterForReflection
    public record Identity(String correlationId, String operation, String kind, String accountId,
                           String originAccountId, @JsonInclude(JsonInclude.Include.NON_NULL) String roleArn,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String roleId,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String roleSessionName,
                           String principalArn, String principalId,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String expiresAt, boolean sessionPolicyPresent,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String accessKeyId,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String ecsServiceArn,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String sessionPolicy,
                           @JsonInclude(JsonInclude.Include.NON_EMPTY) List<String> sessionPolicyArns,
                           @JsonInclude(JsonInclude.Include.NON_EMPTY) Map<String, String> sessionTags,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String issuedAt,
                           @JsonInclude(JsonInclude.Include.NON_NULL) String issuerArn) {}

    record Snapshot(String kind, String accessKey, String secret, String token, String account, String origin,
                            String roleArn, String roleId, String sessionName, String principalArn,
                            String principalId, Instant expiry, boolean policyPresent, String ecsServiceArn,
                            String sessionPolicy, List<String> sessionPolicyArns, Map<String, String> sessionTags,
                            Instant issuedAt, String issuerArn) {
        @Override
        public String toString() {
            return "IssuedSessionSnapshot[redacted]";
        }

        /** No longer once each policy of a session that had some is deleted: it is allowed nothing then, not all. */
        boolean namesItsLimits() {
            return !policyPresent || sessionPolicy != null || !sessionPolicyArns.isEmpty();
        }

        Identity verified(String correlation, Instant expiration) {
            return new Identity(correlation, "Verify", kind, account, origin, roleArn, roleId,
                    sessionName, principalArn, principalId, Objects.toString(expiration, null), policyPresent, null,
                    ecsServiceArn, sessionPolicy, sessionPolicyArns, sessionTags, Objects.toString(issuedAt, null),
                    issuerArn);
        }

        Identity lookedUp(String correlation, Instant expiration, boolean includeAccessKey) {
            return new Identity(correlation, "Lookup", kind, account, origin, roleArn, roleId,
                    sessionName, principalArn, principalId, expiration.toString(), policyPresent,
                    includeAccessKey ? accessKey : null, ecsServiceArn, null, List.of(), Map.of(), null, null);
        }
    }

    Identity verify(Map<String, String> request) {
        List<Snapshot> initial = signers(request.get("accessKeyId"));
        require(initial.size() == 1);
        Snapshot session = initial.getFirst();
        verifyProof(session, request, clock, 900, 300, true);
        require(initial.equals(signers(request.get("accessKeyId"))) && session.namesItsLimits());
        return session.verified(request.get("correlationId"), stated(session.expiry()));
    }

    /** The session of a role that signs with this key, else the Lambda function, the IAM user or the federated user. */
    private List<Snapshot> signers(String accessKeyId) {
        List<Snapshot> found = orUser(snapshots("accessKeyId", accessKeyId, null, true), accessKeyId);
        return !found.isEmpty() ? found
                : iam.federatedUserCredential(accessKeyId).stream().map(this::federatedUser).toList();
    }

    /** A kind of its own and not {@code USER}: it may do less than the user who issued it. No key is derived for it. */
    private Snapshot federatedUser(IamService.FederatedUserCredential found) {
        SessionCredential session = found.session();
        String account = session.getOriginAccountId();
        String arn = session.getRoleArn();
        String name = AwsArnUtils.parse(arn).resource().substring(StsResourceType.FEDERATED_USER.prefix().length());
        return new Snapshot("FEDERATED_USER", session.getAccessKeyId(), session.getSecretAccessKey(),
                session.getSessionToken(), account, account, null, null, null, arn, account + ":" + name,
                session.getExpiration(), true, null, session.getSessionPolicyDocument(),
                iam.currentSessionPolicyArns(session), session.getSessionTags(), session.getIssuedAt(),
                found.issuer().getArn());
    }

    /** Whose signing key the derived signing key endpoint returns: a {@link #current} session, a function or a user. */
    List<Snapshot> derivable(String accessKeyId) {
        return orUser(current(accessKeyId, true), accessKeyId);
    }

    private List<Snapshot> orUser(List<Snapshot> sessions, String accessKeyId) {
        return !sessions.isEmpty() ? sessions : iam.userCredential(accessKeyId).stream().map(found -> new Snapshot(
                "USER", accessKeyId, found.secretAccessKey(), found.sessionToken(), found.accountId(), found.accountId(),
                null, null, null, found.user().getArn(), found.user().getUserId(), found.expiration(), false, null, null,
                List.of(), Map.of(), found.issuedAt(), null)).toList();
    }

    /** Whether a proof names a role's or a user's key, with the token that a temporary one has. */
    static boolean validSigner(String accessKeyId, String sessionToken) {
        return ACCESS_KEY.matcher(accessKeyId).matches() && !sessionToken.isEmpty()
                || USER_KEY.matcher(accessKeyId).matches();
    }

    Instant verifyProof(Snapshot session, Map<String, String> request, Clock clock,
                        long maxAgeSeconds, long futureSkewSeconds) {
        return verifyProof(session, request, clock, maxAgeSeconds, futureSkewSeconds, false);
    }

    /**
     * Verifies the caller's original proof. With {@code allowSigV4a}, a SigV4A
     * ({@code AWS4-ECDSA-P256-SHA256}) string to sign is verified with the ECDSA key pair derived from the
     * session's secret and access key, as AWS verifies a SigV4A request; its scope carries no region.
     */
    private Instant verifyProof(Snapshot session, Map<String, String> request, Clock clock,
                                long maxAgeSeconds, long futureSkewSeconds, boolean allowSigV4a) {
        String text = request.get("stringToSign");
        boolean sigV4a = allowSigV4a && text != null && text.startsWith(SigV4aSignature.ALGORITHM + "\n");
        String[] scope = sigV4a ? validateSigV4aStringToSign(text, clock, maxAgeSeconds, futureSkewSeconds)
                : validateStringToSign(text, clock, maxAgeSeconds, futureSkewSeconds);
        require(carries(request.get("sessionToken"), session));
        if (sigV4a) {
            boolean valid;
            try {
                valid = SigV4aSignature.verify(session.secret(), session.accessKey(), text, request.get("signature"));
            } catch (RuntimeException error) {
                throw refused();
            }
            require(valid);
            return LocalDateTime.parse(text.split("\n", -1)[1], SIGNED_TIME).toInstant(ZoneOffset.UTC);
        }
        try {
            byte[] signingKey = SigV4RequestValidator.deriveSigningKey(session.secret(), scope[0], scope[1], scope[2]);
            byte[] expected;
            try {
                expected = SigV4RequestValidator.hmacSha256(signingKey, request.get("stringToSign"));
            } finally {
                Arrays.fill(signingKey, (byte) 0);
            }
            require(MessageDigest.isEqual(expected, HexFormat.of().parseHex(request.get("signature"))));
            return LocalDateTime.parse(request.get("stringToSign").split("\n", -1)[1], SIGNED_TIME)
                    .toInstant(ZoneOffset.UTC);
        } catch (Exception error) {
            throw refused();
        }
    }

    Identity lookup(Map<String, String> request) {
        return lookup(request, null);
    }

    Identity lookup(Map<String, String> request, String accountId) {
        String selector = request.keySet().stream().filter(key -> !key.equals("correlationId"))
                .findFirst().orElseThrow(IssuedSessionVerifier::refused);
        List<Snapshot> initial = snapshots(selector, request.get(selector), accountId);
        require(!initial.isEmpty() && initial.size() <= 128);
        Snapshot first = initial.getFirst();
        Identity reference = first.lookedUp("", Instant.EPOCH, false);
        for (Snapshot candidate : initial) {
            require(reference.equals(candidate.lookedUp("", Instant.EPOCH, false)));
        }
        Instant expiry = initial.stream().map(Snapshot::expiry).min(Comparator.naturalOrder()).orElseThrow();
        require(initial.equals(snapshots(selector, request.get(selector), accountId)));
        return first.lookedUp(request.get("correlationId"), stated(expiry), selector.equals("accessKeyId"));
    }

    /**
     * The end that an answer names for a session: its own, or, for one that lasts as long as its workload, an hour from
     * now, so that nobody relies on it for longer without asking again.
     */
    Instant stated(Instant expiry) {
        return Instant.MAX.equals(expiry)
                ? clock.instant().plus(Duration.ofHours(1)).truncatedTo(ChronoUnit.SECONDS) : expiry;
    }

    static boolean validSelector(String selector, String value) {
        return switch (selector) {
            case "accessKeyId" -> ACCESS_KEY.matcher(value).matches();
            case "principalId" -> PRINCIPAL_ID.matcher(value).matches();
            case "principalArn" -> PRINCIPAL_ARN.matcher(value).matches();
            default -> false;
        };
    }

    private List<Snapshot> snapshots(String selector, String value, String accountId) {
        return snapshots(selector, value, accountId, false);
    }

    private List<Snapshot> snapshots(String selector, String value, String accountId, boolean functionsToo) {
        List<Snapshot> result = new ArrayList<>();
        for (SessionCredential candidate : iam.issuedSessionCandidates(
                selector.equals("accessKeyId") ? value : null)) {
            Snapshot snapshot = snapshot(candidate, functionsToo && ofFunction(candidate));
            if (snapshot == null || accountId != null && !accountId.equals(snapshot.account())) {
                continue;
            }
            String selected = switch (selector) {
                case "accessKeyId" -> snapshot.accessKey();
                case "principalId" -> snapshot.principalId();
                case "principalArn" -> snapshot.principalArn();
                default -> throw refused();
            };
            if (value.equals(selected)) {
                result.add(snapshot);
                require(result.size() <= 128);
            }
        }
        result.sort(Comparator.comparing(Snapshot::accessKey));
        return List.copyOf(result);
    }

    /**
     * Current sessions of a role with this exact access key, for the derived signing key endpoint: the one that may ask,
     * and one that it derives for. Each is a session that {@link #snapshot} verifies, so an ECS task's role only while
     * the task runs, and an EC2 instance-profile session must also carry the in-process issuance mark that live IMDS
     * minting sets (never restored from storage).
     */
    List<Snapshot> current(String accessKeyId) {
        return current(accessKeyId, false);
    }

    private List<Snapshot> current(String accessKeyId, boolean functionsToo) {
        List<Snapshot> result = new ArrayList<>();
        if (accessKeyId == null) {
            return result;
        }
        for (SessionCredential candidate : iam.issuedSessionCandidates(accessKeyId)) {
            Snapshot snapshot = snapshot(candidate, functionsToo && ofFunction(candidate));
            if (snapshot == null || !accessKeyId.equals(snapshot.accessKey())
                    || ("EC2_INSTANCE_PROFILE".equals(snapshot.kind()) && candidate.getEc2InstanceArn() == null)) {
                continue;
            }
            result.add(snapshot);
            require(result.size() <= 128);
        }
        return List.copyOf(result);
    }

    /** Whether a Lambda function has started with this session, and not another service's workload. */
    private static boolean ofFunction(SessionCredential session) {
        return session.isLambdaExecutionRole() && !session.isAssumedForWorkload();
    }

    Snapshot snapshot(SessionCredential session, boolean lambdaRoot) {
        boolean ec2 = !lambdaRoot && session.getEc2InstanceId() != null;
        boolean ecs = !lambdaRoot && session.getEcsTaskArn() != null;
        boolean workload = !lambdaRoot && session.isAssumedForWorkload();
        if ((ec2 || ecs) && (session.isAssumeRoleIssued() || session.isLambdaExecutionRole()
                || session.getLambdaParentSession() != null)) {
            return null;
        }
        if (ec2 && (ecs || !session.getEc2InstanceId().matches("i-(?:[0-9a-f]{8}|[0-9a-f]{17})"))) {
            return null;
        }
        if (lambdaRoot ? !session.isLambdaExecutionRole() || session.getLambdaExecution() == null
                : !ec2 && !ecs && !workload && (!session.isAssumeRoleIssued() || session.isLambdaExecutionRole())) {
            return null;
        }
        String sessionName = ec2 ? session.getEc2InstanceId() : session.getRoleSessionName();
        if ((lambdaRoot && (session.getEc2InstanceId() != null || session.getEcsTaskArn() != null))
                || session.getPresignedAction() != null || session.getIssuerArn() != null
                || (!lambdaRoot && !workload && session.getExpiration() == null)
                || (session.getExpiration() != null && !session.getExpiration().isAfter(clock.instant()))
                || !nonempty(session.getSecretAccessKey()) || !nonempty(session.getSessionToken())
                || !nonempty(session.getRoleArn()) || !nonempty(sessionName)
                || !nonempty(session.getAssumedRoleId()) || !nonempty(session.getOriginAccountId())
                || !session.getOriginAccountId().matches("[0-9]{12}")) {
            return null;
        }
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(session.getRoleArn());
        } catch (IllegalArgumentException error) {
            return null;
        }
        if (!arn.partition().matches(AwsArnUtils.PARTITION_REGEX) || !arn.service().equals("iam")
                || !arn.region().isEmpty() || !arn.accountId().matches("[0-9]{12}")
                || !arn.resource().startsWith(IamResourceType.ROLE.prefix())) {
            return null;
        }
        // A closed account's sessions are refused from the moment it closes, whatever time they have left.
        if (iam.accountClosed(arn.accountId())) {
            return null;
        }
        String roleName = arn.resource().substring(arn.resource().lastIndexOf('/') + 1);
        IamRole role = iam.findRole(arn.accountId(), roleName).orElse(null);
        if (role == null || !Objects.equals(role.getArn(), session.getRoleArn())
                || !nonempty(role.getRoleId()) || !session.getAssumedRoleId().equals(
                role.getRoleId() + ":" + sessionName)) {
            return null;
        }
        if (ec2 && !role.getRoleId().equals(session.getEc2RoleId())) {
            return null;
        }
        if ((ec2 || ecs) && (!arn.accountId().equals(session.getOriginAccountId())
                || session.getSessionPolicyDocument() != null || session.isManagedSessionPolicyPresent())) {
            return null;
        }
        // The one check that tells an ECS task's session from a CodeBuild build's, which IAM stores alike.
        RunningTaskLookup.RunningTask task = ecs
                ? tasks.runningTask(session.getEcsTaskArn(), role.getArn()).orElse(null) : null;
        if (ecs && task == null) {
            return null;
        }
        String principalArn = AwsArnUtils.Arn.global(arn.partition(), "sts", arn.accountId(),
                StsResourceType.ASSUMED_ROLE.prefix() + roleName + "/" + sessionName).toString();
        return new Snapshot(ecs ? "ECS_TASK_ROLE" : ec2 ? "EC2_INSTANCE_PROFILE" : lambdaRoot ? "LAMBDA_EXECUTION" : "ASSUMED_ROLE",
                session.getAccessKeyId(), session.getSecretAccessKey(), session.getSessionToken(),
                arn.accountId(), session.getOriginAccountId(), role.getArn(), role.getRoleId(),
                sessionName, principalArn, session.getAssumedRoleId(),
                session.getExpiration() == null ? Instant.MAX : session.getExpiration(),
                session.getSessionPolicyDocument() != null || session.isManagedSessionPolicyPresent(),
                task == null ? null : task.serviceArn(), session.getSessionPolicyDocument(),
                iam.currentSessionPolicyArns(session), session.getSessionTags(), session.getIssuedAt(), null);
    }

    private static String[] validateStringToSign(String value, Clock clock, long maxAgeSeconds,
                                                 long futureSkewSeconds) {
        try {
            String[] lines = value.split("\n", -1);
            require(lines.length == 4 && lines[0].equals("AWS4-HMAC-SHA256")
                    && lines[3].matches("[a-fA-F0-9]{64}"));
            Instant signed = LocalDateTime.parse(lines[1], SIGNED_TIME).toInstant(ZoneOffset.UTC);
            Instant now = clock.instant();
            require(!signed.isBefore(now.minusSeconds(maxAgeSeconds)) && !signed.isAfter(now.plusSeconds(futureSkewSeconds)));
            String[] scope = lines[2].split("/", -1);
            require(scope.length == 4 && scope[0].equals(lines[1].substring(0, 8))
                    && scope[1].matches("[a-z][a-z0-9-]{0,62}")
                    && scope[2].matches("[A-Za-z][A-Za-z0-9._-]{0,63}") && scope[3].equals("aws4_request"));
            return scope;
        } catch (RuntimeException error) {
            throw refused();
        }
    }

    /** A SigV4A string to sign: algorithm, signed time, {@code date/service/aws4_request}, request hash. */
    private static String[] validateSigV4aStringToSign(String value, Clock clock, long maxAgeSeconds,
                                                       long futureSkewSeconds) {
        try {
            String[] lines = value.split("\n", -1);
            require(lines.length == 4 && lines[0].equals(SigV4aSignature.ALGORITHM)
                    && lines[3].matches("[a-fA-F0-9]{64}"));
            Instant signed = LocalDateTime.parse(lines[1], SIGNED_TIME).toInstant(ZoneOffset.UTC);
            Instant now = clock.instant();
            require(!signed.isBefore(now.minusSeconds(maxAgeSeconds)) && !signed.isAfter(now.plusSeconds(futureSkewSeconds)));
            String[] scope = lines[2].split("/", -1);
            require(scope.length == 3 && scope[0].equals(lines[1].substring(0, 8))
                    && scope[1].matches("[A-Za-z][A-Za-z0-9._-]{0,63}") && scope[2].equals("aws4_request"));
            return scope;
        } catch (RuntimeException error) {
            throw refused();
        }
    }

    private static boolean nonempty(String value) {
        return value != null && !value.isEmpty();
    }

    /** Whether the token that a request carries is this session's. */
    boolean carries(String token, Snapshot session) {
        return iam.isSessionToken(session.token(), token);
    }

    private static void require(boolean condition) {
        if (!condition) {
            throw refused();
        }
    }

    private static IllegalArgumentException refused() {
        return new IllegalArgumentException("Issued-session verification refused");
    }
}
