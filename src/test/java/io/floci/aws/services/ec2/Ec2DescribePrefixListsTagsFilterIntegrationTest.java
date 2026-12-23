package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.not;

/**
 * DescribePrefixLists, DescribeManagedPrefixLists and DescribeTags refuse a filter name they do not serve, and a
 * filter of DescribeVpcEndpointServices that carries no value matches nothing.
 *
 * <p>The prefix list calls ignored a name they did not evaluate and DescribeTags answered true for it, so a lookup of
 * a list or a tag by a misspelled or unsupported filter returned every row of the account instead of the ones asked
 * for.
 */
@QuarkusTest
class Ec2DescribePrefixListsTagsFilterIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20261222/us-east-1/ec2/aws4_request";
    private static final String S3_SERVICE = "com.amazonaws.us-east-1.s3";
    private static final String DYNAMODB_SERVICE = "com.amazonaws.us-east-1.dynamodb";

    private static ValidatableResponse describe(String action, String filterName, String... values) {
        RequestSpecification request = given()
            .formParam("Action", action)
            .formParam("Filter.1.Name", filterName)
            .header("Authorization", AUTH_HEADER);
        for (int i = 0; i < values.length; i++) {
            request = request.formParam("Filter.1.Value." + (i + 1), values[i]);
        }
        return request.when().post("/").then();
    }

    private static String create(String action, String path, String... params) {
        RequestSpecification request = given().formParam("Action", action)
            .header("Authorization", AUTH_HEADER);
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        return request.when().post("/").then().statusCode(200).extract().path(path);
    }

    private static void call(String action, String... params) {
        RequestSpecification request = given().formParam("Action", action)
            .header("Authorization", AUTH_HEADER);
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        request.when().post("/").then().statusCode(200);
    }

    @Test
    void anUnknownFilterNameIsRefusedByEachCall() {
        for (String action : new String[] {"DescribePrefixLists", "DescribeManagedPrefixLists", "DescribeTags"}) {
            describe(action, "not-a-filter", "anything")
                .statusCode(400)
                .body(containsString("InvalidParameterValue"))
                .body(containsString("not-a-filter"));
        }
    }

    @Test
    void thePrefixListNameFilterNarrowsRatherThanReturningEveryList() {
        describe("DescribePrefixLists", "prefix-list-name", S3_SERVICE)
            .statusCode(200)
            .body(containsString(S3_SERVICE))
            .body(not(containsString(DYNAMODB_SERVICE)));
        describe("DescribePrefixLists", "prefix-list-name", "com.amazonaws.us-east-1.no-such-service")
            .statusCode(200)
            .body(not(containsString(S3_SERVICE)))
            .body(not(containsString(DYNAMODB_SERVICE)));
        describe("DescribePrefixLists", "prefix-list-name")
            .statusCode(200)
            .body(not(containsString(S3_SERVICE)))
            .body(not(containsString(DYNAMODB_SERVICE)));
    }

    @Test
    void theOwnerAndTagFiltersNarrowRatherThanMatchingEveryManagedList() {
        String listId = create("CreateManagedPrefixList", "CreateManagedPrefixListResponse.prefixList.prefixListId",
                "PrefixListName", "filter-probe-list", "AddressFamily", "IPv4", "MaxEntries", "5",
                "Entry.1.Cidr", "203.0.113.0/24", "TagSpecification.1.ResourceType", "prefix-list",
                "TagSpecification.1.Tag.1.Key", "env", "TagSpecification.1.Tag.1.Value", "probe");
        try {
            describe("DescribeManagedPrefixLists", "tag:env", "probe")
                .statusCode(200).body(containsString(listId));
            describe("DescribeManagedPrefixLists", "tag:env", "other")
                .statusCode(200).body(not(containsString(listId)));
            describe("DescribeManagedPrefixLists", "owner-id", "999999999999")
                .statusCode(200).body(not(containsString(listId)));
            describe("DescribeManagedPrefixLists", "prefix-list-name", "filter-probe-*")
                .statusCode(200).body(containsString(listId));
            describe("DescribeManagedPrefixLists", "prefix-list-name")
                .statusCode(200).body(not(containsString(listId)));
        } finally {
            call("DeleteManagedPrefixList", "PrefixListId", listId);
        }
    }

    @Test
    void aTagFilterWithoutValuesMatchesNoTag() {
        String vpcId = create("CreateVpc", "CreateVpcResponse.vpc.vpcId", "CidrBlock", "10.93.0.0/16");
        try {
            call("CreateTags", "ResourceId.1", vpcId, "Tag.1.Key", "Name", "Tag.1.Value", "probe");

            describe("DescribeTags", "resource-id", vpcId)
                .statusCode(200).body(containsString("<key>Name</key>"));
            describe("DescribeTags", "resource-id")
                .statusCode(200).body(not(containsString(vpcId)));
        } finally {
            call("DeleteVpc", "VpcId", vpcId);
        }
    }

    @Test
    void anEndpointServiceFilterWithoutValuesMatchesNoService() {
        describe("DescribeVpcEndpointServices", "service-name", S3_SERVICE)
            .statusCode(200).body(containsString(S3_SERVICE));
        describe("DescribeVpcEndpointServices", "service-name")
            .statusCode(200).body(not(containsString(S3_SERVICE)));
    }
}
