package io.floci.aws.services.eks;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.secretsmanager.ManagedSecretCallerAccess;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;

/**
 * What a caller needs on the KMS key it gives a cluster, with IAM enforcement on: the EKS user guide asks for
 * {@code kms:DescribeKey} and {@code kms:CreateGrant} "for the principal that calls the {@code create-cluster} API".
 * With enforcement off, nothing is checked and the key is not looked up.
 */
@ApplicationScoped
public class EksEncryptionKeyAccess {

    private static final List<String> KEY_ACTIONS = List.of("kms:DescribeKey", "kms:CreateGrant");

    private final ManagedSecretCallerAccess callerAccess;

    @Inject
    public EksEncryptionKeyAccess(ManagedSecretCallerAccess callerAccess) {
        this.callerAccess = callerAccess;
    }

    /**
     * Refuses a {@code caller} that may not give a cluster the key {@code keyArn}, and a key KMS does not know, both
     * with EKS's error for "a resource on behalf of an IAM principal that doesn't have permissions to use" it "or
     * specifying an identifier that is not valid".
     */
    void requireMayGive(Caller caller, String keyArn, String region) {
        try {
            callerAccess.requireMayUseKey(caller, "eks", KEY_ACTIONS, keyArn, region);
        } catch (AwsException e) {
            throw new AwsException("ClientException", "The KMS key " + keyArn + " does not exist in " + region
                    + " or the caller may not use it: kms:DescribeKey and kms:CreateGrant are required", 400);
        }
    }
}
