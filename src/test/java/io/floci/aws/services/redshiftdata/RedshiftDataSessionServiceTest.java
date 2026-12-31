package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.common.jdbc.JdbcConnections;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamService;
import org.h2.Driver;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static io.floci.aws.testing.TestCallers.SIGNER;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.*;

class RedshiftDataSessionServiceTest {

    private static final String ROLE = "arn:aws:iam::000000000000:role/service/TaskRole";

    @Test
    void sessionOnlyRequestsShareTemporaryTablesAndReportSessionMetadata() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ObjectNode created = fixture.service.executeStatement(fixture.request(
                    "CREATE LOCAL TEMPORARY TABLE staging(id integer)").put("SessionKeepAliveSeconds", 60),
                            "us-east-1", SIGNER);
            assertTrue(created.path("SessionId").isString(), "A retained session must have an id");
            String session = created.path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO staging VALUES (42)"), "us-east-1",
                    SIGNER);
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT id FROM staging"),
                    "us-east-1", SIGNER);
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", query.path("Id").asString()));

            assertEquals("FINISHED", described.path("Status").asString(), described.toString());
            assertEquals(session, described.path("SessionId").asString());
            ObjectNode result = fixture.service.getStatementResult(fixture.mapper.createObjectNode().put("Id", query.path("Id").asString()));
            assertEquals(42, result.path("Records").get(0).get(0).path("longValue").asInt());
            assertEquals(session, fixture.service.listStatements(fixture.mapper.createObjectNode())
                    .path("Statements").get(0).path("SessionId").asString());
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void batchAndSingleStatementCanShareOneSession() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ObjectNode request = fixture.request("unused").put("SessionKeepAliveSeconds", 60);
            request.remove("Sql");
            request.putArray("Sqls").add("CREATE LOCAL TEMPORARY TABLE staging(id integer)")
                    .add("INSERT INTO staging VALUES (7)");
            ObjectNode batch = fixture.service.batchExecuteStatement(request, "us-east-1", SIGNER);
            String session = batch.path("SessionId").asString();
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT id FROM staging"),
                    "us-east-1", SIGNER);
            ObjectNode result = fixture.service.getStatementResult(fixture.mapper.createObjectNode().put("Id", query.path("Id").asString()));

            assertEquals(7, result.path("Records").get(0).get(0).path("longValue").asInt());
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void clientTokenRetryKeepsTheOriginalSessionAndExecutesOnce() throws Exception {
        try (Fixture fixture = new Fixture()) {
            ObjectNode request = fixture.request("CREATE LOCAL TEMPORARY TABLE staging(id integer)")
                    .put("SessionKeepAliveSeconds", 60).put("ClientToken", "retained-session");
            ObjectNode first = fixture.service.executeStatement(request, "us-east-1", SIGNER);
            ObjectNode retry = fixture.service.executeStatement(request, "us-east-1", SIGNER);

            assertTrue(first.path("SessionId").isString());
            assertEquals(first.path("SessionId"), retry.path("SessionId"));
            assertEquals(first.path("Id"), retry.path("Id"));
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void explicitTransactionCanBeRolledBackAcrossCalls() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1", SIGNER);
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (1)"), "us-east-1",
                    SIGNER);
            assertEquals(0, fixture.count("changes"));
            fixture.service.executeStatement(fixture.reuse(session, "ROLLBACK"), "us-east-1", SIGNER);
            assertEquals(0, fixture.count("changes"));
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN TRANSACTION"), "us-east-1", SIGNER);
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (2)"), "us-east-1",
                    SIGNER);
            fixture.service.executeStatement(fixture.reuse(session, "COMMIT"), "us-east-1", SIGNER);
            assertEquals(1, fixture.count("changes"));
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1", SIGNER);
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (3)"), "us-east-1",
                    SIGNER);
            ObjectNode batch = fixture.reuse(session, "unused");
            batch.remove("Sql");
            batch.putArray("Sqls").add("INSERT INTO changes VALUES (4)");
            fixture.service.batchExecuteStatement(batch, "us-east-1", SIGNER);
            assertEquals(3, fixture.count("changes"));
        }
    }

    @Test
    void failedExplicitTransactionCannotAccidentallyCommitLaterStatements() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN -- keep this transaction open"),
                    "us-east-1", SIGNER);
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (1)"), "us-east-1",
                    SIGNER);
            assertEquals(0, fixture.count("changes"));
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO missing_table VALUES (2)"),
                    "us-east-1", SIGNER);
            ObjectNode later = fixture.service.executeStatement(fixture.reuse(session,
                    "INSERT INTO changes VALUES (3)"), "us-east-1", SIGNER);
            assertEquals("FAILED", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", later.path("Id").asString())).path("Status").asString());
            ObjectNode batch = fixture.reuse(session, "unused");
            batch.remove("Sql");
            batch.putArray("Sqls").add("INSERT INTO changes VALUES (9)");
            String batchId = fixture.service.batchExecuteStatement(batch, "us-east-1", SIGNER).path("Id").asString();
            assertEquals("FAILED", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", batchId)).path("Status").asString());
            fixture.service.executeStatement(fixture.reuse(session, "ROLLBACK"), "us-east-1", SIGNER);
            assertEquals(0, fixture.count("changes"));
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (4)"), "us-east-1",
                    SIGNER);
            assertEquals(1, fixture.count("changes"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void connectionFailureRetiresTheSessionWithoutReportingCancellation(boolean batch) throws Exception {
        try (Fixture fixture = new Fixture()) {
            Connection connection = spy(JdbcConnections.open(fixture.url));
            doThrow(new SQLException("broken connection", "08006")).when(connection).prepareStatement("SELECT broken");
            when(fixture.factory.open(any())).thenReturn(connection);
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            ObjectNode request = fixture.reuse(session, "SELECT broken");
            if (batch) {
                request.remove("Sql");
                request.putArray("Sqls").add("SELECT broken");
            }
            String failed = (batch ? fixture.service.batchExecuteStatement(request, "us-east-1", SIGNER)
                    : fixture.service.executeStatement(request, "us-east-1", SIGNER)).path("Id").asString();
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", failed));
            assertEquals("FAILED", described.path("Status").asString());
            assertTrue(connection.isClosed());
            assertThrows(AwsException.class, () ->
                    fixture.service.executeStatement(fixture.reuse(session, "SELECT 2"), "us-east-1", SIGNER));
        }
    }

    @Test
    void unsupportedTransactionModesFailInsteadOfSilentlyCommitting() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            for (String sql : new String[]{"BEGIN ISOLATION LEVEL SERIALIZABLE", "START TRANSACTION READ ONLY", "COMMIT AND CHAIN"}) {
                ObjectNode response = fixture.service.executeStatement(fixture.reuse(session, sql), "us-east-1",
                        SIGNER);
                ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", response.path("Id").asString()));
                assertEquals("FAILED", described.path("Status").asString());
                assertTrue(described.path("Error").asString().contains("not supported"));
            }
        }
    }

    @Test
    void failedBatchRollsBackWithoutClosingTheReusableConnection() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE LOCAL TEMPORARY TABLE staging(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            ObjectNode batch = fixture.reuse(session, "unused");
            batch.remove("Sql");
            batch.putArray("Sqls").add("INSERT INTO staging VALUES (42)").add("INSERT INTO missing_table VALUES (1)");
            String id = fixture.service.batchExecuteStatement(batch, "us-east-1", SIGNER).path("Id").asString();
            assertEquals("FAILED", fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id))
                    .path("Status").asString());
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT COUNT(*) FROM staging"),
                    "us-east-1", SIGNER);
            ObjectNode result = fixture.service.getStatementResult(fixture.mapper.createObjectNode().put("Id", query.path("Id").asString()));
            assertEquals(0, result.path("Records").get(0).get(0).path("longValue").asInt());
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void anAutoCommitBatchRefusesVacuumInTheSessionsOpenTransaction() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1", SIGNER);
            ObjectNode batch = fixture.reuse(session, "unused").put("ExecutionMode", "AUTO_COMMIT");
            batch.remove("Sql");
            batch.putArray("Sqls").add("VACUUM").add("SELECT 2");
            String id = fixture.service.batchExecuteStatement(batch, "us-east-1", SIGNER).path("Id").asString();
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id));
            assertEquals("Failed SubQueries: [1]", described.path("Error").asString());
            assertEquals("Statement cannot run inside a transaction block",
                    described.path("SubStatements").get(0).path("Error").asString());
        }
    }

    @Test
    void theFirstEntryOfAnAutoCommitBatchCommitsTheSessionsOpenTransaction() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("CREATE LOCAL TEMPORARY TABLE staging(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1", SIGNER);
            fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO staging VALUES (1)"), "us-east-1", SIGNER);
            ObjectNode batch = fixture.reuse(session, "unused").put("ExecutionMode", "AUTO_COMMIT");
            batch.remove("Sql");
            batch.putArray("Sqls").add("INSERT INTO staging VALUES (2)").add("INSERT INTO missing_table VALUES (3)")
                    .add("INSERT INTO staging VALUES (4)");
            fixture.service.batchExecuteStatement(batch, "us-east-1", SIGNER);
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT COUNT(*) FROM staging"), "us-east-1", SIGNER);
            ObjectNode result = fixture.service.getStatementResult(fixture.mapper.createObjectNode().put("Id", query.path("Id").asString()));
            assertEquals(3, result.path("Records").get(0).get(0).path("longValue").asInt());
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void explicitSessionTerminationStillAllowsIdempotentReplay() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            ObjectNode request = fixture.reuse(session, "SELECT 2").put("SessionKeepAliveSeconds", 0).put("ClientToken", "last");
            ObjectNode first = fixture.service.executeStatement(request, "us-east-1", SIGNER);
            ObjectNode retry = fixture.service.executeStatement(request, "us-east-1", SIGNER);
            assertEquals(first.path("Id"), retry.path("Id"));
            AwsException gone = assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                    fixture.reuse(session, "SELECT 3"), "us-east-1", SIGNER));
            assertEquals("ResourceNotFoundException", gone.getErrorCode());
        }
    }

    @Test
    void busySessionRejectsNewQueriesButAllowsClientTokenRetriesAndQueuedCancellation() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            CountDownLatch started = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            for (int n = 0; n < 2; n++) {
                fixture.executor.submit("000000000000", "us-east-1", "block-" + n, execution -> {
                    started.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException expected) {
                        Thread.currentThread().interrupt();
                    }
                });
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                ObjectNode request = fixture.reuse(session, "SELECT 2").put("ClientToken", "queued");
                request.remove("WaitTimeSeconds");
                ObjectNode queued = fixture.service.executeStatement(request, "us-east-1", SIGNER);
                assertEquals(queued.path("Id"), fixture.service.executeStatement(request, "us-east-1", SIGNER)
                        .path("Id"));
                AwsException busy = assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                        fixture.reuse(session, "SELECT 3"), "us-east-1", SIGNER));
                assertEquals("ValidationException", busy.getErrorCode());
                assertTrue(fixture.service.cancelStatement(fixture.mapper.createObjectNode()
                        .put("Id", queued.path("Id").asString())).path("Status").asBoolean());
            } finally {
                release.countDown();
            }
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT 4"), "us-east-1",
                    SIGNER);
            assertEquals("FINISHED", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", query.path("Id").asString())).path("Status").asString());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void serverlessSessionAcceptsBothNamesAndArnsWithoutChangingItsTarget(boolean startWithArn) throws Exception {
        try (Fixture fixture = new Fixture()) {
            String arn = "arn:aws:redshift-serverless:us-east-1:000000000000:workgroup/12345678-1234-1234-1234-123456789012";
            String name = "analytics";
            RedshiftDataResourceResolver.DatabaseTarget target = new RedshiftDataResourceResolver.DatabaseTarget(
                    arn, "localhost", 5439, "dev", "admin", "password", null, null, "admin", name);
            doReturn(target).when(fixture.resolver).resolve(any(), any(), any(), any());
            ObjectNode create = fixture.mapper.createObjectNode().put("Database", "dev")
                    .put("WorkgroupName", startWithArn ? arn : name)
                    .put("Sql", "CREATE LOCAL TEMPORARY TABLE staging(id integer)")
                    .put("WaitTimeSeconds", 5).put("SessionKeepAliveSeconds", 60);
            String session = fixture.service.executeStatement(create, "us-east-1", SIGNER).path("SessionId").asString();

            // A different spelling of the same workgroup must retain the existing connection and its local state.
            ObjectNode batch = fixture.reuse(session, "unused").put("WorkgroupName", startWithArn ? name : arn);
            batch.remove("Sql");
            batch.putArray("Sqls").add("INSERT INTO staging VALUES (42)");
            ObjectNode inserted = fixture.service.batchExecuteStatement(batch, "us-east-1", SIGNER);
            assertEquals(session, inserted.path("SessionId").asString());

            for (String mismatched : List.of("another-workgroup",
                    arn.replace("000000000000", "111111111111"),
                    arn.replace("us-east-1", "us-west-2"),
                    arn.replace("12345678-1234-1234-1234-123456789012", "87654321-1234-1234-1234-123456789012"))) {
                AwsException error = assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                        fixture.reuse(session, "INSERT INTO staging VALUES (99)").put("WorkgroupName", mismatched),
                        "us-east-1", SIGNER));
                assertEquals("ValidationException", error.getErrorCode());
            }
            AwsException wrongDatabase = assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                    fixture.reuse(session, "INSERT INTO staging VALUES (99)").put("WorkgroupName", name)
                            .put("Database", "other"), "us-east-1", SIGNER));
            assertEquals("ValidationException", wrongDatabase.getErrorCode());
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT id FROM staging")
                    .put("WorkgroupName", startWithArn ? name : arn), "us-east-1", SIGNER);
            ObjectNode result = fixture.service.getStatementResult(fixture.mapper.createObjectNode().put("Id", query.path("Id").asString()));
            assertEquals(1, result.path("TotalNumRows").asInt());
            assertEquals(42, result.path("Records").get(0).get(0).path("longValue").asInt());
            verify(fixture.resolver).resolve(any(), any(), any(), any());
            verify(fixture.factory).open(target);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"omitted", "null", "", " "})
    void provisionedSessionRejectsClusterArnAsWorkgroup(String initialField) throws Exception {
        try (Fixture fixture = new Fixture()) {
            ObjectNode create = fixture.request("CREATE LOCAL TEMPORARY TABLE staging(id integer)")
                    .put("SessionKeepAliveSeconds", 60);
            if ("null".equals(initialField)) {
                create.putNull("WorkgroupName");
            } else if (!"omitted".equals(initialField)) {
                create.put("WorkgroupName", initialField);
            }
            String session = fixture.service.executeStatement(create, "us-east-1", SIGNER).path("SessionId").asString();
            String clusterArn = "arn:aws:redshift:us-east-1:000000000000:cluster:warehouse";
            ObjectNode single = fixture.reuse(session, "INSERT INTO staging VALUES (99)")
                    .put("WorkgroupName", clusterArn);
            ObjectNode batch = fixture.reuse(session, "unused").put("WorkgroupName", clusterArn);
            batch.remove("Sql");
            batch.putArray("Sqls").add("INSERT INTO staging VALUES (99)");
            assertAll(
                    () -> assertEquals("ValidationException", assertThrows(AwsException.class,
                            () -> fixture.service.executeStatement(single, "us-east-1", SIGNER)).getErrorCode()),
                    () -> assertEquals("ValidationException", assertThrows(AwsException.class,
                            () -> fixture.service.batchExecuteStatement(batch, "us-east-1", SIGNER)).getErrorCode()));
            ObjectNode query = fixture.service.executeStatement(fixture.reuse(session, "SELECT COUNT(*) FROM staging"), "us-east-1", SIGNER);
            ObjectNode result = fixture.service.getStatementResult(fixture.mapper.createObjectNode().put("Id", query.path("Id").asString()));
            assertEquals(0, result.path("Records").get(0).get(0).path("longValue").asInt());
        }
    }

    @Test
    void mismatchedTargetsAndResetSessionsAreRejected() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            for (String field : new String[]{"Database", "DbUser", "ClusterIdentifier", "WorkgroupName", "SecretArn"}) {
                assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                        fixture.reuse(session, "SELECT 2").put(field, "different"), "us-east-1", SIGNER));
            }
            fixture.service.clear();
            assertThrows(AwsException.class, () ->
                    fixture.service.executeStatement(fixture.reuse(session, "SELECT 2"), "us-east-1", SIGNER));
        }
    }

    @Test
    void fullExecutorQueueDoesNotLeaveTheSessionBusy() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            CountDownLatch started = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            List<RedshiftDataExecution> executions = new ArrayList<>();
            for (int n = 0; n < 2; n++) {
                executions.add(fixture.executor.submit("000000000000", "us-east-1", "block-" + n, execution -> {
                    started.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException expected) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                for (int n = 0; n < 8; n++) {
                    executions.add(fixture.executor.submit("000000000000", "us-east-1", "queued-" + n, execution -> { }));
                }
                AwsException full = assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                        fixture.reuse(session, "SELECT 2"), "us-east-1", SIGNER));
                assertEquals("ActiveStatementsExceededException", full.getErrorCode());
            } finally {
                release.countDown();
            }
            for (RedshiftDataExecution execution : executions) {
                execution.await(Duration.ofSeconds(5));
                assertTrue(execution.isDone());
            }
            String query = fixture.service.executeStatement(fixture.reuse(session, "SELECT 3"), "us-east-1", SIGNER)
                    .path("Id").asString();
            assertEquals("FINISHED", fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", query)).path("Status").asString());
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void rejectedAdmissionReleasesAnExistingSessionWithoutOpeningAnotherConnection() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            doThrow(new IllegalStateException("statement storage unavailable")).when(fixture.statements)
                    .putForAccount(any(), any());
            assertThrows(IllegalStateException.class, () -> fixture.service.executeStatement(
                    fixture.reuse(session, "SELECT 2"), "us-east-1", SIGNER));
            doCallRealMethod().when(fixture.statements).putForAccount(any(), any());
            doThrow(new IllegalStateException("receipt storage unavailable")).when(fixture.receipts).put(any(), any(), any());
            assertThrows(IllegalStateException.class, () -> fixture.service.executeStatement(
                    fixture.reuse(session, "SELECT 2").put("ClientToken", "rejected"), "us-east-1", SIGNER));
            doCallRealMethod().when(fixture.receipts).put(any(), any(), any());
            ObjectNode retried = fixture.service.executeStatement(fixture.reuse(session, "SELECT 2")
                    .put("ClientToken", "rejected"), "us-east-1", SIGNER);
            assertEquals("FINISHED", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", retried.path("Id").asString())).path("Status").asString());
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void receiptReplaysAfterLosingLiveSessionsAndEvictingStatementResults() throws Exception {
        try (Fixture fixture = new Fixture()) {
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            ObjectNode request = fixture.reuse(session, "SELECT 2").put("ClientToken", "restart-replay");
            ObjectNode first = fixture.service.executeStatement(request, "us-east-1", SIGNER);
            fixture.statements.deleteForAccount("000000000000", first.path("Id").asString());
            RedshiftDataService restarted = new RedshiftDataService(fixture.resolver, fixture.factory, fixture.statements,
                    fixture.mapper, null, fixture.executor, null, null, null, fixture.receipts);

            ObjectNode replay = restarted.executeStatement(request, "us-east-1", SIGNER);
            assertEquals(first.path("Id"), replay.path("Id"));
            assertEquals(first.path("SessionId"), replay.path("SessionId"));
            verify(fixture.factory).open(any());
        }
    }

    @Test
    void uncheckedFailureAfterSqlExecutionAbortsTheExplicitTransaction() throws Exception {
        try (Fixture fixture = new Fixture()) {
            Connection connection = spy(JdbcConnections.open(fixture.url));
            when(fixture.factory.open(any())).thenReturn(connection);
            String session = fixture.service.executeStatement(fixture.request("CREATE TABLE changes(id integer)")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            PreparedStatement insert = spy(connection.prepareStatement("INSERT INTO changes VALUES (1)"));
            doAnswer(invocation -> {
                invocation.callRealMethod();
                throw new IllegalStateException("result conversion failed");
            }).when(insert).execute();
            doReturn(insert).when(connection).prepareStatement("INSERT INTO changes VALUES (1)");
            fixture.service.executeStatement(fixture.reuse(session, "BEGIN"), "us-east-1", SIGNER);
            String failed = fixture.service.executeStatement(fixture.reuse(session, "INSERT INTO changes VALUES (1)"),
                    "us-east-1", SIGNER)
                    .path("Id").asString();
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", failed));
            assertEquals("FAILED", described.path("Status").asString());
            assertTrue(described.path("Error").asString().contains("result conversion failed"), described.toString());
            String committed = fixture.service.executeStatement(fixture.reuse(session, "COMMIT"), "us-east-1", SIGNER)
                    .path("Id").asString();
            assertEquals("FINISHED", fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", committed))
                    .path("Status").asString());
            assertEquals(0, fixture.count("changes"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void malformedSessionIdentifiersFailBeforeTargetLookup(boolean batch) throws Exception {
        try (Fixture fixture = new Fixture()) {
            for (String raw : new String[]{"\"malformed\"", "7", "true", "null", "[]", "{}"}) {
                ObjectNode request = fixture.request("SELECT 1");
                JsonNode invalid = fixture.mapper.readTree(raw);
                request.set("SessionId", invalid);
                if (batch) {
                    request.remove("Sql");
                    request.putArray("Sqls").add("SELECT 1");
                }
                AwsException error = assertThrows(AwsException.class, () -> {
                    if (batch) {
                        fixture.service.batchExecuteStatement(request, "us-east-1", SIGNER);
                    } else {
                        fixture.service.executeStatement(request, "us-east-1", SIGNER);
                    }
                });
                assertEquals("ValidationException", error.getErrorCode());
            }
            verifyNoInteractions(fixture.factory, fixture.resolver);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void ordinaryRequestsAreTheCallersAndOpenNoSession(boolean batch) throws Exception {
        RequestContext context = new RequestContext();
        context.setAccessKeyId("caller-key");
        IamService iam = mock(IamService.class);
        signedAs(iam, "caller-key", "caller-arn", "caller-arn");
        try (Fixture fixture = new Fixture(context, iam)) {
            for (boolean token : new boolean[]{false, true}) {
                ObjectNode request = fixture.request("SELECT 1").put("SessionKeepAliveSeconds", 0);
                if (token) {
                    request.put("ClientToken", "ordinary");
                }
                if (batch) {
                    request.remove("Sql");
                    request.putArray("Sqls").add("SELECT 1");
                }
                ObjectNode made = batch ? fixture.service.batchExecuteStatement(request, "us-east-1", SIGNER)
                        : fixture.service.executeStatement(request, "us-east-1", SIGNER);
                assertFalse(made.hasNonNull("SessionId"), made.toString());
                assertEquals(new RedshiftDataOwner("caller-arn", "caller-arn", null),
                        fixture.statements.getForAccount("000000000000", made.path("Id").asString()).owner);
            }
            assertEquals(0, fixture.service.listSessions(fixture.mapper.createObjectNode(), "us-east-1", SIGNER)
                    .path("Sessions").size());
        }
    }

    @Test
    void cleanupFailureIsReportedWithoutSkippingResetOfStatementAndReceiptState() throws Exception {
        try (Fixture fixture = new Fixture(); Connection connection = spy(JdbcConnections.open(fixture.url))) {
            when(fixture.factory.open(any())).thenReturn(connection);
            ObjectNode request = fixture.request("SELECT 1").put("ClientToken", "cleanup-reset").put("SessionKeepAliveSeconds", 60);
            String id = fixture.service.executeStatement(request, "us-east-1", SIGNER).path("Id").asString();
            doThrow(new IllegalStateException("unexpected close failure")).doCallRealMethod().when(connection).close();

            assertThrows(IllegalStateException.class, fixture.service::clear);

            assertNull(fixture.statements.getForAccount("000000000000", id));
            assertNull(fixture.receipts.find(new RedshiftDataIdempotencyStore.Scope("000000000000", "us-east-1",
                    "ExecuteStatement", "cleanup-reset")));
        }
    }

    @Test
    void terminatingSessionReportsUnexpectedConnectionCleanupFailure() throws Exception {
        try (Fixture fixture = new Fixture(); Connection connection = spy(JdbcConnections.open(fixture.url))) {
            when(fixture.factory.open(any())).thenReturn(connection);
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId").asString();
            doThrow(new IllegalStateException("unexpected close failure")).doCallRealMethod().when(connection).close();
            String id = fixture.service.executeStatement(fixture.reuse(session, "SELECT 2")
                    .put("SessionKeepAliveSeconds", 0), "us-east-1", SIGNER).path("Id").asString();
            ObjectNode described = fixture.service.describeStatement(fixture.mapper.createObjectNode().put("Id", id));
            assertEquals("FAILED", described.path("Status").asString());
            assertTrue(described.path("Error").asString().contains("unexpected close failure"), described.toString());
        }
    }

    @Test
    void replayWithoutSessionFieldsStillChecksRetainedReceiptOwnership() throws Exception {
        RequestContext context = new RequestContext();
        context.setAccessKeyId("owner");
        IamService iam = mock(IamService.class);
        signedAs(iam, "owner", "owner-principal", "owner-principal");
        signedAs(iam, "other", "other-principal", "other-principal");
        try (Fixture fixture = new Fixture(context, iam)) {
            ObjectNode request = fixture.request("SELECT 1").put("ClientToken", "retained-replay")
                    .put("SessionKeepAliveSeconds", 60);
            String id = fixture.service.executeStatement(request, "us-east-1", SIGNER).path("Id").asString();
            request.remove("SessionKeepAliveSeconds");
            context.setAccessKeyId("other");
            AwsException denied = assertThrows(AwsException.class, () ->
                    fixture.service.executeStatement(request, "us-east-1", SIGNER));
            assertEquals("ResourceNotFoundException", denied.getErrorCode());
            context.setAccessKeyId("owner");
            assertEquals(id, fixture.service.executeStatement(request, "us-east-1", SIGNER).path("Id").asString());
            verify(fixture.factory).open(any());
        }
    }

    /** A service's request runs as the role it is made as, whoever signed the request being served. */
    @Test
    void aRequestMadeAsARoleTakesItsDatabaseUserFromTheRole() throws Exception {
        try (Fixture fixture = new Fixture(signedBy("starter"), signers())) {
            RedshiftDataJsonHandler handler = new RedshiftDataJsonHandler(fixture.service);
            doThrow(new AwsException("AsTheRole", "", 400)).when(fixture.resolver)
                    .resolve(any(), any(), eq(ROLE), any());
            doThrow(new AwsException("AsTheSigner", "", 400)).when(fixture.resolver)
                    .resolve(any(), any(), isNull(), any());
            ObjectNode request = fixture.request("SELECT 1").put("Table", "orders");
            request.putArray("Sqls").add("SELECT 1");
            for (String operation : List.of("ExecuteStatement", "BatchExecuteStatement", "ListDatabases",
                    "ListSchemas", "ListTables", "DescribeTable")) {
                assertEquals("AsTheRole", assertThrows(AwsException.class, () ->
                        handler.handle(operation, request, "us-east-1", Caller.role(ROLE))).getErrorCode(), operation);
                assertEquals("AsTheSigner", assertThrows(AwsException.class, () ->
                        handler.handle(operation, request, "us-east-1", SIGNER)).getErrorCode(), operation);
            }
        }
    }

    @Test
    void aSessionOpenedAsARoleIsTheRolesAlone() throws Exception {
        try (Fixture fixture = new Fixture(signedBy("starter"), signers())) {
            Caller role = Caller.role(ROLE);
            RedshiftDataJsonHandler handler = new RedshiftDataJsonHandler(fixture.service);
            String session = fixture.service.executeStatement(fixture.request("SELECT 1")
                    .put("SessionKeepAliveSeconds", 60), "us-east-1", role).path("SessionId").asString();
            ObjectNode everySession = fixture.mapper.createObjectNode();

            assertEquals(session, fixture.service.listSessions(everySession, "us-east-1", role)
                    .path("Sessions").get(0).path("SessionId").asString());
            assertEquals(0, fixture.service.listSessions(everySession, "us-east-1", SIGNER).path("Sessions").size());
            assertEquals(List.of("arn:aws:redshift:us-east-1:000000000000:cluster:warehouse"),
                    handler.storedResourceArns(role).through("SessionId", session, "us-east-1"));
            assertEquals(List.of(), fixture.service.through("SessionId", session, "us-east-1"));
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, () -> fixture.service
                    .executeStatement(fixture.reuse(session, "SELECT 2"), "us-east-1", SIGNER)).getErrorCode());
            assertEquals(session, fixture.service.batchExecuteStatement(batch(fixture, session), "us-east-1", role)
                    .path("SessionId").asString());
        }
    }

    /** "By default, users with the same IAM role as the runner ... can act on the same statement", and no others. */
    @Test
    void aStatementIsWhoeverHoldsItsRolesAlone() throws Exception {
        RequestContext context = signedBy("alice");
        IamService iam = signers();
        roleSession(iam, "alice", "analysts", "alice");
        roleSession(iam, "bob", "analysts", "bob");
        roleSession(iam, "carol", "auditors", "carol");
        try (Fixture fixture = new Fixture(context, iam)) {
            ObjectNode request = fixture.request("unused");
            request.remove("Sql");
            request.putArray("Sqls").add("SELECT 1").add("SELECT 2");
            String id = fixture.service.batchExecuteStatement(request, "us-east-1", SIGNER).path("Id").asString();
            ObjectNode own = fixture.mapper.createObjectNode().put("RoleLevel", false);

            assertEquals(List.of(id), listed(fixture, own));
            for (String key : List.of("alice", "bob")) {
                context.setAccessKeyId(key);
                assertEquals(List.of(id), listed(fixture, fixture.mapper.createObjectNode()), key);
                assertEquals(List.of(id), listed(fixture, fixture.mapper.createObjectNode().putNull("RoleLevel")), key);
                for (String named : List.of(id, id + ":2")) {
                    ObjectNode statement = fixture.mapper.createObjectNode().put("Id", named);
                    assertEquals("FINISHED", fixture.service.describeStatement(statement).path("Status").asString());
                }
                ObjectNode second = fixture.mapper.createObjectNode().put("Id", id + ":2");
                assertEquals(1, fixture.service.getStatementResult(second).path("Records").size());
                assertEquals(1, fixture.service.getStatementResultV2(second).path("Records").size());
            }
            assertEquals(List.of(), listed(fixture, own));

            for (String key : List.of("carol", "starter")) {
                context.setAccessKeyId(key);
                assertEquals(List.of(), listed(fixture, fixture.mapper.createObjectNode()), key);
                assertReachesNone(fixture, id, SIGNER);
                assertReachesNone(fixture, id + ":2", SIGNER);
            }
            assertReachesNone(fixture, id, Caller.role(ROLE));
            assertEquals(List.of(), listed(fixture, fixture.mapper.createObjectNode(), Caller.role(ROLE)));
            // The account's own credentials, which are no IAM identity's, act on all the account's statements.
            context.setAccessKeyId("000000000000");
            assertEquals(List.of(id), listed(fixture, fixture.mapper.createObjectNode()));
            assertEquals("FINISHED", fixture.service.describeStatement(
                    fixture.mapper.createObjectNode().put("Id", id)).path("Status").asString());
        }
    }

    /**
     * The account's root acts on all the account's statements, by a session of its credentials too. Where IAM is
     * enforced a key it resolves to nobody was somebody's when the request was let in, and reaches none of them.
     */
    @ParameterizedTest
    @CsvSource({"root-session, true, true", "root-session, false, true", "000000000000, true, true",
            "test, true, true", "ASIAGONE, true, false", "ASIAGONE, false, true"})
    void theAccountsOwnCredentialsReachEveryStatementAndAKeyOfNobodysNone(String accessKey, boolean enforced,
                                                                          boolean reaches) throws Exception {
        RequestContext context = signedBy("alice");
        IamService iam = signers();
        roleSession(iam, "alice", "analysts", "alice");
        signedAs(iam, "root-session", "arn:aws:iam::000000000000:root", "arn:aws:iam::000000000000:root");
        try (Fixture fixture = new Fixture(context, iam, enforced)) {
            String id = fixture.service.executeStatement(fixture.request("SELECT 1"), "us-east-1", SIGNER).path("Id")
                    .asString();
            context.setAccessKeyId(accessKey);

            assertEquals(reaches ? List.of(id) : List.of(), listed(fixture, fixture.mapper.createObjectNode()));
            if (reaches) {
                assertEquals("FINISHED", fixture.service.describeStatement(
                        fixture.mapper.createObjectNode().put("Id", id)).path("Status").asString());
            } else {
                assertReachesNone(fixture, id, SIGNER);
            }
        }
    }

    /** "Anyone who is allowed to assume the role is able to submit queries to the database session." */
    @Test
    void aSessionIsSharedByTheSessionsOfItsRole() throws Exception {
        RequestContext context = signedBy("alice");
        IamService iam = signers();
        roleSession(iam, "alice", "analysts", "alice");
        roleSession(iam, "bob", "analysts", "bob");
        roleSession(iam, "carol", "auditors", "carol");
        try (Fixture fixture = new Fixture(context, iam)) {
            String session = fixture.service.executeStatement(fixture.request("CREATE LOCAL TEMPORARY TABLE staging"
                    + "(id integer)").put("SessionKeepAliveSeconds", 60), "us-east-1", SIGNER).path("SessionId")
                    .asString();
            context.setAccessKeyId("bob");
            ObjectNode used = fixture.service.executeStatement(fixture.reuse(session, "SELECT id FROM staging"),
                    "us-east-1", SIGNER);

            assertEquals("FINISHED", fixture.service.describeStatement(fixture.mapper.createObjectNode()
                    .put("Id", used.path("Id").asString())).path("Status").asString());
            assertEquals(Optional.of("AROA-analysts:alice"), recorded(fixture, "session", session));
            assertEquals(Optional.of("AROA-analysts:bob"), recorded(fixture, "statement", used.path("Id").asString()));
            assertEquals(Optional.empty(), recorded(fixture, "session", UUID.randomUUID().toString()));
            assertEquals(Optional.empty(), fixture.service.find("session", List.of(session), "eu-west-1"));
            context.setAccessKeyId("carol");
            assertEquals("ResourceNotFoundException", assertThrows(AwsException.class, () -> fixture.service
                    .executeStatement(fixture.reuse(session, "SELECT 2"), "us-east-1", SIGNER)).getErrorCode());
            verify(fixture.factory).open(any());
        }
    }

    private static Optional<String> recorded(Fixture fixture, String type, String id) {
        return fixture.service.find(type, List.of(id), "us-east-1")
                .flatMap(found -> fixture.service.recorded(found, "OwnerUserId"));
    }

    private static List<String> listed(Fixture fixture, ObjectNode request) {
        return listed(fixture, request, SIGNER);
    }

    private static List<String> listed(Fixture fixture, ObjectNode request, Caller caller) {
        return fixture.service.listStatements(request, caller).path("Statements").valueStream()
                .map(statement -> statement.path("Id").asString()).toList();
    }

    private static void assertReachesNone(Fixture fixture, String id, Caller caller) {
        RedshiftDataJsonHandler handler = new RedshiftDataJsonHandler(fixture.service);
        for (String operation : List.of("DescribeStatement", "GetStatementResult", "GetStatementResultV2",
                "CancelStatement")) {
            AwsException refused = assertThrows(AwsException.class, () -> handler.handle(operation,
                    fixture.mapper.createObjectNode().put("Id", id), "us-east-1", caller), operation);
            assertEquals("ResourceNotFoundException", refused.getErrorCode(), operation);
            assertEquals("Statement " + id + " was not found.", refused.getMessage(), operation);
        }
    }

    private static void roleSession(IamService iam, String accessKey, String role, String session) {
        String arn = "arn:aws:sts::000000000000:assumed-role/" + role + "/" + session;
        String principal = "arn:aws:iam::000000000000:role/" + role;
        when(iam.resolveCallerArn(accessKey)).thenReturn(Optional.of(arn));
        when(iam.resolveCallerArns(accessKey)).thenReturn(Optional.of(new IamService.CallerArns(arn, principal,
                IamService.CallerArns.TYPE_ASSUMED_ROLE, "AROA-" + role + ":" + session, null, false, Map.of(), null,
                null, null)));
    }

    /** Has {@code iam} know {@code accessKey} as that caller's, whose principal has no {@code aws:userid}. */
    static void signedAs(IamService iam, String accessKey, String caller, String principal) {
        when(iam.resolveCallerArn(accessKey)).thenReturn(Optional.of(caller));
        when(iam.resolveCallerArns(accessKey)).thenReturn(Optional.of(new IamService.CallerArns(caller, principal,
                IamService.CallerArns.TYPE_USER, null, null, false, Map.of(), null, null, null)));
    }

    private static ObjectNode batch(Fixture fixture, String session) {
        ObjectNode batch = fixture.reuse(session, "unused");
        batch.remove("Sql");
        batch.putArray("Sqls").add("SELECT 3");
        return batch;
    }

    private static RequestContext signedBy(String accessKey) {
        RequestContext context = new RequestContext();
        context.setAccessKeyId(accessKey);
        return context;
    }

    private static IamService signers() {
        IamService iam = mock(IamService.class);
        signedAs(iam, "starter", "arn:aws:iam::000000000000:user/starter", "arn:aws:iam::000000000000:user/starter");
        return iam;
    }

    @Test
    void malformedKeepAliveValuesAreRejectedBeforeOpeningAConnection() throws Exception {
        try (Fixture fixture = new Fixture()) {
            for (int seconds : new int[]{-1, 86401}) {
                AwsException error = assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                        fixture.request("SELECT 1").put("SessionKeepAliveSeconds", seconds), "us-east-1", SIGNER));
                assertEquals("ValidationException", error.getErrorCode());
            }
            assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                    fixture.request("SELECT 1").put("SessionKeepAliveSeconds", "60"), "us-east-1", SIGNER));
            assertThrows(AwsException.class, () -> fixture.service.executeStatement(
                    fixture.request("SELECT 1").put("SessionKeepAliveSeconds", 0.5), "us-east-1", SIGNER));
            verifyNoInteractions(fixture.factory);
        }
    }

    private static final class Fixture implements AutoCloseable {
        private final ObjectMapper mapper = JacksonConfig.jsonMapper();
        private final RedshiftDataResourceResolver resolver = mock(RedshiftDataResourceResolver.class);
        private final RedshiftDataConnectionFactory factory = mock(RedshiftDataConnectionFactory.class);
        private final RedshiftDataExecutor executor = new RedshiftDataExecutor(2, 8, 1);
        private final RedshiftDataStatementStore statements = spy(new RedshiftDataStatementStore(24, Clock.systemUTC()));
        private final RedshiftDataIdempotencyStore receipts = spy(new RedshiftDataIdempotencyStore(
                AccountAwareStorageBackend.inMemory("000000000000"), Clock.systemUTC()));
        private final RedshiftDataService service;
        private final String url = "jdbc:h2:mem:" + UUID.randomUUID();

        private Fixture() throws Exception {
            this(null, null);
        }

        private Fixture(RequestContext context, IamService iam) throws Exception {
            this(context, iam, false);
        }

        private Fixture(RequestContext context, IamService iam, boolean enforced) throws Exception {
            Driver.load();
            when(resolver.resolve(any(), any(), any(), any())).thenAnswer(invocation -> {
                ObjectNode request = invocation.getArgument(0);
                if (!request.has("Database")) {
                    throw new AwsException("ValidationException", "Database is required", 400);
                }
                return new RedshiftDataResourceResolver.DatabaseTarget(
                        "arn:aws:redshift:us-east-1:000000000000:cluster:warehouse", "localhost", 5439,
                        "dev", "admin", "password");
            });
            when(factory.open(any())).thenAnswer(invocation -> JdbcConnections.open(url));
            service = new RedshiftDataService(resolver, factory, statements, mapper, null, executor, null,
                    context, iam, receipts, new RedshiftDataSessions(), null, () -> enforced);
        }

        private ObjectNode request(String sql) {
            return mapper.createObjectNode().put("Sql", sql).put("WaitTimeSeconds", 5)
                    .put("ClusterIdentifier", "warehouse").put("Database", "dev").put("DbUser", "admin");
        }

        private ObjectNode reuse(String session, String sql) {
            return mapper.createObjectNode().put("Sql", sql).put("SessionId", session).put("WaitTimeSeconds", 5);
        }

        private int count(String table) throws Exception {
            try (Connection connection = JdbcConnections.open(url);
                 Statement statement = connection.createStatement();
                 ResultSet rows = statement.executeQuery("SELECT COUNT(*) FROM " + table)) {
                assertTrue(rows.next());
                return rows.getInt(1);
            }
        }

        @Override
        public void close() {
            service.clear();
            executor.close();
        }
    }
}
