package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsException;

/** How the master user of a PostgreSQL database signs in: what {@code MasterUserAuthenticationType} says. */
final class RdsMasterAuthentication {

    private static final String PASSWORD = "password";
    private static final String IAM = "iam-db-auth";

    private RdsMasterAuthentication() {
    }

    /**
     * The {@code type} asked of a database of {@code engine}, or null for a request without one. "This option is only
     * valid for RDS for PostgreSQL and Aurora PostgreSQL engines", as the API reference has it, so any other is refused
     * to sign its master user in with IAM; a password is what each of them signs in with anyway.
     */
    static String requested(String type, String engine) {
        if (type == null || type.isBlank()) {
            return null;
        }
        if (!PASSWORD.equals(type) && !IAM.equals(type)) {
            throw new AwsException("InvalidParameterValue", "Invalid master user authentication type: " + type
                    + ". Valid values are " + PASSWORD + " and " + IAM + ".", 400);
        }
        if (IAM.equals(type) && (engine == null || !engine.contains("postgres"))) {
            throw new AwsException("InvalidParameterCombination", "MasterUserAuthenticationType " + IAM
                    + " isn't supported for engine " + engine + ".", 400);
        }
        return type;
    }

    static boolean signsInWithIam(String type) {
        return IAM.equals(type);
    }
}
