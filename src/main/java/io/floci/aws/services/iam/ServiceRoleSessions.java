package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamGlobalConditionKeys;
import io.floci.aws.core.common.IamGlobalConditionKeys.ValueSource;
import io.floci.aws.core.common.StsResourceType;
import io.floci.aws.services.iam.model.IamRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.security.SecureRandom;
import java.time.Clock;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static io.floci.aws.services.iam.AssumeRolePolicyEvaluator.ASSUME_ROLE_ACTION;

/**
 * Opens a role session for a caller that an AWS service authenticated itself and that holds no AWS credentials, as IAM
 * Roles Anywhere does for the holder of an X.509 certificate: the service performs the {@code sts:AssumeRole}.
 *
 * <p>The role's trust policy is read whether IAM enforcement is on or not, as it is for a web identity token or a SAML
 * assertion: it is what decides which authenticated callers may take the role.
 */
@ApplicationScoped
public class ServiceRoleSessions {

    private static final String ASSUME_ROLE = ASSUME_ROLE_ACTION.substring(ASSUME_ROLE_ACTION.indexOf(':') + 1);

    private final IamService iamService;
    private final AssumeRolePolicyEvaluator trustPolicyEvaluator;
    private final Clock clock;
    private final SecureRandom secureRandom = new SecureRandom();

    @Inject
    public ServiceRoleSessions(IamService iamService, AssumeRolePolicyEvaluator trustPolicyEvaluator, Clock clock) {
        this.iamService = iamService;
        this.trustPolicyEvaluator = trustPolicyEvaluator;
        this.clock = clock;
    }

    /**
     * The session a service asks for. Its role has to allow setting a source identity and session tags. The session has
     * a source identity and session tags whose values nothing here gives.
     *
     * @param servicePrincipal the principal the service assumes the role as
     * @param sourceArn the resource it assumes the role for, as {@code aws:SourceArn}
     * @param sourceAccount the account of that resource, which has to be the role's, as {@code aws:SourceAccount}
     * @param sessionPolicy the inline session policy, or null for none
     * @param unknownTags the keys of those session tags, each whole or as its start followed by {@code *}
     * @param unknownKeys other condition keys the service gives the session with values nothing here gives, each as
     *         {@link IamPolicyEvaluator#UNKNOWN_KEYS} names it
     */
    public record Request(String roleArn, String sessionName, int durationSeconds,
                          String sessionPolicy, List<String> managedPolicyArns, String servicePrincipal,
                          String sourceArn, String sourceAccount, List<String> unknownTags,
                          List<String> unknownKeys) {
    }

    /** An opened session. {@code packedPolicySize} is the percentage AssumeRole answers for the same session. */
    public record Session(String accessKeyId, String secretAccessKey, String sessionToken, Instant expiration,
                          String roleArn, String assumedRoleArn, String assumedRoleId, int packedPolicySize) {
    }

    /** Why a session was refused, for the service to log and to answer in its own words. */
    public static final class RefusedException extends RuntimeException {

        private RefusedException(String reason) {
            super(reason);
        }
    }

    /** What AssumeRole's model finds wrong with {@code name} as a role session name; empty for nothing. */
    public static List<String> roleSessionNameViolations(String name) {
        return StsRequestShapes.valueViolations(ASSUME_ROLE, "RoleSessionName", name);
    }

    /**
     * Opens the session {@code request} asks for, in the calling scope's account.
     *
     * @throws RefusedException when AssumeRole would refuse it
     */
    public Session open(Request request) {
        IamRole role = trustingRole(request);
        if (request.durationSeconds() > role.getMaxSessionDuration()) {
            throw new RefusedException("the duration of " + request.durationSeconds()
                    + " seconds exceeds the role's MaxSessionDuration of " + role.getMaxSessionDuration());
        }
        for (String policyArn : request.managedPolicyArns()) {
            if (!iamService.managedSessionPolicyExists(request.roleArn(), policyArn)) {
                throw new RefusedException("the managed session policy " + policyArn + " does not exist");
            }
        }
        AssembledSession assembled = AssembledSession.of(StsQueryHandler.SESSION_TOKEN_LENGTH,
                request.sessionPolicy(), request.managedPolicyArns(), List.of());
        if (assembled.tooLarge()) {
            throw new RefusedException("the session policies make a token of " + assembled.bytes()
                    + " bytes, over the limit of " + AssembledSession.LIMIT);
        }

        String roleArn = AwsArnUtils.isArn(role.getArn()) ? role.getArn() : request.roleArn();
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(roleArn);
        String assumedRoleArn = AwsArnUtils.Arn.global(parsed.partition(), "sts", parsed.accountId(),
                StsResourceType.ASSUMED_ROLE.prefix() + role.getRoleName() + "/" + request.sessionName()).toString();
        String assumedRoleId = StsQueryHandler.assumedRoleId(role, request.sessionName());
        StsSessionPolicies.Resolved policies = sessionPolicies(request, roleArn);
        String accessKeyId = "ASIA" + StsQueryHandler.randomId(16);
        String secretAccessKey = StsQueryHandler.randomSecret(secureRandom, 40);
        String sessionToken = StsQueryHandler.randomSecret(secureRandom, StsQueryHandler.SESSION_TOKEN_LENGTH);
        Instant expiration = clock.instant().truncatedTo(ChronoUnit.SECONDS).plusSeconds(request.durationSeconds());

        iamService.registerSession(accessKeyId, secretAccessKey, sessionToken, roleArn, expiration,
                policies.inline(), request.sourceAccount(), request.sessionName(), assumedRoleId, Map.of(),
                Map.of(), null, policies.managedArns());
        List<String> unknown = sessionKeys(request);
        StsQueryHandler.sourceIdentityCompanion().ifPresent(companion -> unknown.add(companion.carried()));
        iamService.recordUnknownKeys(accessKeyId, unknown);
        return new Session(accessKeyId, secretAccessKey, sessionToken, expiration, roleArn, assumedRoleArn,
                assumedRoleId, assembled.utilization());
    }

