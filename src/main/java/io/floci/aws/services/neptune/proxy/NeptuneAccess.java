package io.floci.aws.services.neptune.proxy;

import io.floci.aws.core.common.AwsArnUtils;

import java.util.Set;

/**
 * What a cluster's proxy checks each connection against, read from the cluster's record as the connection opens: so
 * a change to {@code IAMDatabaseAuthenticationEnabled} applies to the connections opened after it.
 *
 * @param iamAuthentication whether the cluster has IAM database authentication on
 * @param accountId         the cluster's account, the only one whose keys may sign for it
 * @param region            the cluster's Region, the one a signature is scoped to
 * @param resourceId        the cluster's resource ID ({@code cluster-…}), which the data-access ARN names
 * @param engineVersion     the cluster's engine version, which decides the actions checked
 * @param hosts             the names the cluster's endpoints report, one of which a signature's {@code Host} names
 * @param port              the cluster's proxy port, which a signature's {@code Host} names too
 */
public record NeptuneAccess(boolean iamAuthentication, String accountId, String region, String resourceId,
                            String engineVersion, Set<String> hosts, int port) {

    /** The release from which Neptune authorizes each query, by the actions it may perform, instead of a connect. */
    static final int[] QUERY_ACTIONS_FROM = {1, 2, 0, 0};

    /** A cluster with IAM database authentication off: every connection is let through. */
    public static NeptuneAccess open() {
        return new NeptuneAccess(false, null, null, null, null, Set.of(), 0);
    }

    /**
     * Whether queries are authorized one by one, with {@code ReadDataViaQuery}, {@code WriteDataViaQuery} and
     * {@code DeleteDataViaQuery}, as from engine 1.2.0.0, where {@code connect} is deprecated; otherwise each
     * connection or request is authorized with {@code connect}. A version that does not read as one is taken as
     * a current one.
     */
    boolean authorizesQueries() {
        if (engineVersion == null) {
            return true;
        }
        String[] parts = engineVersion.split("\\.");
        for (int i = 0; i < QUERY_ACTIONS_FROM.length; i++) {
            int part;
            try {
                part = i < parts.length ? Integer.parseInt(parts[i]) : 0;
            } catch (NumberFormatException e) {
                return true;
            }
            if (part != QUERY_ACTIONS_FROM[i]) {
                return part > QUERY_ACTIONS_FROM[i];
            }
        }
        return true;
    }

    /** The data-access resource: {@code arn:<partition>:neptune-db:<region>:<account>:<cluster resource ID>/*}. */
    String resourceArn() {
        return AwsArnUtils.Arn.of("neptune-db", region, accountId, resourceId + "/*").toString();
    }
}
