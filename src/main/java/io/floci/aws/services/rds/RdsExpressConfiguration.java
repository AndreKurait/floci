package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.rds.model.DbCluster;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.UnaryOperator;

/**
 * What a request may say of a DB cluster that uses the internet access gateway, and of one it creates with
 * {@code WithExpressConfiguration}, by the page CHAP_GettingStartedAurora.AuroraPostgreSQL.ExpressConfig of the Aurora
 * user guide. A request is read by the names its members have in the API, null for one it leaves out.
 */
public final class RdsExpressConfiguration {

    /** The class of the instance that comes with the cluster. */
    public static final String WRITER_CLASS = "db.serverless";
    /** The one port of a cluster that uses the gateway. */
    public static final int PORT = 5432;

    /** What an express configuration sets where the request says nothing. */
    public static final Map<String, String> DEFAULTS = Map.of(
            "MasterUsername", "postgres",
            "DatabaseName", "postgres",
            "EnableIAMDatabaseAuthentication", "true",
            "MasterUserAuthenticationType", RdsMasterAuthentication.IAM,
            "StorageEncrypted", "true");

    private static final String ENGINE = "aurora-postgresql";
    private static final int MAX_IDENTIFIER = 63;
    private static final String WRITER_SUFFIX = "-instance-1";

    private static final List<String> NOT_WITHOUT_VPC = List.of("DBSubnetGroupName", "VpcSecurityGroupIds",
            "NetworkType", "MasterUserPassword", "MasterUserSecretKmsKeyId", "Domain", "GlobalClusterIdentifier",
            "ReplicationSourceIdentifier");
    private static final List<String> NOT_AT_EXPRESS_CREATE = List.of("EngineVersion", "KmsKeyId",
            "MasterUserPassword", "MasterUserSecretKmsKeyId", "AvailabilityZones", "Domain",
            "GlobalClusterIdentifier", "ReplicationSourceIdentifier");
    /** The members with one value at an express create, which a request may repeat. */
    private static final Map<String, String> FIXED_AT_EXPRESS_CREATE = Map.ofEntries(
            Map.entry("EnableIAMDatabaseAuthentication", "true"),
            Map.entry("MasterUserAuthenticationType", RdsMasterAuthentication.IAM),
            Map.entry("ManageMasterUserPassword", "false"),
            Map.entry("StorageEncrypted", "true"),
            Map.entry("StorageType", "aurora"),
            Map.entry("Port", String.valueOf(PORT)),
            Map.entry("EngineMode", "provisioned"),
            Map.entry("AutoMinorVersionUpgrade", "true"),
            Map.entry("BackupRetentionPeriod", "1"),
            Map.entry("MonitoringInterval", "0"),
            Map.entry("EnablePerformanceInsights", "false"),
            Map.entry("DatabaseInsightsMode", "standard"),
            Map.entry("EnableHttpEndpoint", "false"));

    private RdsExpressConfiguration() {
    }

    /** Refuses a CreateDBCluster request that asks an express configuration for what it doesn't let one choose. */
    public static void requireExpressCreate(UnaryOperator<String> request) {
        String engine = request.apply("Engine");
        if (!ENGINE.equalsIgnoreCase(engine)) {
            throw refused("Express configuration is available for engine " + ENGINE + " only, not for " + engine + ".");
        }
        for (String member : NOT_AT_EXPRESS_CREATE) {
            if (given(request, member)) {
                throw refused(member + " can't be specified with WithExpressConfiguration.");
            }
        }
        FIXED_AT_EXPRESS_CREATE.forEach((member, value) -> {
            if (given(request, member) && !value.equalsIgnoreCase(request.apply(member).trim())) {
                throw refused(member + " can only be " + value + " with WithExpressConfiguration.");
            }
        });
        String group = request.apply("DBClusterParameterGroupName");
        if (group != null && !group.isBlank() && !group.toLowerCase(Locale.ROOT).startsWith("default.")) {
            throw refused("DBClusterParameterGroupName can only be the default one with WithExpressConfiguration.");
        }
    }

