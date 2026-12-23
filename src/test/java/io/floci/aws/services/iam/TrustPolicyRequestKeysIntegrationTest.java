package io.floci.aws.services.iam;

import io.floci.aws.core.common.CompactJws;
import io.floci.aws.services.eks.EksOidcService;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import software.amazon.awssdk.auth.credentials.AnonymousCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.auth.credentials.StaticCredentialsProvider;
import software.amazon.awssdk.awscore.AwsRequestOverrideConfiguration;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.IamException;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;
import software.amazon.awssdk.services.sts.model.StsException;
import software.amazon.awssdk.services.sts.model.Tag;
import tools.jackson.databind.ObjectMapper;

import javax.xml.crypto.dsig.Transform;
import javax.xml.crypto.dsig.spec.TransformParameterSpec;
import java.io.ByteArrayInputStream;
import java.net.URI;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.spec.PKCS8EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A role's trust policy reads the keys of the request that assumes the role, as every other policy does: the
 * connection it was sent on, the headers it carries, the Region and time it was made in, and the role's account.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class TrustPolicyRequestKeysIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ACCOUNT_ROOT = "{\"AWS\":\"arn:aws:iam::" + ACCOUNT + ":root\"}";
    private static final String ISSUER = "https://idp.example.test/saml";
    private static final String SAML = "urn:oasis:names:tc:SAML:2.0:assertion";
    private static final String SOURCE_IDENTITY = "Person_A";
    private static final String REFERER = "https://app.example.test/start";
    private static final AwsCredentialsProvider ROOT =
            StaticCredentialsProvider.create(AwsBasicCredentials.create("test", "test"));

    /** A key of the request, in a condition the test's plain request over loopback meets and in one it does not. */
    enum RequestKey {
        SECURE_TRANSPORT("{\"Bool\":{\"aws:SecureTransport\":\"false\"}}",
                "{\"Bool\":{\"aws:SecureTransport\":\"true\"}}"),
        SOURCE_IP("{\"IpAddress\":{\"aws:SourceIp\":[\"127.0.0.0/8\",\"::1/128\"]}}",
                "{\"IpAddress\":{\"aws:SourceIp\":\"192.0.2.0/24\"}}"),
        USER_AGENT("{\"StringLike\":{\"aws:UserAgent\":\"aws-sdk-java/*\"}}",
                "{\"StringEquals\":{\"aws:UserAgent\":\"another-agent\"}}"),
        REFERER_HEADER("{\"StringEquals\":{\"aws:referer\":\"" + REFERER + "\"}}",
                "{\"StringEquals\":{\"aws:referer\":\"https://other.example.test/\"}}"),
        REQUESTED_REGION("{\"StringEquals\":{\"aws:RequestedRegion\":\"us-east-1\"}}",
                "{\"StringEquals\":{\"aws:RequestedRegion\":\"eu-west-1\"}}"),
        RESOURCE_ACCOUNT("{\"StringEquals\":{\"aws:ResourceAccount\":\"" + ACCOUNT + "\"}}",
                "{\"StringEquals\":{\"aws:ResourceAccount\":\"111111111111\"}}"),
        CURRENT_TIME("{\"DateGreaterThan\":{\"aws:CurrentTime\":\"2020-01-01T00:00:00Z\"}}",
                "{\"DateLessThan\":{\"aws:CurrentTime\":\"2020-01-01T00:00:00Z\"}}"),
        EPOCH_TIME("{\"NumericGreaterThan\":{\"aws:EpochTime\":\"1577836800\"}}",
                "{\"NumericLessThan\":{\"aws:EpochTime\":\"1577836800\"}}"),
        VIA_AWS_SERVICE("{\"Bool\":{\"aws:ViaAWSService\":\"false\"}}",
                "{\"Bool\":{\"aws:ViaAWSService\":\"true\"}}"),
        VIA_AWS_MCP_SERVICE("{\"Bool\":{\"aws:ViaAWSMCPService\":\"false\"}}",
                "{\"Bool\":{\"aws:ViaAWSMCPService\":\"true\"}}");

        private final String met;
        private final String notMet;

        RequestKey(String met, String notMet) {
            this.met = met;
            this.notMet = notMet;
        }
    }

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iamService;

    @Inject
    EksOidcService oidc;

    @Inject
    ObjectMapper mapper;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String name = "trust-keys-" + UUID.randomUUID();
    private IamClient admin;

    @BeforeAll
    static void signingCertificate() throws Exception {
        AssumeRoleWithSamlValidationIntegrationTest.createSigningCertificate();
    }

    @BeforeEach
    void openAdmin() {
        admin = IamClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1).credentialsProvider(ROOT)
                .build();
        cleanup.register(admin::close);
    }

    @AfterEach
    void removeSigningKey() {
        oidc.deleteKey(name);
    }

    // Catches: an account root assuming a role of its own account past a Deny its trust policy makes on the request.
    @ParameterizedTest
    @EnumSource(RequestKey.class)
    void theAccountRootsAssumeRole(RequestKey key) {
        StsClient sts = sts(ROOT);

        assertTrustReads(key, ACCOUNT_ROOT, "sts:AssumeRole", assumeRole(sts));
    }

    // Catches: a user assuming a role past a Deny its trust policy makes on the request.
    @ParameterizedTest
    @EnumSource(RequestKey.class)
    void aUsersAssumeRole(RequestKey key) throws Exception {
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "trust-keys-", "assume",
                "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"sts:AssumeRole\",\"Resource\":\"*\"}}")) {
            StsClient sts = sts(StaticCredentialsProvider.create(AwsBasicCredentials.create(
                    user.accessKeyId(), user.secretAccessKey())));

            assertTrustReads(key, ACCOUNT_ROOT, "sts:AssumeRole", assumeRole(sts));
        }
    }

    // Catches: a role session assuming another role past a Deny that role's trust policy makes on the request.
    @ParameterizedTest
    @EnumSource(RequestKey.class)
    void aRoleSessionsAssumeRole(RequestKey key) {
        String caller = role("caller", "{\"Version\":\"2012-10-17\",\"Statement\":"
                + statement("Allow", ACCOUNT_ROOT, "sts:AssumeRole", null) + "}");
        permits("caller", "sts:AssumeRole", null);
        Credentials session = registered(assumeRole(sts(ROOT)).apply(caller));

        assertTrustReads(key, ACCOUNT_ROOT, "sts:AssumeRole", assumeRole(sts(provider(session))));
    }

    // Catches: a SAML assertion's holder assuming a role past a Deny its trust policy makes on the request.
    @ParameterizedTest
    @EnumSource(RequestKey.class)
    void aSamlIdentitysAssumeRole(RequestKey key) {
        String provider = samlProvider();
        StsClient sts = sts(AnonymousCredentialsProvider.create());

        assertTrustReads(key, "{\"Federated\":\"" + provider + "\"}", "sts:AssumeRoleWithSAML",
                assumeRoleWithSaml(sts, provider, document -> { }));
    }

    // Catches: a web identity token's holder assuming a role past a Deny its trust policy makes on the request.
    @ParameterizedTest
    @EnumSource(RequestKey.class)
    void aWebIdentitysAssumeRole(RequestKey key) {
        String issuer = oidc.newIssuerUrl("us-east-1");
        StsClient sts = sts(AnonymousCredentialsProvider.create());

        assertTrustReads(key, "{\"Federated\":\"" + oidcProvider(issuer) + "\"}", "sts:AssumeRoleWithWebIdentity",
                assumeRoleWithWebIdentity(sts, token(issuer)));
    }

    // Catches: a token's holder assuming a role past a Deny its trust policy makes on the provider or on the issuer.
    @Test
    void aWebIdentitysProviderAndIssuer() {
        String issuer = oidc.newIssuerUrl("us-east-1");
        String provider = oidcProvider(issuer);
        String principal = "{\"Federated\":\"" + provider + "\"}";
        Function<String, Credentials> assume = assumeRoleWithWebIdentity(sts(AnonymousCredentialsProvider.create()),
                token(issuer));

        assertTrustReads("provider", isFrom("aws:FederatedProvider", provider),
                isFrom("aws:FederatedProvider", oidcProvider("https://other.example.test")), principal,
                "sts:AssumeRoleWithWebIdentity", assume);
        assertTrustReads("issuer", isFrom("aws:OriginIdentity/Issuer", issuer.substring("https://".length())),
                isFrom("aws:OriginIdentity/Issuer", issuer), principal, "sts:AssumeRoleWithWebIdentity", assume);
    }

    // Catches: an assertion's holder assuming a role past a Deny its trust policy makes on the key that signed it, or
    // a SAML provider described as an OpenID Connect one.
    @Test
    void aSamlIdentitysIssuer() throws Exception {
        String provider = samlProvider();
        String principal = "{\"Federated\":\"" + provider + "\"}";
        Function<String, Credentials> assume = assumeRoleWithSaml(sts(AnonymousCredentialsProvider.create()), provider,
                document -> { });
        Certificate signing = CertificateFactory.getInstance("X.509").generateCertificate(new ByteArrayInputStream(
                Base64.getDecoder().decode(AssumeRoleWithSamlValidationIntegrationTest.certificateBase64)));
        String keyHash = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-384")
                .digest(signing.getPublicKey().getEncoded()));

        assertTrustReads("issuer", isFrom("aws:OriginIdentity/Issuer", keyHash),
                isFrom("aws:OriginIdentity/Issuer", ISSUER), principal, "sts:AssumeRoleWithSAML", assume);
        assertTrustReads("provider", "{\"Null\":{\"aws:FederatedProvider\":\"true\"}}",
                "{\"Null\":{\"aws:FederatedProvider\":\"false\"}}", principal, "sts:AssumeRoleWithSAML", assume);
    }

    // Catches: a web identity session whose requests do not say which provider it came from, one that loses its source
    // identity to it, or a session assumed from it that says so too.
    @Test
    void aWebIdentitySessionsOwnRequestsCarryItsProvider() throws Exception {
        String issuer = oidc.newIssuerUrl("us-east-1");
        String provider = oidcProvider(issuer);
        StsClient unsigned = sts(AnonymousCredentialsProvider.create());
        String web = role("web", "{\"Version\":\"2012-10-17\",\"Statement\":{\"Effect\":\"Allow\",\"Principal\":"
                + "{\"Federated\":\"" + provider + "\"},\"Action\":[\"sts:AssumeRoleWithWebIdentity\","
                + "\"sts:TagSession\",\"sts:SetSourceIdentity\"]}}");
        Credentials identified = registered(assumeRoleWithWebIdentity(unsigned, tokenWithSessionClaims(issuer))
                .apply(web));
        permits("web", "iam:GetRole", "{\"StringEquals\":{\"aws:FederatedProvider\":\"" + provider
                + "\",\"aws:SourceIdentity\":\"" + SOURCE_IDENTITY + "\"}}");
        assertEquals(web, getRole(identified, "web"));

        permits("web", "iam:GetRole", isFrom("aws:FederatedProvider", oidcProvider("https://other.example.test")));
        assertEquals(403, assertThrows(IamException.class, () -> getRole(identified, "web")).statusCode());
        permits("web", "iam:GetRole", "{\"Null\":{\"aws:OriginIdentity/Issuer\":\"true\"}}");
        assertEquals(web, getRole(identified, "web"));

        permits("web", "sts:AssumeRole", null);
        String next = role("next", "{\"Version\":\"2012-10-17\",\"Statement\":"
                + statement("Allow", ACCOUNT_ROOT, "sts:AssumeRole", isFrom("aws:FederatedProvider", provider)) + "}");
        permits("next", "iam:GetRole", "{\"Null\":{\"aws:FederatedProvider\":\"true\"}}");
        Credentials plain = registered(assumeRoleWithWebIdentity(unsigned, token(issuer)).apply(web));
        Credentials chained = registered(assumeRole(sts(provider(plain))).apply(next));
        assertEquals(next, getRole(chained, "next"));
    }

    // Catches: tags or a source identity set on a session past a Deny the trust policy makes on the request alone for
    // sts:TagSession or sts:SetSourceIdentity, read without the request's keys.
    @ParameterizedTest
    @EnumSource(value = RequestKey.class, names = {"SECURE_TRANSPORT", "SOURCE_IP"})
    void whatAnAssumedSessionCarries(RequestKey key) throws Exception {
        StsClient signed = sts(ROOT);
        assertSessionTrustReads(key, "assume", ACCOUNT_ROOT, "sts:AssumeRole", role -> signed.assumeRole(
                r -> r.roleArn(role).roleSessionName("keys").sourceIdentity(SOURCE_IDENTITY)
                        .tags(Tag.builder().key("Project").value("blue").build())).credentials());

        String provider = samlProvider();
        StsClient unsigned = sts(AnonymousCredentialsProvider.create());
        assertSessionTrustReads(key, "saml", "{\"Federated\":\"" + provider + "\"}", "sts:AssumeRoleWithSAML",
                assumeRoleWithSaml(unsigned, provider, TrustPolicyRequestKeysIntegrationTest::addSessionAttributes));

        String issuer = oidc.newIssuerUrl("us-east-1");
        String token = tokenWithSessionClaims(issuer);
        assertSessionTrustReads(key, "web", "{\"Federated\":\"" + oidcProvider(issuer) + "\"}",
                "sts:AssumeRoleWithWebIdentity", assumeRoleWithWebIdentity(unsigned, token));
    }

    // Catches: a request no AWS credentials sign described as the call of a signer that is not a service.
    @Test
    void anUnsignedRequestHasNoKeyOfASigner() {
        String signer = "{\"Null\":{\"aws:PrincipalIsAWSService\":\"false\"}}";
        String provider = samlProvider();
        String issuer = oidc.newIssuerUrl("us-east-1");
        StsClient sts = sts(AnonymousCredentialsProvider.create());

        String samlRole = role("saml", trust("{\"Federated\":\"" + provider + "\"}", "sts:AssumeRoleWithSAML", signer));
        String webRole = role("web", trust("{\"Federated\":\"" + oidcProvider(issuer) + "\"}",
                "sts:AssumeRoleWithWebIdentity", signer));

        assertNotNull(registered(assumeRoleWithSaml(sts, provider, document -> { }).apply(samlRole)));
        assertNotNull(registered(assumeRoleWithWebIdentity(sts, token(issuer)).apply(webRole)));
    }

    /**
     * The trust policy refuses the tags and the source identity of the session {@code assume} asks for where its Deny
     * on that action alone is on a condition the request meets, and lets them through where it is on another value.
     */
    private void assertSessionTrustReads(RequestKey key, String suffix, String principal, String action,
                                         Function<String, Credentials> assume) {
        String allow = "{\"Effect\":\"Allow\",\"Principal\":" + principal + ",\"Action\":[\"" + action
                + "\",\"sts:TagSession\",\"sts:SetSourceIdentity\"]}";
        String role = role(suffix, "{\"Version\":\"2012-10-17\",\"Statement\":[" + allow + "]}");
        for (String sessionAction : List.of("sts:TagSession", "sts:SetSourceIdentity")) {
            trusts(suffix, "{\"Version\":\"2012-10-17\",\"Statement\":[" + allow + ","
                    + statement("Deny", principal, sessionAction, key.met) + "]}");
            StsException denied = assertThrows(StsException.class, () -> registered(assume.apply(role)),
                    action + " " + sessionAction);
            assertEquals("AccessDenied", denied.awsErrorDetails().errorCode());
            assertTrue(denied.awsErrorDetails().errorMessage().contains(sessionAction),
                    denied.awsErrorDetails().errorMessage());

            trusts(suffix, "{\"Version\":\"2012-10-17\",\"Statement\":[" + allow + ","
                    + statement("Deny", principal, sessionAction, key.notMet) + "]}");
            assertNotNull(registered(assume.apply(role)));
        }
    }

    /**
     * The trust policy refuses the request where its Deny is on a condition the request meets, and lets it through
     * where it is on another value of the same key, or where its Allow needs the value the request has.
     */
    private void assertTrustReads(RequestKey key, String principal, String action,
                                  Function<String, Credentials> assume) {
        assertTrustReads("role", key.met, key.notMet, principal, action, assume);
    }

    private void assertTrustReads(String suffix, String met, String notMet, String principal, String action,
                                  Function<String, Credentials> assume) {
        String role = role(suffix, trust(principal, action, met));

        StsException denied = assertThrows(StsException.class, () -> registered(assume.apply(role)));
        assertEquals("AccessDenied", denied.awsErrorDetails().errorCode());
        assertEquals(403, denied.statusCode());

        trusts(suffix, trust(principal, action, notMet));
        assertNotNull(registered(assume.apply(role)));

        trusts(suffix, "{\"Version\":\"2012-10-17\",\"Statement\":"
                + statement("Allow", principal, action, met) + "}");
        assertNotNull(registered(assume.apply(role)));
    }

    /** A trust policy allowing {@code principal} the {@code action}, but not where {@code denied} holds. */
    private static String trust(String principal, String action, String denied) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + statement("Allow", principal, action, null) + ","
                + statement("Deny", principal, action, denied) + "]}";
    }

    private static String statement(String effect, String principal, String action, String condition) {
        return "{\"Effect\":\"" + effect + "\",\"Principal\":" + principal + ",\"Action\":\"" + action + "\""
                + (condition == null ? "" : ",\"Condition\":" + condition) + "}";
    }

    private static String isFrom(String key, String value) {
        return "{\"StringEquals\":{\"" + key + "\":\"" + value + "\"}}";
    }

    private String role(String suffix, String trust) {
        String roleName = name + "-" + suffix;
        String arn = admin.createRole(r -> r.roleName(roleName).assumeRolePolicyDocument(trust)).role().arn();
        cleanup.register(() -> {
            admin.listRolePolicies(r -> r.roleName(roleName)).policyNames()
                    .forEach(policy -> admin.deleteRolePolicy(r -> r.roleName(roleName).policyName(policy)));
            admin.deleteRole(r -> r.roleName(roleName));
        });
        return arn;
    }

    private void trusts(String suffix, String trust) {
        admin.updateAssumeRolePolicy(r -> r.roleName(name + "-" + suffix).policyDocument(trust));
    }

    /** Permits the role the {@code action} on every resource, where {@code condition} holds. */
    private void permits(String suffix, String action, String condition) {
        String roleName = name + "-" + suffix;
        admin.putRolePolicy(r -> r.roleName(roleName).policyName("permits").policyDocument(
                "{\"Version\":\"2012-10-17\",\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"" + action
                        + "\",\"Resource\":\"*\"" + (condition == null ? "" : ",\"Condition\":" + condition) + "}}"));
    }

    private String getRole(Credentials session, String suffix) {
        try (IamClient iam = IamClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(provider(session)).build()) {
            return iam.getRole(r -> r.roleName(name + "-" + suffix)).role().arn();
        }
    }

    private static AwsCredentialsProvider provider(Credentials session) {
        return StaticCredentialsProvider.create(AwsSessionCredentials.create(session.accessKeyId(),
                session.secretAccessKey(), session.sessionToken()));
    }

    private Credentials registered(Credentials session) {
        cleanup.register(() -> iamService.unregisterSession(ACCOUNT, session.accessKeyId()));
        return session;
    }

    private StsClient sts(AwsCredentialsProvider credentials) {
        StsClient sts = StsClient.builder().endpointOverride(endpoint).region(Region.US_EAST_1)
                .credentialsProvider(credentials).build();
        cleanup.register(sts::close);
        return sts;
    }

    private static Function<String, Credentials> assumeRole(StsClient sts) {
        return role -> sts.assumeRole(r -> r.roleArn(role).roleSessionName("keys")
                .overrideConfiguration(TrustPolicyRequestKeysIntegrationTest::fromPage)).credentials();
    }

    private static Function<String, Credentials> assumeRoleWithSaml(StsClient sts, String provider,
                                                                    Consumer<Document> customize) {
        return role -> {
            String assertion = AssumeRoleWithSamlValidationIntegrationTest.assertion(role, provider,
                    Instant.now().plusSeconds(1800), "urn:amazon:webservices", ISSUER, true, false, factory -> {
                        try {
                            return List.of(factory.newTransform(Transform.ENVELOPED, (TransformParameterSpec) null));
                        } catch (GeneralSecurityException e) {
                            throw new IllegalStateException(e);
                        }
                    }, customize);
            return sts.assumeRoleWithSAML(r -> r.roleArn(role).principalArn(provider).samlAssertion(assertion)
                    .overrideConfiguration(TrustPolicyRequestKeysIntegrationTest::fromPage)).credentials();
        };
    }

    private static Function<String, Credentials> assumeRoleWithWebIdentity(StsClient sts, String token) {
        return role -> sts.assumeRoleWithWebIdentity(r -> r.roleArn(role).roleSessionName("keys")
                .webIdentityToken(token).overrideConfiguration(TrustPolicyRequestKeysIntegrationTest::fromPage))
                .credentials();
    }

    private String token(String issuer) {
        return oidc.mintServiceAccountToken(name, issuer, "default", "app", "sts.amazonaws.com", 3600);
    }

    /** A token of {@code issuer} that passes a session tag and sets the session's source identity. */
    private String tokenWithSessionClaims(String issuer) throws Exception {
        PrivateKey key = KeyFactory.getInstance("RSA").generatePrivate(new PKCS8EncodedKeySpec(
                Base64.getDecoder().decode(oidc.ensureKey(name, issuer).getPrivateKey())));
        Map<String, Object> claims = Map.of("iss", issuer, "sub", "subject", "aud", "sts.amazonaws.com",
                "exp", Instant.now().plusSeconds(3600).getEpochSecond(),
                "https://aws.amazon.com/source_identity", SOURCE_IDENTITY,
                "https://aws.amazon.com/tags", Map.of("principal_tags", Map.of("Project", List.of("blue"))));
        return CompactJws.sign(mapper.writeValueAsBytes(Map.of("alg", "RS256")), mapper.writeValueAsBytes(claims), key,
                "SHA256withRSA");
    }

    /** Adds the attributes an assertion passes a session tag and sets the session's source identity in. */
    private static void addSessionAttributes(Document document) {
        Element statement = (Element) document.getElementsByTagNameNS(SAML, "AttributeStatement").item(0);
        Map.of("PrincipalTag:Project", "blue", "SourceIdentity", SOURCE_IDENTITY).forEach((attribute, text) -> {
            Element element = document.createElementNS(SAML, "saml:Attribute");
            element.setAttribute("Name", "https://aws.amazon.com/SAML/Attributes/" + attribute);
            Element value = document.createElementNS(SAML, "saml:AttributeValue");
            value.setTextContent(text);
            element.appendChild(value);
            statement.appendChild(element);
        });
    }

    private static void fromPage(AwsRequestOverrideConfiguration.Builder configuration) {
        configuration.putHeader("Referer", REFERER);
    }

    private static String oidcProvider(String issuer) {
        return "arn:aws:iam::" + ACCOUNT + ":oidc-provider/" + issuer.substring("https://".length());
    }

    private String samlProvider() {
        String metadata = "<md:EntityDescriptor xmlns:md=\"urn:oasis:names:tc:SAML:2.0:metadata\" entityID=\"" + ISSUER
                + "\"><md:IDPSSODescriptor><md:KeyDescriptor use=\"signing\">"
                + "<ds:KeyInfo xmlns:ds=\"http://www.w3.org/2000/09/xmldsig#\"><ds:X509Data><ds:X509Certificate>"
                + AssumeRoleWithSamlValidationIntegrationTest.certificateBase64
                + "</ds:X509Certificate></ds:X509Data></ds:KeyInfo></md:KeyDescriptor></md:IDPSSODescriptor>"
                + "</md:EntityDescriptor>";
        String arn = admin.createSAMLProvider(r -> r.name(name).samlMetadataDocument(metadata)).samlProviderArn();
        cleanup.register(() -> admin.deleteSAMLProvider(r -> r.samlProviderArn(arn)));
        return arn;
    }
}
