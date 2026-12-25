package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.rolesanywhere.RolesAnywhereService;
import io.floci.aws.services.rolesanywhere.model.AttributeMapping;
import io.floci.aws.services.rolesanywhere.model.Crl;
import io.floci.aws.services.rolesanywhere.model.MappingRule;
import io.floci.aws.services.rolesanywhere.model.NotificationSettingDetail;
import io.floci.aws.services.rolesanywhere.model.Profile;
import io.floci.aws.services.rolesanywhere.model.TrustAnchor;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.DmsTestCertificate;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** {@code AWS::RolesAnywhere::TrustAnchor}, {@code Profile} and {@code CRL}, and who may change them. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationRolesAnywhereIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String REGION = "us-east-1";
    private static final String CRL_PEM = "-----BEGIN X509 CRL-----\\nMAA=\\n-----END X509 CRL-----\\n";
    private static final JsonMapper JSON = JsonMapper.builder().build();
    private static final String CREATES = allow("rolesanywhere:CreateTrustAnchor", "rolesanywhere:CreateProfile",
            "rolesanywhere:ImportCrl", "rolesanywhere:TagResource", "rolesanywhere:PutAttributeMapping",
            "rolesanywhere:DeleteTrustAnchor", "rolesanywhere:DeleteProfile", "rolesanywhere:DeleteCrl");

    @Inject
    RolesAnywhereService rolesAnywhere;

    @Test
    void theThreeChangeInPlaceAndRollBack() {
        deploy("CreateStack", root, template("one", ""), "CREATE_COMPLETE");
        TrustAnchor anchor = anchor();
        Profile profile = profile();
        Crl crl = crl();
        assertFirst(anchor, profile, crl);
        JsonNode before = everything();
        assertEquals(new TreeMap<>(Map.of(
                "AnchorRef", anchor.getTrustAnchorId(), "AnchorId", anchor.getTrustAnchorId(),
                "AnchorArn", anchor.getTrustAnchorArn(), "AnchorAlias", arn("alias/trust-anchor/one"),
                "ProfileRef", profile.getProfileId(), "ProfileId", profile.getProfileId(),
                "ProfileArn", profile.getProfileArn(), "ProfileAlias", arn("alias/profile/one"),
                "CrlRef", crl.getCrlId(), "CrlId", crl.getCrlId())), outputs());

        deploy("UpdateStack", root, template("two", CfnStackWaits.failingResourceAfter("Crl")),
                "UPDATE_ROLLBACK_COMPLETE");
        // The time of the last change too.
        assertEquals(before, everything());

        deploy("UpdateStack", root, template("two", ""), "UPDATE_COMPLETE");
        assertEquals(anchor.getTrustAnchorId(), anchor().getTrustAnchorId());
        assertEquals(profile.getProfileId(), profile().getProfileId());
        assertEquals(crl.getCrlId(), crl().getCrlId());
        assertSecond(anchor(), profile(), crl());

        deleteStack(root);
        assertThrows(AwsException.class,
                () -> inAccount(() -> rolesAnywhere.getTrustAnchor(anchor.getTrustAnchorId(), REGION)));
        assertThrows(AwsException.class,
                () -> inAccount(() -> rolesAnywhere.getProfile(profile.getProfileId(), REGION)));
        assertThrows(AwsException.class, () -> inAccount(() -> rolesAnywhere.getCrl(crl.getCrlId(), REGION)));
    }

    @Test
    void anUpdateLeavesWhatTheTemplateDropsButTheMappingsAndSettingsItMade() {
        deploy("CreateStack", root, template("one", ""), "CREATE_COMPLETE");
        deploy("UpdateStack", root, bare(), "UPDATE_COMPLETE");
        TrustAnchor anchor = anchor();
        assertEquals("one", anchor.getAliasName());
        assertEquals(true, anchor.isEnabled());
        assertEquals(Map.of("CA_CERTIFICATE_EXPIRY", "true 45 rolesanywhere.amazonaws.com",
                "END_ENTITY_CERTIFICATE_EXPIRY", "true 45 rolesanywhere.amazonaws.com"), settings(anchor));
        Profile profile = profile();
        assertEquals(List.of(), profile.getAttributeMappings());
        assertEquals("one", profile.getAliasName());
        assertEquals(900, profile.getDurationSeconds());
        assertEquals(Map.of(), StackTags.others(profile.getTags()));
    }

    @Test
    void anotherRequireInstancePropertiesMakesAnotherProfileAndAnotherTrustAnchorOfACrlFails() {
        deploy("CreateStack", root, template("one", ""), "CREATE_COMPLETE");
        String profile = profile().getProfileId();
        String crl = crl().getCrlId();
        deploy("UpdateStack", root, template("one", "").replace("\"RequireInstanceProperties\": false",
                "\"RequireInstanceProperties\": true"), "UPDATE_COMPLETE");
        assertNotEquals(profile, profile().getProfileId());

        deploy("UpdateStack", root, template("one", "").replace("\"RequireInstanceProperties\": false",
                "\"RequireInstanceProperties\": true").replace("\"Fn::GetAtt\": [\"Anchor\", \"TrustAnchorArn\"]}, \"N",
                "\"Fn::Sub\": \"arn:aws:rolesanywhere:us-east-1:${AWS::AccountId}:trust-anchor/other\"}, \"N"),
                "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("TrustAnchorArn cannot be changed"));
        assertEquals(crl, crl().getCrlId());
    }

    @Test
    void theyAreMadeOnlyByWhoMayMakeThemAndPassTheRoles() {
        assertCreateRefused(caller(STACKS_ONLY, CREATES, statement("Allow", "iam:PassRole", role("first"))),
                template("one", "").replace(role("first") + "\"", role("first") + "\", \"" + role("second") + "\""),
                "iam:PassRole", role("second"));
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, CREATES.replace("rolesanywhere:TagResource", "rolesanywhere:TagOther"),
                allow("iam:PassRole")), template("one", ""), "rolesanywhere:TagResource", "");
        deleteStack(root);
        assertCreateRefused(caller(STACKS_ONLY, allow("iam:PassRole"),
                CREATES.replace("rolesanywhere:PutAttributeMapping", "rolesanywhere:PutOther")),
                template("one", ""), "rolesanywhere:PutAttributeMapping", ":profile/");
        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, CREATES, statement("Allow", "iam:PassRole", role("first"))),
                template("one", ""), "CREATE_COMPLETE");
    }

    @Test
    void theyAreChangedAndDeletedOnlyByWhoMayDoItToThem() {
        deploy("CreateStack", root, template("one", ""), "CREATE_COMPLETE");
        String anchor = anchor().getTrustAnchorArn();
        String profile = profile().getProfileArn();
        String crl = crl().getCrlArn();
        String all = statement("Allow", "rolesanywhere:*", "*");
        String passes = allow("iam:PassRole");
        for (String request : List.of("UpdateTrustAnchor " + anchor, "DisableTrustAnchor " + anchor,
                "PutNotificationSettings " + anchor, "ResetNotificationSettings " + anchor, "TagResource " + anchor,
                "UpdateProfile " + profile, "DisableProfile " + profile, "PutAttributeMapping " + profile,
                "DeleteAttributeMapping " + profile, "TagResource " + profile,
                "UpdateCrl " + crl, "EnableCrl " + crl, "TagResource " + crl)) {
            String[] parts = request.split(" ");
            assertUpdateRefused(caller(STACKS_ONLY, all, passes,
                    statement("Deny", "rolesanywhere:" + parts[0], parts[1])),
                    "rolesanywhere:" + parts[0] + " on resource: " + parts[1]);
        }
        assertUpdateRefused(caller(STACKS_ONLY, all), "iam:PassRole on resource: " + role("first"));

        deploy("UpdateStack", caller(STACKS_ONLY, passes, statement("Allow", "rolesanywhere:*", anchor),
                statement("Allow", "rolesanywhere:*", profile), statement("Allow", "rolesanywhere:*", crl)),
                template("two", ""), "UPDATE_COMPLETE");
        cfn("DeleteStack", caller(STACKS_ONLY, all, statement("Deny", "rolesanywhere:DeleteCrl", crl)))
                .when().post("/").then().statusCode(200);
        CfnStackWaits.awaitStatus(stack, "DELETE_FAILED", root.get("Authorization"));
        deleteStack(caller(STACKS_ONLY, statement("Allow", "rolesanywhere:DeleteTrustAnchor", anchor),
                statement("Allow", "rolesanywhere:DeleteProfile", profile),
                statement("Allow", "rolesanywhere:DeleteCrl", crl)));
    }

    private void assertUpdateRefused(Map<String, String> caller, String request) {
        deploy("UpdateStack", caller, template("two", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")),
                containsString("is not authorized to perform: " + request));
        assertFirst(anchor(), profile(), crl());
    }

    private void assertFirst(TrustAnchor anchor, Profile profile, Crl crl) {
        assertEquals("anchor one", anchor.getName());
        assertEquals(DmsTestCertificate.PEM, anchor.getSource().getSourceData().getX509CertificateData());
        assertEquals("one", anchor.getAliasName());
        assertNull(anchor.getCrlDpRevocationEnabled());
        assertEquals(true, anchor.isEnabled());
        assertEquals(Map.of("CA_CERTIFICATE_EXPIRY", "true 30 " + account,
                "END_ENTITY_CERTIFICATE_EXPIRY", "true 45 rolesanywhere.amazonaws.com"), settings(anchor));
        assertEquals(Map.of("Owner", "one"), StackTags.others(anchor.getTags()));
        assertEquals("profile one", profile.getName());
        assertEquals(List.of(role("first")), profile.getRoleArns());
        assertEquals(List.of("arn:aws:iam::aws:policy/ReadOnlyAccess"), profile.getManagedPolicyArns());
        assertEquals("{\"Version\": \"2012-10-17\"}", profile.getSessionPolicy());
        assertEquals(900, profile.getDurationSeconds());
        assertEquals(true, profile.isEnabled());
        assertEquals(Map.of("x509Subject", List.of("CN"), "x509SAN", List.of("DNS", "URI")), mappings(profile));
        assertEquals(Map.of("Owner", "one"), StackTags.others(profile.getTags()));
        assertEquals("crl one", crl.getName());
        assertEquals(Base64.getEncoder().encodeToString(
                CRL_PEM.replace("\\n", "\n").getBytes(StandardCharsets.UTF_8)), crl.getCrlData());
        assertEquals(anchor.getTrustAnchorArn(), crl.getTrustAnchorArn());
        assertEquals(false, crl.isEnabled());
        assertEquals(Map.of("Owner", "one"), StackTags.others(crl.getTags()));
    }

    private void assertSecond(TrustAnchor anchor, Profile profile, Crl crl) {
        assertEquals("anchor two", anchor.getName());
        assertEquals("two", anchor.getAliasName());
        assertEquals(true, anchor.getCrlDpRevocationEnabled());
        assertEquals(false, anchor.isEnabled());
        assertEquals(Map.of("CA_CERTIFICATE_EXPIRY", "true 45 rolesanywhere.amazonaws.com",
                "END_ENTITY_CERTIFICATE_EXPIRY", "true 10 " + account), settings(anchor));
        assertEquals(Map.of("Owner", "two"), StackTags.others(anchor.getTags()));
        assertEquals("profile two", profile.getName());
        assertEquals(List.of(role("first"), role("third")), profile.getRoleArns());
        assertEquals(List.of("arn:aws:iam::aws:policy/SecurityAudit"), profile.getManagedPolicyArns());
        assertEquals("{\"Version\": \"2008-10-17\"}", profile.getSessionPolicy());
        assertEquals(1800, profile.getDurationSeconds());
        assertEquals(false, profile.isEnabled());
        assertEquals(Map.of("x509Issuer", List.of("O"), "x509SAN", List.of("DNS")), mappings(profile));
        assertEquals(Map.of("Owner", "two"), StackTags.others(profile.getTags()));
        assertEquals("crl two", crl.getName());
        assertEquals("AAAA", crl.getCrlData());
        assertEquals(true, crl.isEnabled());
        assertEquals(Map.of("Owner", "two"), StackTags.others(crl.getTags()));
    }

    /** A copy, as the service may answer the very objects that an update changes. */
    private JsonNode everything() {
        return JSON.valueToTree(List.of(anchor(), profile(), crl()));
    }

    private static Map<String, String> settings(TrustAnchor anchor) {
        Map<String, String> settings = new TreeMap<>();
        for (NotificationSettingDetail setting : anchor.getNotificationSettings()) {
            settings.put(setting.getEvent(), setting.isEnabled() + " " + setting.getThreshold() + " "
                    + setting.getConfiguredBy());
        }
        return settings;
    }

    private static Map<String, List<String>> mappings(Profile profile) {
        Map<String, List<String>> mappings = new TreeMap<>();
        for (AttributeMapping mapping : profile.getAttributeMappings()) {
            mappings.put(mapping.getCertificateField(),
                    mapping.getMappingRules().stream().map(MappingRule::getSpecifier).toList());
        }
        return mappings;
    }

    private TrustAnchor anchor() {
        return inAccount(() -> rolesAnywhere.listTrustAnchors(REGION, null, null)).items().getFirst();
    }

    private Profile profile() {
        return inAccount(() -> rolesAnywhere.listProfiles(REGION, null, null)).items().getFirst();
    }

    private Crl crl() {
        return inAccount(() -> rolesAnywhere.listCrls(REGION, null, null)).items().getFirst();
    }

    private <T> T inAccount(Supplier<T> call) {
        return RequestScopes.callAs(account, REGION, call);
    }

    private String role(String name) {
        return "arn:aws:iam::" + account + ":role/" + name;
    }

    private String arn(String resource) {
        return "arn:aws:rolesanywhere:" + REGION + ":" + account + ":" + resource;
    }

    private Map<String, String> outputs() {
        Map<String, String> outputs = new TreeMap<>();
        XmlPath described = cfn("DescribeStacks", root).when().post("/").then().statusCode(200).extract().xmlPath();
        List<String> keys = described.getList("**.findAll { it.name() == 'OutputKey' }", String.class);
        List<String> values = described.getList("**.findAll { it.name() == 'OutputValue' }", String.class);
        for (int i = 0; i < keys.size(); i++) {
            outputs.put(keys.get(i), values.get(i));
        }
        return outputs;
    }

    private String template(String value, String more) {
        boolean first = "one".equals(value);
        return stack("""
                "AliasName": "%s", %s "Enabled": %s, "NotificationSettings": [
                    {"Enabled": true, "Event": "%s", "Threshold": %s}],\
                """.formatted(value, first ? "" : "\"CrlDpRevocationEnabled\": true,", first,
                first ? "CA_CERTIFICATE_EXPIRY" : "END_ENTITY_CERTIFICATE_EXPIRY", first ? 30 : 10), """
                "AliasName": "%s", "Enabled": %s, "DurationSeconds": %s, "RequireInstanceProperties": false,
                  "ManagedPolicyArns": ["arn:aws:iam::aws:policy/%s"], "SessionPolicy": "{\\"Version\\": \\"%s\\"}",
                  "AttributeMappings": [%s, {"CertificateField": "x509SAN", "MappingRules": [{"Specifier": "DNS"}]}%s],\
                """.formatted(value, first, first ? 900 : 1800,
                first ? "ReadOnlyAccess" : "SecurityAudit", first ? "2012-10-17" : "2008-10-17",
                "{\"CertificateField\": \"" + (first ? "x509Subject" : "x509Issuer")
                        + "\", \"MappingRules\": [{\"Specifier\": \"" + (first ? "CN" : "O") + "\"}]}",
                first ? ", {\"CertificateField\": \"x509SAN\", \"MappingRules\": [{\"Specifier\": \"URI\"}]}" : ""),
                "\"" + role("first") + "\"" + (first ? "" : ", \"" + role("third") + "\""), """
                "Enabled": %s, "CrlData": "%s",""".formatted(!first, first ? CRL_PEM : "AAAA"),
                value, "\"Tags\": [{\"Key\": \"Owner\", \"Value\": \"" + value + "\"}],", more);
    }

    /** The first template without a property that may be left out. */
    private String bare() {
        return stack("", "\"RequireInstanceProperties\": false,", "\"" + role("first") + "\"",
                "\"CrlData\": \"AAAA\",", "one", "", "");
    }

    private static String stack(String anchor, String profile, String roles, String crl, String name, String tags,
                                String more) {
        boolean aliases = !anchor.isEmpty();
        return """
                {"Resources": {
                  "Anchor": {"Type": "AWS::RolesAnywhere::TrustAnchor", "Properties": {%1$s %6$s
                    "Source": {"SourceType": "CERTIFICATE_BUNDLE", "SourceData": {"X509CertificateData": "%8$s"}},
                    "Name": "anchor %5$s"}},
                  "Profile": {"Type": "AWS::RolesAnywhere::Profile", "Properties": {%2$s %6$s
                    "RoleArns": [%3$s], "Name": "profile %5$s"}},
                  "Crl": {"Type": "AWS::RolesAnywhere::CRL", "DependsOn": "Profile", "Properties": {%4$s %6$s
                    "TrustAnchorArn": {"Fn::GetAtt": ["Anchor", "TrustAnchorArn"]}, "Name": "crl %5$s"}}%7$s},
                 "Outputs": {
                  "AnchorRef": {"Value": {"Ref": "Anchor"}},
                  "AnchorId": {"Value": {"Fn::GetAtt": ["Anchor", "TrustAnchorId"]}},
                  "AnchorArn": {"Value": {"Fn::GetAtt": ["Anchor", "TrustAnchorArn"]}},
                  "ProfileRef": {"Value": {"Ref": "Profile"}},
                  "ProfileId": {"Value": {"Fn::GetAtt": ["Profile", "ProfileId"]}},
                  "ProfileArn": {"Value": {"Fn::GetAtt": ["Profile", "ProfileArn"]}},
                  "CrlRef": {"Value": {"Ref": "Crl"}},
                  "CrlId": {"Value": {"Fn::GetAtt": ["Crl", "CrlId"]}}%9$s}}"""
                .formatted(anchor, profile, roles, crl, name, tags, more, DmsTestCertificate.PEM_JSON, aliases ? """
                        ,
                          "AnchorAlias": {"Value": {"Fn::GetAtt": ["Anchor", "AliasArn"]}},
                          "ProfileAlias": {"Value": {"Fn::GetAtt": ["Profile", "AliasArn"]}}""" : "");
    }
}
