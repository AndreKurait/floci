package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.core.storage.InMemoryStorage;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.iam.model.IamPolicy;
import io.floci.aws.services.iam.model.SessionCredential;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static io.floci.aws.services.iam.StsPolicyArnRefusalsIntegrationTest.NOT_A_POLICY;
import static io.floci.aws.services.iam.StsPolicyArnRefusalsIntegrationTest.NO_SUCH_POLICY;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StsSessionPoliciesTest {
    private static final String ACCOUNT = "111122223333";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/example";
    private static final String ARN = "arn:aws:iam::" + ACCOUNT + ":policy/path/limited";
    private static final String FOREIGN = "arn:aws:iam::999988887777:policy/foreign";
    private static final String ALLOW = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"iam:ListRoles\",\"Resource\":\"*\"}}";
    private static final String NO_STATEMENT = "Syntax error at position (-1,-1)";
    private static final String UNEXPECTED_T = "Unexpected IOException: Unexpected character ('t' (code 116)): was "
            + "expecting double-quote to start field name\n at " + at(2);
    private final IamService iam = mock(IamService.class);
    private final MultivaluedMap<String, String> params = new MultivaluedHashMap<>();

    @Test
    void noManagedPolicyPreservesOriginalInlineDocument() {
        assertNull(resolve().inline());
        assertTrue(resolve().managedArns().isEmpty());
        params.putSingle("Policy", ALLOW);
        assertEquals(ALLOW, resolve().inline());
        verifyNoInteractions(iam);
    }

    @Test
    void inlineAndMultipleManagedStatementsFormOneSessionRestriction() throws Exception {
        params.putSingle("Policy", ALLOW);
        params.putSingle("PolicyArns.member.1.arn", ARN);
        params.putSingle("PolicyArns.member.3.arn", ARN + "2");
        when(iam.sessionPolicyDocument(ROLE, ARN)).thenReturn(Optional.of(
                "{\"Statement\":[{\"Effect\":\"Deny\",\"Action\":\"iam:ListRoles\",\"Resource\":\"*\"}]}"));
        when(iam.sessionPolicyDocument(ROLE, ARN + "2")).thenReturn(Optional.of(ALLOW));
        StsSessionPolicies.Resolved combined = resolve();
        assertEquals(ALLOW, combined.inline());
        assertEquals(2, combined.managedArns().size());
        assertEquals(List.of(ARN, ARN + "2"), combined.managedArns());
        verify(iam).sessionPolicyDocument(ROLE, ARN);
        verify(iam).sessionPolicyDocument(ROLE, ARN + "2");
    }

    /**
     * AWS's own answers, as its evaluation suite records them in wire/sts/assume-role-policy-arn-length-bounds.json
     * and wire/sts/assume-role-policy-arns-arn-character-pattern.json. A policy another account has is none to the role.
     */
    @ParameterizedTest
    @CsvSource({"'', " + NOT_A_POLICY, "not-an-arn, " + NOT_A_POLICY, "arn:aws:iam::aws:pol, " + NOT_A_POLICY,
            "arn:aws:iam:us-east-1:111122223333:policy/regional, " + NOT_A_POLICY,
            "arn:aws:iam::111122223333:role/wrong, " + NOT_A_POLICY,
            "arn:aws:s3::111122223333:policy/wrong, " + NOT_A_POLICY,
            FOREIGN + ", " + NO_SUCH_POLICY, "arn:aws-cn:iam::111122223333:policy/foreign, " + NO_SUCH_POLICY,
            "arn:aws:iam::111122223333:policy/limited\u0084, " + NO_SUCH_POLICY})
    void anArnOfNoPolicyTheRoleCanBeGivenIsRefusedAsAwsRefusesIt(String arn, String message) {
        AccountAwareStorageBackend<IamPolicy> policies = AccountAwareStorageBackend.inMemory(ACCOUNT);
        policies.putForAccount("999988887777", FOREIGN, new IamPolicy());
        IamService service = service(policies);

        assertEquals(Optional.of(new StsPolicyArnAnswers.Refusal(400, "ValidationError", message)),
                StsPolicyArnAnswers.refusal("AssumeRole", List.of(arn), 10,
                        named -> service.managedSessionPolicyExists(ROLE, named)));
    }

    /** An operation AWS records no refusal of it for makes the session, which the ARN then allows nothing. */
    @Test
    void anArnOfNoPolicyStaysWithTheSession() {
        params.putSingle("PolicyArns.member.1.arn", ARN);

        assertEquals(List.of(ARN), resolve().managedArns());
        verify(iam).sessionPolicyDocument(ROLE, ARN);
    }

    @Test
    void maximumTenPoliciesIsAcceptedAndElevenRejected() {
        when(iam.sessionPolicyDocument(ROLE, ARN)).thenReturn(Optional.of(ALLOW));
        IntStream.rangeClosed(1, 10).forEach(i -> params.putSingle("PolicyArns.member." + i + ".arn", ARN));
        assertDoesNotThrow(this::resolve);
        clearInvocations(iam);
        params.putSingle("PolicyArns.member.11.arn", ARN);
        assertEquals("ValidationError", assertThrows(AwsException.class, this::resolve).getErrorCode());
        verifyNoInteractions(iam);
    }

    @Test
    void combinedTextLengthIsValidatedBeforeLookup() {
        params.putSingle("PolicyArns.member.1.arn", ARN);
        params.putSingle("Policy", " ".repeat(2048 - ARN.length() - ALLOW.length()) + ALLOW);
        when(iam.sessionPolicyDocument(ROLE, ARN)).thenReturn(Optional.of(ALLOW));
        assertDoesNotThrow(this::resolve);
        clearInvocations(iam);
        params.putSingle("Policy", params.getFirst("Policy") + " ");
        assertEquals("ValidationError", assertThrows(AwsException.class, this::resolve).getErrorCode());
        verifyNoInteractions(iam);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{", "null", "{}", "{\"Statement\":false}", "{\"Statement\":[1]}"})
    void malformedDocumentCannotBecomeUnrestrictedSession(String document) {
        params.putSingle("PolicyArns.member.1.arn", ARN);
        when(iam.sessionPolicyDocument(ROLE, ARN)).thenReturn(Optional.of(document));
        assertEquals("MalformedPolicyDocument", assertThrows(AwsException.class, this::resolve).getErrorCode());
    }

    /** The answers AWS's evaluation suite records for the three operations that assume a role, in wire/sts. */
    @ParameterizedTest
    @MethodSource("unreadablePolicies")
    void anInlinePolicyThatIsNoPolicyIsRefusedAsAwsRefusesIt(String document, String message) {
        params.putSingle("Policy", document);

        assertRefused(message, this::resolve);
        params.putSingle("PolicyArns.member.1.arn", ARN);
        assertRefused(message, this::resolve);
        verifyNoInteractions(iam);
    }

    static Stream<Arguments> unreadablePolicies() {
        return Stream.of(
                Arguments.of("{\"Version\": \"2012-10-17\", \"Statement\": [", endsEarly("Array", 40, 41)),
                Arguments.of("{", endsEarly("Object", 1, 2)),
                Arguments.of("{\"Statement\":[{\"Effect\":\"Allow\"", endsEarly("Object", 15, 32)),
                Arguments.of("{this is not valid json", UNEXPECTED_T),
                Arguments.of("{}", NO_STATEMENT),
                Arguments.of("[]", NO_STATEMENT),
                Arguments.of("{\"Statement\":\"all\"}", NO_STATEMENT),
                Arguments.of("{\"Statement\":[1]}", NO_STATEMENT),
                Arguments.of(ALLOW.replace("Allow", "Allow\u00e9"), "Invalid effect: Allow\u00e9"));
    }

    /**
     * An inline session policy's resources are not completed: AWS's evaluation suite records the refusal for
     * AssumeRoleWithWebIdentity and GetFederationToken, and IAM's guide gives it for the three operations.
     */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "\"Resource\":\"arn:aws:ssm:*\" | arn:aws:ssm:*",
            "\"NotResource\":\"arn:aws:sqs\" | arn:aws:sqs",
            "\"Resource\":[\"*\",\"arn:aws:sqs:us-east-1:111122223333\",\"orders\"] | "
                    + "arn:aws:sqs:us-east-1:111122223333, orders"})
    void anInlinePolicyWithAnIncompleteArnIsRefused(String resource, String invalid) {
        String document = "{\"Statement\":{\"Effect\":\"Deny\",\"Action\":\"*\"," + resource + "}}";
        params.putSingle("Policy", document);

        assertRefused("The following resources are invalid. They must be either '*' or an arn pattern: " + invalid,
                this::resolve);
        assertRefused("The following resources are invalid : " + invalid,
                () -> StsSessionPolicies.checkFederatedInline(document));
        when(iam.sessionPolicyDocument(ROLE, ARN)).thenReturn(Optional.of(document));
        params.remove("Policy");
        params.putSingle("PolicyArns.member.1.arn", ARN);
        assertEquals(List.of(ARN), resolve().managedArns());
    }

    @ParameterizedTest
    @ValueSource(strings = {"arn:aws:s3:::bucket/*", "arn:aws:iam::*:user/${aws:username}", "arn:*:*:*:*:*"})
    void aWholeArnIsAResourceOfAnInlinePolicy(String resource) {
        params.putSingle("Policy", ALLOW.replace("\"*\"", "\"" + resource + "\""));

        assertDoesNotThrow(this::resolve);
    }

    /** GetFederationToken answers a policy that ends too early with a sentence of its own, and the others alike. */
    @Test
    void aFederatedUsersPolicyThatEndsEarlyHasASentenceOfItsOwn() {
        assertRefused("Syntax errors in policy.",
                () -> StsSessionPolicies.checkFederatedInline("{\"Version\": \"2012-10-17\", \"Statement\": ["));
        assertRefused(UNEXPECTED_T, () -> StsSessionPolicies.checkFederatedInline("{this is not valid json"));
        assertRefused(NO_STATEMENT, () -> StsSessionPolicies.checkFederatedInline("{}"));
        assertDoesNotThrow(() -> StsSessionPolicies.checkFederatedInline(ALLOW));
        assertDoesNotThrow(() -> StsSessionPolicies.checkFederatedInline(null));
    }

    private static String endsEarly(String kind, int start, int end) {
        return "Unexpected IOException: Unexpected end-of-input: expected close marker for " + kind
                + " (start marker at " + at(start) + ")\n at " + at(end);
    }

    private static String at(int column) {
        return "[Source: REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: 1, column: "
                + column + "]";
    }

    private static void assertRefused(String message, Executable call) {
        AwsException refused = assertThrows(AwsException.class, call);
        assertEquals("MalformedPolicyDocument", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }

    private static IamService service(AccountAwareStorageBackend<IamPolicy> policies) {
        return new IamService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), policies,
                new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(),
                new RegionResolver("us-east-1", ACCOUNT));
    }

    private StsSessionPolicies.Resolved resolve() {
        return StsSessionPolicies.resolve(params, ROLE, iam);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2008-10-17", "2012-10-17"})
    void eachDocumentRetainsItsOwnPolicyVariableVersion(String version) {
        String variableAllow = "{\"Version\":\"" + version + "\",\"Statement\":{\"Effect\":\"Allow\","
                + "\"Action\":\"iam:ListRoles\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:SourceIdentity\":\"${aws:username}\"}}}}";
        params.putSingle("PolicyArns.member.1.arn", ARN);
        when(iam.sessionPolicyDocument(ROLE, ARN)).thenReturn(Optional.of(variableAllow));
        StsSessionPolicies.Resolved resolved = resolve();
        CallerContext caller = new CallerContext(List.of(ALLOW), resolved.inline(), null)
                .withManagedSessionPolicies(List.of(variableAllow))
                .withPrincipalArn(ROLE)
                .withScpLevels(null);
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        assertEquals("2012-10-17".equals(version) ? IamPolicyEvaluator.Decision.ALLOW : IamPolicyEvaluator.Decision.DENY,
                evaluator.evaluate(caller, List.of(), "iam:ListRoles", "*",
                        Map.of("aws:SourceIdentity", List.of("Alice"), "aws:username", List.of("Alice"))));
        assertEquals(variableAllow, caller.managedSessionPolicyDocuments().getFirst());
    }

    @Test
    void resolvesPolicyFromSessionAccountInsteadOfRequestAccount() {
        AccountAwareStorageBackend<IamPolicy> policies = AccountAwareStorageBackend.inMemory(ACCOUNT);
        IamService service = service(policies);
        IamPolicy policy = service.createPolicy("limited", "/path/", null, ALLOW, null);
        policies.delete(policy.getArn());
        policies.putForAccount("999988887777", policy.getArn(), policy);
        assertEquals(Optional.of(ALLOW),
                service.sessionPolicyDocument("arn:aws:iam::999988887777:role/example", policy.getArn()));
        assertEquals(Optional.empty(), service.sessionPolicyDocument(ROLE, policy.getArn()));
    }

    @Test
    void managedAllowsAreUnitedBeforeIntersectionWithIdentity() {
        String users = ALLOW.replace("iam:ListRoles", "iam:ListUsers");
        CallerContext caller = CallerContext.of(List.of(ALLOW)).withManagedSessionPolicies(List.of(ALLOW, users));
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        assertEquals(IamPolicyEvaluator.Decision.ALLOW,
                evaluator.evaluate(caller, List.of(), "iam:ListRoles", "*", Map.of()));
        assertEquals(IamPolicyEvaluator.Decision.DENY,
                evaluator.evaluate(caller, List.of(), "iam:ListUsers", "*", Map.of()));
        CallerContext expandedIdentity = CallerContext.of(List.of(ALLOW, users))
                .withManagedSessionPolicies(List.of(ALLOW, users));
        assertEquals(IamPolicyEvaluator.Decision.ALLOW,
                evaluator.evaluate(expandedIdentity, List.of(), "iam:ListUsers", "*", Map.of()));
    }

    @Test
    void storedPolicyArnsRoundTripWithoutAliasing() throws Exception {
        List<String> input = new ArrayList<>(List.of(ARN));
        SessionCredential session = new SessionCredential();
        session.setManagedSessionPolicyArns(input);
        input.clear();
        assertEquals(List.of(ARN), session.getManagedSessionPolicyArns());
        assertThrows(UnsupportedOperationException.class, () -> session.getManagedSessionPolicyArns().clear());
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        SessionCredential restored = mapper.readValue(mapper.writeValueAsBytes(session), SessionCredential.class);
        assertEquals(List.of(ARN), restored.getManagedSessionPolicyArns());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void addingIdentityPolicyCannotDropManagedSessionRestrictions(boolean explicitDeny) {
        String users = ALLOW.replace("iam:ListRoles", "iam:ListUsers");
        List<String> policies = explicitDeny
                ? List.of(ALLOW, users.replace("\"Allow\"", "\"Deny\"")) : List.of(ALLOW);
        CallerContext caller = CallerContext.of(List.of(ALLOW))
                .withManagedSessionPolicies(policies)
                .withIdentityPolicy(users)
                .withPrincipalArn(ROLE)
                .withScpLevels(null);
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        assertEquals(IamPolicyEvaluator.Decision.ALLOW,
                evaluator.evaluate(caller, List.of(), "iam:ListRoles", "*", Map.of()));
        assertEquals(IamPolicyEvaluator.Decision.DENY,
                evaluator.evaluate(caller, List.of(), "iam:ListUsers", "*", Map.of()));
    }
}
