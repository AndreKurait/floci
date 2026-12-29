package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges;
import io.floci.aws.services.cloudformation.provisioners.PropertyChanges.Kind;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.UnaryOperator;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;

/**
 * A property whose template text is the same on both sides still moved when the value it names
 * moved: a role, policy or key that arrives through a {@code Ref} or {@code Fn::GetAtt} of a
 * resource the update changed, an export, another stack's output or a dynamic reference. The engine
 * states it once, so a provisioner that skips a write on UNCHANGED never skips one that is owed, and
 * one that does more than write (a rotation, a refusal) is not asked again for a value that stayed.
 */
class CfnResolvedChangesTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final String TYPE = "AWS::IAM::Policy";
    private static final String IMPORTED = "{\"Fn::ImportValue\": \"shared-role\"}";
    private static final String OUTPUT = "{\"Fn::GetStackOutput\": {\"StackName\": \"other\", \"OutputName\": \"Arn\"}}";
    private static final String DYNAMIC = "\"{{resolve:ssm:/a/b}}\"";

    private static JsonNode json(String json) {
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            throw new IllegalArgumentException(e);
        }
    }

    /** An engine whose export, other stack's output and dynamic reference all read {@code lookedUp}. */
    private static CloudFormationTemplateEngine engine(Map<String, String> parameters, Map<String, String> physicalIds,
                                                       Map<String, Map<String, String>> attributes, String lookedUp) {
        return new CloudFormationTemplateEngine("000000000000", "us-east-1", "stack", "stack-id", parameters,
                physicalIds, attributes, Map.of(), Map.of(), MAPPER, (Function<String, String>) name -> lookedUp,
                (UnaryOperator<String>) value -> value.replace("{{resolve:ssm:/a/b}}", lookedUp),
                (stackName, outputName, region, roleArn) -> lookedUp);
    }

    private static CloudFormationTemplateEngine engine(Map<String, String> physicalIds,
                                                       Map<String, Map<String, String>> attributes) {
        return engine(Map.of(), physicalIds, attributes, "export-value");
    }

    private static CloudFormationTemplateEngine reading(String lookedUp) {
        return engine(Map.of(), Map.of(), Map.of(), lookedUp);
    }

    /** An engine whose condition {@code Prod} is {@code prod} and whose mapping {@code Keys} has {@code alias}. */
    private static CloudFormationTemplateEngine deciding(boolean prod, String alias) {
        return new CloudFormationTemplateEngine("000000000000", "us-east-1", "stack", "stack-id", Map.of(), Map.of(),
                Map.of(), Map.of("Prod", prod),
                Map.of("Keys", json("{\"prod\": {\"alias\": \"" + alias + "\"}}")), MAPPER,
                (Function<String, String>) name -> null);
    }

    private static JsonNode properties(String property) {
        return json("{\"Name\": \"literal\", \"Value\": " + property + "}");
    }

    /** A property written the same on both sides of the update, and a literal beside it. */
    private static PropertyChanges unchanged(String property) {
        JsonNode props = properties(property);
        return PropertyChanges.between(TYPE, true, props, props);
    }

    /** A resource that was last given its values while {@code engine} resolved the lookups of {@code property}. */
    private static StackResource writtenWith(String property, CloudFormationTemplateEngine engine) {
        StackResource resource = new StackResource();
        CfnResolvedChanges.remember(resource,
                CfnResolvedChanges.lookupValues(properties(property), engine, resource));
        return resource;
    }

    private static Kind moved(String property, CloudFormationTemplateEngine previous,
                              CloudFormationTemplateEngine current, StackResource resource) {
        PropertyChanges answered = CfnResolvedChanges.withResolvedMoves(unchanged(property), "Policy", TYPE,
                previous, current, resource);
        assertEquals(Kind.UNCHANGED, answered.kindOf("Name"), "a literal never moves");
        return answered.kindOf("Value");
    }

    private static Kind moved(String property, CloudFormationTemplateEngine previous,
                              CloudFormationTemplateEngine current) {
        return moved(property, previous, current, new StackResource());
    }

    /** A rollback cannot tell what the reference had in the failed update, only what the resource was given last. */
    @Test
    void aPropertyWithTheValueItWasLastGivenReadsUnchanged() {
        PropertyChanges unknown = unchanged(DYNAMIC).withMoved(change -> true);
        StackResource resource = writtenWith(DYNAMIC, reading("then"));

        PropertyChanges same = CfnResolvedChanges.withoutUnmoved(unknown, "Policy", reading("then"), resource);
        PropertyChanges other = CfnResolvedChanges.withoutUnmoved(unknown, "Policy", reading("now"), resource);

        assertEquals(Kind.UNCHANGED, same.kindOf("Value"));
        assertEquals(Kind.CHANGED, same.kindOf("Name"), "a literal has no digest");
        assertEquals(Kind.CHANGED, other.kindOf("Value"));
        assertEquals(Kind.CHANGED, CfnResolvedChanges.withoutUnmoved(unknown, "Policy", reading("then"),
                new StackResource()).kindOf("Value"));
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
        CloudFormationTemplateEngine previous = engine(Map.of("Key", "alias/a"), Map.of(), Map.of(), "x");
        CloudFormationTemplateEngine current = engine(Map.of("Key", "alias/a"), Map.of(), Map.of(), "x");

        assertEquals(Kind.UNCHANGED, moved("{\"Ref\": \"Key\"}", previous, current));
    }

    @Test
    void aParameterThatTookAnotherValueReadsChanged() {
        CloudFormationTemplateEngine previous = engine(Map.of("Key", "alias/a"), Map.of(), Map.of(), "x");
        CloudFormationTemplateEngine current = engine(Map.of("Key", "alias/b"), Map.of(), Map.of(), "x");

        assertEquals(Kind.CHANGED, moved("{\"Ref\": \"Key\"}", previous, current));
        assertEquals(Kind.CHANGED, moved("{\"Fn::Sub\": \"${AWS::Region}-${Key}\"}", previous, current));
    }

    @Test
    void anEntryOfAMappingThatChangedReadsChanged() {
        String entry = "{\"Fn::FindInMap\": [\"Keys\", \"prod\", \"alias\"]}";
        CloudFormationTemplateEngine previous = deciding(false, "alias/a");

        assertEquals(Kind.CHANGED, moved(entry, previous, deciding(false, "alias/b")));
        assertEquals(Kind.UNCHANGED, moved(entry, previous, deciding(false, "alias/a")));
    }

    @Test
    void aChoiceWhoseConditionTurnedReadsChanged() {
        String choice = "{\"Fn::If\": [\"Prod\", \"alias/a\", \"alias/b\"]}";
        CloudFormationTemplateEngine previous = deciding(false, "x");

        assertEquals(Kind.CHANGED, moved(choice, previous, deciding(true, "x")));
        assertEquals(Kind.UNCHANGED, moved(choice, previous, deciding(false, "x")));
    }

    /**
     * AWS::Include is merged before the comparison. No other macro is run: the call stays in the property as it is
     * written, so the resource gets the same value again, unless what the call reads moved.
     */
    @Test
    void aCallOfAnotherMacroReadsChangedOnlyWhenItsParametersMoved() {
        String call = "{\"Fn::Transform\": {\"Name\": \"Macro\", \"Parameters\": {\"Role\": {\"Ref\": \"Role\"}}}}";
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "old-role"), Map.of());

        assertEquals(Kind.UNCHANGED, moved(call, previous, engine(Map.of("Role", "old-role"), Map.of())));
        assertEquals(Kind.CHANGED, moved(call, previous, engine(Map.of("Role", "new-role"), Map.of())));
    }

    /** Whether another value of one replaces the resource is decided apart from this. */
    @Test
    void aCreateOnlyPropertyThatMovedReadsChangedAndIsNoDecisionToReplace() {
        JsonNode props = json("{\"QueueName\": {\"Ref\": \"Role\"}, \"DelaySeconds\": 1}");
        PropertyChanges answered = CfnResolvedChanges.withResolvedMoves(
                PropertyChanges.between("AWS::SQS::Queue", true, props, props), "Queue", "AWS::SQS::Queue",
                engine(Map.of("Role", "old-role"), Map.of()), engine(Map.of("Role", "new-role"), Map.of()),
                new StackResource());

        assertEquals(Kind.CHANGED, answered.kindOf("QueueName"));
        assertEquals(Kind.UNCHANGED, answered.kindOf("DelaySeconds"));
        assertFalse(answered.requiresReplacement());
    }

    @Test
    void aPropertyWithoutAFunctionIsNotResolved() {
        CloudFormationTemplateEngine previous = mock(CloudFormationTemplateEngine.class);
        CloudFormationTemplateEngine current = mock(CloudFormationTemplateEngine.class);

        assertEquals(Kind.UNCHANGED, moved("{\"Statement\": [{\"Effect\": \"Allow\"}]}", previous, current));
        verifyNoInteractions(previous, current);
    }

    @Test
    void aLiteralIsNeverReadAsMoved() {
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "old-role"), Map.of());
        CloudFormationTemplateEngine current = engine(Map.of("Role", "new-role"), Map.of());

        assertEquals(Kind.UNCHANGED, moved("\"Role\"", previous, current));
        assertEquals(Kind.UNCHANGED, moved("{\"Effect\": \"Allow\"}", previous, current));
    }

    @Test
    void anImportedValueReadsUnchangedWhenItResolvesToWhatItDidWhenTheResourceWasWritten() {
        CloudFormationTemplateEngine written = reading("arn:role");
        StackResource resource = writtenWith(IMPORTED, written);
        String wrapped = "{\"Fn::Sub\": [\"${Arn}/*\", {\"Arn\": " + IMPORTED + "}]}";

        assertEquals(Kind.UNCHANGED, moved(IMPORTED, reading("arn:role"), reading("arn:role"), resource));
        assertEquals(Kind.UNCHANGED, moved(wrapped, reading("arn:role"), reading("arn:role"),
                writtenWith(wrapped, written)));
    }

    @Test
    void anImportedValueReadsChangedWhenItResolvesElsewhereThanWhenTheResourceWasWritten() {
        StackResource resource = writtenWith(IMPORTED, reading("arn:old-role"));
        String wrapped = "{\"Fn::Sub\": [\"${Arn}/*\", {\"Arn\": " + IMPORTED + "}]}";

        assertEquals(Kind.CHANGED, moved(IMPORTED, reading("arn:new-role"), reading("arn:new-role"), resource));
        assertEquals(Kind.CHANGED, moved(wrapped, reading("arn:new-role"), reading("arn:new-role"),
                writtenWith(wrapped, reading("arn:old-role"))));
    }

    @Test
    void anotherStacksOutputIsReadAgainstWhatItWasWhenTheResourceWasWritten() {
        StackResource resource = writtenWith(OUTPUT, reading("arn:old"));

        assertEquals(Kind.UNCHANGED, moved(OUTPUT, reading("arn:old"), reading("arn:old"), resource));
        assertEquals(Kind.CHANGED, moved(OUTPUT, reading("arn:new"), reading("arn:new"), resource));
    }

    @Test
    void aDynamicReferenceIsReadAgainstWhatItWasWhenTheResourceWasWrittenWhetherWrittenOrCarriedByAParameter() {
        String carried = "{\"Ref\": \"Secret\"}";
        CloudFormationTemplateEngine first = engine(Map.of("Secret", "{{resolve:ssm:/a/b}}"), Map.of(), Map.of(), "v1");
        CloudFormationTemplateEngine same = engine(Map.of("Secret", "{{resolve:ssm:/a/b}}"), Map.of(), Map.of(), "v1");
        CloudFormationTemplateEngine next = engine(Map.of("Secret", "{{resolve:ssm:/a/b}}"), Map.of(), Map.of(), "v2");

        assertEquals(Kind.UNCHANGED, moved(DYNAMIC, same, same, writtenWith(DYNAMIC, first)));
        assertEquals(Kind.CHANGED, moved(DYNAMIC, next, next, writtenWith(DYNAMIC, first)));
        assertEquals(Kind.UNCHANGED, moved(carried, same, same, writtenWith(carried, first)));
        assertEquals(Kind.CHANGED, moved(carried, next, next, writtenWith(carried, first)));
    }

    /** The user data of an instance is given encoded, and the reference in it is resolved before that. */
    @Test
    void aReferenceThatIsEncodedIsReadAgainstWhatItWasWhenTheResourceWasWritten() {
        String encoded = "{\"Fn::Base64\": {\"Fn::Sub\": \"echo {{resolve:ssm:/a/b}} ${AWS::Region}\"}}";
        String nested = "{\"ImageId\": \"ami-1\", \"UserData\": {\"Fn::If\": [\"Prod\", \"\", " + encoded + "]}}";
        for (String property : List.of(encoded, nested)) {
            StackResource resource = writtenWith(property, reading("v1"));

            assertEquals(Kind.UNCHANGED, moved(property, reading("v1"), reading("v1"), resource));
            assertEquals(Kind.CHANGED, moved(property, reading("v2"), reading("v2"), resource));
            assertEquals(Kind.UNCHANGED, moved(property, reading("v2"), reading("v2")), "no digest is kept");
        }
        String literal = "{\"Fn::Base64\": \"echo\"}";
        assertNull(CfnResolvedChanges.lookupValues(properties(literal), reading("v1"), new StackResource()));
    }

    @Test
    void aResourceThatKeptNoLookupValuesReadsAnImportAsUnchanged() {
        assertEquals(Kind.UNCHANGED, moved(IMPORTED, reading("arn:new"), reading("arn:new")));
        assertEquals(Kind.UNCHANGED, moved(OUTPUT, reading("arn:new"), reading("arn:new")));
        assertEquals(Kind.UNCHANGED, moved(DYNAMIC, reading("v2"), reading("v2")));
    }

    @Test
    void aLookupWithNoDigestIsComparedOverThePreviousAndTheCurrentState() {
        String mixed = "{\"Fn::Join\": [\"-\", [{\"Ref\": \"Role\"}, " + IMPORTED + "]]}";
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "old-role"), Map.of());
        CloudFormationTemplateEngine current = engine(Map.of("Role", "new-role"), Map.of());

        assertEquals(Kind.CHANGED, moved(mixed, previous, current));
        assertEquals(Kind.UNCHANGED, moved(mixed, current, current));
    }

    @Test
    void aLookupWithNoDigestReadsChangedWhenOnlyThePreviousSideCannotResolveIt() {
        String mixed = "{\"Fn::Join\": [\"-\", [{\"Fn::GetAtt\": [\"Role\", \"Arn\"]}, " + IMPORTED + "]]}";
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "r"),
                Map.of("Role", Map.of(CloudFormationTemplateEngine.SERVICE_DISABLED_ATTR, "true")));
        CloudFormationTemplateEngine current = engine(Map.of("Role", "r"), Map.of("Role", Map.of("Arn", "arn:new")));

        assertEquals(Kind.CHANGED, moved(mixed, previous, current));
    }

    @Test
    void aLookupWithADigestIsReadAgainstTheDigestAndNotAgainstThePreviousState() {
        String mixed = "{\"Fn::Join\": [\"-\", [{\"Ref\": \"Role\"}, " + IMPORTED + "]]}";
        CloudFormationTemplateEngine written = engine(Map.of("Role", "new-role"), Map.of());
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "old-role"), Map.of());

        assertEquals(Kind.UNCHANGED, moved(mixed, previous, written, writtenWith(mixed, written)));
    }

    @Test
    void aPropertyThatCannotBeResolvedAtThatMomentKeepsTheDigestItHad() {
        String unresolvable = "{\"Fn::Join\": [\"-\", [{\"Fn::GetAtt\": [\"OnlyTheResource\"]}, " + IMPORTED + "]]}";
        StackResource resource = writtenWith(IMPORTED, reading("arn:old"));
        String kept = resource.getAttributes().get(CfnResolvedChanges.LOOKUP_VALUES_ATTR);
        JsonNode props = json("{\"Value\": " + unresolvable + "}");

        assertNull(CfnResolvedChanges.lookupValues(props, reading("arn:new"), new StackResource()));
        assertEquals(kept, CfnResolvedChanges.lookupValues(props, reading("arn:new"), resource));
    }

    @Test
    void anImportedPropertyReadsUnchangedWhenItStayedAndChangedWhenItMoved() {
        JsonNode props = json("{\"RoleName\": " + IMPORTED + "}");
        PropertyChanges changes = PropertyChanges.between(TYPE, true, props, props);
        StackResource resource = new StackResource();
        CfnResolvedChanges.remember(resource, CfnResolvedChanges.lookupValues(props, reading("arn:role"), resource));

        PropertyChanges stayed = CfnResolvedChanges.withResolvedMoves(changes, "Role", TYPE,
                reading("arn:role"), reading("arn:role"), resource);
        PropertyChanges changed = CfnResolvedChanges.withResolvedMoves(changes, "Role", TYPE,
                reading("arn:other"), reading("arn:other"), resource);

        assertEquals(Kind.UNCHANGED, stayed.kindOf("RoleName"));
        assertEquals(Kind.CHANGED, changed.kindOf("RoleName"));
    }

    @Test
    void withoutAKnownPreviousDeploymentARefIsNotAskedButAnImportIsStillCompared() {
        CloudFormationTemplateEngine current = engine(Map.of("Role", "new-role"), Map.of());
        StackResource resource = writtenWith(IMPORTED, reading("arn:old"));

        assertEquals(Kind.UNCHANGED, moved("{\"Ref\": \"Role\"}", null, current));
        assertEquals(Kind.CHANGED, moved(IMPORTED, null, reading("arn:new"), resource));
    }

    @Test
    void aValueThatCannotBeResolvedNowIsLeftToTheProvisioner() {
        CloudFormationTemplateEngine previous = engine(Map.of(), Map.of());
        CloudFormationTemplateEngine current = engine(Map.of(), Map.of());

        assertEquals(Kind.UNCHANGED, moved("{\"Fn::GetAtt\": [\"OnlyTheResource\"]}", previous, current));
    }

    @Test
    void aValueOnlyThePreviousSideCannotResolveReadsChanged() {
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "r"),
                Map.of("Role", Map.of(CloudFormationTemplateEngine.SERVICE_DISABLED_ATTR, "true")));
        CloudFormationTemplateEngine current = engine(Map.of("Role", "r"), Map.of("Role", Map.of("Arn", "arn:new")));

        assertEquals(Kind.CHANGED, moved("{\"Fn::GetAtt\": [\"Role\", \"Arn\"]}", previous, current));
    }

    @Test
    void onlyUnchangedPropertiesAreReadAndTheDecisionToReplaceIsKept() {
        JsonNode prior = json("{\"Name\": \"a\", \"Value\": {\"Ref\": \"Role\"}, \"Gone\": 1}");
        JsonNode now = json("{\"Name\": \"b\", \"Value\": {\"Ref\": \"Role\"}, \"Added\": 2}");
        PropertyChanges changes = PropertyChanges.between(TYPE, true, prior, now, null, null, true);
        CloudFormationTemplateEngine previous = engine(Map.of("Role", "old-role"), Map.of());
        CloudFormationTemplateEngine current = engine(Map.of("Role", "new-role"), Map.of());

        PropertyChanges answered = CfnResolvedChanges.withResolvedMoves(changes, "Policy", TYPE, previous, current,
                new StackResource());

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
                engine(Map.of(), Map.of()), engine(Map.of(), Map.of()), null));
    }

    @Test
    void theLookupValuesAreKeptPerPropertyAndLeaveOutWhatNoLookupReads() {
        JsonNode props = json("{\"A\": " + IMPORTED + ", \"B\": {\"Ref\": \"Role\"}, \"C\": 1, \"D\": " + OUTPUT + "}");

        String values = CfnResolvedChanges.lookupValues(props, reading("arn:role"), new StackResource());

        assertNotNull(values);
        assertTrue(values.contains("A="));
        assertTrue(values.contains("D="));
        assertFalse(values.contains("B="));
        assertFalse(values.contains("C="));
        assertNull(CfnResolvedChanges.lookupValues(json("{\"B\": {\"Ref\": \"Role\"}, \"C\": 1}"), reading("x"),
                new StackResource()));
    }

    @Test
    void theLookupValuesFollowTheResourceThroughAWriteAndARollback() {
        StackResource before = new StackResource();
        CfnResolvedChanges.remember(before,
                CfnResolvedChanges.lookupValues(properties(IMPORTED), reading("arn:old"), before));
        String kept = before.getAttributes().get(CfnResolvedChanges.LOOKUP_VALUES_ATTR);
        StackResource after = new StackResource();
        after.getAttributes().put("Arn", "arn:resource");

        CfnResolvedChanges.remember(after,
                CfnResolvedChanges.lookupValues(properties(IMPORTED), reading("arn:new"), after));
        assertNotNull(after.getAttributes().get(CfnResolvedChanges.LOOKUP_VALUES_ATTR));
        assertEquals("arn:resource", after.getAttributes().get("Arn"));

        CfnResolvedChanges.restore(after, before);
        assertEquals(kept, after.getAttributes().get(CfnResolvedChanges.LOOKUP_VALUES_ATTR));

        CfnResolvedChanges.restore(after, new StackResource());
        assertFalse(after.getAttributes().containsKey(CfnResolvedChanges.LOOKUP_VALUES_ATTR));
        assertEquals("arn:resource", after.getAttributes().get("Arn"));
    }

    @Test
    void aResourceWrittenWithoutLookupsDropsTheValuesItKept() {
        StackResource resource = writtenWith(IMPORTED, reading("arn:old"));

        CfnResolvedChanges.remember(resource,
                CfnResolvedChanges.lookupValues(json("{\"A\": 1}"), reading("x"), resource));

        assertFalse(resource.getAttributes().containsKey(CfnResolvedChanges.LOOKUP_VALUES_ATTR));
    }
}
