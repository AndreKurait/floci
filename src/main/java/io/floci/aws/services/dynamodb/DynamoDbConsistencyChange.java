package io.floci.aws.services.dynamodb;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.dynamodb.model.TableDefinition;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * What a replica update says of a global table's consistency: the {@code MultiRegionConsistency} of a new one and the
 * witness it adds or removes. Members it does not name are null.
 *
 * <p>The rules are the ones of the developer guide's page on multi-Region strong consistency (MRSC). A table takes it
 * when it gets its other Regions, exactly two, both replicas or one a witness, and gives it up when it loses both.
 * AWS documents these rules but not their messages.
 *
 * @see <a href="https://docs.aws.amazon.com/amazondynamodb/latest/developerguide/global-tables-mrsc.html">MRSC</a>
 */
public record DynamoDbConsistencyChange(String mode, String witnessAdded, String witnessRemoved) {

    public static final String EVENTUAL = "EVENTUAL";
    public static final String STRONG = "STRONG";
    public static final List<String> MODES = List.of(EVENTUAL, STRONG);
    public static final DynamoDbConsistencyChange NONE = new DynamoDbConsistencyChange(null, null, null);

    boolean none() {
        return equals(NONE);
    }

    /** Refuses a change that would leave {@code table}, whose Region is {@code region}, a global table AWS has not. */
    void requireAllowed(TableDefinition table, List<String> adds, List<String> removes, String region,
                        boolean unknownRegionsAllowed) {
        if (strong(table) && EVENTUAL.equals(mode)) {
            throw refused("Table " + table.getTableName() + " is a global table with multi-Region strong consistency,"
                    + " which cannot be changed: remove its other replicas first");
        }
        if (mode != null && adds.isEmpty()) {
            throw refused("MultiRegionConsistency is only valid with a Create action in ReplicaUpdates");
        }
        if (strong(table)) {
            requireAllowedOnStrong(table, adds, removes);
        } else if (STRONG.equals(mode)) {
            requireConvertible(table, adds, removes, region, unknownRegionsAllowed);
        } else if (witnessAdded != null || witnessRemoved != null) {
            throw refused("Table " + table.getTableName() + " has no witness and can have none: a witness belongs to a"
                    + " global table with multi-Region strong consistency");
        }
    }

    private void requireAllowedOnStrong(TableDefinition table, List<String> adds, List<String> removes) {
        List<String> replicas = table.getReplicaRegions();
        boolean removesSome = witnessRemoved != null || removes.stream().anyMatch(replicas::contains);
        boolean removesAll = removes.containsAll(replicas) && Objects.equals(witnessRemoved, table.getWitnessRegion());
        if (witnessAdded != null || !replicas.containsAll(adds) || removesSome && !removesAll) {
            throw DynamoDbUpdateTableChecks.unsupportedStrongReplicaCount();
        }
    }

    private void requireConvertible(TableDefinition table, List<String> adds, List<String> removes, String region,
                                    boolean unknownRegionsAllowed) {
        Set<String> regions = new HashSet<>(adds);
        regions.add(region);
        boolean separateWitness = witnessAdded == null || regions.add(witnessAdded);
        if (!table.getReplicaRegions().isEmpty() || !removes.isEmpty() || witnessRemoved != null || !separateWitness
                || regions.size() != 3) {
            throw DynamoDbUpdateTableChecks.unsupportedStrongReplicaCount();
        }
        DynamoDbUpdateTableChecks.requireStrongRegions(regions, unknownRegionsAllowed);
        if (!table.getLocalSecondaryIndexes().isEmpty()) {
            throw DynamoDbUpdateTableChecks.unsupportedWithStrongConsistency("local secondary indexes");
        }
        if (table.isTtlActive()) {
            throw DynamoDbUpdateTableChecks.unsupportedWithStrongConsistency("TimeToLive");
        }
    }

    /** Records the change on {@code table}, whose replicas are already the ones after it. */
    void applyTo(TableDefinition table) {
        if (STRONG.equals(mode) && !strong(table)) {
            table.setMultiRegionConsistency(STRONG);
            table.setWitnessRegion(witnessAdded);
        } else if (strong(table) && table.getReplicaRegions().isEmpty()) {
            table.setMultiRegionConsistency(null);
            table.setWitnessRegion(null);
            table.setGlobalTableHomeRegion(null);
        }
    }

    static boolean strong(TableDefinition table) {
        return STRONG.equals(table.getMultiRegionConsistency());
    }

    /** Refuses {@code feature} on a table whose global table has multi-Region strong consistency. */
    static void requireSupported(TableDefinition table, String feature) {
        if (strong(table)) {
            throw refused(feature + " is not supported on table " + table.getTableName()
                    + ", a global table with multi-Region strong consistency");
        }
    }

    private static AwsException refused(String message) {
        return new AwsException("ValidationException", message, 400);
    }
}
