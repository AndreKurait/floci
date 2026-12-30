package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * Which properties an update leaves as the stack last wrote them: those whose text is the same and which resolve to
 * the value the stack last wrote.
 */
class CfnResolvedChangesTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String KEY = "AWS::KMS::Key";

    private static CloudFormationTemplateEngine engine(Map<String, String> parameters, Map<String, String> physicalIds,
                                                       Map<String, Map<String, String>> attributes,
                                                       Map<String, Boolean> conditions,
                                                       Map<String, JsonNode> mappings) {
        return new CloudFormationTemplateEngine("000000000000", "us-east-1", "test-stack", "stack/id",
                parameters, physicalIds, attributes, conditions, mappings, MAPPER,
                (Function<String, String>) name -> null);
    }

    /** The state in which {@code Role} is the role of that name. */
    private static CloudFormationTemplateEngine withRole(String roleName) {
        return engine(Map.of(), Map.of("Role", roleName),
                Map.of("Role", Map.of("Arn", "arn:test:iam::000000000000:role/" + roleName)), Map.of(), Map.of());
    }

    private static CloudFormationTemplateEngine withMapping(String value) {
        return engine(Map.of(), Map.of(), Map.of(), Map.of(),
                Map.of("Table", MAPPER.readTree("{\"k\": {\"v\": \"" + value + "\"}}")));
    }

    private static CloudFormationTemplateEngine withCondition(boolean holds) {
        return engine(Map.of(), Map.of(), Map.of(), Map.of("Prod", holds), Map.of());
    }

    private static CloudFormationTemplateEngine withParameter(String value) {
        return engine(Map.of("Text", value), Map.of(), Map.of(), Map.of(), Map.of());
    }

    /** Whether an update from {@code previous} to {@code current} leaves a description of the same text. */
    private static boolean leaves(String description, CloudFormationTemplateEngine previous,
                                  CloudFormationTemplateEngine current) {
        JsonNode same = MAPPER.readTree("{\"Description\": " + description + ", \"Enabled\": true}");
        PropertyChanges changes = CfnResolvedChanges.withLeft(PropertyChanges.between(KEY, true, same, same),
                "Key", KEY, previous, current);
        assertTrue(changes.leaves("Enabled"), "plain text is left whatever stands beside it");
        assertEquals(Set.of("Description", "Enabled"), changes.unchanged(), "the kind stays what the template says");
        return changes.leaves("Description");
    }

    @Test
    void aValueThatMovedUnderTheSameTextIsNotLeft() {
        assertAll(
                () -> assertFalse(leaves("{\"Fn::GetAtt\": [\"Role\", \"Arn\"]}", withRole("old"), withRole("new"))),
                () -> assertFalse(leaves("{\"Ref\": \"Role\"}", withRole("old"), withRole("new"))),
                () -> assertFalse(leaves("{\"Ref\": \"Text\"}", withParameter("old"), withParameter("new"))),
                () -> assertFalse(leaves("{\"Fn::Sub\": \"p-${Text}-${AWS::Region}\"}", withParameter("old"),
                        withParameter("new"))),
                () -> assertFalse(leaves("{\"Fn::FindInMap\": [\"Table\", \"k\", \"v\"]}", withMapping("old"),
                        withMapping("new"))),
                () -> assertFalse(leaves("{\"Fn::If\": [\"Prod\", \"one\", \"two\"]}", withCondition(false),
                        withCondition(true))));
    }

    @Test
    void aValueThatResolvesAlikeOnBothSidesIsLeft() {
        assertAll(
                () -> assertTrue(leaves("{\"Fn::GetAtt\": [\"Role\", \"Arn\"]}", withRole("same"), withRole("same"))),
                () -> assertTrue(leaves("{\"Fn::Sub\": \"p-${Text}-${AWS::Region}\"}", withParameter("same"),
                        withParameter("same"))),
                () -> assertTrue(leaves("{\"Fn::FindInMap\": [\"Table\", \"k\", \"v\"]}", withMapping("same"),
                        withMapping("same"))),
                () -> assertTrue(leaves("{\"Fn::If\": [\"Prod\", \"one\", \"two\"]}", withCondition(true),
                        withCondition(true))));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"Fn::ImportValue\": \"shared\"}",
        "{\"Fn::Join\": [\"-\", [{\"Fn::ImportValue\": \"shared\"}, \"x\"]]}",
        "{\"Fn::GetStackOutput\": {\"StackName\": \"s\", \"OutputName\": \"o\"}}",
        "{\"Fn::Transform\": {\"Name\": \"Macro\"}}",
        "\"{{resolve:ssm:/path/to/parameter}}\"",
        "{\"Fn::Sub\": \"{{resolve:ssm:/path/to/parameter}}-x\"}",
        "{\"Fn::Join\": [\"\", [\"{{resolve\", \":ssm:/path/to/parameter}}\"]]}",
        "{\"Fn::GetAtt\": \"NoDot\"}"})
    void aValueNotKnownFromBothSidesIsNotLeft(String description) {
        assertFalse(leaves(description, withRole("same"), withRole("same")));
    }

    @Test
    void aDynamicReferenceInAParameterOrAMappingIsNotLeft() {
        String reference = "{{resolve:ssm:/path/to/parameter}}";

        assertAll(
                () -> assertFalse(leaves("{\"Ref\": \"Text\"}", withParameter(reference), withParameter(reference))),
                () -> assertFalse(leaves("{\"Fn::FindInMap\": [\"Table\", \"k\", \"v\"]}", withMapping(reference),
                        withMapping(reference))));
    }

    @Test
    void withoutThePreviousDeploymentOnlyPlainTextIsLeft() {
        assertFalse(leaves("{\"Ref\": \"Role\"}", null, withRole("new")));
        assertTrue(leaves("\"d\"", null, withRole("new")));
    }

    @Test
    void aPropertyOfPlainTextIsNotResolved() {
        CloudFormationTemplateEngine previous = mock(CloudFormationTemplateEngine.class);
        CloudFormationTemplateEngine current = mock(CloudFormationTemplateEngine.class);

        assertTrue(leaves("\"d\"", previous, current));

        verifyNoInteractions(previous, current);
    }
}
