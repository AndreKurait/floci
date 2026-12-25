package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.Origin;
import software.amazon.awssdk.services.cloudfront.model.OriginProtocolPolicy;
import software.amazon.awssdk.services.cloudfront.model.SslProtocol;
import software.amazon.awssdk.services.cloudfront.model.Tag;
import software.amazon.awssdk.services.cloudfront.model.VpcOrigin;
import software.amazon.awssdk.services.cloudfront.model.VpcOriginEndpointConfig;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.CfnStackWaits.output;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@QuarkusTest
class CloudFormationVpcOriginIntegrationTest {

    private static final String PLAIN = "\"Name\": \"%s\", \"Arn\": {\"Ref\": \"Inner\"}";
    private static final String CHANGED = """
            "Name": "%s", "Arn": {"Ref": "Network"}, "HTTPPort": 8080, "HTTPSPort": 8443,
            "OriginProtocolPolicy": "https-only", "OriginSSLProtocols": ["TLSv1.2"], "IpAddressType": "dualstack\"""";
    private static final String ORIGIN = """
            "VpcOriginConfig": {"VpcOriginId": {"Ref": "Origin"}, "OwnerAccountId": {"Ref": "AWS::AccountId"},
              "OriginReadTimeout": 45, "OriginKeepaliveTimeout": 7}""";
    private static final String BUCKET = "\"S3OriginConfig\": {}";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-vpc-origin");

