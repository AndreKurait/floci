package io.floci.aws.services.iam;

import io.floci.aws.core.common.XmlParser;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.w3c.dom.Element;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** The condition keys an assertion is read as, by the IAM User Guide's tables of attributes. */
class SamlClaimKeysTest {

    private static final String SAML = "urn:oasis:names:tc:SAML:2.0:assertion";
    private static final String PERSISTENT = "urn:oasis:names:tc:SAML:2.0:nameid-format:persistent";
    /** The reference's example: {@code BASE64(SHA1("https://example.com/saml" + "123456789012" + "/MySAMLIdP"))}. */
    private static final String NAME_QUALIFIER = "1uAJanUnBc2XeUkHURMht+xam2c=";
    private static final String UNSPECIFIED = "urn:oasis:names:tc:SAML:1.1:nameid-format:unspecified";
    private static final String EMAIL = "urn:oasis:names:tc:SAML:1.1:nameid-format:emailAddress";
    /** The attribute key the guide lists without an attribute it is read from. */
    private static final String UNREAD = "primaryGroupSID";

    @Test
    void theAssertionAndItsProviderAreReadAsTheGuideAndTheApiReferenceWriteThem() throws Exception {
        assertEquals(Map.of("aud", List.of("https://signin.aws.amazon.com/saml"),
                "doc", List.of("123456789012/MySAMLIdP"),
                "iss", List.of("https://example.com/saml"),
                "namequalifier", List.of(NAME_QUALIFIER),
                "sub", List.of("alice"),
                "sub_type", List.of("persistent")), read("").values());
        assertEquals(List.of(UNREAD), read("").unknown());
        assertEquals(List.of("saml:" + UNREAD), read("").unknownKeys());
    }

    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "urn:oasis:names:tc:SAML:2.0:nameid-format:transient, transient",
            EMAIL + ", " + EMAIL, "persistent, persistent", "'', " + UNSPECIFIED, "-, " + UNSPECIFIED})
    void aSubjectTypeIsTheFormatWithoutTheSamlPrefix(String format, String type) {
        SamlClaimKeys keys = SamlClaimKeys.of("https://example.com/saml", "alice", format,
                "https://signin.aws.amazon.com/saml", "arn:aws:iam::123456789012:saml-provider/MySAMLIdP", List.of());
        assertEquals(type, keys.value("sub_type"));
        // No page says what a name ID without a format gives.
        assertEquals(format == null || format.isEmpty() ? List.of(UNREAD, "sub_type") : List.of(UNREAD),
                keys.unknown());
    }

    @Test
    void anAttributeIsReadAsTheKeyItsNameMapsTo() throws Exception {
        SamlClaimKeys keys = read(
                attribute("urn:oid:1.3.6.1.4.1.5923.1.1.1.1", "eduPersonAffiliation", "staff", "faculty")
                + attribute("http://schemas.xmlsoap.org/ws/2005/05/identity/claims/emailaddress", null, "a@example.com")
                + attribute("https://aws.amazon.com/SAML/Attributes/PrincipalTag:team", null, "blue"));
        assertEquals(List.of("staff", "faculty"), keys.values().get("edupersonaffiliation"));
        assertEquals(List.of("a@example.com"), keys.values().get("mail"));
        assertEquals(8, keys.values().size());
        assertEquals(List.of(UNREAD), keys.unknown());
    }

    /** "If you include more than one, only one claim will be mapped", and the guide does not say which. */
    @Test
    void aKeyTwoAttributesMapToIsUnknown() throws Exception {
        assertEquals(List.of(UNREAD, "uid"), read(
                attribute("0.9.2342.19200300100.1.1", null, "alice")
                        + attribute("http://schemas.microsoft.com/ws/2008/06/identity/claims/primarygroupsid", null,
                                "S-1-5-21")).unknown());
        assertEquals(List.of(UNREAD, "mail"), read(
                attribute("0.9.2342.19200300100.1.3", null, "a@example.com")
                        + attribute("0.9.2342.19200300100.1.3", null, "b@example.com")).unknown());
    }

    @Test
    void anAttributeWithoutAValueGivesNoKey() throws Exception {
        SamlClaimKeys keys = read(attribute("0.9.2342.19200300100.1.3", "mail")
                + attribute("http://schemas.xmlsoap.org/ws/2005/05/identity/claims/emailaddress", null, "a@example.com")
                + attribute("urn:oid:1.3.6.1.4.1.5923.1.1.1.1", null));
        assertEquals(List.of("a@example.com"), keys.values().get("mail"));
        assertNull(keys.values().get("edupersonaffiliation"));
        assertEquals(List.of(UNREAD), keys.unknown());
    }

    /** The guide lists {@code saml:edupersonprincipalname} as holding one value. */
    @Test
    void aKeyOfOneValueWhoseAttributeHasSeveralIsUnknown() throws Exception {
        String name = "urn:oid:1.3.6.1.4.1.5923.1.1.1.6";
        assertEquals(List.of(UNREAD), read(attribute(name, null, "alice@example.com")).unknown());
        assertEquals(List.of(UNREAD, "edupersonprincipalname"), read(
                attribute(name, null, "alice@example.com", "bob@example.com")).unknown());
    }

    /** An attribute the guide's tables leave out, though it is spelled as a key or by the identifier of one. */
    @ParameterizedTest
    @CsvSource(nullValues = "-", value = {
            "urn:oid:2.5.4.42, givenName, givenName",
            "Mail, -, mail",
            "urn:oid:2.5.4.4, -, surname",
            // As registered, which the guide's X.500 table gives otherwise.
            "urn:oid:0.9.2342.19200300.100.1.1, -, uid",
            "urn:oid:0.9.2342.19200300.100.1.3, -, mail",
            "urn:oid:2.5.4.42, -, givenName",
            "URN:OID:2.5.4.42, -, givenName",
            "1.3.6.1.4.1.5923.1.1.1.1, -, edupersonaffiliation"})
    void aKeyAnAttributeOutsideTheTablesMayStandForIsUnknown(String name, String friendlyName, String key)
            throws Exception {
        SamlClaimKeys keys = read(attribute(name, friendlyName, "value"));
        assertEquals(List.of(UNREAD, key), keys.unknown());
        assertNull(keys.values().get(key));
    }

    /** The guide's tables give the identifier 2.5.4.3 both ways: {@code urn:oid:2.5.4.3} is {@code cn}. */
    @Test
    void anIdentifierOfTwoKeysIsReadAsTheOneItsNameMapsTo() throws Exception {
        SamlClaimKeys keys = read(attribute("urn:oid:2.5.4.3", "cn", "Alice"));
        assertEquals(List.of("Alice"), keys.values().get("cn"));
        assertEquals(List.of(UNREAD, "commonName"), keys.unknown());
    }

    @Test
    void aSessionKeepsTheKeysTheGuideListsForItsRequests() throws Exception {
        assertEquals(Map.of("saml:namequalifier", NAME_QUALIFIER, "saml:sub", "alice", "saml:sub_type",
                "persistent"), read(attribute("urn:oid:1.3.6.1.4.1.5923.1.1.1.1", null, "staff")).ofSession());
    }

    private static SamlClaimKeys read(String attributes) throws Exception {
        Element statement = XmlParser.parseDocument("<saml:AttributeStatement xmlns:saml=\"" + SAML + "\">" + attributes
                + "</saml:AttributeStatement>").getDocumentElement();
        return SamlClaimKeys.of("https://example.com/saml", "alice", PERSISTENT, "https://signin.aws.amazon.com/saml",
                "arn:aws:iam::123456789012:saml-provider/MySAMLIdP",
                new ArrayList<>(SAMLAssertionVerifier.children(statement, SAML, "Attribute")));
    }

    private static String attribute(String name, String friendlyName, String... values) {
        StringBuilder attribute = new StringBuilder("<saml:Attribute Name=\"").append(name).append('"');
        if (friendlyName != null) {
            attribute.append(" FriendlyName=\"").append(friendlyName).append('"');
        }
        attribute.append('>');
        for (String value : values) {
            attribute.append("<saml:AttributeValue>").append(value).append("</saml:AttributeValue>");
        }
        return attribute.append("</saml:Attribute>").toString();
    }
}
