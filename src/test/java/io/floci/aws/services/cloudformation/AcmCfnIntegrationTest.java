package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.route53.Route53Client;
import software.amazon.awssdk.services.route53.model.RRType;
import software.amazon.awssdk.services.route53.model.ResourceRecordSet;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.nullValue;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Provisions an {@code AWS::CertificateManager::Certificate} through a CloudFormation stack and
 * asserts that {@code Ref} and {@code Fn::GetAtt CertificateArn} are a real ARN that ACM's
 * {@code DescribeCertificate} finds. A status-only assertion would pass for the stub arm too,
 * where the attribute resolves to the literal {@code Cert.CertificateArn}.
 *
 * <p>The second stack drives {@code CertificateExport} and
 * {@code CertificateTransparencyLoggingPreference} through create and update: the logging
 * preference changes in place, the export setting replaces the certificate, and both read back
 * from {@code DescribeCertificate}.
 */
@QuarkusTest
class AcmCfnIntegrationTest {

    private static final String CFN_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20260903/us-east-1/cloudformation/aws4_request";
    private static final String ACM_CONTENT_TYPE = "application/x-amz-json-1.1";
    private static final String STACK = "acm-cfn-it";
    private static final String OPTIONS_STACK = "acm-cfn-options-it";
    private static final String MISSING_ZONE = "Z0000000000000000000A";

    private static final String TEMPLATE = """
        {
          "Resources": {
            "Cert": {
              "Type": "AWS::CertificateManager::Certificate",
              "Properties": {
                "DomainName": "api.cfn-it.example.com",
                "SubjectAlternativeNames": ["www.cfn-it.example.com"],
                "ValidationMethod": "DNS",
                "DomainValidationOptions": [
                  {"DomainName": "api.cfn-it.example.com", "HostedZoneId": "Z0000000000000000000A"}
                ],
                "Tags": [{"Key": "stack", "Value": "acm-cfn-it"}]
              }
            }
          },
          "Outputs": {
            "CertRef": {"Value": {"Ref": "Cert"}},
            "CertArn": {"Value": {"Fn::GetAtt": ["Cert", "CertificateArn"]}}
          }
        }
        """;

    /** Both options are parameters so one template drives the create and both kinds of update. */
    private static final String OPTIONS_TEMPLATE = """
        {
          "Parameters": {
            "Export": {"Type": "String"},
            "TransparencyLogging": {"Type": "String"}
          },
          "Resources": {
            "Cert": {
              "Type": "AWS::CertificateManager::Certificate",
              "Properties": {
                "DomainName": "options.cfn-it.example.com",
                "ValidationMethod": "DNS",
                "CertificateExport": {"Ref": "Export"},
                "CertificateTransparencyLoggingPreference": {"Ref": "TransparencyLogging"}
              }
            }
          },
          "Outputs": {
            "CertArn": {"Value": {"Fn::GetAtt": ["Cert", "CertificateArn"]}}
          }
        }
        """;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void certificateStackExposesAnArnThatDescribeCertificateFinds() {
        try (Route53Client route53 = AwsTestClients.create(Route53Client.builder(), "test", Region.US_EAST_1)) {
            String zoneId = route53.createHostedZone(r -> r.name("cfn-it.example.com")
                    .callerReference(UUID.randomUUID().toString())).hostedZone().id().replace("/hostedzone/", "");
            cloudFormation(STACK, "CreateStack", TEMPLATE.replace(MISSING_ZONE, zoneId), Map.of());

            String stacks = describeStacks(STACK, "CREATE_COMPLETE");
            String arn = outputValue(stacks, "CertArn");
            assertTrue(arn.startsWith("arn:aws:acm:us-east-1:"), "Fn::GetAtt CertificateArn must be an ARN: " + arn);
            assertEquals(arn, outputValue(stacks, "CertRef"));

            Response described = describeCertificate(arn);
            described.then()
                .statusCode(200)
                .body("Certificate.CertificateArn", equalTo(arn))
                .body("Certificate.DomainName", equalTo("api.cfn-it.example.com"))
                .body("Certificate.Status", equalTo("ISSUED"))
                .body("Certificate.Options.Export", equalTo("DISABLED"))
                .body("Certificate.Options.CertificateTransparencyLoggingPreference", equalTo("ENABLED"));

            String name = described.path("Certificate.DomainValidationOptions.find { it.DomainName == 'api.cfn-it.example.com' }"
                    + ".ResourceRecord.Name");
            String value = described.path("Certificate.DomainValidationOptions.find { it.DomainName == 'api.cfn-it.example.com' }"
                    + ".ResourceRecord.Value");
            List<ResourceRecordSet> written = validationRecords(route53, zoneId);
            assertEquals(1, written.size(), "only the domain that names the zone gets a record");
            assertEquals(name, written.get(0).name());
            assertEquals(value, written.get(0).resourceRecords().get(0).value());

            cloudFormation(STACK, "DeleteStack", null, Map.of());
            CfnStackWaits.awaitStackDeleted(STACK);

            describeCertificate(arn).then()
                .statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"));
            assertEquals(1, validationRecords(route53, zoneId).size(), "the record stays when the stack is deleted");
        }
    }

