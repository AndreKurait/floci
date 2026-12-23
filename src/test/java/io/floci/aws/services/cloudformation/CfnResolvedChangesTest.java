package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges.Kind;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.Map;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A property whose template text is the same on both sides still moved when the value it names
 * moved: a role, policy or key that arrives through a {@code Ref} or {@code Fn::GetAtt} of a
 * resource the update changed, an export, another stack's output or a dynamic reference. The engine
 * states it once, so a provisioner that skips a write on UNCHANGED never skips one that is owed.
 */
class CfnResolvedChangesTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String TYPE = "AWS::IAM::Policy";

    private static JsonNode json(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    private static CloudFormationTemplateEngine engine(Map<String, String> parameters, Map<String, String> physicalIds,
                                                       Map<String, Map<String, String>> attributes) {
        return new CloudFormationTemplateEngine("000000000000", "us-east-1", "stack", "stack-id", parameters,
                physicalIds, attributes, Map.of(), Map.of(), MAPPER, (Function<String, String>) name -> "export-value");
    }

    private static CloudFormationTemplateEngine engine(Map<String, String> physicalIds,
                                                       Map<String, Map<String, String>> attributes) {
        return engine(Map.of(), physicalIds, attributes);
    }

    /** A property written the same on both sides of the update, and a literal beside it. */
    private static PropertyChanges unchanged(String property) {
        JsonNode props = json("{\"Name\": \"literal\", \"Value\": " + property + "}");
        return PropertyChanges.between(TYPE, true, props, props);
    }

    private static Kind moved(String property, CloudFormationTemplateEngine previous,
                              CloudFormationTemplateEngine current) {
        PropertyChanges answered = CfnResolvedChanges.withResolvedMoves(unchanged(property), "Policy", TYPE,
                previous, current);
        assertEquals(Kind.UNCHANGED, answered.kindOf("Name"), "a literal never moves");
        return answered.kindOf("Value");
    }

    @Test
    void aRefToAResourceWhoseIdMovedReadsChanged() {
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "old-role"), Map.of());
        CloudFormationTemplateEngine current = engine(Map.of("Role", "new-role"), Map.of());

        assertEquals(Kind.CHANGED, moved("{\"Ref\": \"Role\"}", previous, current));
    }

    @Test
    void aRefToAResourceWhoseIdStayedReadsUnchanged() {
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "same-role"), Map.of());
        CloudFormationTemplateEngine current = engine(Map.of("Role", "same-role"), Map.of());

        assertEquals(Kind.UNCHANGED, moved("{\"Ref\": \"Role\"}", previous, current));
    }

    @Test
    void aGetAttOfAnAttributeThatMovedReadsChanged() {
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "r"), Map.of("Role", Map.of("Arn", "arn:old")));
        CloudFormationTemplateEngine current = engine(Map.of("Role", "r"), Map.of("Role", Map.of("Arn", "arn:new")));

        assertEquals(Kind.CHANGED, moved("{\"Fn::GetAtt\": [\"Role\", \"Arn\"]}", previous, current));
        assertEquals(Kind.CHANGED, moved("{\"Fn::GetAtt\": \"Role.Arn\"}", previous, current));
    }

    @Test
    void aGetAttOfAnAttributeThatStayedReadsUnchanged() {
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "r"), Map.of("Role", Map.of("Arn", "arn:same")));
        CloudFormationTemplateEngine current = engine(Map.of("Role", "r"), Map.of("Role", Map.of("Arn", "arn:same")));

        assertEquals(Kind.UNCHANGED, moved("{\"Fn::GetAtt\": [\"Role\", \"Arn\"]}", previous, current));
    }

    @Test
    void aMovedValueDeepInsideAStructuredPropertyReadsChanged() {
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "r"), Map.of("Role", Map.of("Arn", "arn:old")));
        CloudFormationTemplateEngine current = engine(Map.of("Role", "r"), Map.of("Role", Map.of("Arn", "arn:new")));
        String document = "{\"Statement\": [{\"Effect\": \"Allow\", \"Principal\": {\"AWS\": "
                + "{\"Fn::Sub\": \"${Role.Arn}\"}}, \"Action\": \"sts:AssumeRole\"}]}";

        assertEquals(Kind.CHANGED, moved(document, previous, current));
    }

    @Test
    void aParameterReadsUnchangedWhenBothSidesResolveItAlike() {
        CloudFormationTemplateEngine previous = engine(Map.of("Key", "alias/a"), Map.of(), Map.of());
        CloudFormationTemplateEngine current = engine(Map.of("Key", "alias/a"), Map.of(), Map.of());

        assertEquals(Kind.UNCHANGED, moved("{\"Ref\": \"Key\"}", previous, current));
    }

    @Test
    void aLiteralIsNeverReadAsMoved() {
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "old-role"), Map.of());
        CloudFormationTemplateEngine current = engine(Map.of("Role", "new-role"), Map.of());

        assertEquals(Kind.UNCHANGED, moved("\"Role\"", previous, current));
        assertEquals(Kind.UNCHANGED, moved("{\"Effect\": \"Allow\"}", previous, current));
    }

    @Test
    void anImportedValueReadsChangedWhateverBothSidesResolveTo() {
        CloudFormationTemplateEngine previous = engine(Map.of(), Map.of());
        CloudFormationTemplateEngine current = engine(Map.of(), Map.of());

        assertEquals(Kind.CHANGED, moved("{\"Fn::ImportValue\": \"shared-role\"}", previous, current));
        assertEquals(Kind.CHANGED, moved("{\"Fn::Sub\": [\"${Arn}/*\", {\"Arn\": {\"Fn::ImportValue\": \"x\"}}]}",
                previous, current));
    }

    @Test
    void anotherStacksOutputReadsChanged() {
        CloudFormationTemplateEngine previous = engine(Map.of(), Map.of());
        CloudFormationTemplateEngine current = engine(Map.of(), Map.of());

        assertEquals(Kind.CHANGED, moved(
                "{\"Fn::GetStackOutput\": {\"StackName\": \"other\", \"OutputName\": \"Arn\"}}", previous, current));
    }

    @Test
    void aDynamicReferenceReadsChangedWhetherWrittenOrCarriedByAParameter() {
        CloudFormationTemplateEngine previous = engine(Map.of("Secret", "{{resolve:ssm:/a/b}}"), Map.of(), Map.of());
        CloudFormationTemplateEngine current = engine(Map.of("Secret", "{{resolve:ssm:/a/b}}"), Map.of(), Map.of());

        assertEquals(Kind.CHANGED, moved("\"{{resolve:ssm:/a/b}}\"", previous, current));
        assertEquals(Kind.CHANGED, moved("{\"Ref\": \"Secret\"}", previous, current));
    }

    @Test
    void withoutAKnownPreviousDeploymentOnlyTheValuesNoStoreCanTellApartAreChanged() {
        CloudFormationTemplateEngine current = engine(Map.of("Role", "new-role"), Map.of());

        assertEquals(Kind.UNCHANGED, moved("{\"Ref\": \"Role\"}", null, current));
        assertEquals(Kind.CHANGED, moved("{\"Fn::ImportValue\": \"shared-role\"}", null, current));
    }

    @Test
    void aValueThatCannotBeResolvedIsNoEvidenceOfAChange() {
        CloudFormationTemplateEngine previous = engine(Map.of(), Map.of());
        CloudFormationTemplateEngine current = engine(Map.of(), Map.of());

        assertEquals(Kind.UNCHANGED, moved("{\"Fn::GetAtt\": [\"OnlyTheResource\"]}", previous, current));
    }

    @Test
    void onlyUnchangedPropertiesAreReadAndTheDecisionToReplaceIsKept() {
        JsonNode prior = json("{\"Name\": \"a\", \"Value\": {\"Ref\": \"Role\"}, \"Gone\": 1}");
        JsonNode now = json("{\"Name\": \"b\", \"Value\": {\"Ref\": \"Role\"}, \"Added\": 2}");
        PropertyChanges changes = PropertyChanges.between(TYPE, true, prior, now, null, null, true);
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "old-role"), Map.of());
        CloudFormationTemplateEngine current = engine(Map.of("Role", "new-role"), Map.of());

        PropertyChanges answered = CfnResolvedChanges.withResolvedMoves(changes, "Policy", TYPE, previous, current);

        assertEquals(Kind.CHANGED, answered.kindOf("Name"));
        assertEquals(Kind.CHANGED, answered.kindOf("Value"));
        assertEquals(Kind.DROPPED, answered.kindOf("Gone"));
        assertEquals(Kind.ADDED, answered.kindOf("Added"));
        assertTrue(answered.requiresReplacement());
    }

    @Test
    void anUpdateWithNothingUnchangedIsReturnedAsItIs() {
        PropertyChanges changes = PropertyChanges.between(TYPE, true, json("{\"A\": 1}"), json("{\"A\": 2}"));

        assertSame(changes, CfnResolvedChanges.withResolvedMoves(changes, "Policy", TYPE,
                engine(Map.of(), Map.of()), engine(Map.of(), Map.of())));
    }
}
