package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsQueryDefinitionService;
import io.floci.aws.services.cloudwatch.logs.model.QueryDefinition;
import io.floci.aws.services.cloudwatch.logs.model.QueryDefinition.QueryParameter;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::Logs::QueryDefinition} against a real in-memory CloudWatch Logs service. */
class LogsQueryDefinitionCfnProvisionerTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String TYPE = "AWS::Logs::QueryDefinition";
    private static final String FULL = """
            {"Name":"errors","QueryString":"filter @message like {{word}}","LogGroupNames":["app","web"],
             "QueryLanguage":"CWLI","Parameters":[{"Name":"word","DefaultValue":"ERROR","Description":"d"}]}""";

    private final CloudWatchLogsQueryDefinitionService definitions = new CloudWatchLogsQueryDefinitionService(
            new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT));
    private final LogsQueryDefinitionCfnProvisioner provisioner = new LogsQueryDefinitionCfnProvisioner(definitions);

    private StackResource create(JsonNode props) {
        return ProvisionContexts.provisionCreate(provisioner, TYPE, props.toString());
    }

    private List<QueryDefinition> held() {
        return definitions.describeQueryDefinitions(null, null, null, null, REGION).items();
    }

    @Test
    void theRefIsTheIdAndEveryPropertyReachesTheDefinition() {
        StackResource created = create(ProvisionContexts.json(FULL));

        QueryDefinition held = held().getFirst();
        String id = held.queryDefinitionId();
        assertEquals(id, created.getPhysicalId());
        assertEquals(Map.of("QueryDefinitionId", id), created.getAttributes());
        assertEquals(new QueryDefinition(id, "errors", "filter @message like {{word}}", List.of("app", "web"), "CWLI",
                List.of(new QueryParameter("word", "ERROR", "d")), held.lastModified(), null), held);
        provisioner.delete(created, REGION);
        assertEquals(List.of(), held());
        provisioner.delete(created, REGION);
    }

    @ParameterizedTest
    @ValueSource(strings = {"Name", "QueryString"})
    void aRequiredPropertyIsRefusedByName(String required) {
        ObjectNode props = (ObjectNode) ProvisionContexts.json(FULL);
        props.remove(required);

        AwsRefusals.assertRefused("InvalidRequest", "Model validation failed (#: required key [" + required
                + "] not found)", () -> create(props));
        assertEquals(List.of(), held());
    }

    @Test
    void aNameTheSchemaRefusesMakesNothing() {
        AwsRefusals.assertRefused("InvalidRequest",
                "Model validation failed (#/Name: expected maxLength: 255, actual: 256)",
                () -> create(((ObjectNode) ProvisionContexts.json(FULL)).put("Name", "n".repeat(256))));
        assertEquals(List.of(), held());
    }

    /** PutQueryDefinition would change the definition of the ID it is given, which a template cannot name. */
    @Test
    void aTemplateThatSetsTheReadOnlyIdChangesNoDefinition() {
        create(ProvisionContexts.json(FULL));
        QueryDefinition other = held().getFirst();
        ObjectNode naming = ((ObjectNode) ProvisionContexts.json(FULL)).put("Name", "mine")
                .put("QueryDefinitionId", other.queryDefinitionId());

        AwsRefusals.assertRefused("InvalidRequest",
                "QueryDefinitionId is a ReadOnly property which cannot be specified in the template",
                () -> create(naming));
        assertEquals(List.of(other), held());
    }

    @Test
    void aNumberIsTheTextItIsWrittenAs() {
        create(ProvisionContexts.json("""
                {"Name":7,"QueryString":"fields @message","Parameters":[{"Name":"limit","DefaultValue":100}]}"""));

        assertEquals("7", held().getFirst().name());
        assertEquals(List.of(new QueryParameter("limit", "100", null)), held().getFirst().parameters());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDroppedPropertyIsGoneAndARollbackPutsItBack(boolean committed) {
        StackResource created = create(ProvisionContexts.json(FULL));
        QueryDefinition before = held().getFirst();

        StackResource updated = ProvisionContexts.updated(provisioner, created, ProvisionContexts.json(FULL),
                ProvisionContexts.json("{\"Name\":\"all\",\"QueryString\":\"fields @message\"}"));

        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        QueryDefinition after = held().getFirst();
        assertEquals(new QueryDefinition(before.queryDefinitionId(), "all", "fields @message", List.of(), "CWLI",
                List.of(), after.lastModified(), null), after);
        ProvisionContexts.settle(provisioner, updated, committed);
        assertEquals(List.of(committed ? after : before), held());
    }

    @Test
    void aDefinitionDeletedOutsideTheStackIsNotFound() {
        StackResource created = create(ProvisionContexts.json(FULL));
        definitions.deleteQueryDefinition(created.getPhysicalId(), REGION);

        StackResource updated = ProvisionContexts.updated(provisioner, created, ProvisionContexts.json(FULL),
                ProvisionContexts.json("{\"Name\":\"all\",\"QueryString\":\"fields @message\"}"));

        assertEquals("Resource of type '" + TYPE + "' with identifier '" + created.getPhysicalId()
                + "' was not found.", updated.getStatusReason());
        assertEquals(List.of(), held());
    }

    @Test
    void aStubGetsADefinitionAndARollbackLeavesTheStub() {
        StackResource stub = ProvisionContexts.stub(TYPE, "Query");
        String id = stub.getPhysicalId();

        StackResource updated = ProvisionContexts.updated(provisioner, stub, ProvisionContexts.json(FULL),
                ProvisionContexts.json(FULL));

        assertEquals(held().getFirst().queryDefinitionId(), updated.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals(id, updated.getPhysicalId());
        assertEquals(List.of(), held());
    }
}