    @Test
    void aHostedZoneThatDoesNotExistFailsTheCertificateAndLeavesNothingBehind() {
        String stack = "acm-cfn-missing-zone-it";
        cloudFormation(stack, "CreateStack", TEMPLATE, Map.of());

        describeStacks(stack, "ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack, CFN_AUTH),
                containsString("No hosted zone found with ID: " + MISSING_ZONE));
        cloudFormation(stack, "DeleteStack", null, Map.of());
        CfnStackWaits.awaitStackDeleted(stack);
    }

    private static List<ResourceRecordSet> validationRecords(Route53Client route53, String zoneId) {
        return route53.listResourceRecordSets(r -> r.hostedZoneId(zoneId)).resourceRecordSets().stream()
                .filter(set -> set.type() == RRType.CNAME).toList();
    }

    @Test
    void certificateStackAcceptsEmptySans() {
        String stack = "acm-empty-sans";
        String template = """
                {
                  "Resources": {"Cert": {
                    "Type": "AWS::CertificateManager::Certificate",
                    "Properties": {
                      "DomainName": "empty-sans.example.com",
                      "SubjectAlternativeNames": [],
                      "ValidationMethod": "DNS"
                    }
                  }},
                  "Outputs": {"CertArn": {"Value": {"Ref": "Cert"}}}
                }
                """;
        cloudFormation(stack, "CreateStack", template, Map.of());
        try {
            String arn = outputValue(describeStacks(stack, "CREATE_COMPLETE"), "CertArn");
            describeCertificate(arn).then()
                .statusCode(200)
                .body("Certificate.SubjectAlternativeNames", equalTo(List.of("empty-sans.example.com")));
        } finally {
            cloudFormation(stack, "DeleteStack", null, Map.of());
            CfnStackWaits.awaitStackDeleted(stack);
        }
    }

    @Test
    void certificateOptionsFollowTheTemplateThroughCreateAndUpdate() {
        cloudFormation(OPTIONS_STACK, "CreateStack", OPTIONS_TEMPLATE, options("ENABLED", "DISABLED"));
        String arn = outputValue(describeStacks(OPTIONS_STACK, "CREATE_COMPLETE"), "CertArn");
        describeCertificate(arn).then()
            .statusCode(200)
            .body("Certificate.Status", equalTo("ISSUED"))
            .body("Certificate.Options.Export", equalTo("ENABLED"))
            .body("Certificate.Options.CertificateTransparencyLoggingPreference", equalTo("DISABLED"));

        cloudFormation(OPTIONS_STACK, "UpdateStack", OPTIONS_TEMPLATE, options("ENABLED", "ENABLED"));
        assertEquals(arn, outputValue(describeStacks(OPTIONS_STACK, "UPDATE_COMPLETE"), "CertArn"),
                "a transparency logging change updates the certificate in place");
        describeCertificate(arn).then()
            .statusCode(200)
            .body("Certificate.Options.Export", equalTo("ENABLED"))
            .body("Certificate.Options.CertificateTransparencyLoggingPreference", equalTo("ENABLED"));

        cloudFormation(OPTIONS_STACK, "UpdateStack", OPTIONS_TEMPLATE, options("DISABLED", "ENABLED"));
        String replacement = outputValue(describeStacks(OPTIONS_STACK, "UPDATE_COMPLETE"), "CertArn");
        assertNotEquals(arn, replacement, "an export change replaces the certificate");
        describeCertificate(arn).then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
        describeCertificate(replacement).then()
            .statusCode(200)
            .body("Certificate.DomainName", equalTo("options.cfn-it.example.com"))
            .body("Certificate.Options.Export", equalTo("DISABLED"))
            .body("Certificate.Options.CertificateTransparencyLoggingPreference", equalTo("ENABLED"));

        cloudFormation(OPTIONS_STACK, "DeleteStack", null, Map.of());
        CfnStackWaits.awaitStackDeleted(OPTIONS_STACK);

        describeCertificate(replacement).then()
            .statusCode(400)
            .body("__type", equalTo("ResourceNotFoundException"));
    }

