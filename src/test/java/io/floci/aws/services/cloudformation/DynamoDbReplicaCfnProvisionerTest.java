package io.floci.aws.services.cloudformation;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.dynamodb.DynamoDbService;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;

import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

class DynamoDbReplicaCfnProvisionerTest {

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private DynamoDbService dynamoDbService;
    private CfnResourceDispatcher provisioner;

    @BeforeEach
    void setUp() {
        dynamoDbService = mock(DynamoDbService.class);
        provisioner = CfnProvisionerFixture.builder()
                .dynamoDb(dynamoDbService)
                .objectMapper(mapper)
                .build();
    }

    @Test
    void changingReplicaRegionFailsWithoutOverwritingPhysicalIdWhenOldRemovalFails() throws Exception {
        Set<String> replicas = new HashSet<>(Set.of("us-west-2"));
        when(dynamoDbService.applyReplicaUpdates(
                eq("global-table"), anyList(), anyList(), eq("us-east-1")))
                .thenAnswer(invocation -> {
                    List<String> additions = invocation.getArgument(1);
                    List<String> removals = invocation.getArgument(2);
                    if (removals.contains("us-west-2")) {
                        throw new AwsException("InternalError", "simulated removal failure", 500);
                    }
                    replicas.removeAll(removals);
                    replicas.addAll(additions);
                    return null;
                });

        StackResource resource = provisioner.provision(
                "Replica", "Custom::DynamoDBReplica",
                mapper.readTree("""
                        {"TableName":"global-table","Region":"eu-west-1"}
                        """),
                engine(), "us-east-1", "000000000000", "my-stack", "global-table-us-west-2",
                Map.of("TableName", "global-table", "__FlociDynamoDbReplicaRegion", "us-west-2"));

        assertEquals("CREATE_FAILED", resource.getStatus());
        assertEquals("simulated removal failure", resource.getStatusReason());
        assertEquals("global-table-us-west-2", resource.getPhysicalId());
        assertEquals(Set.of("us-west-2"), replicas);
        verify(dynamoDbService).applyReplicaUpdates(
                "global-table", List.of("eu-west-1"), List.of("us-west-2"), "us-east-1");
        verifyNoMoreInteractions(dynamoDbService);
    }

    @Test
    void usesCdkPhysicalIdAndPersistsReplicaDeleteProperties() throws Exception {
        StackResource resource = provisioner.provision(
                "Replica", "Custom::DynamoDBReplica",
                mapper.readTree("""
                        {"TableName":"global-table","Region":"us-west-2","SkipReplicaDeletion":false}
                        """),
                engine(), "us-east-1", "000000000000", "my-stack");

        assertEquals("CREATE_COMPLETE", resource.getStatus());
        assertEquals("global-table-us-west-2", resource.getPhysicalId());
        assertEquals("global-table", resource.getAttributes().get("TableName"));
        assertEquals("us-west-2", resource.getAttributes().get("__FlociDynamoDbReplicaRegion"));
        assertEquals("false", resource.getAttributes().get("__FlociDynamoDbReplicaSkipDeletion"));
        verify(dynamoDbService).applyReplicaUpdates(
                "global-table", List.of("us-west-2"), List.of(), "us-east-1");
        verifyNoMoreInteractions(dynamoDbService);
    }

    @Test
    void deleteKeepsReplicaWhenSkipReplicaDeletionIsTrue() throws Exception {
        StackResource resource = provisioner.provision(
                "Replica", "Custom::DynamoDBReplica",
                mapper.readTree("""
                        {"TableName":"global-table","Region":"us-west-2","SkipReplicaDeletion":true}
                        """),
                engine(), "us-east-1", "000000000000", "my-stack");

        provisioner.delete(resource, "us-east-1");

        verify(dynamoDbService).applyReplicaUpdates(
                "global-table", List.of("us-west-2"), List.of(), "us-east-1");
        verifyNoMoreInteractions(dynamoDbService);
    }

    /**
     * An update is refused before the first of its changes, here the table's tags. A new table is there by then, as on
     * AWS, and goes again.
     */
    @Test
    void aGlobalTableStaysAsItWasWhenItsReplicaIsRefused() throws Exception {
        provisioner = CfnProvisionerFixture.builder().dynamoDb(dynamoDbService).objectMapper(mapper)
                .access(CfnResourceAccesses.enforcing(policyOf(Stream.of(
                                "CreateTable", "UpdateTable", "TagResource", "DeleteTable")
                        .map(action -> statement("Allow", "dynamodb:" + action,
                                "arn:aws:dynamodb:us-east-1:000000000000:table/orders"))
                        .collect(Collectors.joining(","))))).build();
        String template = "{\"TableName\":\"orders\",\"Replicas\":[{\"Region\":\"us-east-1\"%s}%s]}";
        String added = template.formatted(",\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]",
                ",{\"Region\":\"eu-west-1\"}");

        TableDefinition table = new TableDefinition();
        table.setTableName("orders");
        table.setTableArn("arn:aws:dynamodb:us-east-1:000000000000:table/orders");
        when(dynamoDbService.describeTable("orders", "us-east-1")).thenReturn(table);
        assertReplicaRefused(provisioner.provision("Orders", "AWS::DynamoDB::GlobalTable", mapper.readTree(added),
                engine(), "us-east-1", "000000000000", "my-stack", "orders", Map.of(), event -> { },
                mapper.readTree(template.formatted("", ""))));
        verify(dynamoDbService, atLeastOnce()).describeTable("orders", "us-east-1");
        verifyNoMoreInteractions(dynamoDbService);

        when(dynamoDbService.describeTable("orders", "us-east-1"))
                .thenThrow(new AwsException("ResourceNotFoundException", "Requested resource not found", 400));
        when(dynamoDbService.createTable(eq("orders"), anyList(), anyList(), any(), any(), anyList(), anyList(),
                eq("us-east-1"))).thenReturn(table);
        assertReplicaRefused(create(added));
        verify(dynamoDbService).deleteCreated(table, "us-east-1");
        verify(dynamoDbService, never()).applyReplicaUpdates(anyString(), anyList(), anyList(), anyString());
    }