    private StsSessionPolicies.Resolved sessionPolicies(Request request, String roleArn) {
        try {
            return StsSessionPolicies.resolve(request.sessionPolicy(), request.managedPolicyArns(), roleArn,
                    iamService);
        } catch (AwsException e) {
            throw new RefusedException(e.getMessage());
        }
    }

    /** The role, once its trust policy allows the service the assume and what it sets on the session. */
    private IamRole trustingRole(Request request) {
        AwsArnUtils.Arn arn = AwsArnUtils.parseOrThrow(request.roleArn(),
                () -> new RefusedException("the role is not named by an ARN"));
        if (!arn.accountId().equals(request.sourceAccount())) {
            throw new RefusedException("the role is not in the account of " + request.sourceArn());
        }
        Optional<IamRole> found = AwsArnShapes.roleName(arn)
                .flatMap(name -> iamService.findRole(arn.accountId(), name))
                .filter(role -> IamService.roleArnMatches(request.roleArn(), role));
        IamRole role = found.orElseThrow(() -> new RefusedException("the role does not exist"));

        ServiceCaller caller = new ServiceCaller(List.of(request.servicePrincipal()), null, request.sourceArn(),
                request.sourceAccount(), requestKeys(request));
        StsQueryHandler.sourceIdentityCompanion().ifPresent(
                companion -> requireTrust(companion.action(), role, caller));
        requireTrust(ASSUME_ROLE_ACTION, role, caller);
        for (String tagging : IamConditionContextResolver.taggingActions(ASSUME_ROLE_ACTION)) {
            requireTrust(tagging, role, caller);
        }
        return role;
    }

    private void requireTrust(String action, IamRole role, ServiceCaller caller) {
        if (!trustPolicyEvaluator.allowsServiceCompanion(action, role, caller)) {
            throw new RefusedException("its trust policy does not allow " + caller.description() + " " + action);
        }
    }

    private static Map<String, List<String>> requestKeys(Request request) {
        Map<String, List<String>> keys = new HashMap<>();
        // The service sets a source identity and tags whose values nothing here gives: no condition on them is decided.
        List<String> unknown = sessionKeys(request);
        if (!request.unknownTags().isEmpty()) {
            unknown.addAll(tagKeys(ValueSource.REQUEST_TAG, request));
            unknown.add(IamGlobalConditionKeys.key(ValueSource.REQUEST_TAG_KEYS));
        }
        StsQueryHandler.sourceIdentityCompanion().ifPresent(companion -> unknown.addAll(IamConditionContextResolver
                .withCarriedMember(Map.of(), ASSUME_ROLE_ACTION, companion.member(), "").keySet()));
        IamPolicyEvaluator.addUnknownKeys(keys, unknown);
        return IamConditionContextResolver.withCarriedMember(keys, ASSUME_ROLE_ACTION, "RoleSessionName",
                request.sessionName());
    }

    /** The condition keys the session has values as that nothing here gives, but its source identity's. */
    private static List<String> sessionKeys(Request request) {
        List<String> keys = tagKeys(ValueSource.PRINCIPAL_TAG, request);
        keys.addAll(request.unknownKeys());
        return keys;
    }

    /** The condition keys that read the request's unknown tags from {@code source}. */
    private static List<String> tagKeys(ValueSource source, Request request) {
        String prefix = IamGlobalConditionKeys.tagKeyPrefix(source);
        return request.unknownTags().stream().map(prefix::concat).collect(Collectors.toCollection(ArrayList::new));
    }
}
