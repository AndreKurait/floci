package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.apigateway.model.GetDomainNameResponse;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import static io.floci.aws.services.cloudformation.CfnStackTestSupport.physicalId;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The RoutingMode, EndpointAccessMode, OwnershipVerificationCertificateArn, MutualTlsAuthentication and
 * EndpointConfiguration.IpAddressType of an AWS::ApiGateway::DomainName: stored and returned by the domain,
 * changed in place by an update, kept when a template drops them. Floci neither routes by rules nor checks a
 * client certificate, so a routing rule mode fails the resource.
 */
@QuarkusTest
class ApiGatewayDomainSettingsCfnIntegrationTest {

    private static final String CERTIFICATE_ARN =
            "arn:aws:acm:us-east-1:000000000000:certificate/11111111-2222-3333-4444-555555555555";
    private static final String OWNERSHIP_ARN =
            "arn:aws:acm:us-east-1:000000000000:certificate/99999999-2222-3333-4444-555555555555";

    private static final String BASIC = settings("BASE_PATH_MAPPING_ONLY", "BASIC", CERTIFICATE_ARN,
            "s3://trust-bucket/ca-one.pem", "version-one");
    private static final String STRICT = settings("BASE_PATH_MAPPING_ONLY", "STRICT", OWNERSHIP_ARN,
            "s3://trust-bucket/ca-two.pem", "version-two");

