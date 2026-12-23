package io.floci.aws.services.ec2;

import io.floci.aws.testing.QueryRequests;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.floci.aws.services.ec2.Ec2QueryCalls.ec2;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.greaterThan;

/**
 * DescribeInstanceTypes and DescribeInstanceTypeOfferings refuse a filter name the API reference does not list, and a
 * listed name the instance type catalog holds no value for answers no instance type.
 */
@QuarkusTest
class Ec2DescribeInstanceTypesFilterIntegrationTest {

    private static final String ACCOUNT = "726700000001";
    private static final String TYPES = "DescribeInstanceTypesResponse.instanceTypeSet.item";
    private static final String OFFERINGS = "DescribeInstanceTypeOfferingsResponse.instanceTypeOfferingSet.item";

    private static RequestSpecification inAccount(String action, String... params) {
        return QueryRequests.request(ACCOUNT, "ec2", action, params);
    }

    @Test
    void anInstanceTypeFilterNameAwsDoesNotListIsRefused() {
        inAccount("DescribeInstanceTypes", "Filter.1.Name", "family", "Filter.1.Value.1", "m8gd")
                .post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                .body("Response.Errors.Error.Message", containsString("family"));
    }

    @Test
    void anOfferingsFilterNameAwsDoesNotListIsRefused() {
        inAccount("DescribeInstanceTypeOfferings", "Filter.1.Name", "current-generation", "Filter.1.Value.1", "true")
                .post("/").then().statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                .body("Response.Errors.Error.Message", containsString("current-generation"));
    }

    @Test
    void aListedNameTheCatalogHoldsNoValueForAnswersNoInstanceType() {
        assertThat(ec2(ACCOUNT, "DescribeInstanceTypes", "Filter.1.Name", "instance-type",
                "Filter.1.Value.1", "m8gd.large").getInt(TYPES + ".size()"), equalTo(1));
        assertThat(ec2(ACCOUNT, "DescribeInstanceTypes", "Filter.1.Name", "instance-type",
                "Filter.1.Value.1", "m8gd.large", "Filter.2.Name", "hypervisor",
                "Filter.2.Value.1", "nitro").getInt(TYPES + ".size()"), equalTo(0));
        assertThat(ec2(ACCOUNT, "DescribeInstanceTypes", "Filter.1.Name", "bare-metal",
                "Filter.1.Value.1", "false").getInt(TYPES + ".size()"), equalTo(0));
        assertThat(ec2(ACCOUNT, "DescribeInstanceTypes", "Filter.1.Name", "hypervisor")
                .getInt(TYPES + ".size()"), greaterThan(1));
    }

    @Test
    void anOfferingsFilterOfAListedNameStillNarrowsTheOfferings() {
        assertThat(ec2(ACCOUNT, "DescribeInstanceTypeOfferings", "LocationType", "region",
                "Filter.1.Name", "instance-type", "Filter.1.Value.1", "m8gd.large")
                .getInt(OFFERINGS + ".size()"), equalTo(1));
        assertThat(ec2(ACCOUNT, "DescribeInstanceTypeOfferings", "LocationType", "region",
                "Filter.1.Name", "location", "Filter.1.Value.1", "eu-west-1")
                .getInt(OFFERINGS + ".size()"), equalTo(0));
    }
}
