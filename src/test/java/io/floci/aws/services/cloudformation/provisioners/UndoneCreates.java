package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.cloudformation.model.StackResource;

import java.util.List;

/** Test support for the rollback of a create: what the stack does with a resource that is being undone. */
final class UndoneCreates {

    private UndoneCreates() {
    }

    /**
     * What the stack does with a resource whose create is rolled back: puts back what the create overwrote, and
     * deletes the resource unless that settled it. {@code peers} are the other resources of the stack.
     */
    static void undo(CfnResourceProvisioner provisioner, StackResource created, StackResource... peers) {
        if (!provisioner.undoTakeover(created, "us-east-1", List.of(peers))) {
            provisioner.delete(created, "us-east-1", List.of(peers));
        }
    }
}
