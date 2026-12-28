package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.UUID;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.contains;
import static org.hamcrest.Matchers.equalTo;

@QuarkusTest
class Ec2PlacementGroupQueryIntegrationTest {

    private static final String AUTH =
            "AWS4-HMAC-SHA256 Credential=000000000000/20261112/us-east-1/ec2/aws4_request";

    @Test
    void queryGetAndXmlReturnElementsKeepTheNativeEnvelope() {
        String name = "pg-query-" + UUID.randomUUID();
        Response created = given().header("Authorization", AUTH).formParam("Action", "CreatePlacementGroup")
                .formParam("Version", "2016-11-15").formParam("GroupName", name).formParam("Strategy", "cluster")
                .post("/");
        try {
            created.then().statusCode(200).body("CreatePlacementGroupResponse.return", equalTo("true"))
                    .body("CreatePlacementGroupResponse.placementGroup.groupName", equalTo(name));
            given().header("Authorization", AUTH).queryParam("Action", "DescribePlacementGroups")
                    .queryParam("Version", "2016-11-15").queryParam("GroupName.1", name).get("/")
                    .then().statusCode(200)
                    .body("DescribePlacementGroupsResponse.placementGroupSet.item.groupName", equalTo(name));
        } finally {
            given().header("Authorization", AUTH).formParam("Action", "DeletePlacementGroup")
                    .formParam("Version", "2016-11-15").formParam("GroupName", name).post("/")
                    .then().statusCode(200).body("DeletePlacementGroupResponse.return", equalTo("true"));
        }
    }

    /** AWS, "Tag your Amazon EC2 resources": a placement group can be tagged when it is made and later. */
    @Test
    void laterTagChangesReachTheGroupItsFiltersAndDescribeTags() {
        String name = "pg-query-" + UUID.randomUUID();
        String id = call("CreatePlacementGroup", Map.of("GroupName", name, "Strategy", "cluster",
                "TagSpecification.1.ResourceType", "placement-group",
                "TagSpecification.1.Tag.1.Key", "owner", "TagSpecification.1.Tag.1.Value", "one"))
                .statusCode(200).extract().path("CreatePlacementGroupResponse.placementGroup.groupId");
        try {
            tagsOf(id).body("DescribeTagsResponse.tagSet.item.key", equalTo("owner"))
                    .body("DescribeTagsResponse.tagSet.item.resourceType", equalTo("placement-group"));

            call("CreateTags", Map.of("ResourceId.1", id, "Tag.1.Key", "owner", "Tag.1.Value", "two",
                    "Tag.2.Key", "stage", "Tag.2.Value", "test")).statusCode(200);
            call("DescribePlacementGroups", Map.of("Filter.1.Name", "tag:owner", "Filter.1.Value.1", "two",
                    "Filter.2.Name", "group-id", "Filter.2.Value.1", id)).statusCode(200)
                    .body("DescribePlacementGroupsResponse.placementGroupSet.item.tagSet.item.key",
                            contains("owner", "stage"))
                    .body("DescribePlacementGroupsResponse.placementGroupSet.item.tagSet.item.value",
                            contains("two", "test"));

            call("DeleteTags", Map.of("ResourceId.1", id, "Tag.1.Key", "owner")).statusCode(200);
            tagsOf(id).body("DescribeTagsResponse.tagSet.item.key", equalTo("stage"));
            call("DescribePlacementGroups", Map.of("GroupName.1", name)).statusCode(200)
                    .body("DescribePlacementGroupsResponse.placementGroupSet.item.tagSet.item.key", equalTo("stage"));
        } finally {
            call("DeletePlacementGroup", Map.of("GroupName", name)).statusCode(200);
        }
        tagsOf(id).body("DescribeTagsResponse.tagSet.item.size()", equalTo(0));
        call("CreateTags", Map.of("ResourceId.1", id, "Tag.1.Key", "owner", "Tag.1.Value", "three")).statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidPlacementGroup.Unknown"));
    }

    private static ValidatableResponse tagsOf(String id) {
        return call("DescribeTags", Map.of("Filter.1.Name", "resource-id", "Filter.1.Value.1", id)).statusCode(200);
    }

    private static ValidatableResponse call(String action, Map<String, String> parameters) {
        return given().header("Authorization", AUTH).formParam("Action", action).formParam("Version", "2016-11-15")
                .formParams(parameters).post("/").then();
    }

    @Test
    void malformedDryRunAndWrongTagTypeDoNotCreateTheGroup() {
        String name = "pg-query-" + UUID.randomUUID();
        try {
            given().header("Authorization", AUTH).formParam("Action", "CreatePlacementGroup")
                    .formParam("GroupName", name).formParam("Strategy", "cluster").formParam("DryRun", "not-a-boolean")
                    .post("/").then().statusCode(400)
                    .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
            given().header("Authorization", AUTH).formParam("Action", "CreatePlacementGroup")
                    .formParam("GroupName", name).formParam("Strategy", "cluster")
                    .formParam("TagSpecification.1.ResourceType", "instance")
                    .formParam("TagSpecification.1.Tag.1.Key", "owner")
                    .formParam("TagSpecification.1.Tag.1.Value", "test")
                    .post("/").then().statusCode(400)
                    .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
            given().header("Authorization", AUTH).formParam("Action", "DescribePlacementGroups")
                    .formParam("GroupName.1", name).post("/").then().statusCode(400)
                    .body("Response.Errors.Error.Code", equalTo("InvalidPlacementGroup.Unknown"));
        } finally {
            given().header("Authorization", AUTH).formParam("Action", "DeletePlacementGroup")
                    .formParam("GroupName", name).post("/");
        }
    }
}
