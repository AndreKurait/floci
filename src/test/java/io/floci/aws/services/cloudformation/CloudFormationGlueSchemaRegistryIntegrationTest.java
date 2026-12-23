package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.EntityNotFoundException;
import software.amazon.awssdk.services.glue.model.GetSchemaResponse;
import software.amazon.awssdk.services.glue.model.GetSchemaVersionResponse;

import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code AWS::Glue::*} types of the Schema Registry through the AWS SDK. */
@QuarkusTest
class CloudFormationGlueSchemaRegistryIntegrationTest {

    private static final String ARN = "arn:aws:glue:us-east-1:000000000000:";
    private static final String EMAIL = field("email");
    private static final String PHONE = field("phone");
    private static final String FIRST = """
            "Compatibility": "NONE", "Description": "first", "Tags": [{"Key": "stage", "Value": "old"}]""";
    private static final String SECOND = """
            "Compatibility": "BACKWARD", "Description": "second", "CheckpointVersion": {"VersionNumber": 2},
            "Tags": [{"Key": "stage", "Value": "new"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-registry");

    @Test
    void aSchemaAndItsVersionsAreMadeChangedAndRemovedWithTheStack() {
        Stack created = stack.create(template(FIRST, EMAIL, ""));
        String registry = output(created, "Registry");
        String schema = output(created, "Schema");
        String version = output(created, "Version");
        assertEquals(ARN + "registry/" + stack.name(), registry);
        assertEquals(ARN + "schema/" + stack.name() + "/user", schema);
        assertEquals(schema, output(created, "SchemaArn"));
        assertEquals(version("1", schema).schemaVersionId(), output(created, "Initial"));
        assertEquals(version("2", schema).schemaVersionId(), version);
        assertEquals(version, output(created, "VersionId"));
        assertEquals(version + "|owner|ops", output(created, "Metadata"));
        assertSchema(schema, "NONE", "first", 1, "old");
        assertEquals("ops", metadata(version).get("owner"));

        stack.update(template(SECOND, EMAIL, CfnStackWaits.failingResourceAfter("Schema")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertSchema(schema, "NONE", "first", 1, "old");

        assertEquals(version, output(stack.update(template(SECOND, EMAIL, ""), "UPDATE_COMPLETE"), "Version"));
        assertSchema(schema, "BACKWARD", "second", 2, "new");

        stack.update("""
                {"Resources": {"Kept": {"Type": "AWS::SQS::Queue"}}}""", "UPDATE_COMPLETE");
        assertThrows(EntityNotFoundException.class, () -> schema(schema));
        assertThrows(EntityNotFoundException.class,
                () -> glue().getRegistry(request -> request.registryId(id -> id.registryArn(registry))));
    }

    /** Another definition replaces a version, and the former one is deleted while its schema stays. */
    @Test
    void anotherDefinitionReplacesAVersionWithItsMetadata() {
        Stack created = stack.create(template(FIRST, EMAIL, ""));
        String schema = output(created, "Schema");
        String former = output(created, "Version");

        Stack updated = stack.update(template(FIRST, PHONE, ""), "UPDATE_COMPLETE");
        String version = output(updated, "Version");
        assertEquals(schema, output(updated, "Schema"));
        assertEquals(3, version("3", schema).versionNumber());
        assertEquals(version("3", schema).schemaVersionId(), version);
        assertEquals("ops", metadata(version).get("owner"));
        assertThrows(EntityNotFoundException.class, () -> version("2", schema));
        assertFalse(former.equals(version));
    }

    /** The version would go with the stack, so a definition that the schema has already is refused. */
    @Test
    void aVersionWithTheDefinitionOfAnotherFails() {
        Stack created = stack.create(template(FIRST, EMAIL, ""));
        stack.update(template(FIRST, "{\\\"type\\\": \\\"record\\\", \\\"name\\\": \\\"User\\\","
                + " \\\"fields\\\": []}", ""), "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(CfnStackWaits.failedResourceReason(stack.name()).contains("already exists"));
        assertEquals(2, schema(output(created, "Schema")).latestSchemaVersion());
    }

    private void assertSchema(String arn, String compatibility, String description, long checkpoint, String stage) {
        GetSchemaResponse schema = schema(arn);
        assertEquals(compatibility, schema.compatibilityAsString());
        assertEquals(description, schema.description());
        assertEquals(checkpoint, schema.schemaCheckpoint());
        assertEquals("AVRO", schema.dataFormatAsString());
        assertEquals(Map.of("stage", stage), glue().getTags(request -> request.resourceArn(arn)).tags());
        String registry = glue().getRegistry(request -> request.registryId(id -> id.registryName(stack.name())))
                .description();
        if ("old".equals(stage)) {
            assertEquals("schemas", registry);
        } else {
            assertNull(registry);
        }
    }

    private GetSchemaResponse schema(String arn) {
        return glue().getSchema(request -> request.schemaId(id -> id.schemaArn(arn)));
    }

    private GetSchemaVersionResponse version(String number, String schema) {
        return glue().getSchemaVersion(request -> request.schemaId(id -> id.schemaArn(schema))
                .schemaVersionNumber(version -> version.versionNumber(Long.valueOf(number))));
    }

    private Map<String, String> metadata(String version) {
        return glue().querySchemaVersionMetadata(request -> request.schemaVersionId(version)).metadataInfoMap()
                .entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
                        entry -> entry.getValue().metadataValue()));
    }

    /** An Avro record as text in a JSON string, with one field that a reader may lack. */
    private static String field(String name) {
        return "{\\\"type\\\": \\\"record\\\", \\\"name\\\": \\\"User\\\", \\\"fields\\\": [{\\\"name\\\": \\\"" + name
                + "\\\", \\\"type\\\": \\\"string\\\", \\\"default\\\": \\\"\\\"}]}";
    }

    private String template(String properties, String definition, String more) {
        return """
                {"Resources": {
                  "Registry": {"Type": "AWS::Glue::Registry", "Properties": {"Name": "%1$s"%5$s}},
                  "Schema": {"Type": "AWS::Glue::Schema", "Properties": {"Registry": {"Arn": {"Ref": "Registry"}},
                    "Name": "user", "DataFormat": "AVRO", %2$s,
                    "SchemaDefinition": "{\\"type\\": \\"record\\", \\"name\\": \\"User\\", \\"fields\\": []}"}},
                  "Version": {"Type": "AWS::Glue::SchemaVersion", "Properties": {
                    "Schema": {"SchemaArn": {"Ref": "Schema"}}, "SchemaDefinition": "%3$s"}},
                  "Metadata": {"Type": "AWS::Glue::SchemaVersionMetadata", "Properties": {
                    "SchemaVersionId": {"Ref": "Version"}, "Key": "owner", "Value": "ops"}}%4$s},
                 "Outputs": {
                  "Registry": {"Value": {"Ref": "Registry"}}, "Schema": {"Value": {"Ref": "Schema"}},
                  "SchemaArn": {"Value": {"Fn::GetAtt": ["Schema", "Arn"]}},
                  "Initial": {"Value": {"Fn::GetAtt": ["Schema", "InitialSchemaVersionId"]}},
                  "Version": {"Value": {"Ref": "Version"}},
                  "VersionId": {"Value": {"Fn::GetAtt": ["Version", "VersionId"]}},
                  "Metadata": {"Value": {"Ref": "Metadata"}}}}
                """.formatted(stack.name(), properties, definition, more,
                properties.equals(FIRST) ? ", \"Description\": \"schemas\"" : "");
    }

    private GlueClient glue() {
        return stack.client(GlueClient.builder());
    }
}
