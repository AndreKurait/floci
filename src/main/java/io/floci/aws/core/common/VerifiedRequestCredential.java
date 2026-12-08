package io.floci.aws.core.common;

/** Credential material whose identity is retained after a request signature has been verified. */
public interface VerifiedRequestCredential {

    String getSecretAccessKey();

    String getSessionToken();
}
