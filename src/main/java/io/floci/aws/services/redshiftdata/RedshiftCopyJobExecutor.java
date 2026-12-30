package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PostgresSuperuserSession;
import io.floci.aws.services.redshift.RedshiftService;
import io.floci.aws.services.redshift.RedshiftZeroEtlEndpoints;
import io.floci.aws.services.redshift.model.Cluster;
import io.floci.aws.services.redshift.model.Integration;
import io.floci.aws.services.redshift.proxy.CopyJobSql;
import io.floci.aws.services.redshift.proxy.S3CopySimulator.S3TransferException;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessRuntime;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessService.WorkgroupTarget;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

/** Runs the automatic COPY jobs of an S3 event integration, each in a session that signs in as the job's owner. */
@ApplicationScoped
public class RedshiftCopyJobExecutor {
    private static final Logger LOG = Logger.getLogger(RedshiftCopyJobExecutor.class);

    /** Has a row where the database holds Floci's own table of jobs. */
    private static final String JOB_TABLE_SQL = "SELECT 1 FROM pg_class c JOIN pg_roles r ON r.oid = c.relowner "
            + "WHERE c.oid = to_regclass('floci_internal.copy_job') AND c.relkind = 'r' AND r.rolsuper";

    private final RedshiftService service;
    private final RedshiftZeroEtlEndpoints endpoints;
    private final RedshiftDataConnectionFactory connections;

    private record Job(String name, String owner) {
    }

    private record TargetResolution(RedshiftDataResourceResolver.DatabaseTarget database, boolean unavailable) {
        private static final TargetResolution MISSING = new TargetResolution(null, false);
        private static final TargetResolution UNAVAILABLE = new TargetResolution(null, true);
    }

    @Inject
    RedshiftCopyJobExecutor(RedshiftService service, RedshiftZeroEtlEndpoints endpoints,
                           RedshiftDataConnectionFactory connections) {
        this.service = service;
        this.endpoints = endpoints;
        this.connections = connections;
    }

    /** Returns whether the bucket needs another sweep. */
    public boolean runAutomatic(Integration integration) {
        return apply(integration, false);
    }

    public void disable(Integration integration) {
        apply(integration, true);
    }

    private boolean apply(Integration integration, boolean disable) {
        TargetResolution resolution = target(integration, disable);
        RedshiftDataResourceResolver.DatabaseTarget target = resolution.database();
        if (target == null) {
            return !disable && resolution.unavailable();
        }
        boolean retry = false;
        try (Connection connection = PostgresSuperuserSession.catalogOnly(connections.open(target))) {
            List<String> databases = new ArrayList<>();
            try (Statement statement = connection.createStatement(); ResultSet rows = statement.executeQuery(
                    "SELECT datname FROM pg_database WHERE datallowconn AND NOT datistemplate AND datname <> 'postgres'")) {
                while (rows.next()) {
                    databases.add(rows.getString(1));
                }
            }
            for (String database : databases) {
                List<Job> jobs = List.of();
                try (Connection databaseConnection = PostgresSuperuserSession.catalogOnly(
                        connections.open(target.signingInAs(null, database)))) {
                    jobs = applyToDatabase(databaseConnection, integration, disable);
                } catch (SQLException exception) {
                    if (disable) {
                        throw exception;
                    }
                    retry = true;
                    LOG.warnv(exception, "S3 auto-copy failed in database {0} for integration {1}; will retry",
                            database, integration.getIntegrationArn());
                }
                for (Job job : jobs) {
                    retry |= runAutomaticJob(target.signingInAs(job.owner(), database), job.name());
                }
            }
        } catch (SQLException exception) {
            throw new AwsException("InternalFailure", "Could not process Redshift S3 copy jobs: "
                    + exception.getMessage(), 500);
        }
        return retry;
    }

