package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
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

/** What the {@code Auth.UsagePlan} of {@code AWS::Serverless::Api} resources expands into. */
class SamRestApiUsagePlansTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final SamTransformProcessor processor = new SamTransformProcessor(mapper);

    @Test
    void anApiHasAPlanAndAKeyOfItsOwn() throws Exception {
        JsonNode resources = expand("", api("One", "\"Condition\":\"A\",\"DeletionPolicy\":\"Retain\"", """
                "CreateUsagePlan":{"Ref":"Create"},"Description":"mine","UsagePlanName":"","Quota":{"Limit":5},
                "Throttle":{"RateLimit":1},"Tags":[{"Key":"k","Value":"v"}]""")).path("Resources");
        assertEquals(mapper.readTree("""
                {"Type":"AWS::ApiGateway::UsagePlan","DependsOn":["One"],"Condition":"A","DeletionPolicy":"Retain",
                 "Properties":{"ApiStages":[{"ApiId":{"Ref":"One"},"Stage":{"Ref":"OneStage"}}],"Description":"mine",
                   "Quota":{"Limit":5},"Throttle":{"RateLimit":1},"Tags":[{"Key":"k","Value":"v"}]}}"""),
                resources.path("OneUsagePlan"));
        assertEquals(mapper.readTree("""
                {"Type":"AWS::ApiGateway::ApiKey","DependsOn":["OneUsagePlan"],"Condition":"A",
                 "DeletionPolicy":"Retain","Properties":{"Enabled":true,
                   "StageKeys":[{"RestApiId":{"Ref":"One"},"StageName":{"Ref":"OneStage"}}]}}
                """), resources.path("OneApiKey"));
        assertEquals(mapper.readTree("""
                {"Type":"AWS::ApiGateway::UsagePlanKey","DependsOn":["OneApiKey"],"Condition":"A",
                 "DeletionPolicy":"Retain","Properties":{"KeyType":"API_KEY","KeyId":{"Ref":"OneApiKey"},
                   "UsagePlanId":{"Ref":"OneUsagePlan"}}}"""), resources.path("OneUsagePlanKey"));
    }

    @Test
    void apisShareAPlanUnlessTheyLeaveIt() throws Exception {
        JsonNode resources = expand("\"Api\":{\"Auth\":{\"UsagePlan\":{\"CreateUsagePlan\":\"SHARED\"}}}",
                api("One", "\"UpdateReplacePolicy\":\"Delete\"", "\"Description\":\"both\"") + ","
                        + api("Two", "\"UpdateReplacePolicy\":\"Retain\"", "\"Quota\":{\"Limit\":5}") + ","
                        + api("Own", "\"DeletionPolicy\":\"Retain\"", "\"CreateUsagePlan\":\"NONE\"") + """
                        ,"Topic":{"Type":"AWS::SNS::Topic","Metadata":{"Used":[
                          {"Ref":"One.UsagePlan"},{"Ref":"Two.ApiKey"},{"Ref":"One.UsagePlanKey"}]}}""")
                .path("Resources");
        JsonNode plan = resources.path("ServerlessUsagePlan");
        assertEquals(mapper.readTree("""
                {"ApiStages":[{"ApiId":{"Ref":"One"},"Stage":{"Ref":"OneStage"}},
                              {"ApiId":{"Ref":"Two"},"Stage":{"Ref":"TwoStage"}}],
                 "Description":"both","Quota":{"Limit":5}}"""), plan.path("Properties"));
        assertEquals("[\"One\",\"Two\"]", plan.path("DependsOn").toString());
        assertEquals("Retain", plan.path("UpdateReplacePolicy").asString());
        assertFalse(plan.has("DeletionPolicy"));
        assertFalse(plan.has("Condition"));
        assertEquals(2, resources.at("/ServerlessApiKey/Properties/StageKeys").size());
        assertTrue(resources.has("ServerlessUsagePlanKey"));
        assertEquals("[{\"Ref\":\"ServerlessUsagePlan\"},{\"Ref\":\"ServerlessApiKey\"},"
                + "{\"Ref\":\"ServerlessUsagePlanKey\"}]", resources.at("/Topic/Metadata/Used").toString());
        assertFalse(resources.has("OwnUsagePlan"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "\"Condition\":\"A\" | \"Condition\":\"A\" | A | false | false",
        "\"Condition\":\"A\" | \"Condition\":\"B\" | SharedUsagePlanCondition | true | true",
        "\"Condition\":\"A\" | \"Metadata\":{} | `` | true | false",
    })
    void aSharedPlanExistsWhereOneOfItsApisDoes(String first, String second, String condition, boolean firstChosen,
                                                boolean secondChosen) throws Exception {
        String shared = "\"CreateUsagePlan\":\"SHARED\"";
        JsonNode template = expand("", api("One", first, shared) + "," + api("Two", second, shared));
        for (String id : new String[] {"ServerlessUsagePlan", "ServerlessApiKey", "ServerlessUsagePlanKey"}) {
            assertEquals(condition, template.path("Resources").path(id).path("Condition").asString(""));
        }
        assertEquals("SharedUsagePlanCondition".equals(condition)
                ? "{\"Fn::Or\":[{\"Condition\":\"A\"},{\"Condition\":\"B\"}]}" : "",
                template.path("Conditions").has("SharedUsagePlanCondition")
                        ? template.at("/Conditions/SharedUsagePlanCondition").toString() : "");
        JsonNode stages = template.at("/Resources/ServerlessUsagePlan/Properties/ApiStages");
        assertEquals(firstChosen, stages.path(0).has("Fn::If"));
        assertEquals(secondChosen, stages.path(1).has("Fn::If"));
    }

    @Test
    void theApiThatEventsShareTakesThePlanOfTheGlobals() throws Exception {
        JsonNode resources = expand("\"Api\":{\"Auth\":{\"UsagePlan\":{\"CreateUsagePlan\":\"PER_API\"}}}", """
                "Fn":{"Type":"AWS::Serverless::Function","Properties":{"Events":{
                  "A":{"Type":"Api","Properties":{"Path":"/a","Method":"get"}}}}}""").path("Resources");
        assertEquals("[{\"ApiId\":{\"Ref\":\"ServerlessRestApi\"},\"Stage\":{\"Ref\":\"ServerlessRestApiProdStage\"}}]",
                resources.at("/ServerlessRestApiUsagePlan/Properties/ApiStages").toString());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "{} | 'CreateUsagePlan' is a required field for UsagePlan.",
        "{\"CreateUsagePlan\":\"per_api\"} | 'CreateUsagePlan' accepts one of ['SHARED', 'PER_API', 'NONE'].",
        "{\"CreateUsagePlan\":{\"Fn::If\":[\"A\",\"NONE\",\"PER_API\"]}} | 'CreateUsagePlan' accepts one of",
        "{\"CreateUsagePlan\":\"NONE\",\"Name\":\"n\"} | Invalid property for 'UsagePlan'",
        "\"PER_API\" | 'UsagePlan' must be a dictionary",
    })
    void whatSamRefusesIsRefused(String plan, String message) {
        AwsException refused = assertThrows(AwsException.class,
                () -> expand("\"Api\":{\"Auth\":{\"UsagePlan\":" + plan + "}}",
                        "\"One\":{\"Type\":\"AWS::Serverless::Api\",\"Properties\":{\"StageName\":\"live\"}}"));
        assertEquals("ValidationError", refused.getErrorCode());
        assertTrue(refused.getMessage().contains(message), refused.getMessage());
    }

    private static String api(String id, String attributes, String plan) {
        return "\"%s\":{\"Type\":\"AWS::Serverless::Api\",%s,\"Properties\":{\"Auth\":{\"UsagePlan\":{%s}}}}"
                .formatted(id, attributes, plan);
    }

    private JsonNode expand(String globals, String resources) throws Exception {
        return processor.expandSamTemplate(mapper.readTree("""
                {"Transform":"AWS::Serverless-2016-10-31","Parameters":{"Create":{"Type":"String"}},"Globals":{%s},
                 "Conditions":{"A":{"Fn::Equals":["a","a"]},"B":{"Fn::Equals":["a","b"]}},"Resources":{%s}}
                """.formatted(globals, resources)), Map.of("Create", "PER_API"));
    }
}
