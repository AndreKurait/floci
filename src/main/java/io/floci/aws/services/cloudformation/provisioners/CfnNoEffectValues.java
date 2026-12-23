package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import tools.jackson.databind.JsonNode;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Values of the properties in {@link CfnIgnoredProperties} that change nothing, because Floci does the same for a
 * resource that leaves the property out. A resource that gives one of them is not reported; any other value of the
 * same property is.
 */
final class CfnNoEffectValues {

    private static final String CFN = "https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/";

    @FunctionalInterface
    interface Check {
        boolean holds(String logicalId, JsonNode declared, CloudFormationTemplateEngine engine);
    }

    /** {@code value} is what changes nothing, {@code docs} the AWS page that says what it means. */
    record Row(String type, String property, String value, Check check, String docs) {
        Row(String type, String property, String value, String docs) {
            this(type, property, value, (logicalId, declared, engine) -> value.equals(engine.resolve(declared)), docs);
        }
    }

    static final List<Row> ROWS = List.of(
            new Row("AWS::EC2::EIP", "Domain", "vpc", CFN + "aws-resource-ec2-eip.html"),
            new Row("AWS::ApiGateway::DomainName", "EndpointAccessMode", "BASIC",
                    "https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-security-policies.html"),
            new Row("AWS::ApiGateway::RestApi", "FailOnWarnings", "false", CFN + "aws-resource-apigateway-restapi.html"),
            new Row("AWS::ECS::Service", "EnableECSManagedTags", "false", CFN + "aws-resource-ecs-service.html"),
            new Row("AWS::ApiGateway::ApiKey", "StageKeys", "stages a usage plan gives the key",
                    CfnNoEffectValues::usagePlansReachEveryStage, CFN + "aws-resource-apigateway-apikey.html"));

    private CfnNoEffectValues() {
    }

    static boolean contains(String type, String property, String logicalId, JsonNode declared,
                            CloudFormationTemplateEngine engine) {
        return ROWS.stream().anyMatch(row -> row.type().equals(type) && row.property().equals(property)
                && row.check().holds(logicalId, declared, engine));
    }

    private record Stage(String api, String name) { }

    /** The key joins its usage plans after it is created, so they are read from the template. */
    private static boolean usagePlansReachEveryStage(String key, JsonNode stageKeys, CloudFormationTemplateEngine engine) {
        Map<String, JsonNode> plans = engine.declared("AWS::ApiGateway::UsagePlan");
        Set<Stage> reached = new HashSet<>();
        for (JsonNode link : engine.declared("AWS::ApiGateway::UsagePlanKey").values()) {
            if (names(link.path("KeyId"), key, "APIKeyId", engine)) {
                plans.forEach((plan, properties) -> {
                    if (names(link.path("UsagePlanId"), plan, "Id", engine)) {
                        reached.addAll(stages(properties.path("ApiStages"), "ApiId", "Stage", engine));
                    }
                });
            }
        }
        return stageKeys.isArray() && reached.containsAll(stages(stageKeys, "RestApiId", "StageName", engine));
    }

    private static boolean names(JsonNode reference, String logicalId, String idAttribute,
                                 CloudFormationTemplateEngine engine) {
        return logicalId.equals(reference.path("Ref").asString(null))
                || engine.referencesGetAttAttribute(reference.path("Fn::GetAtt"), logicalId, Set.of(idAttribute));
    }

    private static Set<Stage> stages(JsonNode list, String apiMember, String nameMember,
                                     CloudFormationTemplateEngine engine) {
        Map<String, JsonNode> declared = engine.declared("AWS::ApiGateway::Stage");
        Set<Stage> stages = new HashSet<>();
        for (JsonNode entry : list) {
            JsonNode name = entry.path(nameMember);
            // Ref returns a stage's name, which the engine knows only once the stage exists.
            JsonNode stage = declared.get(name.path("Ref").asString(""));
            stages.add(new Stage(engine.resolve(entry.path(apiMember)),
                    engine.resolve(stage == null ? name : stage.path("StageName"))));
        }
        return stages;
    }
}
