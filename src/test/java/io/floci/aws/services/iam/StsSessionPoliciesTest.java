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
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class StsSessionPoliciesTest {
    private static final String ACCOUNT = "111122223333";
    private static final String ARN = "arn:aws:iam::" + ACCOUNT + ":policy/path/limited";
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
        when(iam.sessionPolicyDocument(ACCOUNT, ARN)).thenReturn(
                "{\"Statement\":[{\"Effect\":\"Deny\",\"Action\":\"iam:ListRoles\",\"Resource\":\"*\"}]}");
        when(iam.sessionPolicyDocument(ACCOUNT, ARN + "2")).thenReturn(ALLOW);
        StsSessionPolicies.Resolved combined = resolve();
        assertEquals(ALLOW, combined.inline());
        assertEquals(2, combined.managedArns().size());
        assertEquals(List.of(ARN, ARN + "2"), combined.managedArns());
        verify(iam).sessionPolicyDocument(ACCOUNT, ARN);
        verify(iam).sessionPolicyDocument(ACCOUNT, ARN + "2");
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "not-an-arn", "arn:aws:iam::999988887777:policy/foreign",
            "arn:aws-cn:iam::111122223333:policy/foreign", "arn:aws:iam:us-east-1:111122223333:policy/regional",
            "arn:aws:iam::111122223333:role/wrong", "arn:aws:s3::111122223333:policy/wrong"})
    void invalidOwnerPartitionOrShapeNeverResolvesPolicy(String arn) {
        params.putSingle("PolicyArns.member.1.arn", arn);
        assertEquals("ValidationError", assertThrows(AwsException.class, this::resolve).getErrorCode());
        verifyNoInteractions(iam);
    }

    /**
     * AWS's own answers, as its evaluation suite records them in wire/sts/assume-role-policy-arn-length-bounds.json
     * and wire/sts/assume-role-policy-arns-arn-character-pattern.json.
     */
    @ParameterizedTest
    @CsvSource({
            "arn:aws:iam::aws:pol, At least one ARN in the request is not an IAM Managed Policy ARN.",
            "arn:aws:iam::111122223333:policy/limited\u0084, At least one Policy ARN in the PolicyArns parameter does "
                    + "not match an existing IAM Managed Policy ARN."})
    void anArnOfNoPolicyIsRefusedAsAwsRefusesIt(String arn, String message) {
        params.putSingle("PolicyArns.member.1.arn", arn);

        AwsException refused = assertThrows(AwsException.class,
                () -> StsSessionPolicies.resolve(params, ACCOUNT, "aws", service(AccountAwareStorageBackend.inMemory(ACCOUNT))));

        assertEquals("ValidationError", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
    }

    @Test
    void maximumTenPoliciesIsAcceptedAndElevenRejected() {
        when(iam.sessionPolicyDocument(ACCOUNT, ARN)).thenReturn(ALLOW);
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
        when(iam.sessionPolicyDocument(ACCOUNT, ARN)).thenReturn(ALLOW);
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
        when(iam.sessionPolicyDocument(ACCOUNT, ARN)).thenReturn(document);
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
        return StsSessionPolicies.resolve(params, ACCOUNT, "aws", iam);
    }

    @ParameterizedTest
    @ValueSource(strings = {"2008-10-17", "2012-10-17"})
    void eachDocumentRetainsItsOwnPolicyVariableVersion(String version) {
        String variableAllow = "{\"Version\":\"" + version + "\",\"Statement\":{\"Effect\":\"Allow\","
                + "\"Action\":\"iam:ListRoles\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:SourceIdentity\":\"${aws:username}\"}}}}";
        params.putSingle("PolicyArns.member.1.arn", ARN);
        when(iam.sessionPolicyDocument(ACCOUNT, ARN)).thenReturn(variableAllow);
        StsSessionPolicies.Resolved resolved = resolve();
        CallerContext caller = new CallerContext(List.of(ALLOW), resolved.inline(), null)
                .withManagedSessionPolicies(List.of(iam.sessionPolicyDocument(ACCOUNT, resolved.managedArns().getFirst())))
                .withPrincipalArn("arn:aws:iam::" + ACCOUNT + ":role/example")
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
        assertEquals(ALLOW, service.sessionPolicyDocument("999988887777", policy.getArn()));
        assertThrows(AwsException.class, () -> service.sessionPolicyDocument(ACCOUNT, policy.getArn()));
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
                .withPrincipalArn("arn:aws:iam::" + ACCOUNT + ":role/example")
                .withScpLevels(null);
        IamPolicyEvaluator evaluator = new IamPolicyEvaluator(JacksonConfig.jsonMapper());
        assertEquals(IamPolicyEvaluator.Decision.ALLOW,
                evaluator.evaluate(caller, List.of(), "iam:ListRoles", "*", Map.of()));
        assertEquals(IamPolicyEvaluator.Decision.DENY,
                evaluator.evaluate(caller, List.of(), "iam:ListUsers", "*", Map.of()));
    }
}
