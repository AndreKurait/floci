package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.json.JsonPath;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.CfnStackWaits.output;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

/** {@code AWS::AccessAnalyzer::Analyzer}. */
@QuarkusTest
class CloudFormationAccessAnalyzerIntegrationTest {

    private static final String PREFIX = "arn:aws:access-analyzer:us-east-1:000000000000:analyzer/";
    private static final String CONFIGURATION = "analyzer.configuration.unusedAccess.";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-analyzer");

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void anAnalyzerIsMadeChangedAndRemovedWithTheStack() {
        Stack created = stack.create(template("old", "", ""));
        assertEquals(PREFIX + stack.name(), output(created, "Analyzer"));
        assertEquals(PREFIX + stack.name(), output(created, "Arn"));
        assertNull(analyzer(200).get("analyzer.configuration"));
        assertEquals("ORGANIZATION_UNUSED_ACCESS", analyzer(200).getString("analyzer.type"));
        assertEquals("old", analyzer(200).getString("analyzer.tags.stage"));

        String configuration = """
                "AnalyzerConfiguration": {"UnusedAccessConfiguration": {"UnusedAccessAge": "90", "AnalysisRule": {
                  "Exclusions": [{"AccountIds": ["111122223333"],
                    "ResourceTags": [[{"Key": "team", "Value": "one"}, {"Key": "any"}]]}]}}},""";
        stack.update(template("new", configuration, CfnStackWaits.failingResourceAfter("Analyzer")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertNull(analyzer(200).get("analyzer.configuration"));
        assertEquals("old", analyzer(200).getString("analyzer.tags.stage"));

        stack.update(template("new", configuration, ""), "UPDATE_COMPLETE");
        JsonPath held = analyzer(200);
        assertEquals(90, held.getInt(CONFIGURATION + "unusedAccessAge"));
        assertEquals(List.of("111122223333"), held.getList(CONFIGURATION + "analysisRule.exclusions[0].accountIds"));
        assertEquals(List.of(Map.of("team", "one", "any", "")),
                held.getList(CONFIGURATION + "analysisRule.exclusions[0].resourceTags"));
        assertEquals("new", held.getString("analyzer.tags.stage"));

        stack.update("""
                {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""", "UPDATE_COMPLETE");
        analyzer(404);
    }

    private JsonPath analyzer(int status) {
        return given().header("Authorization",
                        "AWS4-HMAC-SHA256 Credential=000000000000/20260101/us-east-1/access-analyzer/aws4_request")
                .get("/analyzer/" + stack.name()).then().statusCode(status).extract().jsonPath();
    }

    private String template(String stage, String configuration, String more) {
        return """
                {"Resources": {"Analyzer": {"Type": "AWS::AccessAnalyzer::Analyzer", "Properties": {
                   "AnalyzerName": "%s", "Type": "ORGANIZATION_UNUSED_ACCESS", %s
                   "Tags": [{"Key": "stage", "Value": "%s"}]}}%s},
                 "Outputs": {"Analyzer": {"Value": {"Ref": "Analyzer"}},
                   "Arn": {"Value": {"Fn::GetAtt": ["Analyzer", "Arn"]}}}}
                """.formatted(stack.name(), configuration, stage, more);
    }
}
