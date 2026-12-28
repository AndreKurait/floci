package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/** {@code AWS::ApiGateway::VpcLink}. */
@QuarkusTest
class CloudFormationVpcLinkIntegrationTest {

    private static final String TARGET =
            "arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/net/%s/1234567890123456";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-vpclink");

    @Test
    void aLinkChangesInPlaceAndOtherTargetsReplaceIt() {
        Stack created = stack.create(template("old", "one", ""));
        String link = output(created, "Link");
        assertEquals(link, output(created, "Id"));
        assertLink(link, "old", "one");

        stack.update(template("new", "one", CfnStackWaits.failingResourceAfter("Link")), "UPDATE_ROLLBACK_COMPLETE");
        assertLink(link, "old", "one");
        assertEquals(link, output(stack.update(template("new", "one", ""), "UPDATE_COMPLETE"), "Link"));
        assertLink(link, "new", "one");

        String other = output(stack.update(template("new", "two", ""), "UPDATE_COMPLETE"), "Link");
        assertNotEquals(link, other);
        assertLink(other, "new", "two");
        given().get("/vpclinks/{id}", link).then().statusCode(404);
        CfnStackWaits.deleteStack(stack.name());
        given().get("/vpclinks/{id}", other).then().statusCode(404);
    }

    private static void assertLink(String id, String stage, String target) {
        JsonPath link = given().get("/vpclinks/{id}", id).then().statusCode(200).extract().jsonPath();
        assertEquals("link-" + stage, link.getString("name"));
        assertEquals(stage, link.getString("description"));
        assertEquals(List.of(TARGET.formatted(target)), link.getList("targetArns"));
        assertEquals(Map.of("stage", stage), StackTags.others(link.getMap("tags")));
    }

    private static String template(String stage, String target, String more) {
        return """
                {"Resources": {"Link": {"Type": "AWS::ApiGateway::VpcLink", "Properties": {
                   "Name": "link-%1$s", "Description": "%1$s", "TargetArns": ["%2$s"],
                   "Tags": [{"Key": "stage", "Value": "%1$s"}]}}%3$s},
                 "Outputs": {"Link": {"Value": {"Ref": "Link"}},
                   "Id": {"Value": {"Fn::GetAtt": ["Link", "VpcLinkId"]}}}}"""
                .formatted(stage, TARGET.formatted(target), more);
    }
}
