package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.glue.GlueClient;
import software.amazon.awssdk.services.glue.model.GetSchemaResponse;
import software.amazon.awssdk.services.glue.model.SchemaVersionListItem;

import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;

import static io.floci.aws.testing.CfnStackWaits.output;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The {@code AWS::Glue::*} types of the Glue Schema Registry, from a stack's creation to its deletion. */
@QuarkusTest
class CloudFormationGlueSchemaRegistryIntegrationTest {

    private static final String ARN = "arn:aws:glue:us-east-1:000000000000:";
    private static final String OLD = """
            "Compatibility": "NONE", "Description": "old", "Tags": [{"Key": "stage", "Value": "old"}]""";
    private static final String NEW = """
            "Compatibility": "BACKWARD", "CheckpointVersion": {"VersionNumber": 1}, "Description": "new",
            "Tags": [{"Key": "stage", "Value": "new"}]""";

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("cfn-registry");

    @Test
    void theRegistryFollowsTheTemplateAndLeavesWithIt() {
        Stack created = stack.create(template(OLD, versionAndMetadata("email")));
        String registry = ARN + "registry/" + stack.name();
        String schema = ARN + "schema/" + stack.name() + "/user";
        assertEquals(List.of(registry, registry, schema, schema), outputs(created, "Registry", "RegistryArn", "Schema",
                "SchemaArn"));
        String first = versions(schema).get(1L);
        String second = versions(schema).get(2L);
        assertEquals(List.of(first, second, second, first + "|owner|ops"),
                outputs(created, "Initial", "Version", "VersionId", "Metadata"));
        assertEquals(Map.of("owner", "ops"), metadata(first));
        assertDescribed(registry, schema, "NONE", "old");

        stack.update(template(NEW, versionAndMetadata("email") + CfnStackWaits.failingResourceAfter("Schema")),
                "UPDATE_ROLLBACK_COMPLETE");
        assertDescribed(registry, schema, "NONE", "old");

        Stack updated = stack.update(template(NEW, versionAndMetadata("phone")), "UPDATE_COMPLETE");
        assertDescribed(registry, schema, "BACKWARD", "new");
        assertEquals(Map.of(1L, first, 3L, output(updated, "Version")), versions(schema));

        stack.update(template(NEW, ""), "UPDATE_COMPLETE");
        assertEquals(Map.of(1L, first), versions(schema));
        assertEquals(Map.of(), metadata(first));

        CfnStackWaits.deleteStack(stack.name());
        assertRegistryGone(registry);
    }

    @Test
    void aSchemaUnderATakenNameTakesTheRegistryBack() {
        stack.create(template(OLD, """
                , "Second": {"Type": "AWS::Glue::Schema", "DependsOn": "Schema", "Properties": {
                    "Registry": {"Arn": {"Ref": "Registry"}}, "Name": "user", "DataFormat": "AVRO",
                    "Compatibility": "NONE", "SchemaDefinition": "%s"}}""".formatted(record("email"))),
                "ROLLBACK_COMPLETE");

        String reason = CfnStackWaits.failedResourceReason(stack.name());
        assertTrue(reason.contains("Resource of type 'AWS::Glue::Schema' with identifier 'user' already exists."),
                reason);
        assertRegistryGone(ARN + "registry/" + stack.name());
    }

    private void assertDescribed(String registry, String schema, String compatibility, String text) {
        GetSchemaResponse described = glue().getSchema(request -> request.schemaId(id -> id.schemaArn(schema)));
        assertEquals(List.of(compatibility, text, "AVRO", 1L), List.of(described.compatibilityAsString(),
                described.description(), described.dataFormatAsString(), described.schemaCheckpoint()));
        assertEquals(text, glue().getRegistry(request -> request.registryId(id -> id.registryArn(registry)))
                .description());
        for (String arn : List.of(registry, schema)) {
            assertEquals(Map.of("stage", text), glue().getTags(request -> request.resourceArn(arn)).tags());
        }
    }

    private void assertRegistryGone(String registry) {
        AwsSdkErrors.assertAwsError("EntityNotFoundException", 400, "Registry not found: " + stack.name(),
                () -> glue().getRegistry(request -> request.registryId(id -> id.registryArn(registry))));
    }

    private Map<Long, String> versions(String schema) {
        return glue().listSchemaVersions(request -> request.schemaId(id -> id.schemaArn(schema))).schemas().stream()
                .collect(Collectors.toMap(SchemaVersionListItem::versionNumber,
                        SchemaVersionListItem::schemaVersionId));
    }

    private Map<String, String> metadata(String version) {
        return glue().querySchemaVersionMetadata(request -> request.schemaVersionId(version)).metadataInfoMap()
                .entrySet().stream().collect(Collectors.toMap(Map.Entry::getKey,
                        entry -> entry.getValue().metadataValue()));
    }

    private static List<String> outputs(Stack stack, String... keys) {
        return List.of(keys).stream().map(key -> output(stack, key)).toList();
    }

    private String template(String properties, String more) {
        return """
                {"Resources": {
                  "Registry": {"Type": "AWS::Glue::Registry", "Properties": {"Name": "%1$s", %2$s}},
                  "Schema": {"Type": "AWS::Glue::Schema", "Properties": {"Registry": {"Arn": {"Ref": "Registry"}},
                    "Name": "user", "DataFormat": "AVRO", %3$s, "SchemaDefinition": "%4$s"}}%5$s},
                 "Outputs": {
                  "Registry": {"Value": {"Ref": "Registry"}},
                  "RegistryArn": {"Value": {"Fn::GetAtt": ["Registry", "Arn"]}},
                  "Schema": {"Value": {"Ref": "Schema"}},
                  "SchemaArn": {"Value": {"Fn::GetAtt": ["Schema", "Arn"]}},
                  "Initial": {"Value": {"Fn::GetAtt": ["Schema", "InitialSchemaVersionId"]}}%6$s}}
                """.formatted(stack.name(), properties.substring(properties.indexOf("\"Description\"")), properties,
                record("name"), more, more.contains("\"Version\"") ? """
                        , "Version": {"Value": {"Ref": "Version"}},
                        "VersionId": {"Value": {"Fn::GetAtt": ["Version", "VersionId"]}},
                        "Metadata": {"Value": {"Ref": "Metadata"}}""" : "");
    }

    private static String versionAndMetadata(String field) {
        return """
                , "Version": {"Type": "AWS::Glue::SchemaVersion", "Properties": {
                    "Schema": {"SchemaArn": {"Ref": "Schema"}}, "SchemaDefinition": "%s"}},
                "Metadata": {"Type": "AWS::Glue::SchemaVersionMetadata", "Properties": {
                    "SchemaVersionId": {"Fn::GetAtt": ["Schema", "InitialSchemaVersionId"]},
                    "Key": "owner", "Value": "ops"}}""".formatted(record(field));
    }

    /** An Avro record as text in a JSON string, with one field that a reader may lack. */
    private static String record(String field) {
        return """
                {"type": "record", "name": "User", "fields": [{"name": "%s", "type": "string", "default": ""}]}"""
                .formatted(field).replace("\"", "\\\"");
    }

    private GlueClient glue() {
        return stack.client(GlueClient.builder());
    }
}
