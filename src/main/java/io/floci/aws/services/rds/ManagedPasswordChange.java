package io.floci.aws.services.rds;

import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;

/**
 * What a ModifyDBInstance asks of the master user password RDS manages in Secrets Manager.
 *
 * @param manage            whether RDS manages the password from now on, null to leave that as it is
 * @param kmsKeyId          the key of the secret RDS makes, null for {@code aws/secretsmanager}
 * @param rotate            whether RDS rotates the secret now
 * @param applyImmediately  whether the request has its changes made at once, which a rotation needs
 * @param caller            whose permissions for the secret are checked, null where the request is made for none
 */
public record ManagedPasswordChange(Boolean manage, String kmsKeyId, boolean rotate, boolean applyImmediately,
                                    Caller caller) {

    static final ManagedPasswordChange NONE = new ManagedPasswordChange(null, null, false, false, null);

    boolean turnsOn() {
        return Boolean.TRUE.equals(manage);
    }

    boolean turnsOff() {
        return Boolean.FALSE.equals(manage);
    }
}
