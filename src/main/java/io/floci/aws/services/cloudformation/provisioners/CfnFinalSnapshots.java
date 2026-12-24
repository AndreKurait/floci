package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;

import java.util.List;
import java.util.function.Consumer;
import java.util.stream.Stream;

/**
 * What the types that take a snapshot of what they delete have in common: when a delete owes one, and what a snapshot
 * that cannot be taken makes of the delete.
 */
final class CfnFinalSnapshots {

    private static final String SNAPSHOT = "Snapshot";

    private CfnFinalSnapshots() {
    }

    /**
     * Whether the stack's delete of {@code resource} takes a snapshot of it first: its {@code DeletionPolicy} says
     * {@code Snapshot}. The one delete that takes none is the undo of the create in flight, which the provisioner
     * makes itself with nothing yet recorded of the resource, for an entity that was never available.
     */
    static boolean owed(StackResource resource) {
        return SNAPSHOT.equals(resource.getDeletionPolicy());
    }

    /**
     * Runs {@code snapshot}, which takes the snapshot of the {@code what} named {@code id} its delete owes. One that
     * cannot be taken fails the delete with the reason ({@link #refused}).
     */
    static void take(String what, String id, String snapshotId, Runnable snapshot) {
        try {
            snapshot.run();
        } catch (AwsException failure) {
            throw refused(what, id, snapshotId, failure);
        }
    }

    /**
     * The snapshot a delete takes where the entity's data is gone before its record says it is being deleted, or a
     * fresh one can fail for good: it has a name of its own, and {@code earlier}, those that failed deletes took of the
     * same entity, go only once it exists. The entity went on running, so they predate what was written since.
     */
    record Numbered(String id, List<String> earlier) {

        /**
         * The next snapshot of the entity that {@code name}, which no other entity gets, stands for: that name, with a
         * number after it while an earlier one still has it.
         *
         * @param taken the names of the snapshots there are of an entity of that identifier
         */
        static Numbered next(String name, Stream<String> taken) {
            List<String> earlier = taken.filter(id -> id.equals(name) || id.startsWith(name + "-")).toList();
            String id = name;
            for (int number = 2; earlier.contains(id); number++) {
                id = name + "-" + number;
            }
            return new Numbered(id, earlier);
        }

        /** Takes the snapshot of the {@code what} named {@code entityId} with {@code create}, as {@link CfnFinalSnapshots#take}. */
        void take(String what, String entityId, Consumer<String> create, Consumer<String> discard) {
            CfnFinalSnapshots.take(what, entityId, id, () -> {
                create.accept(id);
                earlier.forEach(discard);
            });
        }
    }

    /**
     * The failure of a delete whose snapshot could not be taken, which keeps the entity. It names the snapshot, and is
     * never a 404: the stack takes that for an entity already gone, and would drop the record of one still there.
     *
     * @param what       the kind of entity, as the message names it
     * @param snapshotId null where the service makes the snapshot's id up
     */
    static AwsException refused(String what, String id, String snapshotId, AwsException failure) {
        return new AwsException(failure.getErrorCode(), "Could not take the final snapshot "
                + (snapshotId == null ? "" : snapshotId + " ") + "of " + what + " " + id
                + ", so it was not deleted: " + failure.getMessage(),
                failure.getHttpStatus() == 404 ? 400 : failure.getHttpStatus());
    }
}
