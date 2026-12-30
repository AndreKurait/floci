package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.glue.schemaregistry.GlueSchemaRegistryService;
import io.floci.aws.services.glue.schemaregistry.model.Registry;
import io.floci.aws.services.glue.schemaregistry.model.RegistryId;
import io.floci.aws.services.glue.schemaregistry.model.Schema;
import io.floci.aws.services.glue.schemaregistry.model.SchemaId;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.GlueServiceFixtures;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.Arrays;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.resource;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verifyNoInteractions;

/** The Glue Schema Registry's types over the in-memory service, so what a stack leaves is read back from it. */
class GlueSchemaRegistryCfnProvisionerTest {

    private static final String REGISTRY = "AWS::Glue::Registry";
    private static final String SCHEMA = "AWS::Glue::Schema";
    private static final String VERSION = "AWS::Glue::SchemaVersion";
    private static final String METADATA = "AWS::Glue::SchemaVersionMetadata";
    private static final String REGION = "us-east-1";
    private static final String BARE = "{\\\"type\\\":\\\"string\\\"}";
    private static final String BYTES = "{\\\"type\\\":\\\"bytes\\\"}";
    private static final String OLD_REGISTRY = """
            {"Name":"orders","Description":"old","Tags":[{"Key":"env","Value":"old"}]}""";
    private static final String OLD_SCHEMA = """
            {"Name":"order","Registry":{"Name":"orders"},"DataFormat":"AVRO","Compatibility":"NONE",
             "Description":"old","SchemaDefinition":"%s","Tags":[{"Key":"env","Value":"old"}]}""".formatted(BARE);
    private static final String NEW_SCHEMA = OLD_SCHEMA.replace("old", "new")
            .replace("NONE\"", "FULL\",\"CheckpointVersion\":{\"IsLatest\":true}");
    private static final SchemaId ORDER = new SchemaId("orders", "order", null);

    private GlueSchemaRegistryService glue;
    private GlueSchemaRegistryCfnProvisioner provisioner;

    @BeforeEach
    void setUp() {
        glue = spy(GlueServiceFixtures.inMemory().schemaRegistry());
        provisioner = new GlueSchemaRegistryCfnProvisioner(glue);
    }

    /** UpdateRegistry writes the description it is given, and UpdateSchema keeps the one it is given none for. */
    @Test
    void aDroppedDescriptionLeavesARegistryAndStaysOnASchema() {
        StackResource registry = created(REGISTRY, OLD_REGISTRY);
        StackResource schema = created(SCHEMA, OLD_SCHEMA);

        updated(registry, OLD_REGISTRY, "{\"Name\":\"orders\"}");
        updated(schema, OLD_SCHEMA, OLD_SCHEMA.replace("\"Description\":\"old\",", ""));

        assertRegistry(null, Map.of());
        assertSchema("old", "NONE", 1, Map.of("env", "old"));
    }

    @Test
    void aRollbackPutsBackWhatTheUpdateWroteAndLeavesTheOtherTags() {
        StackResource registry = created(REGISTRY, OLD_REGISTRY);
        StackResource schema = created(SCHEMA, OLD_SCHEMA);
        glue.registerSchemaVersion(ORDER, "{\"type\":\"bytes\"}", REGION);
        List.of(registry, schema).forEach(r -> glue.tagResource(r.getPhysicalId(), Map.of("owner", "ops"), REGION));

        StackResource newRegistry = updated(registry, OLD_REGISTRY, OLD_REGISTRY.replace("old", "new"));
        StackResource newSchema = updated(schema, OLD_SCHEMA, NEW_SCHEMA);
        assertRegistry("new", Map.of("env", "new", "owner", "ops"));
        assertSchema("new", "FULL", 2, Map.of("env", "new", "owner", "ops"));

        provisioner.rollbackUpdate(newRegistry);
        provisioner.rollbackUpdate(newSchema);

        assertRegistry("old", Map.of("env", "old", "owner", "ops"));
        assertSchema("old", "NONE", 1, Map.of("env", "old", "owner", "ops"));
        assertEquals(registry.getAttributes(), newRegistry.getAttributes());
        assertEquals(schema.getAttributes(), newSchema.getAttributes());
    }

