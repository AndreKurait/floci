package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.glue.GlueService;
import io.floci.aws.services.rds.container.RdsBackendConnector.BackendConnection;
import io.floci.aws.services.rds.container.RdsBackendGate;
import io.floci.aws.services.rds.model.DatabaseEngine;
import io.floci.aws.services.redshift.spectrum.FederatedTargetResolver.ResolvedBackend;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class FederatedPostgresMaterializerTest {
    private static final String ACCOUNT = "000000000000";
    private static final String CLUSTER = ACCOUNT + ":c";
    private static final String ROLE = "arn:aws:iam::000000000000:role/R";
    private static final FederatedSchemaBinding BINDING = new FederatedSchemaBinding(ACCOUNT, CLUSTER, "dev", "apg",
            FederatedEngine.POSTGRES, "orders", "sales", "localhost", 15432,
            ROLE, "arn:aws:secretsmanager:us-east-1:000000000000:secret:s");

    private FederatedTargetResolver targetResolver;
    private RecordingBackend backend;
    private FederatedPostgresMaterializer materializer;
    private Connection connection;
    private Statement txStatement;
    private PreparedStatement catalogStatement;
    private Statement queryStatement;

    private static class RecordingBackend implements BackendSql {
        private final List<String> statements = new ArrayList<>();
        private final List<String> copySqls = new ArrayList<>();
        private final List<String> copyPayloads = new ArrayList<>();
        private boolean permitsCachePublication = true;
        private Object connectionKey;

        @Override
        public Object connectionKey() {
            return connectionKey;
        }

        @Override
        public boolean permitsCachePublication() {
            return permitsCachePublication;
        }

        @Override
        public void execute(String sql) {
            statements.add(sql);
        }

        @Override
        public long copyIn(String sql, InputStream csv) {
            copySqls.add(sql);
            try {
                String payload = new String(csv.readAllBytes(), StandardCharsets.UTF_8);
                copyPayloads.add(payload);
                return payload.isEmpty() ? 0 : payload.split("\n", -1).length - 1;
            } catch (IOException exception) {
                throw new SpectrumReadException("58030", "copyIn failed", exception);
            }
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        targetResolver = mock(FederatedTargetResolver.class);
        backend = new RecordingBackend();
        ExternalMetadataWriter metadata = new ExternalMetadataWriter(mock(GlueService.class),
                JacksonConfig.jsonMapper());
        materializer = new FederatedPostgresMaterializer(targetResolver, metadata);

        connection = mock(Connection.class);
        txStatement = mock(Statement.class);
        catalogStatement = mock(PreparedStatement.class);
        queryStatement = mock(Statement.class);
        when(targetResolver.resolve(any(), anyString(), any())).thenReturn(
                new ResolvedBackend("runtime-1", DatabaseEngine.POSTGRES, "orders", "u", "p"));
        when(targetResolver.openConnection(any())).thenReturn(new BackendConnection(connection, RdsBackendGate.Lease.NONE));
        when(connection.createStatement()).thenReturn(txStatement, queryStatement);
        when(connection.prepareStatement(anyString())).thenReturn(catalogStatement);
    }

    private void stubSingleTableCatalog(String tableName, String typeName, String formattedType) throws Exception {
        ResultSet catalogRows = mock(ResultSet.class);
        when(catalogRows.next()).thenReturn(true, false);
        when(catalogRows.getString(1)).thenReturn(tableName);
        when(catalogRows.getString(2)).thenReturn("r");
        when(catalogRows.getString(3)).thenReturn("id");
        when(catalogRows.getString(4)).thenReturn(typeName);
        when(catalogRows.getString(5)).thenReturn("b");
        when(catalogRows.getString(6)).thenReturn("N");
        when(catalogRows.getString(7)).thenReturn(formattedType);
        when(catalogRows.getBoolean(8)).thenReturn(false);
        when(catalogStatement.executeQuery()).thenReturn(catalogRows);
    }

    private void stubDataRows(Object... values) throws Exception {
        ResultSet dataRows = mock(ResultSet.class);
        Boolean[] hasMore = new Boolean[values.length];
        for (int i = 0; i < values.length; i++) {
            hasMore[i] = i < values.length - 1;
        }
        when(dataRows.next()).thenReturn(values.length > 0, hasMore);
        if (values.length > 0) {
            Object[] rest = new Object[values.length - 1];
            System.arraycopy(values, 1, rest, 0, rest.length);
            when(dataRows.getObject(1)).thenReturn(values[0], rest);
        }
        when(queryStatement.executeQuery(anyString())).thenReturn(dataRows);
    }

    private static SpectrumSession session(String database, boolean inTransaction) {
        return new SpectrumSession(ACCOUNT, CLUSTER, database, List.of(ROLE), inTransaction);
    }

    @Test
    void materializesViaCopyInWithFetchSizeTimeoutAndRefillsInPlaceOnNextQuery() throws Exception {
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(42);
        SpectrumSession session = session("dev", false);

        materializer.materialize(backend, session, BINDING, Set.of("items"), "us-east-1");

        verify(connection).setAutoCommit(false);
        verify(txStatement).setQueryTimeout(30);
        verify(txStatement).execute("SET TRANSACTION ISOLATION LEVEL REPEATABLE READ, READ ONLY");
        verify(catalogStatement).setQueryTimeout(30);
        verify(queryStatement).setQueryTimeout(30);
        verify(queryStatement).setFetchSize(500);
        verify(connection).rollback();

        assertThat(backend.statements.get(0), containsString("CREATE TEMP TABLE \"floci_fed_stg_"));
        assertThat(backend.copySqls.get(0), containsString("COPY pg_temp.\"floci_fed_stg_"));
        assertThat(backend.copySqls.get(0), containsString("FORMAT csv, NULL '\\N'"));
        assertThat(backend.copyPayloads.get(0), equalTo("42\n"));
        assertThat(backend.statements.get(1), containsString("DROP TABLE IF EXISTS \"apg\".\"items\"; CREATE TABLE \"apg\".\"items\" (\"id\" INTEGER); INSERT INTO \"apg\".\"items\" SELECT * FROM pg_temp.\"floci_fed_stg_"));

        String svvSql = backend.statements.get(2);
        assertThat(svvSql, containsString("refresh_external_catalog(E'apg'"));
        int start = svvSql.indexOf("E'{");
        int end = svvSql.lastIndexOf("}'::jsonb");
        String jsonText = svvSql.substring(start + 2, end + 1).replace("\\\\", "\\").replace("''", "'");
        JsonNode payload = JacksonConfig.jsonMapper().readTree(jsonText);
        assertThat(payload.path("tables").get(0).path("tablename").asString(), equalTo("items"));
        assertThat(payload.path("columns").get(0).path("external_type").asString(), equalTo("INTEGER"));

        // Second query with identical column definitions refills via CREATE TABLE IF NOT EXISTS + TRUNCATE
        backend.statements.clear();
        backend.copyPayloads.clear();
        when(connection.createStatement()).thenReturn(txStatement, queryStatement);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(99);

        materializer.materialize(backend, session, BINDING, Set.of("items"), "us-east-1");

        assertThat(backend.copyPayloads.get(0), equalTo("99\n"));
        assertThat(backend.statements.get(1), containsString("CREATE TABLE IF NOT EXISTS \"apg\".\"items\" (\"id\" INTEGER); TRUNCATE \"apg\".\"items\"; INSERT INTO \"apg\".\"items\" SELECT * FROM pg_temp.\"floci_fed_stg_"));
        assertThat(backend.statements.get(1), not(containsString("DROP TABLE IF EXISTS")));
    }

    @Test
    void enforcesRowLimitAndCleansUpTempStagingTableOnFailure() throws Exception {
        ExternalMetadataWriter metadata = new ExternalMetadataWriter(mock(GlueService.class),
                JacksonConfig.jsonMapper());
        FederatedPostgresMaterializer limited = new FederatedPostgresMaterializer(targetResolver, metadata, 1L);
        stubSingleTableCatalog("items", "int4", "integer");
        stubDataRows(1, 2);

        SpectrumReadException error = assertThrows(SpectrumReadException.class,
                () -> limited.materialize(backend, session("dev", false), BINDING, Set.of("items"), "us-east-1"));

        assertThat(error.sqlState(), equalTo("58030"));
        assertThat(error.getMessage(), containsString("row limit"));
        assertThat(backend.statements.get(1), containsString("DROP TABLE IF EXISTS pg_temp.\"floci_fed_stg_"));
    }

    /** Every call the original PostgreSQL API keeps is the shared materializer's, with the same arguments. */
    @Test
    void everyCallIsTheSharedMaterializers() {
        FederatedMaterializer delegate = mock(FederatedMaterializer.class);
        FederatedPostgresMaterializer wrapper = new FederatedPostgresMaterializer(delegate);
        SpectrumSession session = session("dev", false);
        when(delegate.dropTableStatements(CLUSTER, "dev", "apg")).thenReturn(List.of("DROP TABLE \"apg\".\"items\""));

        wrapper.materialize(backend, session, BINDING, Set.of("items"), "us-east-1");
        assertThat(wrapper.dropTableStatements(CLUSTER, "dev", "apg"), equalTo(List.of("DROP TABLE \"apg\".\"items\"")));
        wrapper.finishCycle(backend);
        wrapper.finishCycle(backend, false);
        wrapper.forgetSchema(CLUSTER, "dev", "apg");
        wrapper.forgetCluster(CLUSTER);
        wrapper.renameDatabase(CLUSTER, "dev", "renamed");

        verify(delegate).materialize(backend, session, BINDING, Set.of("items"), "us-east-1");
        verify(delegate).finishCycle(backend);
        verify(delegate).finishCycle(backend, false);
        verify(delegate).forgetSchema(CLUSTER, "dev", "apg");
        verify(delegate).forgetCluster(CLUSTER);
        verify(delegate).renameDatabase(CLUSTER, "dev", "renamed");
    }
}
