package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import tools.jackson.databind.JsonNode;

import java.util.List;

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
                    "https://docs.aws.amazon.com/apigateway/latest/developerguide/apigateway-security-policies.html"));

    private CfnNoEffectValues() {
    }

    static boolean contains(String type, String property, String logicalId, JsonNode declared,
                            CloudFormationTemplateEngine engine) {
        return ROWS.stream().anyMatch(row -> row.type().equals(type) && row.property().equals(property)
                && row.check().holds(logicalId, declared, engine));
    }
}