    @Test
    void anUpdateWhoseTagsAreRefusedPutsTheSchemaBack() {
        created(REGISTRY, OLD_REGISTRY);
        StackResource schema = created(SCHEMA, OLD_SCHEMA);
        doThrow(new AwsException("OperationTimeoutException", "later", 400)).doCallRealMethod()
                .when(glue).tagResource(any(), any(), any());

        assertEquals("CREATE_FAILED", updated(schema, OLD_SCHEMA, NEW_SCHEMA).getStatus());

        assertSchema("old", "NONE", 1, Map.of("env", "old"));
    }

    /** The rollback of the later update runs over the resource as the committed one left it. */
    @Test
    void aLaterUpdateThatFailsLeavesWhatACommittedOneWrote() {
        StackResource registry = created(REGISTRY, OLD_REGISTRY);
        StackResource schema = created(SCHEMA, OLD_SCHEMA);
        String newRegistry = OLD_REGISTRY.replace("old", "new");
        for (StackResource committed : List.of(updated(registry, OLD_REGISTRY, newRegistry),
                updated(schema, OLD_SCHEMA, NEW_SCHEMA))) {
            provisioner.completeUpdate(committed);
            assertEquals("CREATE_FAILED", updated(committed, "{}", "{}").getStatus());
            provisioner.rollbackUpdate(committed);
        }

        assertRegistry("new", Map.of("env", "new"));
        assertSchema("new", "FULL", 1, Map.of("env", "new"));
    }

    /** Another definition or format needs another schema, which cannot have the name of the one it replaces. */
    @Test
    void aSchemaIsNotReplacedUnderItsOwnName() {
        created(REGISTRY, OLD_REGISTRY);
        StackResource schema = created(SCHEMA, OLD_SCHEMA);

        StackResource refused = updated(schema, OLD_SCHEMA, OLD_SCHEMA.replace(BARE, BYTES));

        assertEquals("CREATE_FAILED", refused.getStatus());
        assertEquals(CfnExceptions.customNamedReplacement("order").getMessage(), refused.getStatusReason());
        assertSchema("old", "NONE", 1, Map.of("env", "old"));
    }

    @Test
    void aSchemaThatNamesNoRegistryGoesToTheDefaultOne() {
        StackResource schema = created(SCHEMA, OLD_SCHEMA.replace("\"Registry\":{\"Name\":\"orders\"},", ""));

        assertEquals("arn:aws:glue:us-east-1:000000000000:schema/default-registry/order", schema.getPhysicalId());
    }

    /** What is there already is not the stack's, so the stack does not take it over and delete it later. */
    @Test
    void whatIsThereAlreadyIsRefused() {
        created(REGISTRY, OLD_REGISTRY);
        StackResource schema = created(SCHEMA, OLD_SCHEMA);
        String first = schema.getAttributes().get("InitialSchemaVersionId");
        String metadata = """
                {"SchemaVersionId":"%s","Key":"owner","Value":"ops"}""".formatted(first);
        created(METADATA, metadata);

        assertTaken(REGISTRY, "orders", OLD_REGISTRY);
        assertTaken(SCHEMA, "order", OLD_SCHEMA);
        assertTaken(VERSION, first, version(BARE));
        assertTaken(METADATA, first + "|owner|ops", metadata);
    }