    /** Refuses a request that creates or restores a cluster without VPC networking and asks for what needs it. */
    public static void requireGatewayCreate(UnaryOperator<String> request, boolean restore) {
        requireWithoutVpc(request);
        if (!is(request, "EnableIAMDatabaseAuthentication", "true")) {
            throw refused("A DB cluster that uses the internet access gateway needs EnableIAMDatabaseAuthentication.");
        }
        if (!restore && !is(request, "MasterUserAuthenticationType", RdsMasterAuthentication.IAM)) {
            throw refused("The MasterUserAuthenticationType of a DB cluster that uses the internet access gateway has "
                    + "to be " + RdsMasterAuthentication.IAM + ".");
        }
    }

    /**
     * Refuses a ModifyDBCluster request after which {@code cluster} uses the internet access gateway, when it asks for
     * what needs a VPC or would let anyone but IAM sign in, or leaves it so on the way out of a VPC.
     */
    public static void requireGatewayModify(UnaryOperator<String> request, DbCluster cluster) {
        requireWithoutVpc(request);
        boolean moves = !cluster.usesInternetAccessGateway();
        if (cluster.getMasterUserSecretArn() != null && !given(request, "ManageMasterUserPassword")) {
            throw refused("A DB cluster whose master user password is managed in Secrets Manager can't use the "
                    + "internet access gateway. Set ManageMasterUserPassword to false.");
        }
        boolean signsInWithIam = given(request, "EnableIAMDatabaseAuthentication")
                ? is(request, "EnableIAMDatabaseAuthentication", "true") : cluster.isIamDatabaseAuthenticationEnabled();
        if (!signsInWithIam) {
            throw refused("IAM database authentication can't be off while a DB cluster uses the internet access "
                    + "gateway.");
        }
        boolean masterWithIam = given(request, "MasterUserAuthenticationType")
                ? is(request, "MasterUserAuthenticationType", RdsMasterAuthentication.IAM)
                : !moves || RdsMasterAuthentication.signsInWithIam(cluster.getMasterUserAuthenticationType());
        if (!masterWithIam) {
            throw refused("The MasterUserAuthenticationType of a DB cluster that uses the internet access gateway has "
                    + "to be " + RdsMasterAuthentication.IAM + ".");
        }
        if (moves && given(request, "EnableIAMDatabaseAuthentication") && !is(request, "ApplyImmediately", "true")) {
            throw refused("EnableIAMDatabaseAuthentication needs ApplyImmediately in a request that moves the DB "
                    + "cluster out of its VPC.");
        }
    }

    private static void requireWithoutVpc(UnaryOperator<String> request) {
        for (String member : NOT_WITHOUT_VPC) {
            if (given(request, member)) {
                throw refused(member + " can't be specified for a DB cluster that uses the internet access gateway.");
            }
        }
        if (is(request, "ManageMasterUserPassword", "true")) {
            throw refused("ManageMasterUserPassword can't be specified for a DB cluster that uses the internet access "
                    + "gateway.");
        }
        if (is(request, "EnableLimitlessDatabase", "true") || is(request, "ClusterScalabilityType", "limitless")) {
            throw refused("Aurora Limitless Database needs VPC networking.");
        }
        if (given(request, "Port") && !is(request, "Port", String.valueOf(PORT))) {
            throw refused("The port of a DB cluster that uses the internet access gateway has to be " + PORT + ".");
        }
    }

    /**
     * The identifier of the instance that comes with the cluster {@code clusterId}, which AWS documents no name of:
     * the cluster's with {@code -instance-1}, as the console names a cluster's first instance.
     */
    public static String writerIdentifier(String clusterId) {
        String prefix = clusterId.substring(0, Math.min(clusterId.length(), MAX_IDENTIFIER - WRITER_SUFFIX.length()));
        return (prefix.endsWith("-") ? prefix.substring(0, prefix.length() - 1) : prefix) + WRITER_SUFFIX;
    }

    private static boolean given(UnaryOperator<String> request, String member) {
        String value = request.apply(member);
        return value != null && !value.isBlank();
    }

    private static boolean is(UnaryOperator<String> request, String member, String value) {
        return given(request, member) && value.equalsIgnoreCase(request.apply(member).trim());
    }

    private static AwsException refused(String message) {
        return new AwsException("InvalidParameterCombination", message, 400);
    }
}
