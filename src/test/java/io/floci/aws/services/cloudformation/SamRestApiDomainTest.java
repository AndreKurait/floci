package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** What the {@code Domain} of an {@code AWS::Serverless::Api} expands into. */
class SamRestApiDomainTest {

    private static final String REQUIRED = "\"DomainName\":\"a.test\",\"CertificateArn\":\"arn:c\"";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void aRegionalDomainHasItsNameMappingsAndRecords() throws Exception {
        JsonNode resources = expand("""
                "DomainName":{"Ref":"Name"},"CertificateArn":"arn:c","OwnershipVerificationCertificateArn":"arn:o",
                "SecurityPolicy":"TLS_1_2","EndpointAccessMode":"STRICT","IpAddressType":"dualstack",
                "MutualTlsAuthentication":{"TruststoreUri":"s3://b/k"},"BasePath":["/orders-v1/","b"],
                "Route53":{"HostedZoneId":"Z1","IpV6":true,"EvaluateTargetHealth":true}""", """
                ,"Http":{"Type":"AWS::Serverless::HttpApi","Properties":{"Domain":{"DomainName":"http.test",
                  "CertificateArn":"arn:c","Route53":{"HostedZoneId":"Z1"}}}},
                "Reader":{"Type":"AWS::SSM::Parameter","Properties":{
                  "Value":{"Fn::GetAtt":["Api","DomainName.RegionalDomainName"]}}}""");

        String domainId = "ApiGatewayDomainName" + suffix("live.test");
        assertEquals(mapper.readTree("""
                {"Type":"AWS::ApiGateway::DomainName","Condition":"On","Properties":{"DomainName":{"Ref":"Name"},
                 "RegionalCertificateArn":"arn:c","OwnershipVerificationCertificateArn":"arn:o",
                 "SecurityPolicy":"TLS_1_2","EndpointAccessMode":"STRICT",
                 "EndpointConfiguration":{"Types":["REGIONAL"],"IpAddressType":"dualstack"},
                 "MutualTlsAuthentication":{"TruststoreUri":"s3://b/k"}}}"""), resources.path(domainId));
        assertEquals(mapper.readTree("""
                {"Type":"AWS::ApiGateway::BasePathMapping","Condition":"On","Properties":{"DomainName":{"Ref":"%s"},
                 "RestApiId":{"Ref":"Api"},"Stage":{"Ref":"ApiStage"},"BasePath":"ordersv1"}}""".formatted(domainId)),
                resources.path("Apiordersv1BasePathMapping"));
        assertEquals("b", resources.at("/ApibBasePathMapping/Properties/BasePath").asString());
        assertEquals("[\"" + domainId + "\",\"RegionalDomainName\"]",
                resources.at("/Reader/Properties/Value/Fn::GetAtt").toString());

        JsonNode records = resources.path("RecordSetGroup" + suffix("Z1")).at("/Properties/RecordSets");
        assertEquals("[\"A\",\"AAAA\",\"A\"]", mapper.valueToTree(records.findValuesAsString("Type")).toString());
        assertEquals(mapper.readTree("""
                {"Name":{"Ref":"Name"},"Type":"AAAA","AliasTarget":{"EvaluateTargetHealth":true,
                 "HostedZoneId":{"Fn::GetAtt":["%1$s","RegionalHostedZoneId"]},
                 "DNSName":{"Fn::GetAtt":["%1$s","RegionalDomainName"]}}}""".formatted(domainId)), records.path(1));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "`` | {\"Fn::GetAtt\":[\"%s\",\"DistributionDomainName\"]}",
        ",\"DistributionDomainName\":\"d1.cloudfront.net\" | \"d1.cloudfront.net\"",
    })
    void anEdgeDomainIsReachedThroughItsDistribution(String distribution, String target) throws Exception {
        JsonNode resources = expand(REQUIRED + ",\"EndpointConfiguration\":\"EDGE\",\"Route53\":{"
                + "\"HostedZoneName\":\"test.\"" + distribution + "}", "");
        String domainId = "ApiGatewayDomainName" + suffix("a.test");
        assertEquals(mapper.readTree("""
                {"DomainName":"a.test","CertificateArn":"arn:c","EndpointConfiguration":{"Types":["EDGE"]}}"""),
                resources.path(domainId).path("Properties"));
        assertFalse(resources.at("/ApiBasePathMapping/Properties").has("BasePath"));
        JsonNode group = resources.path("RecordSetGroup" + suffix("test.")).path("Properties");
        assertEquals("test.", group.path("HostedZoneName").asString());
        assertEquals("[\"" + domainId + "\",\"DistributionHostedZoneId\"]",
                group.at("/RecordSets/0/AliasTarget/HostedZoneId/Fn::GetAtt").toString());
        assertEquals(mapper.readTree(target.formatted(domainId)), group.at("/RecordSets/0/AliasTarget/DNSName"));
    }

    @Test
    void basePathsAndRecordSetGroupsMayBeKeptApart() throws Exception {
        JsonNode resources = expand(REQUIRED + ",\"BasePath\":\"a-b\",\"NormalizeBasePath\":false,\"Route53\":{"
                + "\"HostedZoneId\":\"Z1\",\"SeparateRecordSetGroup\":true}", "");
        assertEquals("a-b", resources.at("/ApiabBasePathMapping/Properties/BasePath").asString());
        assertTrue(resources.has("RecordSetGroup" + suffix("[\"Z1\", \"a.test\"]"))
                || resources.has("RecordSetGroup" + suffix("[\"Z1\",\"a.test\"]")), resources.toString());
        assertFalse(resources.has("RecordSetGroup" + suffix("Z1")));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"DomainName\":\"a.test\" | Property 'Domain.CertificateArn' is required",
        "\"CertificateArn\":\"arn:c\" | Property 'Domain.DomainName' is required",
        "%s,\"EndpointConfiguration\":\"PRIVATE\" | PRIVATE for Custom Domains is not supported",
        "%s,\"EndpointConfiguration\":{\"Type\":\"EDGE\"} | must be one of ['EDGE', 'REGIONAL', 'PRIVATE']",
        "%s,\"Policy\":{\"Statement\":[]} | works only with EndpointConfiguration PRIVATE",
        "%s,\"MutualTlsAuthentication\":{\"Truststore\":\"s3://b/k\"} | Available Domain.MutualTlsAuthentication",
        "%s,\"MutualTlsAuthentication\":\"s3://b/k\" | 'Domain.MutualTlsAuthentication' should be a map",
        "%s,\"BasePath\":[{\"Fn::Sub\":\"a\"}] | 'Domain.BasePath' should be a list of strings",
        "%s,\"Route53\":{\"IpV6\":true} | HostedZoneId or HostedZoneName is required",
        "%s,\"Route53\":\"Z1\" | Property 'Domain.Route53' should be a map",
        "%s,\"Route53\":{\"HostedZoneId\":\"Z1\",\"SeparateRecordSetGroup\":\"yes\"} | should be a boolean",
    })
    void aDomainThatSamCannotExpandIsRefused(String domain, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> expand(domain.formatted(REQUIRED), ""));
        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }

    private static String suffix(String hashed) {
        return Digests.sha1Hex(hashed).substring(0, 10);
    }

    private JsonNode expand(String domain, String resources) throws Exception {
        return processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Parameters":{"Name":{"Type":"String"}},
                 "Conditions":{"On":{"Fn::Equals":["a","a"]}},"Resources":{"Api":{"Type":"AWS::Serverless::Api",
                   "Condition":"On","Properties":{"StageName":"live","Domain":{%s}}}%s}}"""
                .formatted(domain, resources)), Map.of("Name", "live.test")).path("Resources");
    }
}
