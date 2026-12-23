package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Which values of an ignored property change nothing, and that every other value is still reported. */
class CfnNoEffectValuesTest {

    private static final String KEY = "AWS::ApiGateway::ApiKey";
    private static final String STAGE_KEYS = """
            [{"RestApiId": {"Ref": "Api"}, "StageName": {"Ref": "Live"}}, {"RestApiId": {"Ref": "Api"}, "StageName": "test"}]
            """;

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    @Test
    void everyRowIsAnIgnoredPropertyAndNamesTheAwsPageItRestsOn() {
        for (CfnNoEffectValues.Row row : CfnNoEffectValues.ROWS) {
            assertTrue(CfnIgnoredProperties.of(row.type()).contains(row.property()), row.toString());
            assertTrue(row.docs().startsWith("https://docs.aws.amazon.com/"), row.toString());
        }
    }

    @ParameterizedTest
    @CsvSource({"AWS::EC2::EIP, Domain, '\"vpc\"', '\"standard\"'",
            "AWS::ApiGateway::DomainName, EndpointAccessMode, '\"BASIC\"', '\"STRICT\"'",
            "AWS::ApiGateway::RestApi, FailOnWarnings, false, true",
            "AWS::ECS::Service, EnableECSManagedTags, false, true"})
    void onlyTheValueFlociUsesAnywayChangesNothing(String type, String property, String same, String other) {
        CloudFormationTemplateEngine engine = engine("{}");

        assertTrue(CfnNoEffectValues.contains(type, property, "Resource", json(same), engine));
        assertTrue(CfnNoEffectValues.contains(type, property, "Resource",
                json("{\"Fn::Sub\": \"%s\"}".formatted(same.replace("\"", ""))), engine), "an intrinsic that gives it");
        assertFalse(CfnNoEffectValues.contains(type, property, "Resource", json(other), engine));
        assertFalse(CfnNoEffectValues.contains(type, "Tags", "Resource", json(same), engine));
        assertFalse(CfnNoEffectValues.contains("AWS::S3::Bucket", property, "Resource", json(same), engine));
    }

    @Test
    void stageKeysChangeNothingOnceUsagePlansOfTheKeyReachEveryStage() {
        String live = """
                {"ApiId": {"Ref": "Api"}, "Stage": "live"}
                """;
        String test = """
                {"ApiId": {"Ref": "Api"}, "Stage": {"Ref": "Test"}}
                """;

        assertTrue(noEffect(STAGE_KEYS, plan("Plan", live + "," + test), link("Link", "Key", "Plan", "")));
        assertTrue(noEffect(STAGE_KEYS, plan("Plan", live), plan("Other", test), link("Link", "Key", "Plan", ""),
                link("OtherLink", "Key", "Other", "")), "two plans, one for each stage");
        assertTrue(noEffect("[]"));

        assertFalse(noEffect(STAGE_KEYS), "no usage plan");
        assertFalse(noEffect(STAGE_KEYS, plan("Plan", live), link("Link", "Key", "Plan", "")), "only one stage");
        assertFalse(noEffect(STAGE_KEYS, plan("Plan", live + "," + test)), "a plan the key is not in");
        assertFalse(noEffect(STAGE_KEYS, plan("Plan", live + "," + test), link("Link", "OtherKey", "Plan", "")));
        assertFalse(noEffect(STAGE_KEYS, plan("Plan", live + "," + test), link("Link", "Key", "Plan",
                "\"Condition\": \"Never\",")), "the condition leaves the link out");
        assertFalse(noEffect(STAGE_KEYS, plan("Plan", (live + "," + test).replace("\"Api\"", "\"OtherApi\"")),
                link("Link", "Key", "Plan", "")), "the same stages of another API");
    }

    @Test
    void aUsagePlanKeyMayNameTheKeyAndThePlanByAttribute() {
        String link = """
                "Link": {"Type": "AWS::ApiGateway::UsagePlanKey", "Properties": {
                  "KeyId": {"Fn::GetAtt": ["Key", "APIKeyId"]}, "KeyType": "API_KEY",
                  "UsagePlanId": {"Fn::GetAtt": "Plan.Id"}}}
                """;

        assertTrue(noEffect("[{\"RestApiId\": \"api1\", \"StageName\": \"live\"}]",
                plan("Plan", "{\"ApiId\": \"api1\", \"Stage\": \"live\"}"), link));
    }

    private boolean noEffect(String stageKeys, String... resources) {
        String stages = """
                "Live": {"Type": "AWS::ApiGateway::Stage", "Properties": {"RestApiId": {"Ref": "Api"}, "StageName": "live"}},
                "Test": {"Type": "AWS::ApiGateway::Stage", "Properties": {"RestApiId": {"Ref": "Api"}, "StageName": "test"}}
                """;
        String template = "{" + stages + (resources.length == 0 ? "" : "," + String.join(",", resources)) + "}";
        return CfnNoEffectValues.contains(KEY, "StageKeys", "Key", json(stageKeys), engine(template));
    }

    private static String plan(String id, String stages) {
        return """
                "%s": {"Type": "AWS::ApiGateway::UsagePlan", "Properties": {"ApiStages": [%s]}}
                """.formatted(id, stages);
    }

    private static String link(String id, String key, String plan, String condition) {
        return """
                "%s": {"Type": "AWS::ApiGateway::UsagePlanKey", %s "Properties": {
                  "KeyId": {"Ref": "%s"}, "KeyType": "API_KEY", "UsagePlanId": {"Ref": "%s"}}}
                """.formatted(id, condition, key, plan);
    }

    private CloudFormationTemplateEngine engine(String resources) {
        return CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "my-stack", mapper, value -> value)
                .withTemplateResources(json(resources));
    }

    private JsonNode json(String text) {
        return mapper.readTree(text);
    }
}