    /** Glue does not delete the checkpoint version, so the resource stays until the checkpoint moves. */
    @Test
    void theCheckpointVersionIsNotDeleted() {
        created(REGISTRY, OLD_REGISTRY);
        created(SCHEMA, OLD_SCHEMA);
        StackResource second = created(VERSION, version(BYTES));
        glue.updateSchema(ORDER, null, null, 2L, REGION);

        AwsRefusals.assertRefused("InvalidInputException", "Cannot delete the checkpoint version",
                () -> provisioner.delete(VERSION, second.getPhysicalId(), REGION));
        glue.updateSchema(ORDER, null, null, 1L, REGION);
        provisioner.delete(VERSION, second.getPhysicalId(), REGION);
        provisioner.delete(VERSION, second.getPhysicalId(), REGION);

        assertEquals(1, glue.listSchemaVersions(ORDER, REGION).size());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            AWS::Glue::Registry | {} | Model validation failed (#: required key [Name] not found)
            AWS::Glue::Schema | {"Name":"order","DataFormat":"AVRO"} \
            | Model validation failed (#: required key [Compatibility] not found)
            AWS::Glue::SchemaVersion | {"Schema":{"SchemaName":"order","RegistryName":"orders"}} \
            | Model validation failed (#: required key [SchemaDefinition] not found)
            """)
    void aTemplateTheTypeDoesNotTakeIsRefused(String type, String properties, String message) {
        AwsRefusals.assertRefused("InvalidRequest", message, () -> created(type, properties));

        assertEquals(List.of(), glue.listRegistries(REGION));
    }

    @ParameterizedTest
    @CsvSource({"AWS::Glue::Registry,Arn", "AWS::Glue::Schema,Arn", "AWS::Glue::Schema,InitialSchemaVersionId",
            "AWS::Glue::SchemaVersion,VersionId"})
    void aTemplateThatSetsAReadOnlyPropertyMakesNothing(String type, String property) {
        String valid = switch (type) {
            case REGISTRY -> OLD_REGISTRY;
            case SCHEMA -> OLD_SCHEMA;
            default -> version(BYTES);
        };
        String value = "Arn".equals(property) ? "arn:aws:glue:us-east-1:000000000000:registry/other"
                : "00000000-0000-0000-0000-000000000000";

        AwsRefusals.assertRefused("InvalidRequest",
                property + " is a ReadOnly property which cannot be specified in the template",
                () -> created(type, valid.replaceFirst("\\{", "{\"" + property + "\":\"" + value + "\",")));

        verifyNoInteractions(glue);
    }

    /** A stack from before these types had a provisioner names nothing in Glue. */
    @Test
    void aStubGetsARegistry() {
        StackResource stub = resource(REGISTRY, "Thing-0123abcd", Map.of("Arn", "arn:aws:stub:::Thing"));

        StackResource registry = updated(stub, OLD_REGISTRY, OLD_REGISTRY);

        assertEquals("arn:aws:glue:us-east-1:000000000000:registry/orders", registry.getPhysicalId());
        assertRegistry("old", Map.of("env", "old"));
    }

    private void assertTaken(String type, String identifier, String properties) {
        AwsRefusals.assertRefused("AlreadyExists", "Resource of type '" + type + "' with identifier '" + identifier
                + "' already exists.", () -> created(type, properties));
    }

    private void assertRegistry(String description, Map<String, String> tags) {
        Registry registry = glue.getRegistry(new RegistryId("orders", null), REGION);
        assertEquals(description, registry.getDescription());
        assertEquals(tags, glue.storedTags(registry.getRegistryArn()));
    }

    private void assertSchema(String description, String compatibility, long checkpoint, Map<String, String> tags) {
        Schema schema = glue.getSchema(ORDER, REGION);
        assertEquals(Arrays.asList(description, compatibility, checkpoint),
                Arrays.asList(schema.getDescription(), schema.getCompatibility(), schema.getSchemaCheckpoint()));
        assertEquals(tags, glue.storedTags(schema.getSchemaArn()));
    }

    private static String version(String definition) {
        return """
                {"Schema":{"SchemaName":"order","RegistryName":"orders"},"SchemaDefinition":"%s"}"""
                .formatted(definition);
    }

    private StackResource created(String type, String properties) {
        StackResource r = resource(type, null, Map.of());
        provisioner.provision(r, ProvisionContexts.json(properties), ProvisionContexts.standalone(null, null));
        return r;
    }

    private StackResource updated(StackResource current, String before, String properties) {
        return ProvisionContexts.provisionUpdate(provisioner, current, ProvisionContexts.json(properties),
                ProvisionContexts.standalone(current.getPhysicalId(), ProvisionContexts.json(before)));
    }
}
