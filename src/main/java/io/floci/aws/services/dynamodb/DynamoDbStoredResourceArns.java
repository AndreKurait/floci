package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.dynamodb.backend.DynamoDbTableAccess;
import io.floci.aws.services.dynamodb.model.TableDefinition;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;

/**
 * What IAM asks DynamoDB of the resources a request names: the tags of the table an ARN names, or of the table whose
 * index it names, and the Regions of a global table's replicas, from the selected backend, the table an ARN names as
 * DescribeTable describes it, the verb, table and index of a PartiQL statement, as execution parses it, and the stream
 * a shard iterator reads.
 */
@ApplicationScoped
public class DynamoDbStoredResourceArns implements StoredResourceArns {

    /**
     * What IAM reads of a request checked apart from the tables the backend holds, as a state machine's task: the verb,
     * table and index of each PartiQL statement it carries, as execution parses them. DynamoDB mints no id into an ARN
     * a request names by its name, so it finds nothing this class would.
     */
    public static final StoredResourceArns STATEMENTS = new StoredResourceArns() {
        @Override
        public String namespace() {
            return "dynamodb";
        }

        @Override
        public Optional<String> find(String type, List<String> names, String region) {
            return Optional.empty();
        }

        @Override
        public Optional<Statement> statement(String statement) {
            return parsed(statement);
        }
    };

    /** Where DescribeTable's {@code Table} names the Region of each of its replicas. */
    private static final String REPLICA_REGIONS = "Replicas.RegionName";

    private final DynamoDbTableAccess tables;
    private final DynamoDbStreamService streams;
    private final NativeDynamoDbJsonHandler descriptions;

    @Inject
    public DynamoDbStoredResourceArns(DynamoDbTableAccess tables, DynamoDbStreamService streams,
                                      NativeDynamoDbJsonHandler descriptions) {
        this.tables = tables;
        this.streams = streams;
        this.descriptions = descriptions;
    }

    @Override
    public String namespace() {
        return "dynamodb";
    }

    /** DynamoDB mints no id into an ARN a request names by its name, so there is nothing to find. */
    @Override
    public Optional<String> find(String type, List<String> names, String region) {
        return Optional.empty();
    }

    /** The stream a {@code ShardIterator} reads. */
    @Override
    public List<String> through(String member, String value, String region) {
        if (!"ShardIterator".equals(member)) {
            return List.of();
        }
        try {
            return List.of(streams.streamArnOf(value));
        } catch (AwsException ignored) {
            // GetRecords refuses a malformed iterator itself, after the check.
            return List.of();
        }
    }

    @Override
    public Map<String, String> storedTags(String arn) {
        return tables.storedTags(arn);
    }

    /** The table {@code arn} names, as DescribeTable describes it ({@code Table}); empty for an index's or another. */
    @Override
    public Optional<Object> heldRecord(String arn) {
        return tables.storedTable(arn).map(descriptions::description);
    }

    /**
     * What the table {@code arn} names records in {@code members} ({@link #heldRecord}), the Regions of its replicas
     * read from the backend, as DescribeTable names them.
     */
    @Override
    public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
        List<String> others = members.stream().filter(member -> !REPLICA_REGIONS.equals(member)).toList();
        Map<String, List<String>> values = others.isEmpty() ? new LinkedHashMap<>()
                : new LinkedHashMap<>(StoredResourceArns.super.recordedValues(arn, others));
        if (members.contains(REPLICA_REGIONS)) {
            values.putAll(regions(tables.storedReplicaRegions(arn)));
        }
        return values;
    }

    /** A PartiQL statement's verb and the table and index it names, as execution parses it. */
    @Override
    public Optional<Statement> statement(String statement) {
        return parsed(statement);
    }

    /**
     * What IAM reads of a request a state machine's task makes of the tables {@code tables} finds by name, null for
     * none, in the Region the request is sent to: what {@link #STATEMENTS} reads, and the Regions of a table's
     * replicas.
     */
    public static StoredResourceArns reading(Function<String, TableDefinition> tables) {
        return new StoredResourceArns() {
            @Override
            public String namespace() {
                return STATEMENTS.namespace();
            }

            @Override
            public Optional<String> find(String type, List<String> names, String region) {
                return STATEMENTS.find(type, names, region);
            }

            @Override
            public Optional<Statement> statement(String statement) {
                return STATEMENTS.statement(statement);
            }

            @Override
            public Map<String, List<String>> recordedValues(String arn, Collection<String> members) {
                String prefix = DynamoDbResourceType.TABLE.prefix();
                String resource = AwsArnUtils.isArnFor(arn, "dynamodb") ? AwsArnUtils.parse(arn).resource() : "";
                TableDefinition table = !members.contains(REPLICA_REGIONS) || !resource.startsWith(prefix) ? null
                        : tables.apply(resource.substring(prefix.length()));
                return table == null || !arn.equals(table.getTableArn()) ? Map.of()
                        : regions(table.regionsWithReplicas());
            }
        };
    }

    private static Map<String, List<String>> regions(List<String> regions) {
        return regions.isEmpty() ? Map.of() : Map.of(REPLICA_REGIONS, regions);
    }

    private static Optional<Statement> parsed(String statement) {
        return DynamoDbPartiQLParser.target(statement)
                .map(target -> new Statement(target.verb(), target.index() == null
                        ? Map.of("table", target.table()) : Map.of("table", target.table(), "index", target.index())));
    }
}
