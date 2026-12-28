package io.floci.aws.services.redshiftdata;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.ServiceRoleAuthorizer.Permission;
import io.floci.aws.services.redshift.RedshiftResourceType;
import io.floci.aws.services.redshiftserverless.RedshiftServerlessResourceType;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Submits the SQL of a Redshift Data API target of an AWS service that runs it on the customer's behalf,
 * such as an EventBridge rule or a pipe: it builds the Data API request from the target's parameters,
 * has the caller's role checked for everything the submission needs, and then calls the Data API under the
 * owning account and region. The caller decides which service principal assumes the role and how a dynamic
 * parameter path is read, so the two stay with the service whose semantics they are.
 */
@ApplicationScoped
public class RedshiftDataTargetSubmitter {

    private static final Logger LOG = Logger.getLogger(RedshiftDataTargetSubmitter.class);
    private static final String SERVICE = "redshift-data";

    /** The Data API fields of a target, as the service stored them, before any dynamic path is resolved. */
    public record Statement(String database, String dbUser, String secretArn, String sql, List<String> sqls,
                            String statementName, Boolean withEvent) {
    }

    /** Whether the role may submit what the permissions name; a present result is why it may not. */
    @FunctionalInterface
    public interface RoleCheck {
        Optional<String> refusal(List<Permission> permissions);
    }

    private final RedshiftDataService redshiftDataService;
    private final ObjectMapper objectMapper;

    @Inject
    public RedshiftDataTargetSubmitter(RedshiftDataService redshiftDataService, ObjectMapper objectMapper) {
        this.redshiftDataService = redshiftDataService;
        this.objectMapper = objectMapper;
    }

    /**
     * Submits the statement to the cluster or workgroup {@code targetArn} names. A statement with {@code Sqls}
     * is a batch, run as one transaction; the rest is a single statement.
     *
     * @param resolver turns a parameter value into the value to send, which is where a dynamic path is read
     * @param roleCheck refuses the submission when the role lacks a permission; an {@code AccessDeniedException}
     */
    public void submit(String targetArn, Statement statement, String roleArn, String account, String region,
                       UnaryOperator<String> resolver, RoleCheck roleCheck) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(targetArn);
        ObjectNode request = objectMapper.createObjectNode();
        String resource = arn.resource();
        if ("redshift".equals(arn.service()) && resource.startsWith(RedshiftResourceType.CLUSTER.prefix())) {
            request.put("ClusterIdentifier", resource.substring(RedshiftResourceType.CLUSTER.prefix().length()));
        } else if ("redshift-serverless".equals(arn.service()) && resource.startsWith(RedshiftServerlessResourceType.WORKGROUP.prefix())) {
            request.put("WorkgroupName", targetArn);
        } else {
            LOG.warnv("Redshift Data target has an unsupported resource ARN: {0}", targetArn);
            return;
        }
        putIfPresent(request, "Database", resolver.apply(statement.database()));
        putIfPresent(request, "DbUser", resolver.apply(statement.dbUser()));
        putIfPresent(request, "SecretArn", resolver.apply(statement.secretArn()));

        boolean batch = statement.sqls() != null;
        // The SQL does not change what the role needs, so the role is checked before a bad path in it is reported.
        authorize(targetArn, request, batch, account, region, roleCheck);
        putIfPresent(request, "Sql", resolver.apply(statement.sql()));
        putIfPresent(request, "StatementName", resolver.apply(statement.statementName()));
        if (batch) {
            ArrayNode sqls = request.putArray("Sqls");
            for (String sql : statement.sqls()) {
                sqls.add(resolver.apply(sql));
            }
        }
        if (statement.withEvent() != null) {
            request.put("WithEvent", statement.withEvent());
        }

        // Whoever signed the request that set the delivery off is not who the call runs as.
        if (batch) {
            RequestScopes.callAsService(account, region,
                    () -> redshiftDataService.batchExecuteStatement(request, region, roleArn));
        } else {
            RequestScopes.callAsService(account, region,
                    () -> redshiftDataService.executeStatement(request, region, roleArn));
        }
        LOG.debugv("Submitted SQL to Redshift Data API: {0}", targetArn);
    }

    /**
     * The service assumes the target's role to call the Data API, so the role has to be allowed the Data API action. A
     * refusal is an {@code AccessDeniedException}. What signs in to the database, a secret or temporary credentials, is
     * decided where the Data API gets it as the role ({@code RedshiftDataResourceResolver}), as for any other caller.
     */
    private void authorize(String targetArn, ObjectNode request, boolean batch, String account, String region,
                           RoleCheck roleCheck) {
        // A cluster runs by name in the owning account, whatever account the target ARN names, so that is the
        // cluster the role has to be allowed on.
        String statementTarget = request.hasNonNull("ClusterIdentifier")
                ? AwsArnUtils.Arn.of("redshift", region, account,
                        RedshiftResourceType.CLUSTER.prefix() + JsonNodes.asText(request.path("ClusterIdentifier"))).toString()
                : targetArn;
        String action = IamAuthorizedActions.actionFor(SERVICE, batch ? "BatchExecuteStatement" : "ExecuteStatement");
        Optional<String> refusal = roleCheck.refusal(List.of(new Permission(action, statementTarget)));
        if (refusal.isPresent()) {
            throw new AwsException("AccessDeniedException", refusal.get(), 403);
        }
    }

    private static void putIfPresent(ObjectNode request, String field, String value) {
        if (value != null) {
            request.put(field, value);
        }
    }
}
