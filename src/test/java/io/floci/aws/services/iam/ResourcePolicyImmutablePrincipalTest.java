package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourceAccountRelationship;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.model.CallerContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ResourcePolicyImmutablePrincipalTest {
    private static final String ROLE = "arn:aws:iam::111111111111:role/team/source";
    private static final String SESSION = "arn:aws:sts::111111111111:assumed-role/source/session";
    private static final String USER = "arn:aws:iam::111111111111:user/team/source";
    private static final String TARGET = "arn:aws:iam::222222222222:role/target";
    private final IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());

    @Test
    void boundRoleMatchesItsIssuedIdentityAndNotASameArnReplacement() {
        RequestPrincipal original = role("AROAORIGINAL:session");
        RequestPrincipal replacement = role("AROAREPLACEMENT:session");

        assertEquals("AROAORIGINAL", original.identityId());
        assertEquals(ROLE, original.roleArn());
        assertEquals(ResourcePolicyDecision.ALLOW, decide("Allow", "Principal", "AROAORIGINAL", original));
        assertEquals(ResourcePolicyDecision.NEUTRAL, decide("Allow", "Principal", "AROAORIGINAL", replacement));
        assertEquals(ResourcePolicyDecision.NEUTRAL, decide("Allow", "Principal", "AROAREPLACEMENT", original));
        assertEquals(ResourcePolicyDecision.ALLOW, decide("Allow", "Principal", "AROAREPLACEMENT", replacement));
    }

    @Test
    void boundUserKeepsDirectUserGrantSemanticsAndRejectsAReplacement() {
        RequestPrincipal original = user("AIDAORIGINAL");

        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT,
                decide("Allow", "Principal", "AIDAORIGINAL", original));
        assertEquals(ResourcePolicyDecision.NEUTRAL,
                decide("Allow", "Principal", "AIDAORIGINAL", user("AIDAREPLACEMENT")));
    }

    @Test
    void anArnOnlyCallerCannotInventItsIdentityThroughConditionContext() {
        String policy = policy("Allow", "Principal", "AROAORIGINAL");
        Map<String, List<String>> spoofed = Map.of("aws:userid", List.of("AROAORIGINAL:session"));

        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicyFor(List.of(policy),
                RequestPrincipal.roleSession(SESSION, ROLE), "sts:AssumeRole", TARGET, spoofed));
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicyFor(List.of(policy),
                role("AROAREPLACEMENT:session"), "sts:AssumeRole", TARGET, spoofed));
    }

    @Test
    void immutableIdentityDenyAndNotPrincipalKeepTheirExactScope() {
        RequestPrincipal original = role("AROAORIGINAL:session");
        RequestPrincipal replacement = role("AROAREPLACEMENT:session");

        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, decide("Deny", "Principal", "AROAORIGINAL", original));
        assertEquals(ResourcePolicyDecision.NEUTRAL, decide("Deny", "Principal", "AROAORIGINAL", replacement));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY,
                decide("Deny", "NotPrincipal", "AROAORIGINAL", original));
        String accountAndIdentity = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny",
                "NotPrincipal":{"AWS":["111111111111","AROAORIGINAL","%s"]},
                "Action":"sts:AssumeRole","Resource":"%s"}]}""".formatted(SESSION, TARGET);
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicyFor(
                List.of(accountAndIdentity), original, "sts:AssumeRole", TARGET, Map.of()));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, evaluator.evaluateResourcePolicyFor(
                List.of(accountAndIdentity), replacement, "sts:AssumeRole", TARGET, Map.of()));
        RequestPrincipal bounded = RequestPrincipal.caller(new IamService.CallerArns(SESSION, ROLE,
                IamService.CallerArns.TYPE_ASSUMED_ROLE, "AROAORIGINAL:session", null, true));
        assertEquals(ResourcePolicyDecision.EXPLICIT_DENY, evaluator.evaluateResourcePolicyFor(
                List.of(accountAndIdentity), bounded, "sts:AssumeRole", TARGET, Map.of()));
        assertEquals(ResourcePolicyDecision.NEUTRAL, decide("Allow", "Principal", "AROA*", original));
    }

    @ParameterizedTest
    @CsvSource({"AssumedRole,AIDAORIGINAL:session", "AssumedRole,AROAinvalid:session", "User,AROAORIGINAL",
            "User,AIDAORIGINAL:session", "Account,AIDAORIGINAL", "FederatedUser,AROAORIGINAL:session"})
    void identityMustMatchTheVerifiedCallerType(String type, String id) {
        RequestPrincipal principal = RequestPrincipal.caller(new IamService.CallerArns(SESSION, ROLE, type, id, null));

        assertNull(principal.identityId());
        assertEquals(ResourcePolicyDecision.NEUTRAL, decide("Allow", "Principal", "AROAORIGINAL", principal));
        assertEquals(ResourcePolicyDecision.NEUTRAL, decide("Allow", "Principal", "AIDAORIGINAL", principal));
    }

    @Test
    void aRoleIdGrantStaysLimitedByTheSessionPolicyAndBoundaryWhileAUserIdGrantIsDirect() {
        // A role's ID names the role, so a grant to it is one "to an IAM role ARN", which is "limited by an implicit
        // deny in a permissions boundary or session policy". A user's ID names the user, and within the account a
        // grant to "an IAM user ARN" is not limited by the boundary's implicit deny. Across accounts neither is.
        String bucketObject = "arn:aws:s3:::bucket/key";
        String onlyDynamo = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"dynamodb:*","Resource":"*"}]}""";
        String allowS3 = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:*","Resource":"*"}]}""";
        ResourcePolicyDecision byRoleId = objectGrant("AROAORIGINAL", role("AROAORIGINAL:session"), bucketObject);
        ResourcePolicyDecision bySession = objectGrant(SESSION, role("AROAORIGINAL:session"), bucketObject);
        ResourcePolicyDecision byUserId = objectGrant("AIDAORIGINAL", user("AIDAORIGINAL"), bucketObject);

        assertEquals(ResourcePolicyDecision.ALLOW, byRoleId);
        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, bySession);
        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, byUserId);
        for (CallerContext capped : List.of(new CallerContext(List.of(allowS3), onlyDynamo, null),
                new CallerContext(List.of(allowS3), null, onlyDynamo))) {
            assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(capped, byRoleId,
                    ResourceAccountRelationship.SAME_ACCOUNT, "s3:GetObject", bucketObject, Map.of()));
            assertEquals(Decision.ALLOW, evaluator.evaluateResolvedResourcePolicy(capped, bySession,
                    ResourceAccountRelationship.SAME_ACCOUNT, "s3:GetObject", bucketObject, Map.of()));
        }
        CallerContext bounded = new CallerContext(List.of(allowS3), null, onlyDynamo);
        assertEquals(Decision.ALLOW, evaluator.evaluateResolvedResourcePolicy(bounded, byUserId,
                ResourceAccountRelationship.SAME_ACCOUNT, "s3:GetObject", bucketObject, Map.of()));
        assertEquals(Decision.DENY, evaluator.evaluateResolvedResourcePolicy(bounded, byUserId,
                ResourceAccountRelationship.CROSS_ACCOUNT, "s3:GetObject", bucketObject, Map.of()));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"\"AIDAORIGINAL\"", "[\"AIDAORIGINAL\"]"})
    void anIdInABarePrincipalNamesNoOne(String principal) {
        // A bare Principal string or list is not an AWS entry: "*" there means anyone, and an immutable ID names no
        // one, for a direct grant as for any other match. An ID matches only as an AWS principal.
        String bare = """
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","Principal":%s,
                "Action":"sts:AssumeRole","Resource":"%s"}]}""";
        RequestPrincipal original = user("AIDAORIGINAL");

        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicyFor(
                List.of(bare.formatted("Allow", principal, TARGET)), original, "sts:AssumeRole", TARGET, Map.of()));
        assertEquals(ResourcePolicyDecision.NEUTRAL, evaluator.evaluateResourcePolicyFor(
                List.of(bare.formatted("Deny", principal, TARGET)), original, "sts:AssumeRole", TARGET, Map.of()));
        assertEquals(ResourcePolicyDecision.ALLOW_DIRECT, decide("Allow", "Principal", "AIDAORIGINAL", original));
    }

    private ResourcePolicyDecision objectGrant(String principal, RequestPrincipal caller, String resource) {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"AWS":"%s"},
                "Action":"s3:GetObject","Resource":"%s"}]}""".formatted(principal, resource);
        return evaluator.evaluateResourcePolicyFor(List.of(policy), caller, "s3:GetObject", resource, Map.of());
    }

    private RequestPrincipal role(String id) {
        return RequestPrincipal.caller(new IamService.CallerArns(SESSION, ROLE,
                IamService.CallerArns.TYPE_ASSUMED_ROLE, id, null));
    }

    private RequestPrincipal user(String id) {
        return RequestPrincipal.caller(new IamService.CallerArns(USER, USER,
                IamService.CallerArns.TYPE_USER, id, "source"));
    }

    private ResourcePolicyDecision decide(String effect, String element, String id, RequestPrincipal principal) {
        return evaluator.evaluateResourcePolicyFor(List.of(policy(effect, element, id)), principal,
                "sts:AssumeRole", TARGET, Map.of());
    }

    private String policy(String effect, String element, String id) {
        return """
                {"Version":"2012-10-17","Statement":[{"Effect":"%s","%s":{"AWS":"%s"},
                "Action":"sts:AssumeRole","Resource":"%s"}]}""".formatted(effect, element, id, TARGET);
    }
}
