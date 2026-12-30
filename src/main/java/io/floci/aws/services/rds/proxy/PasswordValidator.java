package io.floci.aws.services.rds.proxy;

@FunctionalInterface
public interface PasswordValidator {

    AuthResult validate(String username, String password);

    /**
     * REJECT           : refuse the client.
     * PASSTHROUGH      : the proxy does not vouch for this user; forward the
     *                    client's own credentials so the backend enforces them
     *                    (legacy non-master behaviour).
     * MASTER_EQUIVALENT: the proxy has validated the client; open the backend
     *                    connection as the cluster master.
     * MASTER           : as MASTER_EQUIVALENT, for the master himself where clients
     *                    know him by another name than the database.
     */
    enum AuthResult { REJECT, PASSTHROUGH, MASTER_EQUIVALENT, MASTER }
}
