package io.floci.aws.services.redshift.spectrum;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.Optional;

/**
 * Decides the Glue calls Redshift makes for an external schema, which it makes as the schema's {@code IAM_ROLE}. The
 * role has to be associated with the cluster, as it has to be for the schema's S3 reads, and may make the calls the
 * same Glue request made directly as the role may ({@link ServiceRoleRequestAuthorizer}), on the catalog of the
 * cluster's account in the Region the call runs in.
 *
 * <p>Only active with IAM enforcement on. With it off, nothing is refused.
 */
@ApplicationScoped
public class SpectrumGlueAccess {

    private static final String REDSHIFT_PRINCIPAL = ServicePrincipals.of("redshift");
    private static final String INSUFFICIENT_PRIVILEGE = "42501";

    /** A Glue operation, as {@code glue:<Operation>}, and the members of its request that name what it acts on. */
    record GlueRequest(String operation, ObjectNode body) {

        static GlueRequest getDatabase(String database) {
            return new GlueRequest("glue:GetDatabase", JsonNodeFactory.instance.objectNode().put("Name", database));
        }

        static GlueRequest getTable(String database, String table) {
            return new GlueRequest("glue:GetTable", inDatabase(database).put("Name", table));
        }

        static GlueRequest getTables(String database) {
            return new GlueRequest("glue:GetTables", inDatabase(database));
        }

        static GlueRequest getPartitions(String database, String table) {
            return new GlueRequest("glue:GetPartitions", inDatabase(database).put("TableName", table));
        }

        static GlueRequest createDatabase(String database) {
            ObjectNode body = JsonNodeFactory.instance.objectNode();
            body.putObject("DatabaseInput").put("Name", database);
            return new GlueRequest("glue:CreateDatabase", body);
        }

        static GlueRequest createTable(String database, String table) {
            ObjectNode body = inDatabase(database);
            body.putObject("TableInput").put("Name", table);
            return new GlueRequest("glue:CreateTable", body);
        }

        static GlueRequest deleteTable(String database, String table) {
            return new GlueRequest("glue:DeleteTable", inDatabase(database).put("Name", table));
        }

        static GlueRequest batchCreatePartition(String database, String table) {
            return new GlueRequest("glue:BatchCreatePartition", inDatabase(database).put("TableName", table));
        }

        private static ObjectNode inDatabase(String database) {
            return JsonNodeFactory.instance.objectNode().put("DatabaseName", database);
        }
    }

    private final EmulatorConfig config;
    private final ServiceRoleRequestAuthorizer roles;
    private final RegionResolver regionResolver;

    @Inject
    public SpectrumGlueAccess(EmulatorConfig config, ServiceRoleRequestAuthorizer roles,
                              RegionResolver regionResolver) {
        this.config = config;
        this.roles = roles;
        this.regionResolver = regionResolver;
    }

    /**
     * Refuses {@code request} when the role may not make it. To be asked before Glue is, so a refusal does not tell
     * whether what the request names exists.
     *
     * @throws SpectrumSqlException with SQLSTATE {@code 42501} and the reason
     */
    void require(SpectrumSession session, String roleArn, GlueRequest request) {
        Optional<String> refusal = refusal(session, roleArn, request);
        if (refusal.isPresent()) {
            throw new SpectrumSqlException(INSUFFICIENT_PRIVILEGE, refusal.get());
        }
    }

    /** Why {@code roleArn} may not make {@code request} for the session's cluster, or empty when it may. */
    Optional<String> refusal(SpectrumSession session, String roleArn, GlueRequest request) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        if (roleArn != null && !session.iamRoleArns().contains(roleArn)) {
            return Optional.of("IAM Role '" + roleArn
                    + "' could not be assumed: role is not associated with the Redshift cluster");
        }
        return roles.refusal(new ServiceRole(roleArn, session.accountId(), REDSHIFT_PRINCIPAL, null),
                request.operation(), request.body(), session.accountId(), regionResolver.getRegion());
    }
}
