package io.floci.aws.services.glue.schemaregistry;

import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.glue.schemaregistry.model.MetadataInfo;
import io.floci.aws.services.glue.schemaregistry.model.Registry;
import io.floci.aws.services.glue.schemaregistry.model.Schema;
import io.floci.aws.services.glue.schemaregistry.model.SchemaId;
import io.floci.aws.services.glue.schemaregistry.model.SchemaVersion;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.Test;

import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** Schema registries saved before stores kept accounts apart; a version's metadata goes with the version. */
class GlueSchemaRegistryLegacyOwnerTest extends LegacyOwnerContract {

    private static final String REGISTRIES = "registries.json";
    private static final String SCHEMAS = "schemas.json";
    private static final String VERSION_ID = "4d8c3f1e-0000-4000-8000-000000000001";

    private GlueSchemaRegistryService glue;

    @Override
    protected List<Saved> saved() {
        return List.of(
                Saved.byArn(REGISTRIES, REGION + "::events", "glue", "registry/events",
                        GlueSchemaRegistryLegacyOwnerTest::registry),
                Saved.byArn(SCHEMAS, REGION + "::events:users", "glue", "schema/events/users",
                        GlueSchemaRegistryLegacyOwnerTest::schema),
                Saved.byArn("schema_versions.json", VERSION_ID, "glue", "schema/events/users",
                        GlueSchemaRegistryLegacyOwnerTest::version));
    }

    @Override
    protected List<Follower> followers() {
        return List.of(new Follower("schema_metadata.json", VERSION_ID,
                new LinkedHashMap<>(Map.of("team", new MetadataInfo("billing", Instant.EPOCH)))));
    }

    @Override
    protected void start(StorageFactory stores) {
        glue = new GlueSchemaRegistryService(stores, regions);
        glue.afterCdiInit();
    }

    /** Saved before keys had a Region as well: each moves to its account, then onto the key of its Region. */
    @Test
    void theOwnerFindsItsSchemaTheVersionAndTheMetadataUnderTheirNames() {
        saveFor(OWNER);
        raw(REGISTRIES).clear();
        raw(SCHEMAS).clear();
        raw(REGISTRIES).put("events", registry(arn("registry/events")));
        raw(SCHEMAS).put("events:users", schema(arn("schema/events/users")));

        start();

        assertEquals(Set.of(OWNER + "/" + REGION + "::events"), raw(REGISTRIES).keys());
        assertEquals(Set.of(OWNER + "/" + REGION + "::events:users"), raw(SCHEMAS).keys());
        as(OWNER, () -> {
            assertEquals(VERSION_ID, glue.getSchemaVersion(new SchemaId("events", "users", null), null, 1L, false,
                    REGION).getSchemaVersionId());
            assertEquals("billing", glue.querySchemaVersionMetadata(VERSION_ID, List.of(), REGION).get("team")
                    .getMetadataValue());
        });
    }

    private static String arn(String resource) {
        return "arn:aws:glue:" + REGION + ":" + OWNER + ":" + resource;
    }

    private static Registry registry(String arn) {
        Registry registry = new Registry("events");
        registry.setRegistryArn(arn);
        return registry;
    }

    private static Schema schema(String arn) {
        Schema schema = new Schema();
        schema.setRegistryName("events");
        schema.setSchemaName("users");
        schema.setSchemaArn(arn);
        schema.setDataFormat("AVRO");
        schema.setCompatibility("BACKWARD");
        return schema;
    }

    private static SchemaVersion version(String schemaArn) {
        SchemaVersion version = new SchemaVersion();
        version.setSchemaVersionId(VERSION_ID);
        version.setSchemaArn(schemaArn);
        version.setVersionNumber(1L);
        version.setSchemaDefinition("{\"type\":\"string\"}");
        version.setDataFormat("AVRO");
        return version;
    }
}