    /** The database's automatic jobs for the integration's bucket; none when it switches them off. */
    private static List<Job> applyToDatabase(Connection connection, Integration integration, boolean disable)
            throws SQLException {
        try (Statement statement = connection.createStatement();
                ResultSet table = statement.executeQuery(JOB_TABLE_SQL)) {
            if (!table.next()) {
                return List.of();
            }
        }
        String bucket = AwsArnUtils.parse(integration.getSourceArn()).resource();
        if (disable) {
            try (PreparedStatement statement = connection.prepareStatement(
                    "UPDATE floci_internal.copy_job SET is_auto = false WHERE bucket = ?")) {
                statement.setString(1, bucket);
                statement.executeUpdate();
            }
            return List.of();
        }
        List<Job> jobs = new ArrayList<>();
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT job_name, owner FROM floci_internal.copy_job WHERE is_auto AND bucket = ?")) {
            statement.setString(1, bucket);
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    jobs.add(new Job(rows.getString(1), rows.getString(2)));
                }
            }
        }
        return jobs;
    }

    /** Runs a job in a session of its owner; returns whether its files need another sweep. */
    private boolean runAutomaticJob(RedshiftDataResourceResolver.DatabaseTarget owner, String job) {
        try (Connection connection = connections.open(owner)) {
            connection.setAutoCommit(false);
            try (PreparedStatement lock = connection.prepareStatement(
                    "SELECT is_auto FROM floci_internal.copy_job_for_run(?)")) {
                lock.setQueryTimeout(5);
                lock.setString(1, job);
                try (ResultSet row = lock.executeQuery()) {
                    if (row.next() && row.getBoolean(1)) {
                        try (Statement statement = connection.createStatement()) {
                            statement.execute(CopyJobSql.run(job));
                        }
                    }
                }
                connection.commit();
            } catch (SQLException exception) {
                connection.rollback();
                throw exception;
            }
            return false;
        } catch (SQLException exception) {
            if (S3TransferException.isJobFailure(exception.getSQLState()) || refusedSignIn(exception)) {
                LOG.warnv(exception, "Automatic COPY job {0} failed and will run again on the next upload", job);
                return false;
            }
            LOG.warnv(exception, "Automatic COPY job {0} failed; its files will be retried", job);
            return true;
        }
    }

    /** SQLSTATE class 28: the owner is gone, may not log in, or its password has expired. */
    private static boolean refusedSignIn(SQLException exception) {
        return exception.getSQLState() != null && exception.getSQLState().startsWith("28");
    }

    private TargetResolution target(Integration integration, boolean disable) {
        if (RedshiftZeroEtlEndpoints.isNamespaceArn(integration.getTargetArn())) {
            WorkgroupTarget workgroup;
            try {
                workgroup = endpoints.targetWorkgroup(integration.getAccountId(), integration.getTargetArn());
            } catch (AwsException exception) {
                if ("ResourceNotFoundException".equals(exception.getErrorCode())) {
                    LOG.debugv("Target namespace not found for S3 integration {0}", integration.getIntegrationArn());
                    return TargetResolution.MISSING;
                }
                if ("ValidationException".equals(exception.getErrorCode())) {
                    LOG.debugv("Workgroup target unavailable for S3 integration {0}: {1}",
                            integration.getIntegrationArn(), exception.getMessage());
                    return TargetResolution.UNAVAILABLE;
                }
                throw exception;
            }
            if (workgroup == null || workgroup.host() == null || workgroup.port() <= 0
                    || workgroup.endpoint() == null || workgroup.endpoint().getPort() <= 0) {
                return TargetResolution.UNAVAILABLE;
            }
            AwsArnUtils.Arn arn = AwsArnUtils.parse(workgroup.arn());
            return target(workgroup.arn(), workgroup.endpoint().getPort(), workgroup.database(),
                    workgroup.masterUsername(), workgroup.masterPassword(), arn.accountId() + ":"
                            + RedshiftServerlessRuntime.backendId(arn.region(), workgroup.workgroupName()));
        }
        List<Cluster> clusters;
        try {
            clusters = service.describeClustersForAccount(integration.getAccountId(),
                    integration.getTargetClusterIdentifier());
        } catch (AwsException exception) {
            if ("ClusterNotFound".equals(exception.getErrorCode())) {
                LOG.debugv("Target cluster not found for S3 integration {0}", integration.getIntegrationArn());
                return TargetResolution.MISSING;
            }
            throw exception;
        }
        if (clusters.isEmpty()) {
            return TargetResolution.MISSING;
        }
        Cluster cluster = clusters.getFirst();
        if (!"available".equals(cluster.getClusterStatus()) || cluster.getProxyPort() <= 0) {
            if (disable) {
                throw new AwsException("InvalidClusterState", "Resume the cluster before deleting its S3 integration.", 400);
            }
            return TargetResolution.UNAVAILABLE;
        }
        return target(integration.getTargetArn(), cluster.getProxyPort(), "dev", cluster.getMasterUsername(),
                cluster.getMasterPassword(), integration.getAccountId() + ":" + cluster.getClusterIdentifier());
    }

    /** {@code backendKey} is the one the Data API and the proxy know the backend by. */
    private static TargetResolution target(String arn, int port, String database, String user, String password,
                                           String backendKey) {
        return new TargetResolution(new RedshiftDataResourceResolver.DatabaseTarget(arn, "127.0.0.1", port, database,
                user, password, null, null, null, null, null, backendKey), false);
    }
}
