package io.floci.aws.services.athena;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.services.athena.model.PreparedStatement;
import io.floci.aws.services.athena.model.WorkGroup;
import io.floci.aws.services.athena.model.WorkGroupTag;
import jakarta.enterprise.context.ApplicationScoped;

import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The prepared statements of each workgroup, stored with it, so that they change and go together. {@link AthenaService}
 * runs the SQL that manages and executes them.
 */
@ApplicationScoped
public class AthenaPreparedStatementService {

    private static final int MAX_STATEMENTS = 1000;
    private static final int MAX_BATCH_SIZE = 256;
    private static final Pattern NAME = Pattern.compile("[a-zA-Z_][a-zA-Z0-9_@:]{1,256}");
    private static final Pattern WORK_GROUP = Pattern.compile("[a-zA-Z0-9._-]{1,128}");
    private static final Set<String> ACTIONS = Set.of("athena:CreatePreparedStatement", "athena:GetPreparedStatement",
            "athena:UpdatePreparedStatement", "athena:DeletePreparedStatement", "athena:BatchGetPreparedStatement",
            "athena:ListPreparedStatements");
    private final AthenaService athenaService;

    public AthenaPreparedStatementService(AthenaService athenaService) {
        this.athenaService = athenaService;
    }

    public void create(String region, String workGroup, String name, String query, String description) {
        validate(workGroup, name, query, description);
        synchronized (athenaService.workGroupLock()) {
            WorkGroup group = athenaService.preparedStatementWorkGroup(region, workGroup);
            Map<String, PreparedStatement> current = group.getPreparedStatements();
            if (current.containsKey(name)) {
                // The message ends in a space on AWS too.
                throw invalid("Prepared Statement " + name + " already exists in WorkGroup " + workGroup + " ");
            }
            if (current.size() >= MAX_STATEMENTS) {
                throw invalid("Cannot create prepared statement " + name + ". The number of prepared statements in "
                        + "this workgroup exceeds the limit of " + MAX_STATEMENTS + ".");
            }
            Map<String, PreparedStatement> updated = new LinkedHashMap<>(current);
            updated.put(name, new PreparedStatement(name, query, workGroup, description, Instant.now()));
            athenaService.savePreparedStatements(region, group, updated);
        }
    }

    /** Runs {@code PREPARE}: creates the statement, or gives the one of that name the new query. */
    void prepare(String region, String workGroup, String name, String query) {
        synchronized (athenaService.workGroupLock()) {
            if (find(region, workGroup, name).isPresent()) {
                update(region, workGroup, name, query, null);
            } else {
                create(region, workGroup, name, query, null);
            }
        }
    }

    Optional<PreparedStatement> find(String region, String workGroup, String name) {
        synchronized (athenaService.workGroupLock()) {
            return Optional.ofNullable(athenaService.preparedStatementWorkGroup(region, workGroup)
                    .getPreparedStatements().get(name));
        }
    }

    public PreparedStatement get(String region, String workGroup, String name) {
        validateSelector(workGroup, name);
        return find(region, workGroup, name).orElseThrow(() -> notFound("No Prepared Statement with statement name "
                + name + " exists in WorkGroup " + workGroup));
    }

    /** A page of the workgroup's statements in name order, each as its name and the time it last changed. */
    public Map<String, Object> list(String region, String workGroup, Integer maxResults, String nextToken) {
        validateWorkGroup(workGroup);
        List<PreparedStatement> held;
        synchronized (athenaService.workGroupLock()) {
            held = List.copyOf(athenaService.preparedStatementWorkGroup(region, workGroup).getPreparedStatements()
                    .values());
        }
        int limit = maxResults == null ? AthenaService.DEFAULT_PAGE_SIZE : maxResults;
        PaginatedResult<PreparedStatement> page = Pagination.paginate(
                held.stream().sorted(Comparator.comparing(PreparedStatement::statementName)).toList(),
                PreparedStatement::statementName, limit, nextToken,
                "ListPreparedStatements:" + athenaService.accountId() + ":" + region + ":" + workGroup,
                token -> invalid("The nextPageToken is malformed: " + token));
        Map<String, Object> response = new LinkedHashMap<>();
        response.put("PreparedStatements", page.items().stream()
                .map(statement -> new PreparedStatement(statement.statementName(), null, null, null,
                        statement.lastModifiedTime()))
                .toList());
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return response;
    }

    public void update(String region, String workGroup, String name, String query, String description) {
        validate(workGroup, name, query, description);
        synchronized (athenaService.workGroupLock()) {
            WorkGroup group = athenaService.preparedStatementWorkGroup(region, workGroup);
            // The message ends in a space on AWS too.
            PreparedStatement current = requireStatement(group, name,
                    "Prepared Statement " + name + " does not exist in WorkGroup " + workGroup + " ");
            String updatedDescription = description == null ? current.description() : description;
            Map<String, PreparedStatement> updated = new LinkedHashMap<>(group.getPreparedStatements());
            updated.put(name, new PreparedStatement(name, query, workGroup, updatedDescription, Instant.now()));
            athenaService.savePreparedStatements(region, group, updated);
        }
    }