    /** The record says which tags the stack gave the table, for an update that has to leave the others. */
    @Test
    void aGlobalTableMadeAgainRecordsTheTagsItIsGiven() throws Exception {
        TableDefinition table = new TableDefinition();
        table.setTableName("orders");
        table.setTableArn("arn:aws:dynamodb:us-east-1:000000000000:table/orders");
        AtomicBoolean made = new AtomicBoolean();
        when(dynamoDbService.describeTable("orders", "us-east-1")).thenAnswer(call -> {
            if (!made.get()) {
                throw new AwsException("ResourceNotFoundException", "Requested resource not found", 400);
            }
            return table;
        });
        when(dynamoDbService.createTable(eq("orders"), anyList(), anyList(), any(), any(), anyList(), anyList(),
                eq("us-east-1"))).thenAnswer(call -> {
                    made.set(true);
                    return table;
                });
        String template = "{\"TableName\":\"orders\",\"Replicas\":[{\"Region\":\"us-east-1\","
                + "\"Tags\":[{\"Key\":\"%s\",\"Value\":\"red\"}]}]}";

        StackResource again = provisioner.provision("Orders", "AWS::DynamoDB::GlobalTable",
                mapper.readTree(template.formatted("team")), engine(), "us-east-1", "000000000000", "my-stack",
                "orders", Map.of("__FlociMovedTagKeys", "[\"former\"]"), event -> { },
                mapper.readTree(template.formatted("former")));

        assertEquals("CREATE_COMPLETE", again.getStatus(), again.getStatusReason());
        assertEquals("[\"team\"]", again.getAttributes().get("__FlociMovedTagKeys"));
    }

    /** An earlier image took the two properties of any value and ignored them. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            "TableType":"Regional",| ,"DisassociationProtectionEnabled":false |,{"Region":"us-west-2"}| us-west-2
            "TableType":"Other",| ,"DisassociationProtectionEnabled":"other" |,{"Region":"us-west-2"}| us-west-2
            ``| ,"DisassociationProtectionEnabled":false |``|
            """)
    void anUpdateLeavesTheMembershipThatTheTemplateHadBefore(String tableType, String protection, String other,
                                                              String region) throws Exception {
        TableDefinition table = new TableDefinition();
        table.setTableName("orders");
        table.setTableArn("arn:aws:dynamodb:us-east-1:000000000000:table/orders");
        if (region != null) {
            table.setGlobalTableHomeRegion("us-east-1");
            table.setReplicaRegions(List.of(region));
        }
        when(dynamoDbService.describeTable("orders", "us-east-1")).thenReturn(table);
        String former = "{\"TableName\":\"orders\"," + tableType + "\"Replicas\":[{\"Region\":\"us-east-1\"" + protection
                + "}" + other + "]}";

        StackResource updated = provisioner.provision("Orders", "AWS::DynamoDB::GlobalTable",
                mapper.readTree(former.replace("\"us-east-1\"",
                        "\"us-east-1\",\"Tags\":[{\"Key\":\"team\",\"Value\":\"red\"}]")),
                engine(), "us-east-1", "000000000000", "my-stack", "orders", Map.of(), event -> { },
                mapper.readTree(former));

        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        verify(dynamoDbService).tagResource(anyString(), any(), eq("us-east-1"));
        verify(dynamoDbService, never()).disassociateReplica(anyString(), anyString());
        verify(dynamoDbService, never()).setDisassociationProtection(anyString(), anyBoolean(), anyString());
    }

    private StackResource create(String template) throws Exception {
        return provisioner.provision("Orders", "AWS::DynamoDB::GlobalTable", mapper.readTree(template), engine(),
                "us-east-1", "000000000000", "my-stack");
    }

    private void assertReplicaRefused(StackResource resource) {
        assertEquals("AccessDenied", resource.getErrorCode());
        assertTrue(resource.getStatusReason().contains("dynamodb:CreateTableReplica on resource: "
                + "arn:aws:dynamodb:eu-west-1:000000000000:table/orders"), resource.getStatusReason());
    }

    private CloudFormationTemplateEngine engine() {
        return new CloudFormationTemplateEngine("000000000000", "us-east-1", "my-stack",
                "stack/id", Map.of(), Map.of(), Map.of(), Map.of(), Map.of(), mapper,
                (Function<String, String>) name -> null);
    }
}
