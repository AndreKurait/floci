package io.floci.aws.services.iam;

/** The identity contexts IAM Identity Center issued, which an AssumeRole request can provide to its session. */
public interface IdentityContexts {

    /** Whether {@code assertion} is a context that was issued, in whichever account, and has not expired. */
    boolean issued(String assertion);
}
