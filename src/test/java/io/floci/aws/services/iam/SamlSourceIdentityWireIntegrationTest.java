package io.floci.aws.services.iam;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SamlMetadata;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.AssumeRoleResponse;
import software.amazon.awssdk.services.sts.model.AssumeRoleWithSamlResponse;
import software.amazon.awssdk.services.sts.model.Credentials;
import software.amazon.awssdk.services.sts.model.PolicyDescriptorType;

import java.time.Instant;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mockingDetails;

/** The source identity, the assertion's keys and the session policies of a session that a SAML assertion opens. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class SamlSourceIdentityWireIntegrationTest {
    private static final String ISSUER = "https://idp.example.test/saml";
    private static final String SAML = "urn:oasis:names:tc:SAML:2.0:assertion";
    private static final String SOURCE = "Person_A";
    private static final String FROM_SOURCE = IamTestPolicies.equal("aws:SourceIdentity", SOURCE);

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @InjectSpy
    IamService iam;

    private IamClient admin;
    private String provider;
    private Role role;

    @BeforeAll
    static void signingCertificate() throws Exception {
        AssumeRoleWithSamlValidationIntegrationTest.createSigningCertificate();
    }

    @BeforeEach
    void createRoleOfAProvider() {
        admin = account.client(IamClient.builder());
        provider = admin.createSAMLProvider(request -> request.name("idp").samlMetadataDocument(SamlMetadata.forEntity(
                ISSUER, AssumeRoleWithSamlValidationIntegrationTest.certificateBase64))).samlProviderArn();
        role = account.role(IamTestPolicies.trust(provider, "[\"sts:AssumeRoleWithSAML\",\"sts:SetSourceIdentity\"]")
                .replace("\"AWS\"", "\"Federated\""), IamTestPolicies.allowIf(FROM_SOURCE, "\"iam:ListRoles\""));
    }

    @Test
    void verifiedSamlSessionEnforcesDownstreamSourceIdentity() {
        Credentials session = assume("present", null, null);
        account.client(IamClient.builder(), session).listRoles();
        account.setPolicy(role, IamTestPolicies.allowIf(
                IamTestPolicies.equal("aws:SourceIdentity", "Other"), "\"iam:ListRoles\""));
        assertReads(session, false);
        assertSource(session, SOURCE);
    }

    @Test
    void aSessionWithoutASourceIdentityHasNone() {
        Credentials session = assume("absent", null, null);
        assertReads(session, false);
        assertSource(session, null);
    }

    @Test
    void aChainedSessionKeepsTheSourceIdentity() {
        String actions = "[\"sts:AssumeRole\",\"sts:SetSourceIdentity\"]";
        Role child = account.role(IamTestPolicies.trustIf(IamTestPolicies.equal("sts:SourceIdentity", SOURCE),
                role.arn(), actions), IamTestPolicies.allowIf(FROM_SOURCE, "\"iam:ListRoles\""));
        account.setPolicy(role, IamTestPolicies.allow(actions, child.arn()));
        Credentials session = assume("present", null, null);
        assertSource(session, SOURCE);
        StsClient caller = account.client(StsClient.builder(), session);
        AssumeRoleResponse chained = caller.assumeRole(request -> request
                .roleArn(child.arn()).roleSessionName("chain"));
        assertEquals(SOURCE, chained.sourceIdentity());
        assertReads(chained.credentials(), true);
        clearInvocations(iam);
        AwsSdkErrors.assertAwsError("ValidationError", 400, () -> caller.assumeRole(request -> request
                .roleArn(child.arn()).roleSessionName("changed").sourceIdentity("Other")));
        assertNoSessionIssued();
    }

    /**
     * The IAM User Guide's keys of an assertion that "can be used in subsequent requests to authorize AWS operations in
     * other services and AssumeRole calls", in the role's own policy, in a bucket's and in another role's trust policy.
     */
    @ParameterizedTest
    @CsvSource({"saml:sub, saml-subject", "saml:sub_type, persistent", "saml:namequalifier, -"})
    void aSessionsRequestsCarryTheKeysOfItsAssertion(String key, String value) {
        AssumeRoleWithSamlResponse opened = open("absent", null, null);
        Credentials session = opened.credentials();
        String given = "-".equals(value) ? opened.nameQualifier() : value;
        String bucket = "saml-keys-" + account.id();
        Role child = account.role(IamTestPolicies.trust(role.arn(), "\"sts:AssumeRole\""),
                IamTestPolicies.allow("\"s3:*\"", "*"));
        S3Client owner = account.client(S3Client.builder().forcePathStyle(true));
        owner.createBucket(request -> request.bucket(bucket));
        try {
            S3Client reader = account.client(S3Client.builder().forcePathStyle(true), session);
            StsClient caller = account.client(StsClient.builder(), session);
            for (String named : List.of(given, "other")) {
                boolean holds = named.equals(given);
                account.setPolicy(role, IamTestPolicies.allowIf(IamTestPolicies.equal(key, named),
                        "\"iam:ListRoles\""));
                assertReads(session, holds);

                account.setPolicy(role, IamTestPolicies.allow("\"*\"", "*"));
                String policy = IamTestPolicies.deny(IamTestPolicies.trustIf(IamTestPolicies.equal(key, named),
                        role.arn(), "\"s3:ListBucket\",\"Resource\":\"arn:aws:s3:::" + bucket + "\""));
                owner.putBucketPolicy(request -> request.bucket(bucket).policy(policy));
                assertAllowed(!holds, () -> reader.listObjectsV2(request -> request.bucket(bucket)));

                account.setTrust(child, IamTestPolicies.trustIf(IamTestPolicies.equal(key, named), role.arn(),
                        "\"sts:AssumeRole\""));
                assertAllowed(holds, () -> caller.assumeRole(request -> request.roleArn(child.arn())
                        .roleSessionName("chain")));
            }
        } finally {
            owner.deleteBucket(request -> request.bucket(bucket));
        }
    }

    private static void assertAllowed(boolean allowed, Executable call) {
        if (allowed) {
            assertDoesNotThrow(call);
        } else {
            AwsSdkErrors.assertAwsError("AccessDenied", 403, call);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"no-value", "two-values", "two-attributes"})
    void signedInvalidSourceCardinalityDoesNotIssueCredentials(String scenario) {
        clearInvocations(iam);
        AwsSdkErrors.assertAwsError("InvalidIdentityToken", 400, () -> assume(scenario, null, null));
        assertNoSessionIssued();
    }

    /**
     * The session policies, inline and managed: an effect, an action and the source identity it is for. The role's own
     * policy lets the session list roles alone. An empty one is a request whose list of managed policies is empty.
     */
    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "-, -, true", "Allow iam:ListRoles, -, true", "Deny iam:ListRoles, -, false",
            "Allow iam:ListUsers, -, false", "Allow iam:ListRoles Other, -, false", "Allow iam:*, -, true",
            "-, '', true", "-, Allow iam:ListRoles, true", "-, Deny iam:ListRoles, false",
            "-, Allow iam:ListUsers, false", "-, Allow iam:ListRoles Other, false", "-, Allow iam:*, true",
            "Allow iam:ListRoles, Allow iam:ListUsers, true", "Deny iam:ListRoles, Allow iam:ListRoles, false"})
    void samlSessionPoliciesRestrictSignedDownstreamRequests(String inline, String managed, boolean reads) {
        List<PolicyDescriptorType> policies = managed == null ? null : managed.isEmpty() ? List.of()
                : List.of(managed(admin.createPolicy(request -> request.policyName("session")
                        .policyDocument(policy(managed))).policy().arn()));
        Credentials session = assume("present", inline == null ? null : policy(inline), policies);
        assertReads(session, reads);
        AwsSdkErrors.assertAwsError("AccessDenied", 403, account.client(IamClient.builder(), session)::listUsers);
        assertSource(session, SOURCE);
    }

    /** Also once a policy is created under its ARN. */
    @Test
    void aManagedPolicyThatDoesNotExistAllowsTheSessionNothing() {
        Credentials session = assume("present", null,
                List.of(managed("arn:aws:iam::" + account.id() + ":policy/later")));
        assertReads(session, false);
        admin.createPolicy(request -> request.policyName("later").policyDocument(policy("Allow iam:ListRoles")));
        assertReads(session, false);
    }

    private static PolicyDescriptorType managed(String arn) {
        return PolicyDescriptorType.builder().arn(arn).build();
    }

    private static String policy(String effectActionAndSource) {
        String[] parts = effectActionAndSource.split(" ");
        String action = "\"" + parts[1] + "\"";
        String allow = parts.length == 2 ? IamTestPolicies.allow(action, "*")
                : IamTestPolicies.allowIf(IamTestPolicies.equal("aws:SourceIdentity", parts[2]), action);
        return "Deny".equals(parts[0]) ? IamTestPolicies.deny(allow) : allow;
    }

    private void assertReads(Credentials session, boolean reads) {
        IamClient caller = account.client(IamClient.builder(), session);
        if (reads) {
            caller.listRoles();
        } else {
            AwsSdkErrors.assertAwsError("AccessDenied", 403, caller::listRoles);
        }
    }

    private void assertSource(Credentials session, String source) {
        assertEquals(source, iam.findSourceIdentity(session.accessKeyId(), session.sessionToken()));
        assertNull(iam.findSourceIdentity(session.accessKeyId(), "wrong-token"));
    }

    private void assertNoSessionIssued() {
        assertTrue(mockingDetails(iam).getInvocations().stream()
                .noneMatch(call -> "registerSession".equals(call.getMethod().getName())));
    }

    private Credentials assume(String scenario, String policy, List<PolicyDescriptorType> policies) {
        return open(scenario, policy, policies).credentials();
    }

    private AssumeRoleWithSamlResponse open(String scenario, String policy, List<PolicyDescriptorType> policies) {
        String assertion = AssumeRoleWithSamlValidationIntegrationTest.assertion(role.arn(), provider,
                Instant.now().plusSeconds(1800), "urn:amazon:webservices", ISSUER, true, false,
                factory -> List.of(AssumeRoleWithSamlValidationIntegrationTest.enveloped(factory)),
                document -> addSource(document, scenario));
        // The SDK doesn't sign this operation.
        return account.client(StsClient.builder()).assumeRoleWithSAML(request -> request.roleArn(role.arn())
                .principalArn(provider).samlAssertion(assertion).durationSeconds(900).policy(policy)
                .policyArns(policies));
    }

    private static void addSource(Document document, String scenario) {
        if ("absent".equals(scenario)) {
            return;
        }
        Element attribute = document.createElementNS(SAML, "saml:Attribute");
        attribute.setAttribute("Name", "https://aws.amazon.com/SAML/Attributes/SourceIdentity");
        if (!"no-value".equals(scenario)) {
            Element value = document.createElementNS(SAML, "saml:AttributeValue");
            value.setTextContent(SOURCE);
            attribute.appendChild(value);
            if ("two-values".equals(scenario)) {
                attribute.appendChild(value.cloneNode(true));
            }
        }
        Element statement = (Element) document.getElementsByTagNameNS(SAML, "AttributeStatement").item(0);
        statement.appendChild(attribute);
        if ("two-attributes".equals(scenario)) {
            statement.appendChild(attribute.cloneNode(true));
        }
    }
}