    @Test
    void aVpcOriginChangesInPlaceAndRollsBack() {
        Stack created = stack.create(template(PLAIN, "\"one\"", BUCKET, ""));
        VpcOrigin origin = vpcOrigin(created);
        assertEquals(output(created, "Origin"), output(created, "Id"));
        assertEquals(origin.arn(), output(created, "Arn"));
        assertEquals(origin.accountId(), output(created, "AccountId"));
        assertEquals("Deployed", output(created, "Status"));
        assertEquals(origin.createdTime().toString(), output(created, "CreatedTime"));
        assertEquals(origin.lastModifiedTime().toString(), output(created, "LastModifiedTime"));
        assertPlain(created);

        stack.update(template(CHANGED, "\"two\"", BUCKET, CfnStackWaits.failingResourceAfter("Origin")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertPlain(created);

        Stack updated = stack.update(template(CHANGED, "\"two\"", BUCKET, ""), "UPDATE_COMPLETE");
        assertEquals(output(created, "Origin"), output(updated, "Origin"));
        VpcOriginEndpointConfig endpoint = vpcOrigin(updated).vpcOriginEndpointConfig();
        assertEquals(output(updated, "Network"), endpoint.arn());
        assertEquals(List.of(8080, 8443), List.of(endpoint.httpPort(), endpoint.httpsPort()));
        assertEquals(OriginProtocolPolicy.HTTPS_ONLY, endpoint.originProtocolPolicy());
        assertEquals(List.of(SslProtocol.TLS_V1_2), endpoint.originSslProtocols().items());
        assertEquals("dualstack", endpoint.ipAddressTypeAsString());
        assertEquals(Map.of("step", "two"), tags(updated));

        stack.update(template(PLAIN, "\"one\"", BUCKET, ""), "UPDATE_COMPLETE");
        assertPlain(created);
        CfnStackWaits.deleteStack(stack.name());
        assertAwsError("EntityNotFound", 404, () -> cloudFront().getVpcOrigin(request -> request.id(origin.id())));
    }

    /** AWS updates no VPC origin that a distribution has, but tags it, as the stack does. */
    @Test
    void theVpcOriginOfADistributionOnlyChangesItsTags() {
        Stack created = stack.create(template(PLAIN, "\"one\"", ORIGIN, ""));
        Origin named = origin(created);
        assertEquals(output(created, "Origin"), named.vpcOriginConfig().vpcOriginId());
        assertEquals(vpcOrigin(created).accountId(), named.vpcOriginConfig().ownerAccountId());
        assertEquals(45, named.vpcOriginConfig().originReadTimeout());
        assertEquals(7, named.vpcOriginConfig().originKeepaliveTimeout());
        assertNull(named.s3OriginConfig());
        assertNull(named.customOriginConfig());

        stack.update(template(PLAIN, "\"two\"", ORIGIN, ""), "UPDATE_COMPLETE");
        assertEquals(Map.of("step", "two"), tags(created));
        stack.update(template(CHANGED, "\"three\"", ORIGIN, ""), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(CfnStackWaits.failedResourceReason(stack.name()), containsString("is still used by a distribution"));
        assertEquals(output(created, "Inner"), vpcOrigin(created).vpcOriginEndpointConfig().arn());
        assertEquals(Map.of("step", "two"), tags(created));

        stack.update(template(PLAIN, "\"two\"", BUCKET, ""), "UPDATE_COMPLETE");
        assertNull(origin(created).vpcOriginConfig());
        stack.update(template(CHANGED, "\"two\"", BUCKET, ""), "UPDATE_COMPLETE");
        assertEquals(output(created, "Network"), vpcOrigin(created).vpcOriginEndpointConfig().arn());
    }

    private void assertPlain(Stack created) {
        VpcOriginEndpointConfig endpoint = vpcOrigin(created).vpcOriginEndpointConfig();
        assertEquals(stack.name(), endpoint.name());
        assertEquals(output(created, "Inner"), endpoint.arn());
        assertEquals(List.of(80, 443), List.of(endpoint.httpPort(), endpoint.httpsPort()));
        assertEquals(OriginProtocolPolicy.MATCH_VIEWER, endpoint.originProtocolPolicy());
        assertEquals(List.of(SslProtocol.TLS_V1, SslProtocol.SSL_V3), endpoint.originSslProtocols().items());
        assertEquals("ipv4", endpoint.ipAddressTypeAsString());
        assertEquals(Map.of("step", "one"), tags(created));
    }

    private VpcOrigin vpcOrigin(Stack from) {
        return cloudFront().getVpcOrigin(request -> request.id(output(from, "Origin"))).vpcOrigin();
    }

    private Map<String, String> tags(Stack from) {
        return cloudFront().listTagsForResource(request -> request.resource(output(from, "Arn"))).tags().items()
                .stream().collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private Origin origin(Stack from) {
        return cloudFront().getDistributionConfig(request -> request.id(output(from, "Distribution")))
                .distributionConfig().origins().items().getFirst();
    }

    private CloudFrontClient cloudFront() {
        return stack.client(CloudFrontClient.builder());
    }

    private String template(String endpoint, String step, String origin, String more) {
        return """
                {"Resources": {
                  "Vpc": {"Type": "AWS::EC2::VPC", "Properties": {"CidrBlock": "10.78.0.0/16"}},
                  "Gateway": {"Type": "AWS::EC2::InternetGateway"},
                  "Attachment": {"Type": "AWS::EC2::VPCGatewayAttachment", "Properties": {
                    "VpcId": {"Ref": "Vpc"}, "InternetGatewayId": {"Ref": "Gateway"}}},
                  "One": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.78.1.0/24", "AvailabilityZone": "us-east-1a"}},
                  "Two": {"Type": "AWS::EC2::Subnet", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "CidrBlock": "10.78.2.0/24", "AvailabilityZone": "us-east-1b"}},
                  "Group": {"Type": "AWS::EC2::SecurityGroup", "Properties": {"VpcId": {"Ref": "Vpc"},
                    "GroupDescription": "internal"}},
                  "Inner": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer", "Properties": {
                    "Scheme": "internal", "Subnets": [{"Ref": "One"}, {"Ref": "Two"}],
                    "SecurityGroups": [{"Ref": "Group"}]}},
                  "Network": {"Type": "AWS::ElasticLoadBalancingV2::LoadBalancer", "Properties": {
                    "Type": "network", "Scheme": "internal", "Subnets": [{"Ref": "One"}, {"Ref": "Two"}],
                    "SecurityGroups": [{"Ref": "Group"}]}},
                  "Origin": {"Type": "AWS::CloudFront::VpcOrigin", "DependsOn": "Attachment", "Properties": {
                    "VpcOriginEndpointConfig": {%s}, "Tags": [{"Key": "step", "Value": %s}]}},
                  "Distribution": {"Type": "AWS::CloudFront::Distribution", "Properties": {"DistributionConfig": {
                    "Enabled": true, "Origins": [{"Id": "site", "DomainName": "site.s3.us-east-1.amazonaws.com", %s}],
                    "DefaultCacheBehavior": {"TargetOriginId": "site", "ViewerProtocolPolicy": "allow-all",
                      "ForwardedValues": {"QueryString": false}}}}}%s},
                 "Outputs": {
                  "Origin": {"Value": {"Ref": "Origin"}}, "Distribution": {"Value": {"Ref": "Distribution"}},
                  "Inner": {"Value": {"Ref": "Inner"}}, "Network": {"Value": {"Ref": "Network"}},
                  "Id": {"Value": {"Fn::GetAtt": ["Origin", "Id"]}},
                  "Arn": {"Value": {"Fn::GetAtt": ["Origin", "Arn"]}},
                  "AccountId": {"Value": {"Fn::GetAtt": ["Origin", "AccountId"]}},
                  "Status": {"Value": {"Fn::GetAtt": ["Origin", "Status"]}},
                  "CreatedTime": {"Value": {"Fn::GetAtt": ["Origin", "CreatedTime"]}},
                  "LastModifiedTime": {"Value": {"Fn::GetAtt": ["Origin", "LastModifiedTime"]}}}}"""
                .formatted(endpoint.formatted(stack.name()), step, origin, more);
    }
}
