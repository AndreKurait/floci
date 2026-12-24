package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.model.StackResource;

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
     * The failure of a delete whose snapshot could not be taken, which keeps the entity. It names the snapshot, and is
     * never a 404: the stack takes that for an entity already gone, and would drop the record of one still there.
     *
     * @param what the kind of entity, as the message names it
     */
    static AwsException refused(String what, String id, String snapshotId, AwsException failure) {
        return new AwsException(failure.getErrorCode(), "Could not take the final snapshot " + snapshotId + " of "
                + what + " " + id + ", so it was not deleted: " + failure.getMessage(),
                failure.getHttpStatus() == 404 ? 400 : failure.getHttpStatus());
    }
}
