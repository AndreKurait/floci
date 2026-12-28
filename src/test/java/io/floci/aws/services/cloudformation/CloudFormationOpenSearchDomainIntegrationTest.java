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
import static org.hamcrest.Matchers.not;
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

    /** The policy, too, that the update gave the domain, which had none. */
    @Test
    void aFailedUpdateLeavesTheDomainAsItWas() {
        String stack = "opensearch-domain-undone";
        String template = """
                {"Resources": {"Search": {"Type": "AWS::OpenSearchService::Domain", "Properties": {
                   "DomainName": "cfn-undone", "EngineVersion": "OpenSearch_2.17"%s}}%s}}
                """;
        send("CreateStack", stack, template.formatted("", ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
        String before = domainStatus("cfn-undone");
        assertThat(before, not(containsString("AccessPolicies")));

        send("UpdateStack", stack, template.formatted("""
                , "ClusterConfig": {"InstanceType": "r7g.large.search", "InstanceCount": 2},
                  "AccessPolicies": {"Version": "2012-10-17", "Statement": [{"Effect": "Allow",
                    "Principal": {"AWS": "*"}, "Action": "es:ESHttpGet", "Resource": "*"}]},
                  "AdvancedOptions": {"rest.action.multi.allow_explicit_index": "false"},
                  "EncryptionAtRestOptions": {"Enabled": true}, "NodeToNodeEncryptionOptions": {"Enabled": true},
                  "DomainEndpointOptions": {"EnforceHTTPS": true}""", CfnStackWaits.failingResourceAfter("Search")));

        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
        assertEquals(before, domainStatus("cfn-undone"));
        cloudFormation("DeleteStack", stack).post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    @Test
    void aStackGivesChangesAndPutsBackTheDomainsSettings() {
        String stack = "opensearch-domain-settings";
        String template = """
                {"Resources": {"Logs": {"Type": "AWS::Logs::LogGroup", "Properties": {"LogGroupName": "/cfn/settings"}},
                  "Search": {"Type": "AWS::OpenSearchService::Domain", "Properties": {"DomainName": "cfn-settings",
                   "LogPublishingOptions": {"ES_APPLICATION_LOGS": {"Enabled": "true",
                     "CloudWatchLogsLogGroupArn": {"Fn::GetAtt": ["Logs", "Arn"]}}},
                   "SnapshotOptions": {"AutomatedSnapshotStartHour": "%s"}, "EngineMode": "%s"%s}}%s}}
                """;
        send("CreateStack", stack, template.formatted("4", "GENERAL", """
                , "UseCase": "SEARCH", "AutomatedSnapshotPauseOptions": {"Enabled": "true",
                    "StartTime": "2099-01-01T00:00:00Z", "EndTime": "2099-01-02T00:00:00Z"}""", ""));
        assertEquals("CREATE_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
        openSearch().get("/2021-01-01/opensearch/domain/cfn-settings").then().statusCode(200)
                .body("DomainStatus.LogPublishingOptions.ES_APPLICATION_LOGS.Enabled", equalTo(true))
                .body("DomainStatus.LogPublishingOptions.ES_APPLICATION_LOGS.CloudWatchLogsLogGroupArn",
                        equalTo("arn:aws:logs:us-east-1:000000000000:log-group:/cfn/settings:*"))
                .body("DomainStatus.SnapshotOptions.AutomatedSnapshotStartHour", equalTo(4))
                .body("DomainStatus.AutomatedSnapshotPauseOptions.State", equalTo("Scheduled"))
                .body("DomainStatus.UseCase", equalTo("SEARCH"));

        // A setting that the template drops stays.
        send("UpdateStack", stack, template.formatted("6", "GENERAL", "", ""));
        assertEquals("UPDATE_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
        openSearch().get("/2021-01-01/opensearch/domain/cfn-settings").then().statusCode(200)
                .body("DomainStatus.SnapshotOptions.AutomatedSnapshotStartHour", equalTo(6))
                .body("DomainStatus.UseCase", equalTo("SEARCH"));
        String before = domainStatus("cfn-settings");

        send("UpdateStack", stack, template.formatted("8", "GENERAL", """
                , "DeploymentStrategyOptions": {"DeploymentStrategy": "CapacityOptimized"},
                  "AIMLOptions": {"S3VectorsEngine": {"Enabled": true}}""",
                CfnStackWaits.failingResourceAfter("Search")));
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
        assertEquals(before, domainStatus("cfn-settings"));

        send("UpdateStack", stack, template.formatted("6", "OPTIMIZED", "", ""));
        assertEquals("UPDATE_ROLLBACK_COMPLETE", CfnStackWaits.awaitTerminal(stack).status());
        assertEquals(before, domainStatus("cfn-settings"));

        cloudFormation("DeleteStack", stack).post("/").then().statusCode(200);
        CfnStackWaits.awaitStackDeleted(stack);
    }

    private static String domainStatus(String name) {
        return openSearch().get("/2021-01-01/opensearch/domain/" + name).then().statusCode(200).extract().asString();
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