    @Test
    void theDomainReturnsTheSettingsOfTheTemplateAndAnUpdateChangesThemInPlace() {
        String stack = "apigw-domain-settings";
        String domain = "settings.apigw-domain-settings-it.example.com";
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ApiGatewayClient api = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                     Apache5HttpClient.builder())) {
            CfnStackWaits.createStack(cf, stack, template(domain, BASIC), "CREATE_COMPLETE");
            try {
                GetDomainNameResponse created = api.getDomainName(r -> r.domainName(domain));
                assertEquals("BASE_PATH_MAPPING_ONLY", created.routingModeAsString());
                assertEquals("BASIC", created.endpointAccessModeAsString());
                assertEquals(CERTIFICATE_ARN, created.ownershipVerificationCertificateArn());
                assertEquals("s3://trust-bucket/ca-one.pem", created.mutualTlsAuthentication().truststoreUri());
                assertEquals("version-one", created.mutualTlsAuthentication().truststoreVersion());

                CfnStackWaits.updateStack(cf, stack, template(domain, STRICT), "UPDATE_COMPLETE");
                assertEquals(domain, physicalId(cf, stack, "ApiDomain"), "updated in place");
                GetDomainNameResponse updated = api.getDomainName(r -> r.domainName(domain));
                assertEquals("STRICT", updated.endpointAccessModeAsString());
                assertEquals(OWNERSHIP_ARN, updated.ownershipVerificationCertificateArn());
                assertEquals("s3://trust-bucket/ca-two.pem", updated.mutualTlsAuthentication().truststoreUri());
                assertEquals("version-two", updated.mutualTlsAuthentication().truststoreVersion());

                CfnStackWaits.updateStack(cf, stack, template(domain, ""), "UPDATE_COMPLETE");
                GetDomainNameResponse dropped = api.getDomainName(r -> r.domainName(domain));
                assertEquals("BASE_PATH_MAPPING_ONLY", dropped.routingModeAsString(), "a drop keeps it");
                assertEquals("STRICT", dropped.endpointAccessModeAsString(), "a drop keeps it");
                assertEquals(OWNERSHIP_ARN, dropped.ownershipVerificationCertificateArn(), "a drop keeps it");
                assertEquals("s3://trust-bucket/ca-two.pem", dropped.mutualTlsAuthentication().truststoreUri(),
                        "a drop keeps it");
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    @Test
    void aDomainWithoutTheSettingsReturnsNone() {
        String stack = "apigw-domain-no-settings";
        String domain = "none.apigw-domain-settings-it.example.com";
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ApiGatewayClient api = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                     Apache5HttpClient.builder())) {
            CfnStackWaits.createStack(cf, stack, template(domain, ""), "CREATE_COMPLETE");
            try {
                GetDomainNameResponse created = api.getDomainName(r -> r.domainName(domain));
                assertNull(created.routingModeAsString());
                assertNull(created.endpointAccessModeAsString());
                assertNull(created.ownershipVerificationCertificateArn());
                assertNull(created.mutualTlsAuthentication());
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    @Test
    void aRoutingRuleModeFailsTheResource() {
        String stack = "apigw-domain-routing-rules";
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cf, stack, template("rules.apigw-domain-settings-it.example.com",
                    ",\"RoutingMode\":\"ROUTING_RULE_ONLY\""), "ROLLBACK_COMPLETE");
            try {
                String reason = CfnStackWaits.failedResourceReason(stack);
                assertTrue(reason.contains("Only BASE_PATH_MAPPING_ONLY routing is supported"), reason);
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    @Test
    void aTruststoreWithoutItsUriFailsTheResource() {
        String stack = "apigw-domain-truststore-uri";
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cf, stack, template("nouri.apigw-domain-settings-it.example.com",
                    ",\"MutualTlsAuthentication\":{\"TruststoreVersion\":\"version-one\"}"), "ROLLBACK_COMPLETE");
            try {
                String reason = CfnStackWaits.failedResourceReason(stack);
                assertTrue(reason.contains("MutualTlsAuthentication requires TruststoreUri"), reason);
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    @Test
    void theIpAddressTypeIsStoredAndAnUpdateChangesItInPlaceAndADropKeepsIt() {
        String stack = "apigw-domain-ip-type";
        String domain = "iptype.apigw-domain-settings-it.example.com";
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
             ApiGatewayClient api = AwsTestClients.create(ApiGatewayClient.builder(), "test", Region.US_EAST_1,
                     Apache5HttpClient.builder())) {
            CfnStackWaits.createStack(cf, stack, templateWithIpAddressType(domain, "ipv4"), "CREATE_COMPLETE");
            try {
                GetDomainNameResponse created = api.getDomainName(r -> r.domainName(domain));
                assertEquals("ipv4", created.endpointConfiguration().ipAddressTypeAsString());
                assertEquals("REGIONAL", created.endpointConfiguration().typesAsStrings().get(0));

                CfnStackWaits.updateStack(cf, stack, templateWithIpAddressType(domain, "dualstack"),
                        "UPDATE_COMPLETE");
                assertEquals(domain, physicalId(cf, stack, "ApiDomain"), "updated in place");
                GetDomainNameResponse updated = api.getDomainName(r -> r.domainName(domain));
                assertEquals("dualstack", updated.endpointConfiguration().ipAddressTypeAsString());

                CfnStackWaits.updateStack(cf, stack, template(domain, ""), "UPDATE_COMPLETE");
                GetDomainNameResponse dropped = api.getDomainName(r -> r.domainName(domain));
                assertEquals("dualstack", dropped.endpointConfiguration().ipAddressTypeAsString(), "a drop keeps it");
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    @Test
    void anIpAddressTypeThatIsNeitherIpv4NorDualstackFailsTheResource() {
        String stack = "apigw-domain-ip-type-invalid";
        try (CloudFormationClient cf = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1)) {
            CfnStackWaits.createStack(cf, stack,
                    templateWithIpAddressType("badip.apigw-domain-settings-it.example.com", "ipv6"),
                    "ROLLBACK_COMPLETE");
            try {
                String reason = CfnStackWaits.failedResourceReason(stack);
                assertTrue(reason.contains("Invalid value for IP address type: ipv6"), reason);
            } finally {
                CfnStackWaits.deleteStack(cf, stack);
            }
        }
    }

    private static String settings(String routingMode, String accessMode, String ownershipArn,
                                   String truststoreUri, String truststoreVersion) {
        return ",\"RoutingMode\":\"" + routingMode + "\",\"EndpointAccessMode\":\"" + accessMode
                + "\",\"OwnershipVerificationCertificateArn\":\"" + ownershipArn
                + "\",\"MutualTlsAuthentication\":{\"TruststoreUri\":\"" + truststoreUri
                + "\",\"TruststoreVersion\":\"" + truststoreVersion + "\"}";
    }

    private static String templateWithIpAddressType(String domain, String ipAddressType) {
        return """
                {"Resources":{
                  "ApiDomain":{"Type":"AWS::ApiGateway::DomainName","Properties":{
                    "DomainName":"%s","EndpointConfiguration":{"Types":["REGIONAL"],"IpAddressType":"%s"},
                    "RegionalCertificateArn":"%s"}}
                }}
                """.formatted(domain, ipAddressType, CERTIFICATE_ARN);
    }

    /** A regional domain; {@code settings} are further properties of it, joined with a leading comma. */
    private static String template(String domain, String settings) {
        return """
                {"Resources":{
                  "ApiDomain":{"Type":"AWS::ApiGateway::DomainName","Properties":{
                    "DomainName":"%s","EndpointConfiguration":{"Types":["REGIONAL"]},
                    "RegionalCertificateArn":"%s"%s}}
                }}
                """.formatted(domain, CERTIFICATE_ARN, settings);
    }
}
