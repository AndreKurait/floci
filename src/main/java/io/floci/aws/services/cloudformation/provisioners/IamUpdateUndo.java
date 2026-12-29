package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * The part of undoing a failed stack update that an {@code AWS::IAM::Role} and an {@code AWS::IAM::User}
 * have in common. It undoes the {@code changes} an update recorded back to the {@code prior} values,
 * comparing each with the live principal, so a retry continues where an earlier rollback stopped. A
 * step that is refused does not keep the others of its stage from running, and each method says whether
 * all of its steps worked, so the caller can hold the next stage back.
 */
final class IamUpdateUndo {

    private final String kind;
    private final String principal;
    private final JsonNode prior;
    private final JsonNode changes;
    private final IllegalStateException failure;

    /**
     * {@code kind} is {@code role} or {@code user}. A managed policy goes by its ARN, as the type's
     * {@code ManagedPolicyArns} names it: the policy that ARN names now is the one attached or detached.
     */
    IamUpdateUndo(String kind, String principal, JsonNode prior, JsonNode changes) {
        this.kind = kind;
        this.principal = principal;
        this.prior = prior;
        this.changes = changes;
        this.failure = new IllegalStateException("Could not restore " + kind + " " + principal
                + " to the state before the update");
    }

    /** Runs one step and keeps its failure for {@link #throwFirstFailure}. {@code what} completes the log line. */
    boolean attempt(String what, Runnable step) {
        return CfnRollback.attemptIamCleanup(failure, what + " of " + kind + " " + principal, step);
    }

    /** Throws the first failure, with the others suppressed, once every step was tried. */
    void throwFirstFailure() {
        if (failure.getSuppressed().length > 0) {
            throw CfnRollback.firstFailure(failure);
        }
    }

    /** Puts {@code field} back through {@code restore}, which gets null when there was no value. */
    boolean restoreValue(String field, String what, String live, Consumer<String> restore) {
        return !changes.has(field) || attempt("restore the " + what, () -> {
            String before = CfnRollback.snapshotText(prior, field);
            if (needsRestore(what, before, CfnRollback.snapshotText(changes, field), live)) {
                restore.accept(before);
            }
        });
    }

    boolean restoreBoundary(String live, Consumer<String> restore) {
        return restoreValue("boundary", "permissions boundary", live, restore);
    }

    /** Takes out what the update added to the set {@code field} and is still there. */
    boolean removeAdded(String field, Collection<String> live, Consumer<String> remove) {
        Set<String> before = texts(prior.path(field));
        boolean removed = true;
        for (String member : texts(changes.path(field))) {
            if (live.contains(member) && !before.contains(member)) {
                removed &= attempt("take " + member + " of the update off the " + field, () -> remove.accept(member));
            }
        }
        return removed;
    }

    /** Puts back what the update took out of the set {@code field} and is still missing. */
    boolean addRemoved(String field, Collection<String> live, Consumer<String> add) {
        Set<String> before = texts(prior.path(field));
        boolean added = true;
        for (String member : texts(changes.path(field))) {
            if (!live.contains(member) && before.contains(member)) {
                added &= attempt("put " + member + " back to the " + field, () -> add.accept(member));
            }
        }
        return added;
    }

    /**
     * Whether a value the update wrote still has to be put back. One that is neither what the update
     * wrote nor what it replaced was changed by someone else since, and is not overwritten.
     */
    boolean needsRestore(String what, String before, String written, String live) {
        return needsRestore(kind, principal, what, before, written, live);
    }

    static boolean needsRestore(String kind, String principal, String what, String before, String written,
                                String live) {
        if (Objects.equals(live, before)) {
            return false;
        }
        if (!Objects.equals(live, written)) {
            throw new AwsException("ConcurrentModification", "Cannot restore the " + what + " of " + kind + " "
                    + principal + " because it was changed after the update.", 409);
        }
        return true;
    }

    static Set<String> texts(JsonNode array) {
        Set<String> texts = new LinkedHashSet<>();
        array.forEach(text -> texts.add(JsonNodes.asText(text)));
        return texts;
    }

    /** {@code first} and what {@code second} has besides, in that order. */
    static List<String> union(Collection<String> first, Collection<String> second) {
        Set<String> union = new LinkedHashSet<>(first);
        union.addAll(second);
        return List.copyOf(union);
    }
}
