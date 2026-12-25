package io.floci.aws.services.glue;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestConstraintCheck;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.ServiceRoleCallAuthorizer;
import io.floci.aws.services.glue.model.Table;
import io.floci.aws.services.glue.model.TableOptimizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * The requests on the optimizers of Iceberg tables: compaction, snapshot retention and the deletion of orphan files.
 * Floci keeps an optimizer's configuration and runs none, so no table has a run to list.
 */
@ApplicationScoped
public class GlueTableOptimizers {

    private static final RequestConstraintCheck SHAPES = RequestConstraintCheck.load("aws/glue-request-shapes.json",
            "Glue request shapes", RequestConstraintCheck.standardMessages("ValidationException"));
    private static final TypeReference<Map<String, Object>> CONFIGURATION = new TypeReference<>() { };
    private static final String TYPE = "Type";
    /** "The value must be between 3 and 168 hours (7 days)." */
    private static final int MIN_RUN_RATE_HOURS = 3;
    private static final int MAX_RUN_RATE_HOURS = 168;

    private final GlueService glue;
    private final RegionResolver regions;
    private final ServiceRoleCallAuthorizer roles;
    private final ObjectMapper mapper;

    @Inject
    public GlueTableOptimizers(GlueService glue, RegionResolver regions, ServiceRoleCallAuthorizer roles,
                               ObjectMapper mapper) {
        this.glue = glue;
        this.regions = regions;
        this.roles = roles;
        this.mapper = mapper;
    }

    void create(JsonNode request, String region) {
        SHAPES.check("CreateTableOptimizer", request);
        Map<String, Object> configuration = configuration(request, region);
        glue.createTableOptimizer(text(request, "DatabaseName"), text(request, "TableName"), text(request, TYPE),
                configuration);
    }

    Map<String, Object> get(JsonNode request) {
        SHAPES.check("GetTableOptimizer", request);
        TableOptimizer held = glue.getTableOptimizer(text(request, "DatabaseName"), text(request, "TableName"),
                text(request, TYPE));
        return Map.of("CatalogId", regions.getAccountId(), "DatabaseName", held.databaseName(),
                "TableName", held.tableName(), "TableOptimizer", view(held));
    }

    /**
     * The optimizer of each entry, or the reason there is none. {@code refusal} gives the error of a catalog other
     * than the account's own, null for that one.
     */
    Map<String, Object> batchGet(JsonNode request, Function<String, AwsException> refusal) {
        SHAPES.check("BatchGetTableOptimizer", request);
        List<Map<String, Object>> found = new ArrayList<>();
        List<Map<String, Object>> failures = new ArrayList<>();
        for (JsonNode entry : request.path("Entries")) {
            Map<String, Object> answer = new LinkedHashMap<>();
            entry.properties().stream().filter(member -> member.getValue().isString())
                    .forEach(member -> answer.put(member.getKey(), member.getValue().stringValue()));
            try {
                for (String named : List.of("databaseName", "tableName", "type")) {
                    if (text(entry, named) == null) {
                        throw GlueErrors.invalidInput(named + " is required");
                    }
                }
                AwsException refused = refusal.apply(text(entry, "catalogId"));
                if (refused != null) {
                    throw refused;
                }
                TableOptimizer held = glue.getTableOptimizer(text(entry, "databaseName"), text(entry, "tableName"),
                        text(entry, "type"));
                answer.remove("type");
                answer.put("tableOptimizer", view(held));
                found.add(answer);
            } catch (AwsException missing) {
                answer.put("error", new GlueService.ErrorDetail(missing.getErrorCode(), missing.getMessage()));
                failures.add(answer);
            }
        }
        return Map.of("TableOptimizers", found, "Failures", failures);
    }

    void update(JsonNode request, String region) {
        SHAPES.check("UpdateTableOptimizer", request);
        glue.getTableOptimizer(text(request, "DatabaseName"), text(request, "TableName"), text(request, TYPE));
        Map<String, Object> configuration = configuration(request, region);
        glue.updateTableOptimizer(text(request, "DatabaseName"), text(request, "TableName"), text(request, TYPE),
                configuration);
    }

