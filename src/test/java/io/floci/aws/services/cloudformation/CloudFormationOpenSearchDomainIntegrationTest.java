package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** {@code AWS::OpenSearchService::Domain} through a stack, against the domains the OpenSearch Service API answers for. */
@QuarkusTest
class CloudFormationOpenSearchDomainIntegrationTest {

    private static final String TEMPLATE = """
            {"Resources": {"Search": {"Type": "AWS::OpenSearchService::Domain", "Properties": {
               "DomainName": "cfn-domain", "EngineVersion": "OpenSearch_2.17",
               "ClusterConfig": {"InstanceType": "r7g.large.search", "InstanceCount": %d},
               "EBSOptions": {"EBSEnabled": true, "VolumeSize": 20, "VolumeType": "gp3"},
               "AccessPolicies": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow", "Principal": {"AWS": "*"},
                 "Action": "es:*", "Resource": {"Fn::Sub": "arn:${AWS::Partition}:es:${AWS::Region}:${AWS::AccountId}:domain/cfn-domain/*"}}]},
               "Tags": [{"Key": "team", "Value": "%s"}]}}},
             "Outputs": {
               "Ref": {"Value": {"Ref": "Search"}},
               "Id": {"Value": {"Fn::GetAtt": ["Search", "Id"]}},
               "Arn": {"Value": {"Fn::GetAtt": ["Search", "Arn"]}},
               "DomainArn": {"Value": {"Fn::GetAtt": ["Search", "DomainArn"]}},
               "DomainEndpoint": {"Value": {"Fn::GetAtt": ["Search", "DomainEndpoint"]}}}}
            """;

    @Test
    void aStackCreatesChangesAndDeletesItsDomain() {
        String stack = "opensearch-domain";
        send("CreateStack", stack, TEMPLATE.formatted(2, "data"));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
        String arn = "arn:aws:es:us-east-1:000000000000:domain/cfn-domain";
        String described = cloudFormation("DescribeStacks", stack).post("/").then().statusCode(200).extract().asString();
        assertEquals("cfn-domain", output(described, "Ref"));
        assertEquals("000000000000/cfn-domain", output(described, "Id"));
        assertEquals(arn, output(described, "Arn"));
        assertEquals(arn, output(described, "DomainArn"));
        String endpoint = output(described, "DomainEndpoint");
        assertThat(endpoint, matchesPattern("search-cfn-domain-[0-9a-v]{26}\\.us-east-1\\.es\\.amazonaws\\.com"));
        openSearch().get("/2021-01-01/opensearch/domain/cfn-domain").then().statusCode(200)
                .body("DomainStatus.Endpoint", equalTo(endpoint))
                .body("DomainStatus.EngineVersion", equalTo("OpenSearch_2.17"))
                .body("DomainStatus.ClusterConfig.InstanceCount", equalTo(2))
                .body("DomainStatus.EBSOptions.VolumeSize", equalTo(20))
                .body("DomainStatus.AccessPolicies", containsString("domain/cfn-domain/*"));

        send("UpdateStack", stack, TEMPLATE.formatted(3, "search"));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
        openSearch().get("/2021-01-01/opensearch/domain/cfn-domain").then().statusCode(200)
                .body("DomainStatus.ClusterConfig.InstanceCount", equalTo(3));
        openSearch().queryParam("arn", arn).get("/2021-01-01/tags/").then().statusCode(200)
                .body("TagList.find { it.Key == 'team' }.Value", equalTo("search"));

        cloudFormation("DeleteStack", stack).post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack);
        openSearch().get("/2021-01-01/opensearch/domain/cfn-domain").then().statusCode(409);
    }

    private static void send(String action, String stack, String template) {
        cloudFormation(action, stack).formParam("TemplateBody", template).post("/").then().statusCode(200);
    }

    private static RequestSpecification cloudFormation(String action, String stack) {
        return given().contentType("application/x-www-form-urlencoded").formParam("Action", action).formParam("StackName", stack);
    }

    private static RequestSpecification openSearch() {
        return given().header("Authorization",
                "AWS4-HMAC-SHA256 Credential=test/20261223/us-east-1/es/aws4_request, SignedHeaders=host, Signature=abc");
    }

    private static String output(String described, String key) {
        String from = described.substring(described.indexOf("<OutputKey>" + key + "</OutputKey>"));
        return from.substring(from.indexOf("<OutputValue>") + "<OutputValue>".length(), from.indexOf("</OutputValue>"));
    }
}
