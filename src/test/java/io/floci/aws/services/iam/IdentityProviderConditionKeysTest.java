package io.floci.aws.services.iam;

import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.model.ContextProvider;
import io.floci.aws.services.iam.model.OpenIDConnectProvider;
import io.floci.aws.testing.ClientCertificates;
import io.floci.aws.testing.SamlMetadata;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;

import java.io.InputStream;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** What IAM is told of the identity provider a request makes, changes or deletes, by the IAM User Guide's keys. */
class IdentityProviderConditionKeysTest {

    private static final String ACCOUNT = "123456789012";
    private static final String OIDC = "arn:aws:iam::" + ACCOUNT + ":oidc-provider/idp.example.com/Tenant/";
    private static final String INSTANCE = "arn:aws:sso:::instance/ssoins-1234567890abcdef";
    private static final String TIP = "iam:EnableIdentityPropagation";
    private static final String CENTER = "iam:EnableIdentityCenterAssociation";
    private static final String REQUESTED = "iam:RequestIdentityProviderIssuers";
    private static final String HELD = "iam:ResourceIdentityProviderIssuers";
    private static final String HELD_INSTANCE = "iam:ResourceIdentityCenterInstanceArn";

    private final IamService iam = mock(IamService.class);
    private final SAMLProviderService saml = new SAMLProviderService(new InMemoryStorage<>());
    private final IdentityProviderConditionKeys keys = new IdentityProviderConditionKeys(iam, saml);

    @BeforeEach
    void anOidcProvider() {
        OpenIDConnectProvider provider = new OpenIDConnectProvider();
        provider.setArn(OIDC);
        provider.setUrl("idp.example.com/Tenant/");
        provider.setIdentityCenterInstanceArn(INSTANCE);
        when(iam.findOpenIDConnectProvider(ACCOUNT, OIDC)).thenReturn(Optional.of(provider));
    }

    @Test
    void aNewOidcProviderIsDescribedByItsRequest() {
        assertEquals(Map.of(TIP, List.of("true"), CENTER, List.of("true"),
                        REQUESTED, List.of("idp.example.com/Tenant/"), HELD, List.of("idp.example.com/Tenant/"),
                        HELD_INSTANCE, List.of(INSTANCE)),
                of("CreateOpenIDConnectProvider", "Url", "https://idp.example.com/Tenant/",
                        "ContextProvider.SubjectSourceKey", "sub", "IdentityCenterInstanceArn", INSTANCE));
        assertEquals(Map.of(REQUESTED, List.of("idp.example.com"), HELD, List.of("idp.example.com")),
                of("CreateOpenIDConnectProvider", "Url", "https://idp.example.com"));
    }

    @Test
    void anUpdateSaysWhatItChangesAndTheProviderWhatItHas() {
        Map<String, List<String>> held = Map.of(HELD, List.of("idp.example.com/Tenant/"),
                HELD_INSTANCE, List.of(INSTANCE));

        assertEquals(with(held, TIP, "true"), of("UpdateOpenIDConnectProvider", "OpenIDConnectProviderArn", OIDC,
                "ContextProvider.SubjectSourceKey", "sub"));
        assertEquals(with(held, TIP, "false"), of("UpdateOpenIDConnectProvider", "OpenIDConnectProviderArn", OIDC,
                "RemoveContextProvider", "True"));
        assertEquals(with(held, CENTER, "true"), of("UpdateOpenIDConnectProvider", "OpenIDConnectProviderArn", OIDC,
                "IdentityCenterInstanceArn", INSTANCE));
        assertEquals(with(held, CENTER, "false"), of("UpdateOpenIDConnectProvider", "OpenIDConnectProviderArn", OIDC,
                "RemoveIdentityCenterInstance", "true"));
        assertEquals(held, of("UpdateOpenIDConnectProvider", "OpenIDConnectProviderArn", OIDC,
                "RemoveContextProvider", "false", "RemoveIdentityCenterInstance", "false"));
        assertEquals(held, of("DeleteOpenIDConnectProvider", "OpenIDConnectProviderArn", OIDC));
    }

