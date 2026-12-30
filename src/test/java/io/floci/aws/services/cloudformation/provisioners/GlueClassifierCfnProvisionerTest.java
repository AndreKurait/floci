package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.glue.model.Classifier;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.GlueServiceFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionCreate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionUpdate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The type against an in-memory Glue, so what a stack leaves is read back from it. */
class GlueClassifierCfnProvisionerTest {

    private static final String TYPE = "AWS::Glue::Classifier";
    private static final String REGION = GlueServiceFixtures.REGION;
    private static final String CSV = """
            {"CsvClassifier":{"Name":"thing","Delimiter":",","Header":["id","amount"]}}""";
    private static final String GROK = """
            {"GrokClassifier":{"Name":"thing","Classification":"log","GrokPattern":"%{WORD:level}"}}""";

    private GlueService glue;
    private GlueClassifierCfnProvisioner provisioner;

    @BeforeEach
    void setUp() {
        glue = GlueServiceFixtures.inMemoryService();
        provisioner = new GlueClassifierCfnProvisioner(glue, GlueServiceFixtures.handler(glue));
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', textBlock = """
            CsvClassifier; {"Name":"thing","Delimiter":",","AllowSingleColumn":true}; Delimiter; |
            GrokClassifier; {"Name":"thing","Classification":"log","GrokPattern":"%{WORD:level}"}; Classification; web
            JsonClassifier; {"Name":"thing","JsonPath":"$[*]"}; JsonPath; $.rows[*]
            XMLClassifier; {"Name":"thing","Classification":"xml","RowTag":"row"}; RowTag; entry
            """)
    void eachKindIsMadeChangedPutBackAndDeleted(String kind, String definition, String setting, String changed) {
        String properties = "{\"" + kind + "\":" + definition + "}";
        StackResource created = provisionCreate(provisioner, TYPE, properties);
        assertEquals("thing", created.getPhysicalId());
        assertEquals("thing", created.getAttributes().get("Name"));
        Map<String, Object> before = held(kind);
        ProvisionContexts.json(definition).properties().forEach(member ->
                assertEquals(member.getValue(), JacksonConfig.jsonMapper().valueToTree(before.get(member.getKey()))));
        AwsRefusals.assertRefused("AlreadyExists", "Resource of type '" + TYPE
                + "' with identifier 'thing' already exists.", () -> provisionCreate(provisioner, TYPE, properties));

        JsonNode next = ProvisionContexts.json(properties);
        next.path(kind).asObject().put(setting, changed);
        StackResource updated = provisionUpdate(provisioner, created, properties, next.toString());
        assertEquals("thing", updated.getPhysicalId());
        assertEquals(changed, held(kind).get(setting));
        assertEquals(before.get("CreationTime"), held(kind).get("CreationTime"));
        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals(before.toString(), held(kind).toString());
        assertEquals(created.getAttributes(), updated.getAttributes());

        StackResource committed = provisionUpdate(provisioner, updated, properties, next.toString());
        provisioner.completeUpdate(committed);
        provisioner.rollbackUpdate(committed);
        assertEquals(changed, held(kind).get(setting));

        provisioner.delete(committed, REGION);
        provisioner.delete(committed, REGION);
        assertEquals(List.of(), names());
    }

    /** The update adds custom patterns, which no update call takes away again. */
    @Test
    void aRollbackTakesAnAddedSettingAway() {
        StackResource created = provisionCreate(provisioner, TYPE, GROK);
        Map<String, Object> before = held("GrokClassifier");

        StackResource updated = provisionUpdate(provisioner, created, GROK,
                GROK.replace("{\"Name\"", "{\"CustomPatterns\":\"ID [0-9]+\",\"Name\""));

        assertEquals("ID [0-9]+", held("GrokClassifier").get("CustomPatterns"));
        provisioner.rollbackUpdate(updated);
        assertEquals(before.keySet(), held("GrokClassifier").keySet());
    }

    @Test
    void aCsvClassifierLosesWhatTheTemplateDropsAndItsCustomTypesHaveGluesName() {
        StackResource created = provisionCreate(provisioner, TYPE, CSV);

        provisionUpdate(provisioner, created, CSV, """
                {"CsvClassifier":{"Name":"thing","Delimiter":",","ContainsHeader":"PRESENT",
                 "CustomDatatypeConfigured":true,"ContainsCustomDatatype":["INT","STRING"]}}""");

        Map<String, Object> changed = held("CsvClassifier");
        assertFalse(changed.containsKey("Header"));
        assertEquals("PRESENT", changed.get("ContainsHeader"));
        assertEquals(List.of("INT", "STRING"), changed.get("CustomDatatypes"));
    }

    @Test
    void aStubOfAStackFromBeforeTheTypeGivesWayToTheClassifier() {
        StackResource stub = resource(TYPE, "Thing-0123abcd", Map.of("Arn", "arn:aws:stub:::Thing"));
        provisioner.delete(stub, REGION);

        assertEquals("thing", provisionUpdate(provisioner, stub, CSV, CSV).getPhysicalId());

        assertEquals(List.of("thing"), names());
    }

    @Test
    void anotherNameReplacesTheClassifierAndAnotherKindUnderTheSameNameIsRefused() {
        StackResource created = provisionCreate(provisioner, TYPE, CSV);

        assertFailed("CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                + "Rename thing and update the stack again.", provisionUpdate(provisioner, created, CSV, GROK));
        assertEquals("CsvClassifier", glue.getClassifier("thing").selectedKind());

        StackResource replaced = provisionUpdate(provisioner, created, CSV, GROK.replace("thing", "other"));
        assertEquals("other", replaced.getPhysicalId());
        assertEquals("other", replaced.getAttributes().get("Name"));
        assertEquals(List.of("other", "thing"), names());
        provisioner.completeUpdate(replaced);
        assertEquals(List.of("other"), names());
    }

    @Test
    void aClassifierWithoutANameGetsOneThatItKeepsAndItsKindStays() {
        String unnamed = CSV.replace("\"Name\":\"thing\",", "");
        StackResource created = provisionCreate(provisioner, TYPE, unnamed);
        String name = created.getPhysicalId();
        assertTrue(name.matches("my-stack-Thing-[A-Za-z0-9]+"), name);

        StackResource updated = provisionUpdate(provisioner, created, unnamed, unnamed.replace("\":\",\"", "\":\"|\""));
        assertEquals(name, updated.getPhysicalId());
        assertEquals("|", glue.getClassifier(name).getCsvClassifier().get("Delimiter"));

        assertFailed("Classifier type cannot be changed.",
                provisionUpdate(provisioner, updated, unnamed, GROK.replace("\"Name\":\"thing\",", "")));
        assertEquals(List.of(name), names());
    }

    @ParameterizedTest
    @CsvSource(delimiter = ';', quoteCharacter = '`', textBlock = """
            {}; InvalidInputException; Exactly one classifier type must be specified.
            {"JsonClassifier":{"JsonPath":"$"},"CsvClassifier":{"Delimiter":","}}; \
            InvalidInputException; Exactly one classifier type must be specified.
            {"GrokClassifier":{"Name":"thing"}}; \
            InvalidRequest; `Model validation failed (#/GrokClassifier: 2 schema violations found)
            #/GrokClassifier: required key [GrokPattern] not found (#/GrokClassifier)
            #/GrokClassifier: required key [Classification] not found (#/GrokClassifier)`
            {"CsvClassifier":{"Delimiter":"||"}}; InvalidInputException; Delimiter must be exactly one character.
            {"Name":"thing","CsvClassifier":{"Name":"thing","Delimiter":","}}; \
            InvalidRequest; Name is a ReadOnly property which cannot be specified in the template
            """)
    void aTemplateThatCannotBeDeployedMakesNothing(String properties, String code, String message) {
        AwsRefusals.assertRefused(code, message, () -> provisionCreate(provisioner, TYPE, properties));

        assertEquals(List.of(), names());
    }

    /** The definition of {@code thing} as Glue holds it. */
    private Map<String, Object> held(String kind) {
        Classifier classifier = glue.getClassifier("thing");
        assertEquals(kind, classifier.selectedKind());
        return classifier.selectedDetails();
    }

    private static void assertFailed(String reason, StackResource resource) {
        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals(reason, resource.getStatusReason());
    }

    private List<String> names() {
        return glue.getClassifiers(null, null).items().stream().map(Classifier::name).toList();
    }
}
