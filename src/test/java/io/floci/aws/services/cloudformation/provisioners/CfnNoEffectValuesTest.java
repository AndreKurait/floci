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
            "AWS::ApiGateway::DomainName, EndpointAccessMode, '\"BASIC\"', '\"STRICT\"'"})
    void onlyTheValueFlociUsesAnywayChangesNothing(String type, String property, String same, String other) {
        CloudFormationTemplateEngine engine = engine("{}");

        assertTrue(CfnNoEffectValues.contains(type, property, "Resource", json(same), engine));
        assertTrue(CfnNoEffectValues.contains(type, property, "Resource",
                json("{\"Fn::Sub\": \"%s\"}".formatted(same.replace("\"", ""))), engine), "an intrinsic that gives it");
        assertFalse(CfnNoEffectValues.contains(type, property, "Resource", json(other), engine));
        assertFalse(CfnNoEffectValues.contains(type, "Tags", "Resource", json(same), engine));
        assertFalse(CfnNoEffectValues.contains("AWS::S3::Bucket", property, "Resource", json(same), engine));
    }

    private CloudFormationTemplateEngine engine(String resources) {
        return CloudFormationTemplateEngine.standalone("000000000000", "us-east-1", "my-stack", mapper, value -> value)
                .withTemplateResources(json(resources));
    }

    private JsonNode json(String text) {
        return mapper.readTree(text);
    }
}