    @Test
    void aProviderThatIsNotThereHasNothing() {
        when(iam.findOpenIDConnectProvider(ACCOUNT, OIDC + "other")).thenReturn(Optional.empty());

        assertEquals(Map.of(), of("DeleteOpenIDConnectProvider", "OpenIDConnectProviderArn", OIDC + "other"));
        assertEquals(Map.of(), of("DeleteOpenIDConnectProvider", "OpenIDConnectProviderArn", "not an ARN"));
        assertEquals(Map.of(), of("DeleteOpenIDConnectProvider"));
        assertEquals(Map.of(), of("DeleteSAMLProvider", "SAMLProviderArn", samlArn("none")));
        assertEquals(Map.of(), of("DeleteSAMLProvider"));
    }

    @Test
    void theOtherKindsProviderDecidesNothing() {
        String metadata = SamlMetadata.forEntity("https://idp.example.com");
        String another = "arn:aws:sso:::instance/ssoins-abcdef1234567890";
        saml.create("aws", ACCOUNT, "idp", metadata, Map.of(), new ContextProvider("sub", null, null, null), another,
                SAMLProviderService.EncryptionChange.NONE);
        List<String> hashes = SAMLProviderService.SAMLMetadata.signingKeyHashes(metadata);

        for (String change : List.of("Update", "Delete")) {
            assertEquals(Map.of(HELD, hashes, HELD_INSTANCE, List.of(another)), of(change + "SAMLProvider",
                    "SAMLProviderArn", samlArn("idp"), "OpenIDConnectProviderArn", OIDC));
            assertEquals(Map.of(HELD, List.of("idp.example.com/Tenant/"), HELD_INSTANCE, List.of(INSTANCE)),
                    of(change + "OpenIDConnectProvider", "OpenIDConnectProviderArn", OIDC,
                            "SAMLProviderArn", samlArn("idp")));
            assertEquals(Map.of(), of(change + "SAMLProvider", "OpenIDConnectProviderArn", OIDC));
            assertEquals(Map.of(), of(change + "OpenIDConnectProvider", "SAMLProviderArn", samlArn("idp")));
        }
    }

    @Test
    void aSamlProviderIsNamedByEachOfItsSigningKeys() throws Exception {
        ClientCertificates.Identity first = ClientCertificates.root("first");
        ClientCertificates.Identity second = ClientCertificates.root("second");
        String metadata = SamlMetadata.withKeys("https://idp.example.com",
                SamlMetadata.key("encryption", text(ClientCertificates.root("encryption"))),
                SamlMetadata.key("signing", text(first)), SamlMetadata.key(null, text(second)),
                SamlMetadata.key("signing", text(ClientCertificates.authority("first", null).renewing(first).sign())));
        List<String> hashes = List.of(hash(first), hash(second));

        assertEquals(Map.of(REQUESTED, hashes, HELD, hashes),
                of("CreateSAMLProvider", "Name", "idp", "SAMLMetadataDocument", metadata));

        saml.create("aws", ACCOUNT, "idp", metadata, Map.of());
        assertEquals(text(first), saml.getForAccount(ACCOUNT, samlArn("idp")).getCertificate());
        assertEquals(Map.of(HELD, hashes), of("DeleteSAMLProvider", "SAMLProviderArn", samlArn("idp")));
        assertEquals(Map.of(REQUESTED, List.of(hash(second)), HELD, hashes),
                of("UpdateSAMLProvider", "SAMLProviderArn", samlArn("idp"), "SAMLMetadataDocument",
                        SamlMetadata.forEntity("https://idp.example.com", text(second))));
        assertEquals(Map.of(HELD, hashes, TIP, List.of("true")),
                of("UpdateSAMLProvider", "SAMLProviderArn", samlArn("idp"), "ContextProvider.SubjectSourceKey", "s"));
    }

    @Test
    void theKeyAssertionsAreVerifiedWithIsAlwaysNamed() throws Exception {
        // A document that gives no key for signing: its first certificate is the one taken.
        ClientCertificates.Identity only = ClientCertificates.root("only");
        String metadata = SamlMetadata.withKeys("https://idp.example.com",
                SamlMetadata.key("encryption", text(only)));

        assertEquals(List.of(hash(only)), of("CreateSAMLProvider", "SAMLMetadataDocument", metadata).get(REQUESTED));

        // One stored with the certificate of another of the document's keys.
        ClientCertificates.Identity signing = ClientCertificates.root("signing");
        saml.create("aws", ACCOUNT, "former", SamlMetadata.forEntity("https://idp.example.com", text(signing)),
                Map.of()).setCertificate(text(only));
        assertEquals(List.of(hash(signing), hash(only)),
                of("DeleteSAMLProvider", "SAMLProviderArn", samlArn("former")).get(HELD));
    }

