package io.floci.aws.services.iam;

import java.util.Set;

/**
 * A key Floci mints for an AWS service whose call to another service's resource reaches Floci signed, as Amazon
 * Managed Service for Prometheus's Alertmanager publishes a workspace's alerts to Amazon SNS. A request signed with it
 * is the service principal's, {@code ServicePrincipals.of(service)}, for {@code sourceArn} in {@code sourceAccount}:
 * {@code IamEnforcementFilter} allows only {@code actions}, each as {@code ServiceCallAuthorizer} decides a service's
 * call, on the target's resource policy alone with {@code aws:SourceArn} and {@code aws:SourceAccount} these. It is
 * never an IAM identity: the general secret lookups, the caller context and the caller ARNs know nothing of it, and
 * IAM lists it nowhere. Its secret verifies only for {@code signingService}
 * ({@link IamService#findSecretKeyForVerification}), with no session token, since the client that holds it can send
 * none. It is held in memory alone ({@link ServiceCallKeys}), never stored.
 */
public record ServiceCallKey(String accessKeyId, String secretAccessKey, String service, String signingService,
                             Set<String> actions, String sourceArn, String sourceAccount) {

    public ServiceCallKey {
        actions = Set.copyOf(actions);
    }

    @Override
    public String toString() {
        return "ServiceCallKey[service=" + service + ", sourceArn=" + sourceArn + "]";
    }
}
