package io.floci.aws.services.rds.container;

import java.util.List;

/**
 * What a database server is started with besides what every server of its engine gets.
 *
 * @param environment    the variables it gets beside those every server gets
 * @param iamMasterLogin whether a PostgreSQL server that starts for the first time makes its master user a member of
 *                       {@code rds_iam}, so that the user can sign in with an IAM token only
 */
public record RdsServerOptions(List<String> environment, boolean iamMasterLogin) {

    public static final RdsServerOptions NONE = new RdsServerOptions(List.of(), false);
}