    @Test
    void aCertificateThatCannotBeReadIsStillAnIssuer() {
        String metadata = SamlMetadata.forEntity("https://idp.example.com", "Y2VydA==");

        assertEquals(List.of(Digests.sha384Hex("Y2VydA==".getBytes())),
                of("CreateSAMLProvider", "SAMLMetadataDocument", metadata).get(REQUESTED));
        assertEquals(Map.of(), of("CreateSAMLProvider", "SAMLMetadataDocument", "<cut off"));
    }

    @Test
    void anSdkInputIsReadAsTheFormIs() {
        JsonNode input = JacksonConfig.jsonMapper().readTree("""
                {"OpenIdConnectProviderArn": "%s", "ContextProvider": {"SubjectSourceKey": "sub"},
                 "RemoveIdentityCenterInstance": true, "IdentityCenterInstanceArn": null}""".formatted(OIDC));

        assertEquals(Map.of(TIP, List.of("true"), CENTER, List.of("false"),
                        HELD, List.of("idp.example.com/Tenant/"), HELD_INSTANCE, List.of(INSTANCE)),
                keys.made("iam:UpdateOpenIDConnectProvider", input, "aws"));
    }

    @Test
    void noOtherRequestIsRead() {
        assertEquals(Map.of(), keys.madeOfForm("iam:TagSAMLProvider", () -> {
            throw new AssertionError("read");
        }));
    }

    /** The Service Reference says which of the keys each action has. */
    @ParameterizedTest
    @ValueSource(strings = {"CreateOpenIDConnectProvider", "UpdateOpenIDConnectProvider", "CreateSAMLProvider",
            "UpdateSAMLProvider", "DeleteOpenIDConnectProvider", "DeleteSAMLProvider"})
    void anActionHasTheKeysAwsListsForIt(String action) throws Exception {
        List<String> listed = new ArrayList<>();
        try (InputStream table = getClass().getResourceAsStream("/aws/iam-request-resources.json")) {
            JacksonConfig.jsonMapper().readTree(table).path("actionConditionKeys").path("iam").forEach(row -> {
                if (row.path("actions").valueStream().anyMatch(each -> action.equals(each.asString()))) {
                    row.path("keys").forEach(key -> listed.add(key.asString()));
                }
            });
        }
        listed.remove("iam:RequestIdentityCenterInstanceArn");
        saml.create("aws", ACCOUNT, "all", SamlMetadata.forEntity("https://idp.example.com"), Map.of(),
                new ContextProvider("sub", null, null, null), INSTANCE, SAMLProviderService.EncryptionChange.NONE);
        boolean oidc = action.contains("OpenID");
        Map<String, List<String>> made = of(action, "Url", "https://idp.example.com",
                "SAMLMetadataDocument", SamlMetadata.forEntity("https://idp.example.com"),
                "ContextProvider.SubjectSourceKey", "sub", "IdentityCenterInstanceArn", INSTANCE,
                oidc ? "OpenIDConnectProviderArn" : "SAMLProviderArn", oidc ? OIDC : samlArn("all"));

        assertEquals(made.keySet(), Set.copyOf(listed));
    }

    private Map<String, List<String>> of(String operation, String... parameters) {
        return keys.madeOfForm("iam:" + operation, () -> {
            Map<String, String> form = new HashMap<>();
            for (int i = 0; i < parameters.length; i += 2) {
                form.put(parameters[i], parameters[i + 1]);
            }
            return form;
        });
    }

    private static Map<String, List<String>> with(Map<String, List<String>> keys, String key, String value) {
        Map<String, List<String>> all = new HashMap<>(keys);
        all.put(key, List.of(value));
        return all;
    }

    private static String samlArn(String name) {
        return "arn:aws:iam::" + ACCOUNT + ":saml-provider/" + name;
    }

    private static String text(ClientCertificates.Identity identity) throws Exception {
        return Base64.getEncoder().encodeToString(identity.certificate().getEncoded());
    }

    private static String hash(ClientCertificates.Identity identity) {
        return Digests.sha384Hex(identity.certificate().getPublicKey().getEncoded());
    }
}
