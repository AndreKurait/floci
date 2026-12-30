package io.floci.aws.services.iam;

import io.floci.aws.core.common.CompactJws;
import io.floci.aws.services.eks.EksOidcService;
import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleResponse;
import software.amazon.awssdk.services.sts.model.AssumeRoleWithWebIdentityResponse;
import software.amazon.awssdk.services.sts.model.Credentials;
import software.amazon.awssdk.services.sts.model.PolicyDescriptorType;
import software.amazon.awssdk.services.sts.model.StsException;
import tools.jackson.databind.ObjectMapper;

import java.security.KeyFactory;
import java.security.PrivateKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mockingDetails;

/** What a web identity token gives its session: the source identity, who may set it, and the token's keys. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class WebIdentitySourceIdentityIntegrationTest {
    private static final String CLAIM = "https://aws.amazon.com/source_identity";
    private static final String BOTH = "[\"sts:AssumeRoleWithWebIdentity\",\"sts:SetSourceIdentity\"]";
    private static final String READS =
            IamTestPolicies.allowIf(IamTestPolicies.equal("aws:SourceIdentity", "Person_A"), "\"iam:ListRoles\"");

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @InjectSpy
    IamService iam;
    @Inject
    EksOidcService oidc;
    @Inject
    ObjectMapper mapper;

    private String issuer;
    private String provider;

    @BeforeEach
    void nameAnIssuer() {
        issuer = oidc.newIssuerUrl("us-east-1");
        provider = "arn:aws:iam::" + account.id() + ":oidc-provider/" + issuer.substring("https://".length());
    }

    @ParameterizedTest
    @CsvSource({"named, missing, AccessDenied", "named, deny, AccessDenied", "named, mismatch, AccessDenied",
            "absent, condition, AccessDenied", "short, allow, ValidationError", "blank, allow, ValidationError",
            "number, allow, InvalidIdentityToken", "null, allow, InvalidIdentityToken",
            "tampered, allow, InvalidIdentityToken"})
    void aClaimThatIsNotTrustedOrNotOneIssuesNoSession(String claim, String trust, String refusal) throws Exception {
        Role role = account.role(trust(trust), READS);
        String token = token(claim);
        clearInvocations(iam);
        assertEquals(refusal, assertThrows(StsException.class, () -> assume(role, token, List.of()))
                .awsErrorDetails().errorCode());
        assertTrue(mockingDetails(iam).getInvocations().stream()
                .noneMatch(call -> "registerSession".equals(call.getMethod().getName())));
    }

    /** {@code managed} is the action that a managed session policy allows. */
    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {"named, allow, -, true", "named, condition, -, true",
            "absent, missing, -, false", "named, allow, iam:ListRoles, true", "named, allow, iam:ListUsers, false"})
    void verifiedClaimReachesTheSignedSession(String claim, String trust, String managed, boolean reads)
            throws Exception {
        Role role = account.role(trust(trust), READS);
        List<PolicyDescriptorType> policies = managed == null ? List.of() : List.of(PolicyDescriptorType.builder()
                .arn(account.client(IamClient.builder()).createPolicy(request -> request.policyName("session")
                        .policyDocument(IamTestPolicies.allow("\"" + managed + "\"", "*"))).policy().arn()).build());
        AssumeRoleWithWebIdentityResponse response = assume(role, token(claim), policies);
        Credentials session = response.credentials();
        assertEquals("absent".equals(claim) ? null : "Person_A", response.sourceIdentity());
        assertTrue(response.assumedRoleUser().arn().contains(":assumed-role/" + role.roleName() + "/source"));
        assertEquals(response.sourceIdentity(), iam.findSourceIdentity(session.accessKeyId(), session.sessionToken()));
        assertNull(iam.findSourceIdentity(session.accessKeyId(), "wrong-token"));
        assertFalse(iam.issuedSessionCandidates(session.accessKeyId()).getFirst().isAssumeRoleIssued());
        assertNotNull(iam.issuedSessionCandidates(session.accessKeyId()).getFirst().getIssuedAt());
        IamClient caller = account.client(IamClient.builder(), session);
        if (!reads) {
            AwsSdkErrors.assertAwsError("AccessDenied", 403, caller::listRoles);
            return;
        }
        caller.listRoles();
        if ("allow".equals(trust) && managed == null) {
            assertChain(role, session);
        }
    }

    /**
     * The keys of a token that the IAM User Guide marks "Available in session"
     * (reference_policies_iam-condition-keys.html#condition-keys-wif); the others are the trust policy's alone.
     */
    @ParameterizedTest
    @CsvSource({"sub, subject", "aud, sts.amazonaws.com"})
    void aSessionsRequestsCarryTheKeysOfItsToken(String key, String value) throws Exception {
        Role role = account.role(trust("allow"), READS);
        Credentials session = assume(role, token("absent"), List.of()).credentials();
        FederatedSessionAssertions.assertCarried(account, role, session, keyOfIssuer(key), value);
    }

    /** {@code amr} is multivalued, so a policy asks it with a set operator. */
    @Test
    void aSessionsRequestsCarryEachValueOfAListAndNoKeyTheGuideKeepsFromThem() throws Exception {
        Role role = account.role(trust("allow"), READS);
        Credentials session = assume(role, token("methods"), List.of()).credentials();
        IamClient caller = account.client(IamClient.builder(), session);
        for (String method : List.of("pwd", "mfa", "otp")) {
            account.setPolicy(role, IamTestPolicies.allowIf("{\"ForAnyValue:StringEquals\":{\""
                    + keyOfIssuer("amr") + "\":\"" + method + "\"}}", "\"iam:ListRoles\""));
            FederatedSessionAssertions.assertAllowed(!"otp".equals(method), caller::listRoles);
        }
        for (String key : List.of("oaud", "email")) {
            account.setPolicy(role, IamTestPolicies.allowIf("{\"Null\":{\"" + keyOfIssuer(key) + "\":\"true\"}}",
                    "\"iam:ListRoles\""));
            FederatedSessionAssertions.assertAllowed(true, caller::listRoles);
        }
    }

    private String keyOfIssuer(String key) {
        return issuer.substring("https://".length()) + ":" + key;
    }

    private void assertChain(Role parent, Credentials session) {
        String actions = "[\"sts:AssumeRole\",\"sts:SetSourceIdentity\"]";
        Role child = account.role(IamTestPolicies.trustIf(IamTestPolicies.equal("sts:SourceIdentity", "Person_A"),
                parent.arn(), actions), IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        account.setPolicy(parent, IamTestPolicies.allow(actions, child.arn()));
        StsClient caller = account.client(StsClient.builder(), session);
        AssumeRoleResponse chained = caller.assumeRole(request -> request
                .roleArn(child.arn()).roleSessionName("chained"));
        assertEquals("Person_A", chained.sourceIdentity());
        assertEquals("Person_A", iam.findSourceIdentity(chained.credentials().accessKeyId(),
                chained.credentials().sessionToken()));
        AwsSdkErrors.assertAwsError("ValidationError", 400, () -> caller.assumeRole(request -> request
                .roleArn(child.arn()).roleSessionName("changed").sourceIdentity("Other")));
    }

    private String trust(String kind) {
        String trust = switch (kind) {
            case "missing" -> IamTestPolicies.trust(provider, "\"sts:AssumeRoleWithWebIdentity\"");
            case "condition" -> IamTestPolicies.trustIf(
                    IamTestPolicies.equal("sts:SourceIdentity", "Person_A"), provider, BOTH);
            case "mismatch" -> IamTestPolicies.trustIf(
                    IamTestPolicies.equal("sts:SourceIdentity", "Other"), provider, BOTH);
            case "deny" -> IamTestPolicies.both(IamTestPolicies.trust(provider, BOTH),
                    IamTestPolicies.deny(IamTestPolicies.trust(provider, "\"sts:SetSourceIdentity\"")));
            default -> IamTestPolicies.trust(provider, BOTH);
        };
        return trust.replace("\"AWS\"", "\"Federated\"");
    }

    private AssumeRoleWithWebIdentityResponse assume(Role role, String token, List<PolicyDescriptorType> policies) {
        // The SDK doesn't sign this operation.
        return account.client(StsClient.builder()).assumeRoleWithWebIdentity(request -> request.roleArn(role.arn())
                .roleSessionName("source").webIdentityToken(token).policyArns(policies));
    }

    private String token(String kind) throws Exception {
        String privateKey = oidc.ensureKeyForAccount(account.id(), "cluster", issuer).getPrivateKey();
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(
                new PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKey)));
        Map<String, Object> claims = new LinkedHashMap<>(Map.of("iss", issuer, "sub", "subject",
                "aud", "sts.amazonaws.com", "exp", Instant.now().plusSeconds(3600).getEpochSecond()));
        if ("methods".equals(kind)) {
            claims.put("amr", List.of("pwd", "mfa"));
            claims.put("email", "subject@example.com");
        } else if (!"absent".equals(kind)) {
            claims.put(CLAIM, switch (kind) {
                case "short" -> "x";
                case "blank" -> "";
                case "number" -> 12;
                case "null" -> null;
                default -> "Person_A";
            });
        }
        String token = CompactJws.sign(mapper.writeValueAsBytes(Map.of("alg", "RS256")),
                mapper.writeValueAsBytes(claims), key, "SHA256withRSA");
        if ("tampered".equals(kind)) {
            claims.put(CLAIM, "Attacker");
            String[] parts = token.split("\\.", -1);
            return parts[0] + "." + Base64.getUrlEncoder().withoutPadding().encodeToString(
                    mapper.writeValueAsBytes(claims)) + "." + parts[2];
        }
        return token;
    }
}
