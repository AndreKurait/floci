package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** A resource is looked up by the identifier its template gives, once all of it is known. */
class CfnKnownPropertiesTest {

    private static final String GROUP = "AWS::CodeDeploy::DeploymentGroup";

    @Test
    void anIdentifierOfSeveralPropertiesIsInTheOrderOfTheSchema() {
        List<List<String>> asked = new ArrayList<>();
        CfnKnownProperties properties = properties(GROUP,
                "{\"DeploymentGroupName\": \"group\", \"ApplicationName\": \"app\", \"Other\": \"x\"}");

        assertEquals(Optional.of("app|group"), properties.identifying(asked::add));
        assertEquals(List.of(List.of("app", "group")), asked);
        assertEquals(Optional.empty(), properties.identifying(id -> false));
        assertEquals(Optional.empty(), properties.identifying(id -> {
            throw new AwsException("DeploymentGroupDoesNotExistException", "No such group", 404);
        }));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '~', textBlock = """
        AWS::CodeDeploy::DeploymentGroup | {"DeploymentGroupName": "group"}
        AWS::CodeDeploy::DeploymentGroup | {"DeploymentGroupName": "group", "ApplicationName": {"Ref": "Other"}}
        AWS::CodeDeploy::DeploymentGroup | {"DeploymentGroupName": "group", "ApplicationName": "refused"}
        AWS::CodeDeploy::DeploymentGroup | {"DeploymentGroupName": "group", "ApplicationName": ""}
        AWS::CodeDeploy::DeploymentGroup | {"DeploymentGroupName": "group", "ApplicationName": ["app"]}
        AWS::SNS::Topic | {"TopicName": "topic"}
        """)
    void nothingIsLookedUpByAPartOfAnIdentifier(String type, String properties) {
        assertEquals(Optional.empty(), properties(type, properties).identifying(id -> true));
    }

    @Test
    void aPropertyThatIsNotKnownYetIsThereAllTheSame() {
        CfnKnownProperties properties = properties(GROUP, "{\"A\": {\"Ref\": \"Other\"}, \"B\": \"b\", \"C\": 5}");

        assertTrue(properties.has("A"));
        assertNull(properties.text("A"));
        assertEquals("b", properties.text("B"));
        assertEquals("5", properties.text("C"));
        assertFalse(properties.has("D"));
        assertNull(properties.text("D"));
    }

    /** {@code {"Ref": …}} is not known, and the value {@code refused} cannot be resolved. */
    private static CfnKnownProperties properties(String type, String json) {
        JsonNode properties = JacksonConfig.jsonMapper().readTree(json);
        return new CfnKnownProperties(type, properties, value -> {
            if (value.isString() && "refused".equals(value.asString())) {
                throw new AwsException("ValidationError", "refused", 400);
            }
            return value.has("Ref") ? null : value;
        });
    }
}
