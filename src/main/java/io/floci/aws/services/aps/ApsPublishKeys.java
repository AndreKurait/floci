package io.floci.aws.services.aps;

import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceCallKey;

import java.util.Set;
import java.util.function.BooleanSupplier;

/**
 * The key Cortex's Alertmanager signs a workspace's alert notifications to Amazon SNS with. AMP publishes them as its
 * service principal, {@code aps.amazonaws.com}, which the topic's access policy must allow with {@code aws:SourceArn}
 * the workspace and {@code aws:SourceAccount} its account (AMP user guide, "Give Amazon Managed Service for Prometheus
 * permission to send alert messages to your Amazon SNS topic"). So under IAM enforcement each workspace's key is a
 * service-call key for that principal and that workspace alone ({@link IamService#registerServiceCallKey}), which may
 * publish and nothing else; with enforcement off it is the workspace's account, as every request is let through.
 */
interface ApsPublishKeys {

    /** A key and its secret, which {@link #toString} leaves out. */
    record Key(String accessKeyId, String secretAccessKey) {

        @Override
        public String toString() {
            return "Key[" + accessKeyId + "]";
        }
    }

    /** The key the workspace {@code workspaceArn} of {@code accountId} publishes with until it is retired. */
    Key mint(String workspaceArn, String accountId);

    /** Retires {@code key}, after which nothing signed with it is let publish; null retires nothing. */
    void retire(Key key);

    /** The workspace's account, with the secret any client of an account signs with when IAM is off. */
    ApsPublishKeys ACCOUNT = new ApsPublishKeys() {
        @Override
        public Key mint(String workspaceArn, String accountId) {
            return new Key(accountId, "test");
        }

        @Override
        public void retire(Key key) {
            // Nothing was minted.
        }
    };

    /** Under IAM enforcement, as {@code iamEnforced} says each time, a service-call key; otherwise the account. */
    static ApsPublishKeys of(IamService iam, BooleanSupplier iamEnforced) {
        return new ApsPublishKeys() {
            @Override
            public Key mint(String workspaceArn, String accountId) {
                if (!iamEnforced.getAsBoolean()) {
                    return ACCOUNT.mint(workspaceArn, accountId);
                }
                ServiceCallKey key = iam.registerServiceCallKey("aps", "sns", Set.of("sns:Publish"),
                        workspaceArn, accountId);
                return new Key(key.accessKeyId(), key.secretAccessKey());
            }

            @Override
            public void retire(Key key) {
                if (key != null) {
                    iam.retireServiceCallKey(key.accessKeyId());
                }
            }
        };
    }
}