    void delete(JsonNode request) {
        SHAPES.check("DeleteTableOptimizer", request);
        glue.deleteTableOptimizer(text(request, "DatabaseName"), text(request, "TableName"), text(request, TYPE));
    }

    Map<String, Object> runs(JsonNode request) {
        SHAPES.check("ListTableOptimizerRuns", request);
        TableOptimizer held = glue.getTableOptimizer(text(request, "DatabaseName"), text(request, "TableName"),
                text(request, TYPE));
        Pagination.paginate(List.<String>of(), run -> run,
                request.hasNonNull("MaxResults") ? request.get("MaxResults").intValue() : null,
                text(request, "NextToken"), Integer.MAX_VALUE, "InvalidInputException");
        return Map.of("CatalogId", regions.getAccountId(), "DatabaseName", held.databaseName(),
                "TableName", held.tableName(), "TableOptimizerRuns", List.of());
    }

    /** The configuration a request gives, whose role Glue must be able to use on the table. */
    private Map<String, Object> configuration(JsonNode request, String region) {
        Table table = glue.icebergTable(text(request, "DatabaseName"), text(request, "TableName"));
        JsonNode given = request.path("TableOptimizerConfiguration");
        for (String required : List.of("roleArn", "enabled")) {
            if (!given.hasNonNull(required)) {
                throw GlueErrors.invalidInput(required + " is required in the table optimizer configuration.");
            }
        }
        for (String part : List.of("retentionConfiguration", "orphanFileDeletionConfiguration")) {
            JsonNode rate = given.path(part).path("icebergConfiguration").path("runRateInHours");
            if (rate.isNumber() && (rate.intValue() < MIN_RUN_RATE_HOURS || rate.intValue() > MAX_RUN_RATE_HOURS)) {
                throw GlueErrors.invalidInput("runRateInHours must be between " + MIN_RUN_RATE_HOURS + " and "
                        + MAX_RUN_RATE_HOURS + " hours.");
            }
        }
        String connection = text(given.path("vpcConfiguration"), "glueConnectionName");
        if (connection != null) {
            glue.getConnection(connection, true);
        }
        requireUsableRole(text(given, "roleArn"), table, region);
        JsonNode kept = SHAPES.modeled("TableOptimizerConfiguration", given);
        dropNulls(kept);
        return mapper.convertValue(kept, CONFIGURATION);
    }

    /**
     * With IAM enforcement on, refuses a role that does not trust Glue or that may not read the table, which "the IAM
     * role must have the permissions to" do.
     */
    private void requireUsableRole(String role, Table table, String region) {
        String service = ServicePrincipals.of("glue");
        String account = regions.getAccountId();
        String arn = glue.arn(GlueResourceType.TABLE, table.getDatabaseName() + "/" + table.getName(), region);
        if (roles.authorizeWithoutSourceContext(service, role, "glue:GetTable", arn, account,
                regions.partitionForRegion(region)) == Decision.ALLOW) {
            return;
        }
        throw new AwsException("AccessDeniedException", "The role " + role
                + (roles.mayAssume(service, role, arn, account, Map.of())
                ? " does not have the proper IAM permissions to call Glue APIs."
                : " does not have the correct trust policies and is unable to be assumed by our service."), 400);
    }

    private static void dropNulls(JsonNode node) {
        if (node instanceof ObjectNode object) {
            object.properties().removeIf(member -> member.getValue().isNull());
            object.values().forEach(GlueTableOptimizers::dropNulls);
        }
    }

    private static Map<String, Object> view(TableOptimizer held) {
        return Map.of("type", held.type(), "configuration", held.configuration(), "configurationSource", "table");
    }

    private static String text(JsonNode node, String member) {
        return node.hasNonNull(member) ? node.get(member).asString() : null;
    }
}
