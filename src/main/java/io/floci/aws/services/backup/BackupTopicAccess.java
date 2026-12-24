package io.floci.aws.services.backup;

import io.floci.aws.core.common.ServiceCallAuthorizer;
import io.floci.aws.services.iam.IamPolicyEvaluator.Decision;
import io.floci.aws.services.sns.SnsKeyAuthorizer;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Optional;

/**
 * Whether AWS Backup may publish a vault's events to the topic the vault names: "To allow AWS Backup to publish SNS
 * topics on your behalf, you must specify AWS Backup as a service principal" in the topic's access policy (AWS Backup
 * developer guide, Amazon SNS with backup events). The key of an encrypted topic has to allow it too.
 */
@ApplicationScoped
public class BackupTopicAccess {

    private static final String SERVICE = "backup";

    private final ServiceCallAuthorizer calls;
    private final SnsKeyAuthorizer keys;

    @Inject
    public BackupTopicAccess(ServiceCallAuthorizer calls, SnsKeyAuthorizer keys) {
        this.calls = calls;
        this.keys = keys;
    }

    /** Why the vault {@code vaultArn} of {@code accountId} may not notify {@code topicArn}, or empty when it may. */
    Optional<String> refusal(String topicArn, String vaultArn, String accountId) {
        if (calls.authorize(SERVICE, "sns:Publish", topicArn, vaultArn, accountId) != Decision.ALLOW) {
            return Optional.of("the topic's policy does not let AWS Backup publish for " + vaultArn);
        }
        return keys.serviceRefusal(SERVICE, topicArn, vaultArn, accountId);
    }
}
