package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.RedshiftZeroEtlEndpoints;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.Endpoint;
import io.floci.aws.services.redshift.model.Integration;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService.WorkgroupTarget;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.ArgumentCaptor;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class RedshiftCopyJobExecutorTest {
    private final RedshiftService service = mock(RedshiftService.class);
    private final RedshiftZeroEtlEndpoints endpoints = mock(RedshiftZeroEtlEndpoints.class);
    private final RedshiftDataConnectionFactory connections = mock(RedshiftDataConnectionFactory.class);
    private final RedshiftCopyJobExecutor executor = new RedshiftCopyJobExecutor(service, endpoints, connections);

    @Test
    void missingClusterOrNamespaceDoesNotPreventIntegrationDeletion() {
        Integration cluster = integration("arn:aws:redshift:us-east-1:123456789012:cluster:target");
        when(service.describeClustersForAccount("123456789012", "target"))
                .thenThrow(new AwsException("ClusterNotFound", "Gone", 404));
        assertFalse(executor.runAutomatic(cluster));
        assertDoesNotThrow(() -> executor.disable(cluster));
        Integration namespace = integration("arn:aws:redshift-serverless:us-east-1:123456789012:namespace/target");
        doThrow(new AwsException("ResourceNotFoundException", "Gone", 404))
                .when(endpoints).targetWorkgroup("123456789012", namespace.getTargetArn());
        assertFalse(executor.runAutomatic(namespace));
        assertDoesNotThrow(() -> executor.disable(namespace));
        doThrow(new AwsException("ValidationException",
                "Workgroup runtime is not available for Data API execution.", 400))
                .when(endpoints).targetWorkgroup("123456789012", namespace.getTargetArn());
        assertTrue(executor.runAutomatic(namespace));
        assertDoesNotThrow(() -> executor.disable(namespace));
        verifyNoInteractions(connections);
    }

    @Test
    void pausedClusterSkipsLoadsAndRefusesDeletionWithoutLosingIntegrationState() {
        Integration integration = integration("arn:aws:redshift:us-east-1:123456789012:cluster:target");
        Cluster cluster = new Cluster();
        cluster.setClusterStatus("paused");
        when(service.describeClustersForAccount("123456789012", "target")).thenReturn(List.of(cluster));
        assertTrue(executor.runAutomatic(integration));
        AwsException error = assertThrows(AwsException.class, () -> executor.disable(integration));
        assertEquals("InvalidClusterState", error.getErrorCode());
        verifyNoInteractions(connections);
    }

    @Test
    void serverlessCleanupUsesTheWorkgroupProxyAndMatchesOnlyTheSourceBucket() throws Exception {
        Integration integration = integration("arn:aws:redshift-serverless:us-east-1:123456789012:namespace/target");
        Endpoint endpoint = new Endpoint();
        endpoint.setPort(15439);
        WorkgroupTarget target = new WorkgroupTarget(
                "arn:aws:redshift-serverless:us-east-1:123456789012:workgroup/workgroup", "workgroup",
                "backend", 5432, "analytics", "master", "password", "admin", List.of(), null, endpoint);
        when(endpoints.targetWorkgroup("123456789012", integration.getTargetArn())).thenReturn(target);
        Connection database = mock(Connection.class, RETURNS_DEEP_STUBS);
        PreparedStatement update = mock(PreparedStatement.class);
        openDatabase(database);
        when(database.createStatement().executeQuery(contains("floci_internal.copy_job")).next()).thenReturn(true);
        when(database.prepareStatement(anyString())).thenReturn(update);
        executor.disable(integration);
        verify(connections, times(2)).open(argThat(value -> value.host().equals("127.0.0.1")
                && value.port() == 15439 && value.database().equals("analytics")));
        verify(update).setString(1, "source-bucket");
        verify(update).executeUpdate();
        verify(database).close();
    }

    @ParameterizedTest
    @CsvSource({
            "Connection lost,         08006, true",
            "Target table is missing, 42P01, false"
    })
    void failedJobRollsBackAndRetryIsRequestedOnlyForTransientFailures(String message, String sqlState,
                                                                       boolean retryExpected) throws Exception {
        automaticJobs("failed", "healthy");
        Connection failing = ownerSession("failed", true);
        Connection healthy = ownerSession("healthy", true);
        when(failing.createStatement().execute(anyString())).thenThrow(new SQLException(message, sqlState));

        assertEquals(retryExpected, executor.runAutomatic(cluster()));

        verify(failing).rollback();
        verify(failing, never()).commit();
        verify(failing).close();
        verify(healthy.createStatement()).execute("COPY JOB RUN \"healthy\"");
        verify(healthy).commit();
    }

    /** The two sessions of the master find the databases and the jobs, and run none. */
    @Test
    void aJobRunsInASessionThatSignsInAsItsOwner() throws Exception {
        Connection database = automaticJobs("load");
        Connection owner = ownerSession("load", true);

        assertFalse(executor.runAutomatic(cluster()));

        ArgumentCaptor<RedshiftDataResourceResolver.DatabaseTarget> opened =
                ArgumentCaptor.forClass(RedshiftDataResourceResolver.DatabaseTarget.class);
        verify(connections, times(3)).open(opened.capture());
        assertEquals(Arrays.asList(null, null,
                        new RedshiftDataResourceResolver.DbIdentity("load_owner", false, List.of())),
                opened.getAllValues().stream().map(RedshiftDataResourceResolver.DatabaseTarget::dbIdentity).toList());
        assertEquals("analytics", opened.getValue().database());
        assertEquals("123456789012:target", opened.getValue().backendKey());
        verify(database.createStatement()).execute("SET search_path = pg_catalog, pg_temp");
        verify(database.createStatement(), never()).execute(startsWith("COPY JOB RUN"));
        verify(owner.createStatement()).execute("COPY JOB RUN \"load\"");
    }

    @Test
    void aJobSwitchedOffSinceItWasFoundIsNotRun() throws Exception {
        automaticJobs("load");
        Connection owner = ownerSession("load", false);

        assertFalse(executor.runAutomatic(cluster()));

        verify(owner, never()).createStatement();
        verify(owner).commit();
    }

    @Test
    void aJobWhoseOwnerCannotSignInIsNotRunAndTheNextOneIs() throws Exception {
        automaticJobs("orphaned", "healthy");
        doThrow(new SQLException("role \"orphaned_owner\" does not exist", "28000"))
                .when(connections).open(argThat(target -> signsInAs(target, "orphaned_owner")));
        Connection healthy = ownerSession("healthy", true);

        assertFalse(executor.runAutomatic(cluster()));

        verify(healthy.createStatement()).execute("COPY JOB RUN \"healthy\"");
        verify(connections, times(4)).open(any());
    }

    @Test
    void aDatabaseWithoutFlocisOwnTableOfJobsIsLeftAlone() throws Exception {
        Connection database = mock(Connection.class, RETURNS_DEEP_STUBS);
        openDatabase(database);

        assertFalse(executor.runAutomatic(cluster()));
        assertDoesNotThrow(() -> executor.disable(cluster()));

        verify(database, never()).prepareStatement(anyString());
    }

    /** An integration into an available cluster whose database holds these jobs, each of its own owner. */
    private Connection automaticJobs(String... names) throws SQLException {
        Connection database = mock(Connection.class, RETURNS_DEEP_STUBS);
        openDatabase(database);
        when(database.createStatement().executeQuery(contains("floci_internal.copy_job")).next()).thenReturn(true);
        ResultSet jobs = mock(ResultSet.class);
        when(database.prepareStatement(startsWith("SELECT job_name, owner")).executeQuery()).thenReturn(jobs);
        AtomicInteger row = new AtomicInteger(-1);
        when(jobs.next()).thenAnswer(_ -> row.incrementAndGet() < names.length);
        when(jobs.getString(1)).thenAnswer(_ -> names[row.get()]);
        when(jobs.getString(2)).thenAnswer(_ -> names[row.get()] + "_owner");
        return database;
    }

    private Connection ownerSession(String job, boolean automatic) throws SQLException {
        Connection session = mock(Connection.class);
        doReturn(session).when(connections).open(argThat(target -> signsInAs(target, job + "_owner")));
        PreparedStatement lock = mock(PreparedStatement.class);
        ResultSet locked = mock(ResultSet.class);
        when(session.prepareStatement("SELECT is_auto FROM floci_internal.copy_job_for_run(?)")).thenReturn(lock);
        when(lock.executeQuery()).thenReturn(locked);
        when(locked.next()).thenReturn(true);
        when(locked.getBoolean(1)).thenReturn(automatic);
        Statement run = mock(Statement.class);
        when(session.createStatement()).thenReturn(run);
        return session;
    }

    private static boolean signsInAs(RedshiftDataResourceResolver.DatabaseTarget target, String role) {
        return target != null && target.dbIdentity() != null && role.equals(target.dbIdentity().role());
    }

    private Integration cluster() {
        Cluster cluster = new Cluster();
        cluster.setClusterIdentifier("target");
        cluster.setClusterStatus("available");
        cluster.setProxyPort(15439);
        when(service.describeClustersForAccount("123456789012", "target")).thenReturn(List.of(cluster));
        return integration("arn:aws:redshift:us-east-1:123456789012:cluster:target");
    }

    /** The master's session in the first database finds one more, {@code analytics}, where {@code database} opens. */
    private void openDatabase(Connection database) throws SQLException {
        Connection connection = mock(Connection.class);
        Statement statement = mock(Statement.class);
        ResultSet databases = mock(ResultSet.class);
        AtomicInteger opened = new AtomicInteger();
        when(connections.open(any())).thenAnswer(_ -> opened.getAndIncrement() % 2 == 0 ? connection : database);
        when(connection.createStatement()).thenReturn(statement);
        when(statement.executeQuery(anyString())).thenReturn(databases);
        AtomicInteger row = new AtomicInteger();
        when(databases.next()).thenAnswer(_ -> row.incrementAndGet() % 2 == 1);
        when(databases.getString(1)).thenReturn("analytics");
    }

    private static Integration integration(String target) {
        Integration integration = new Integration();
        integration.setAccountId("123456789012");
        integration.setTargetArn(target);
        integration.setTargetClusterIdentifier("target");
        integration.setSourceArn("arn:aws:s3:::source-bucket");
        return integration;
    }
}