    // Catches: a certificate requested without the CA, root or usage its template gives, or kept when one changes.
    @Test
    void theCaTheRootAndTheUsageAreRequestedAndAChangeReplacesTheCertificate() {
        String stack = "acm-cfn-issuer-it";
        String authority = "arn:aws:acm-pca:us-east-1:000000000000:certificate-authority/" + UUID.randomUUID();
        cloudFormation(stack, "CreateStack", issuerTemplate("\"CertificateAuthorityArn\": \"" + authority + "\""),
                Map.of());
        String issuedByCa = outputValue(describeStacks(stack, "CREATE_COMPLETE"), "CertArn");
        describeCertificate(issuedByCa).then()
            .statusCode(200)
            .body("Certificate.Type", equalTo("PRIVATE"))
            .body("Certificate.CertificateAuthorityArn", equalTo(authority))
            .body("Certificate.RootHierarchyType", nullValue());

        cloudFormation(stack, "UpdateStack", issuerTemplate("""
                "RootHierarchyType": "N2_AMAZON_MANAGED", "CertificateUsage": "CLIENT_AUTH_ONLY\""""), Map.of());
        String clientOnly = outputValue(describeStacks(stack, "UPDATE_COMPLETE"), "CertArn");
        assertNotEquals(issuedByCa, clientOnly);
        describeCertificate(issuedByCa).then().statusCode(400);
        describeCertificate(clientOnly).then()
            .statusCode(200)
            .body("Certificate.Type", equalTo("AMAZON_ISSUED"))
            .body("Certificate.RootHierarchyType", equalTo("N2_AMAZON_MANAGED"))
            .body("Certificate.CertificateUsage", equalTo("CLIENT_AUTH_ONLY"))
            .body("Certificate.ExtendedKeyUsages.Name", equalTo(List.of("TLS_WEB_CLIENT_AUTHENTICATION")));

        cloudFormation(stack, "UpdateStack", issuerTemplate("""
                "RootHierarchyType": "N2_AMAZON_MANAGED", "CertificateUsage": "CLIENT_AUTH_ONLY",
                "Tags": [{"Key": "k", "Value": "v"}]"""), Map.of());
        assertEquals(clientOnly, outputValue(describeStacks(stack, "UPDATE_COMPLETE"), "CertArn"));

        cloudFormation(stack, "UpdateStack", issuerTemplate("\"RootHierarchyType\": \"N2_AMAZON_MANAGED\""), Map.of());
        String both = outputValue(describeStacks(stack, "UPDATE_COMPLETE"), "CertArn");
        assertNotEquals(clientOnly, both);
        describeCertificate(both).then().body("Certificate.CertificateUsage", equalTo("CLIENT_AND_SERVER_AUTH"));

        cloudFormation(stack, "DeleteStack", null, Map.of());
        CfnStackWaits.awaitStackDeleted(stack);
    }

    private static String issuerTemplate(String properties) {
        return """
            {"Resources": {"Cert": {"Type": "AWS::CertificateManager::Certificate", "Properties": {
               "DomainName": "issuer.cfn-it.example.com", "ValidationMethod": "DNS", %s}}},
             "Outputs": {"CertArn": {"Value": {"Ref": "Cert"}}}}
            """.formatted(properties);
    }

    private static Map<String, String> options(String export, String transparencyLogging) {
        return Map.of("Export", export, "TransparencyLogging", transparencyLogging);
    }

    private static void cloudFormation(String stack, String action, String templateBody,
                                       Map<String, String> parameters) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", action)
            .formParam("StackName", stack);
        if (templateBody != null) {
            request.formParam("TemplateBody", templateBody);
        }
        int index = 1;
        for (Map.Entry<String, String> parameter : parameters.entrySet()) {
            request.formParam("Parameters.member." + index + ".ParameterKey", parameter.getKey());
            request.formParam("Parameters.member." + index + ".ParameterValue", parameter.getValue());
            index++;
        }
        request.when().post("/").then().statusCode(200);
    }

    private static String describeStacks(String stack, String expectedStatus) {
        CfnStackWaits.StackState state = CfnStackWaits.awaitTerminal(stack, CFN_AUTH);
        assertEquals(expectedStatus, state.status(), state.reason());
        return given()
            .contentType("application/x-www-form-urlencoded")
            .header("Authorization", CFN_AUTH)
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", stack)
        .when().post("/").then().statusCode(200)
            .body(containsString("<StackStatus>" + expectedStatus + "</StackStatus>"))
            .extract().asString();
    }

    /** DeleteStack runs asynchronously; a successful delete removes the stack entirely. */

    private static Response describeCertificate(String arn) {
        return given()
            .header("X-Amz-Target", "CertificateManager.DescribeCertificate")
            .contentType(ACM_CONTENT_TYPE)
            .body("{\"CertificateArn\": \"" + arn + "\"}")
        .when().post("/");
    }

    private static String outputValue(String xml, String key) {
        return XmlParser.extractPairs(xml, "Outputs", "OutputKey", "OutputValue").get(key);
    }
}
