package io.floci.aws.services.rds.proxy;

import io.floci.aws.core.common.docker.VpcResource;

import java.util.function.Supplier;

@FunctionalInterface
public interface PasswordValidator {

    AuthResult validate(String username, String password);

    /** Where the database is in its VPC, read per connection; null when any VPC reaches it. */
    default VpcResource vpc() {
        return VpcResource.UNKNOWN;
    }

    /** {@code logins} for a database in {@code vpc}. */
    static PasswordValidator in(Supplier<VpcResource> vpc, PasswordValidator logins) {
        return new PasswordValidator() {
            @Override
            public AuthResult validate(String username, String password) {
                return logins.validate(username, password);
            }

            @Override
            public VpcResource vpc() {
                return vpc.get();
            }
        };
    }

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
