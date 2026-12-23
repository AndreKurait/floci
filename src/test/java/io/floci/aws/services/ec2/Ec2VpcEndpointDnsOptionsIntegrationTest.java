package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasItem;
import static org.hamcrest.Matchers.hasItems;
import static org.hamcrest.Matchers.not;

/**
 * CreateVpcEndpoint takes {@code ServiceRegion}, {@code ResourceConfigurationArn}, {@code ServiceNetworkArn} and
 * {@code DnsOptions}, ModifyVpcEndpoint takes {@code DnsOptions}, and DescribeVpcEndpoints returns all of them. The
 * Lattice ARNs name resources of a service Floci does not model, so they are stored as given.
 *
 * @see <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_CreateVpcEndpoint.html">CreateVpcEndpoint</a>
 * @see <a href="https://docs.aws.amazon.com/AWSEC2/latest/APIReference/API_DnsOptionsSpecification.html">DnsOptionsSpecification</a>
 */
@QuarkusTest
class Ec2VpcEndpointDnsOptionsIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";

    private static final String ENDPOINT = "DescribeVpcEndpointsResponse.vpcEndpointSet.item.";

    private RequestSpecification request(String action, String... formParams) {
        RequestSpecification req = given().formParam("Action", action).header("Authorization", AUTH_HEADER);
        for (int i = 0; i < formParams.length; i += 2) {
            req = req.formParam(formParams[i], formParams[i + 1]);
        }
        return req;
    }

    private String ec2Value(String action, String element, String... formParams) {
        return request(action, formParams).when().post("/").then().statusCode(200).extract().path(element);
    }

    private String createVpc(String cidr) {
        return ec2Value("CreateVpc", "CreateVpcResponse.vpc.vpcId", "CidrBlock", cidr);
    }

    private String createEndpoint(String vpcId, String... extraParams) {
        String[] params = new String[extraParams.length + 6];
        params[0] = "VpcId";
        params[1] = vpcId;
        params[2] = "ServiceName";
        params[3] = "com.amazonaws.us-east-1.s3";
        params[4] = "VpcEndpointType";
        params[5] = "Interface";
        System.arraycopy(extraParams, 0, params, 6, extraParams.length);
        return ec2Value("CreateVpcEndpoint", "CreateVpcEndpointResponse.vpcEndpoint.vpcEndpointId", params);
    }

    @Test
    void createStoresAndDescribeReturnsTheServiceRegionArnsAndDnsOptions() {
        String endpointId = createEndpoint(createVpc("10.94.0.0/16"),
                "ServiceRegion", "us-east-1",
                "ResourceConfigurationArn", "arn:aws:vpc-lattice:us-east-1:000000000000:resourceconfiguration/rcfg-1",
                "ServiceNetworkArn", "arn:aws:vpc-lattice:us-east-1:000000000000:servicenetwork/sn-1",
                "DnsOptions.DnsRecordIpType", "dualstack",
                "DnsOptions.PrivateDnsOnlyForInboundResolverEndpoint", "true",
                "DnsOptions.PrivateDnsPreference", "SPECIFIED_DOMAINS_ONLY",
                "DnsOptions.PrivateDnsSpecifiedDomain.1", "a.example.com",
                "DnsOptions.PrivateDnsSpecifiedDomain.2", "b.example.com");

        request("DescribeVpcEndpoints", "VpcEndpointId.1", endpointId).when().post("/").then().statusCode(200)
                .body(ENDPOINT + "serviceRegion", equalTo("us-east-1"))
                .body(ENDPOINT + "resourceConfigurationArn",
                        equalTo("arn:aws:vpc-lattice:us-east-1:000000000000:resourceconfiguration/rcfg-1"))
                .body(ENDPOINT + "serviceNetworkArn",
                        equalTo("arn:aws:vpc-lattice:us-east-1:000000000000:servicenetwork/sn-1"))
                .body(ENDPOINT + "dnsOptions.dnsRecordIpType", equalTo("dualstack"))
                .body(ENDPOINT + "dnsOptions.privateDnsOnlyForInboundResolverEndpoint", equalTo("true"))
                .body(ENDPOINT + "dnsOptions.privateDnsPreference", equalTo("SPECIFIED_DOMAINS_ONLY"))
                .body(ENDPOINT + "dnsOptions.privateDnsSpecifiedDomainSet.item",
                        hasItems("a.example.com", "b.example.com"));
    }

    @Test
    void anEndpointCreatedWithoutThemReportsNone() {
        String endpointId = createEndpoint(createVpc("10.95.0.0/16"));

        request("DescribeVpcEndpoints", "VpcEndpointId.1", endpointId).when().post("/").then().statusCode(200)
                .body(not(containsString("<dnsOptions>")))
                .body(not(containsString("<serviceRegion>")))
                .body(not(containsString("<resourceConfigurationArn>")))
                .body(not(containsString("<serviceNetworkArn>")));
    }

    @Test
    void modifyMergesTheDnsOptionsItNamesAndKeepsTheRest() {
        String endpointId = createEndpoint(createVpc("10.96.0.0/16"),
                "DnsOptions.DnsRecordIpType", "ipv4",
                "DnsOptions.PrivateDnsPreference", "ALL_DOMAINS");

        request("ModifyVpcEndpoint", "VpcEndpointId", endpointId,
                "DnsOptions.PrivateDnsPreference", "VERIFIED_DOMAINS_AND_SPECIFIED_DOMAINS",
                "DnsOptions.PrivateDnsSpecifiedDomain.1", "c.example.com").when().post("/").then().statusCode(200);

        request("DescribeVpcEndpoints", "VpcEndpointId.1", endpointId).when().post("/").then().statusCode(200)
                .body(ENDPOINT + "dnsOptions.dnsRecordIpType", equalTo("ipv4"))
                .body(ENDPOINT + "dnsOptions.privateDnsPreference", equalTo("VERIFIED_DOMAINS_AND_SPECIFIED_DOMAINS"))
                .body(ENDPOINT + "dnsOptions.privateDnsSpecifiedDomainSet.item", equalTo("c.example.com"));
    }

    @Test
    void anUnknownDnsRecordIpTypeIsRefusedOnCreateAndOnModify() {
        String vpcId = createVpc("10.97.0.0/16");
        request("CreateVpcEndpoint", "VpcId", vpcId, "ServiceName", "com.amazonaws.us-east-1.s3",
                "VpcEndpointType", "Interface", "DnsOptions.DnsRecordIpType", "ipv9").when().post("/").then()
                .statusCode(400).body(containsString("InvalidParameterValue"));

        String endpointId = createEndpoint(vpcId);
        request("ModifyVpcEndpoint", "VpcEndpointId", endpointId, "DnsOptions.PrivateDnsPreference", "SOME_DOMAINS")
                .when().post("/").then().statusCode(400).body(containsString("InvalidParameterValue"));
    }

    @Test
    void theServiceRegionFilterMatchesTheEndpointsThatStoreOne() {
        String vpcId = createVpc("10.98.0.0/16");
        String withRegion = createEndpoint(vpcId, "ServiceRegion", "us-east-1");
        String without = createEndpoint(vpcId);

        request("DescribeVpcEndpoints", "Filter.1.Name", "service-region", "Filter.1.Value.1", "us-east-1")
                .when().post("/").then().statusCode(200)
                .body(ENDPOINT + "vpcEndpointId", hasItem(withRegion))
                .body(not(containsString(without)));
    }
}
