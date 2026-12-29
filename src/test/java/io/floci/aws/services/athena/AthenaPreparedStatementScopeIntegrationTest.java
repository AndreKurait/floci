package io.floci.aws.services.athena;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.response.Response;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.athena.AthenaClient;
import software.amazon.awssdk.services.athena.model.InvalidRequestException;
import software.amazon.awssdk.services.athena.model.PreparedStatement;
import software.amazon.awssdk.services.athena.model.ResourceNotFoundException;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.concurrent.atomic.AtomicLong;

import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.*;

@QuarkusTest
class AthenaPreparedStatementScopeIntegrationTest {
    private static final String REGION = "eu-west-2";
    private static final AtomicLong ACCOUNTS = new AtomicLong(741680900000L);
    private String account;
    private AthenaClient client;

    @BeforeAll
    static void configureJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void openClient() {
        account = Long.toString(ACCOUNTS.incrementAndGet());
        client = AwsTestClients.create(AthenaClient.builder(), account, Region.of(REGION));
    }

    @AfterEach
    void closeClient() {
        client.close();
    }

    @Test
    void flociPreparedChildDeletionPolicyRefusesNonrecursiveAndRecreatesEmpty() {
        client.createWorkGroup(r -> r.name("owned"));
        create(client, "owned", "saved", "original");
        assertTrue(client.listQueryExecutions(r -> r.workGroup("owned")).queryExecutionIds().isEmpty());
        assertThrows(InvalidRequestException.class, () -> client.deleteWorkGroup(r -> r.workGroup("owned")));
        assertThrows(InvalidRequestException.class, () -> client.deleteWorkGroup(r -> r.workGroup("owned").recursiveDeleteOption(false)));
        assertEquals("original", get(client, "owned", "saved").queryStatement());
        client.deleteWorkGroup(r -> r.workGroup("owned").recursiveDeleteOption(true));
        assertThrows(InvalidRequestException.class, () -> client.getWorkGroup(r -> r.workGroup("owned")));
        client.createWorkGroup(r -> r.name("owned"));
        assertThrows(ResourceNotFoundException.class, () -> get(client, "owned", "saved"));
        client.deleteWorkGroup(r -> r.workGroup("owned"));
        create(client, "primary", "saved", "primary");
        assertThrows(InvalidRequestException.class, () -> client.deleteWorkGroup(r -> r.workGroup("primary").recursiveDeleteOption(true)));
        assertEquals("primary", get(client, "primary", "saved").queryStatement());
        client.deletePreparedStatement(r -> r.workGroup("primary").statementName("saved"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"us-west-2", "cn-north-1", "us-gov-west-1", "eusc-de-east-1"})
    void accountRegionPartitionAndWorkGroupScopesHaveIndependentSameNamedStatements(String region) {
        client.createWorkGroup(r -> r.name("other"));
        create(client, "primary", "same", "original");
        create(client, "other", "same", "other group");
        try (AthenaClient otherAccount = AwsTestClients.create(AthenaClient.builder(), "741680999999", Region.of(REGION));
             AthenaClient otherRegion = AwsTestClients.create(AthenaClient.builder(), account, Region.of(region))) {
            assertThrows(ResourceNotFoundException.class, () -> get(otherAccount, "primary", "same"));
            assertThrows(ResourceNotFoundException.class, () -> get(otherRegion, "primary", "same"));
            create(otherAccount, "primary", "same", "other account");
            create(otherRegion, "primary", "same", "other region");
            assertEquals("original", get(client, "primary", "same").queryStatement());
            assertEquals("other group", get(client, "other", "same").queryStatement());
            assertEquals("other account", get(otherAccount, "primary", "same").queryStatement());
            assertEquals("other region", get(otherRegion, "primary", "same").queryStatement());
            otherAccount.deletePreparedStatement(r -> r.workGroup("primary").statementName("same"));
            otherRegion.deletePreparedStatement(r -> r.workGroup("primary").statementName("same"));
        }
        client.deleteWorkGroup(r -> r.workGroup("other").recursiveDeleteOption(true));
        client.deletePreparedStatement(r -> r.workGroup("primary").statementName("same"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"StatementName\":3}", "{\"StatementName\":null}", "{\"StatementName\":\"a\"}",
            "{\"QueryStatement\":[]}", "{\"QueryStatement\":null}", "{\"QueryStatement\":\"\"}",
            "{\"Description\":{}}", "{\"Description\":\"\"}", "{\"WorkGroup\":1}", "{\"WorkGroup\":\"bad group\"}"})
    void invalidRequestTypesAndShapesCannotMutateAnExistingStatement(String override) throws Exception {
        create(client, "primary", "saved", "original");
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        ObjectNode body = mapper.createObjectNode().put("WorkGroup", "primary").put("StatementName", "saved")
                .put("QueryStatement", "changed");
        body.setAll((ObjectNode) mapper.readTree(override));
        raw("UpdatePreparedStatement", body.toString()).then().statusCode(400);
        assertEquals("original", get(client, "primary", "saved").queryStatement());
        client.deletePreparedStatement(r -> r.workGroup("primary").statementName("saved"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"WorkGroup\":\"primary\",\"PreparedStatementNames\":null}",
            "{\"WorkGroup\":\"primary\",\"PreparedStatementNames\":\"saved\"}",
            "{\"WorkGroup\":\"primary\",\"PreparedStatementNames\":[\"saved\",1]}",
            "{\"WorkGroup\":\"primary\",\"PreparedStatementNames\":[\"saved\",null]}"})
    void batchRejectsMissingAndWronglyTypedNames(String body) {
        raw("BatchGetPreparedStatement", body).then().statusCode(400);
    }



    private Response raw(String action, String body) {
        return given().header("X-Amz-Target", "AmazonAthena." + action)
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + account
                        + "/20261112/" + REGION + "/athena/aws4_request, SignedHeaders=host, Signature=test")
                .contentType("application/x-amz-json-1.1").body(body).post("/");
    }

    private static void create(AthenaClient client, String group, String name, String query) {
        client.createPreparedStatement(r -> r.workGroup(group).statementName(name).queryStatement(query));
    }

    private static PreparedStatement get(AthenaClient client, String group, String name) {
        return client.getPreparedStatement(r -> r.workGroup(group).statementName(name)).preparedStatement();
    }
}