    /** Puts {@code held} back in the place of the statement that has its name. */
    public void restore(String region, PreparedStatement held) {
        synchronized (athenaService.workGroupLock()) {
            WorkGroup group = athenaService.preparedStatementWorkGroup(region, held.workGroupName());
            Map<String, PreparedStatement> updated = new LinkedHashMap<>(group.getPreparedStatements());
            updated.put(held.statementName(), held);
            athenaService.savePreparedStatements(region, group, updated);
        }
    }

    public void delete(String region, String workGroup, String name) {
        validateSelector(workGroup, name);
        synchronized (athenaService.workGroupLock()) {
            WorkGroup group = athenaService.preparedStatementWorkGroup(region, workGroup);
            requireStatement(group, name, "PreparedStatement " + name + " was not found in WorkGroup " + workGroup);
            Map<String, PreparedStatement> updated = new LinkedHashMap<>(group.getPreparedStatements());
            updated.remove(name);
            athenaService.savePreparedStatements(region, group, updated);
        }
    }

    public BatchResult batchGet(String region, String workGroup, List<String> names) {
        validateWorkGroup(workGroup);
        if (names == null) {
            throw invalid("PreparedStatementNames is required.");
        }
        if (names.size() > MAX_BATCH_SIZE) {
            throw invalid("PreparedStatementNames must contain at most 256 names.");
        }
        for (String name : names) {
            validateName(name);
        }
        List<String> requested = List.copyOf(names);
        synchronized (athenaService.workGroupLock()) {
            Map<String, PreparedStatement> current = athenaService.preparedStatementWorkGroup(region, workGroup)
                    .getPreparedStatements();
            List<PreparedStatement> found = new ArrayList<>();
            List<String> missing = new ArrayList<>();
            for (String name : requested) {
                PreparedStatement statement = current.get(name);
                if (statement == null) {
                    missing.add(name);
                } else {
                    found.add(statement);
                }
            }
            return new BatchResult(List.copyOf(found), List.copyOf(missing));
        }
    }

    public static boolean supportsAction(String action) {
        return ACTIONS.contains(action);
    }

    /** Tags are read from the same account and region as the prepared-statement request. */
    public Map<String, List<String>> resourceTagConditions(String region, String workGroup) {
        validateWorkGroup(workGroup);
        synchronized (athenaService.workGroupLock()) {
            WorkGroup group = athenaService.preparedStatementWorkGroup(region, workGroup);
            Map<String, List<String>> conditions = new LinkedHashMap<>();
            if (group.getTags() != null) {
                for (WorkGroupTag tag : group.getTags()) {
                    if (tag != null && tag.getKey() != null && tag.getValue() != null) {
                        conditions.put("aws:ResourceTag/" + tag.getKey(), List.of(tag.getValue()));
                    }
                }
            }
            return conditions;
        }
    }

    private static PreparedStatement requireStatement(WorkGroup group, String name, String refusal) {
        PreparedStatement statement = group.getPreparedStatements().get(name);
        if (statement == null) {
            throw notFound(refusal);
        }
        return statement;
    }

    private static AwsException notFound(String message) {
        return new AwsException("ResourceNotFoundException", message, 400);
    }

    private static void validate(String workGroup, String name, String query, String description) {
        validateSelector(workGroup, name);
        length("QueryStatement", query, 1, 262144);
        if (description != null) {
            length("Description", description, 1, 1024);
        }
    }

    private static void validateSelector(String workGroup, String name) {
        validateWorkGroup(workGroup);
        validateName(name);
    }

    private static void validateWorkGroup(String name) {
        if (name == null || !WORK_GROUP.matcher(name).matches()) {
            throw invalid("WorkGroup must match [a-zA-Z0-9._-]{1,128}.");
        }
    }

    private static void validateName(String name) {
        length("StatementName", name, 1, 256);
        if (!NAME.matcher(name).matches()) {
            throw invalid("StatementName must match [a-zA-Z_][a-zA-Z0-9_@:]{1,256}.");
        }
    }

    private static void length(String member, String value, int minimum, int maximum) {
        int size = value == null ? 0 : value.codePointCount(0, value.length());
        if (size < minimum || size > maximum) {
            throw invalid(member + " must contain " + minimum + " to " + maximum + " characters.");
        }
    }

    private static AwsException invalid(String message) {
        return AthenaErrors.invalidInput(message);
    }

    public record BatchResult(List<PreparedStatement> statements, List<String> missing) {
    }
}
