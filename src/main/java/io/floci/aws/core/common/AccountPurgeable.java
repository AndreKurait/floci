package io.floci.aws.core.common;

import java.util.Collection;
import java.util.function.Consumer;

/**
 * A service that keeps something of an account outside its storage: state in memory, a file, a scheduled task, a
 * running container. {@link AccountPurge} calls it when Organizations permanently closes the account.
 */
public interface AccountPurgeable {

    /**
     * Removes what the service keeps outside its storage for {@code accountId}, and nothing of any other account.
     *
     * <p>The account's stored records are still there to read and are deleted afterwards, so an implementation leaves
     * them alone. It runs outside any request, so it names the account in every store it reads. It is called again
     * for the same account when a purge did not finish, and throws when something could not be removed, so that the
     * purge is tried again.
     */
    void purgeAccount(String accountId);

    /**
     * Services purge the account in this order, the lowest first: one whose networks, namespaces or instances others
     * still use comes after them.
     */
    default int purgeOrder() {
        return 0;
    }

    /**
     * Runs {@code purge} for each of {@code owned}. One that fails does not keep the others from being purged, and is
     * thrown at the end with the failures after it suppressed.
     */
    static <T> void purgeEach(Collection<T> owned, Consumer<? super T> purge) {
        RuntimeException failure = null;
        for (T one : owned) {
            try {
                purge.accept(one);
            } catch (RuntimeException e) {
                if (failure == null) {
                    failure = e;
                } else if (failure != e) {
                    failure.addSuppressed(e);
                }
            }
        }
        if (failure != null) {
            throw failure;
        }
    }
}
