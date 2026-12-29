package io.floci.aws.services.redshiftdata;

import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.core.common.AwsArnShapes;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Objects;

/**
 * Whose a statement or a session is: "By default, Amazon Redshift Data API treats the IAM role used when calling
 * ExecuteStatement and BatchExecuteStatement as the owner of the SQL statement."
 *
 * @param caller    the identity that made the request, a role's session by its own ARN
 * @param principal the user, or the role the session is of, which any of its sessions acts as
 * @param userId    the {@code aws:userid} of {@code caller}, which the Data API's owner condition keys hold; null for a
 *                  caller IAM holds no identity of
 */
@RegisterForReflection
record RedshiftDataOwner(String caller, String principal,
                         @JsonInclude(JsonInclude.Include.NON_NULL) String userId) {

    private static final String ACCESS_KEY = "access-key:";
    private static final String UNKNOWN_KEY = "unknown-access-key:";
    private static final String ANONYMOUS = "anonymous";

    /** The caller an access key that is no IAM identity's names, such as the account's own; null for none. */
    static RedshiftDataOwner ofAccessKey(String accessKey) {
        String caller = accessKey == null ? ANONYMOUS : ACCESS_KEY + accessKey;
        return new RedshiftDataOwner(caller, caller, null);
    }

    /** The caller of an access key that names nobody, such as that of a session that has expired since. */
    static RedshiftDataOwner ofUnknownKey(String accessKey) {
        String caller = UNKNOWN_KEY + accessKey;
        return new RedshiftDataOwner(caller, caller, null);
    }

    /**
     * Whether this caller may act on what {@code owner} submitted: "users with the same IAM role as the runner of an
     * ExecuteStatement or BatchExecuteStatement API operation can act on the same statement". The account's root, by
     * the account's own credentials or a session of them, acts on all the account's statements.
     */
    boolean reaches(RedshiftDataOwner owner) {
        return caller.startsWith(ACCESS_KEY) || caller.equals(ANONYMOUS) || AwsArnShapes.isAccountRoot(principal)
                || owner != null && Objects.equals(principal, owner.principal());
    }
}
