package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.model.AttributeDefinition;
import io.floci.aws.services.dynamodb.model.KeySchemaElement;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import io.floci.core.storage.InMemoryStorage;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DynamoDbResourcePolicyServiceCompatibilityTest {

    private static final String REGION = "us-east-1";
    private static final String TABLE_ARN = "arn:aws:dynamodb:us-east-1:000000000000:table/Users";
    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    private InMemoryStorage<String, TableDefinition> tables;
    private DynamoDbService service;
    private ObjectMapper mapper;
    private NativeDynamoDbJsonHandler handler;

    @BeforeEach
    void setUp() {
        tables = new InMemoryStorage<>();
        service = new DynamoDbService(tables);
        mapper = JacksonConfig.jsonMapper();
        handler = new NativeDynamoDbJsonHandler(service, null, null, mapper);
        service.createTable("Users", List.of(new KeySchemaElement("userId", "HASH")),
                List.of(new AttributeDefinition("userId", "S")), 5L, 5L, REGION);
    }

    private JsonNode call(String operation, String policy, String expected) throws Exception {
        ObjectNode request = mapper.createObjectNode().put("ResourceArn", TABLE_ARN);
        if (policy != null) {
            request.put("Policy", policy);
        }
        if (expected != null) {
            request.put("ExpectedRevisionId", expected);
        }
        Response response = handler.handle(operation, request, REGION);
        assertEquals(200, response.getStatus());
        return mapper.convertValue(response.getEntity(), JsonNode.class);
    }

    @Test
    void arnServiceApiAndWireHandlerSharePolicyAndRevision() throws Exception {
        String first = service.putResourcePolicy(TABLE_ARN, POLICY, "NO_POLICY", REGION);
        assertEquals(first, call("GetResourcePolicy", null, null).get("RevisionId").asString());
        String second = call("PutResourcePolicy", "{\"Statement\":[]}", first).get("RevisionId").asString();
        assertTrue(Long.parseLong(second) > Long.parseLong(first));
        DynamoDbService.ResourcePolicyResult stored = service.getResourcePolicy(TABLE_ARN, REGION);
        // Kept as DynamoDB keeps it: a policy without a Version gets the default one, 2008-10-17.
        assertEquals("{\"Version\":\"2008-10-17\",\"Statement\":[]}", stored.policy());
        assertEquals(second, stored.revisionId());
        assertEquals(second, service.deleteResourcePolicy(TABLE_ARN, second, REGION));
        assertNull(service.deleteResourcePolicy(TABLE_ARN, null, REGION));
    }

    @Test
    void persistedOpaqueRevisionStillSupportsOptimisticUpdatesAfterReload() {
        String legacyRevision = "7b373bd0-2a86-4f01-bca2-12a19ddc551e";
        TableDefinition table = tables.get(REGION + "::Users").orElseThrow();
        table.setResourcePolicy(POLICY);
        table.setResourcePolicyRevisionId(legacyRevision);
        tables.put(REGION + "::Users", table);
        DynamoDbService reloaded = new DynamoDbService(tables);
        assertEquals(legacyRevision, reloaded.getResourcePolicy(TABLE_ARN, REGION).revisionId());
        assertEquals(legacyRevision, reloaded.putResourcePolicy(TABLE_ARN, POLICY, legacyRevision, REGION));
        String replacement = reloaded.putResourcePolicy(TABLE_ARN, "{}", legacyRevision, REGION);
        assertNotEquals(legacyRevision, replacement);
        assertTrue(Long.parseLong(replacement) >= 0);
        AwsException stale = assertThrows(AwsException.class,
                () -> reloaded.deleteResourcePolicy(TABLE_ARN, legacyRevision, REGION));
        assertEquals("PolicyNotFoundException", stale.getErrorCode());
        assertEquals(replacement, reloaded.getResourcePolicy(TABLE_ARN, REGION).revisionId());
        assertEquals(replacement, reloaded.deleteResourcePolicy(TABLE_ARN, replacement, REGION));
    }

    @Test
    void reorderedDocumentKeepsRevisionAcrossArnAndTableNameEntryPoints() {
        String first = service.putResourcePolicy(TABLE_ARN, "{\"a\":1,\"b\":2}", null, REGION);
        String reordered = "{\"b\":2,\"a\":1}";
        assertEquals(first, service.putResourcePolicy("Users", reordered,
                mapper.readTree(reordered), first, REGION));
        assertEquals(first, service.getResourcePolicy(TABLE_ARN, REGION).revisionId());
        assertEquals(first, service.deleteResourcePolicy("Users", first, REGION));
        assertNull(service.deleteResourcePolicy(TABLE_ARN, null, REGION));
    }

    @Test
    void arnEntryPointsRejectForeignOwnerRegionPartitionAndStream() {
        List<String> invalid = List.of(
                TABLE_ARN.replace("000000000000", "111111111111"),
                TABLE_ARN.replace("us-east-1", "us-west-2"),
                TABLE_ARN.replace("arn:aws:", "arn:aws-cn:"),
                TABLE_ARN + "/stream/2026-12-16T00:00:00.000");
        for (String arn : invalid) {
            AwsException put = assertThrows(AwsException.class,
                    () -> service.putResourcePolicy(arn, POLICY, null, REGION));
            AwsException get = assertThrows(AwsException.class,
                    () -> service.getResourcePolicy(arn, REGION));
            AwsException delete = assertThrows(AwsException.class,
                    () -> service.deleteResourcePolicy(arn, null, REGION));
            assertEquals("ValidationException", put.getErrorCode());
            assertEquals(put.getErrorCode(), get.getErrorCode());
            assertEquals(put.getErrorCode(), delete.getErrorCode());
            assertEquals(put.getMessage(), get.getMessage());
            assertEquals(put.getMessage(), delete.getMessage());
        }
    }

    @Test
    void rejectedArnApiUpdatesPreserveCurrentPolicy() {
        String first = service.putResourcePolicy(TABLE_ARN, POLICY, null, REGION);
        AwsException malformed = assertThrows(AwsException.class,
                () -> service.putResourcePolicy(TABLE_ARN, "[1]", first, REGION));
        assertEquals("ValidationException", malformed.getErrorCode());
        AwsException stale = assertThrows(AwsException.class,
                () -> service.putResourcePolicy(TABLE_ARN, "{}", "stale", REGION));
        assertEquals("PolicyNotFoundException", stale.getErrorCode());
        assertEquals(POLICY, service.getResourcePolicy(TABLE_ARN, REGION).policy());
        assertEquals(first, service.getResourcePolicy(TABLE_ARN, REGION).revisionId());
    }
}
