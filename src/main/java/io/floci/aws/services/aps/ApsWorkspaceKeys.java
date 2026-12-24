package io.floci.aws.services.aps;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorMessages;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/**
 * The requests AMP makes to AWS KMS for a workspace created with a customer managed key. The AMP user guide's
 * "Encryption at rest" page: "When you create an Amazon Managed Service for Prometheus workspace encrypted with a
 * customer managed key, Amazon Managed Service for Prometheus creates the three grants on your behalf by sending
 * CreateGrant requests to AWS KMS", made as the caller, as its AWS CloudTrail examples show, as is the DescribeKey that
 * checks the key. Which requests those are, and the members each sends, come from the generated table
 * ({@link IamAuthorizedActions#forwarded}); only the key is the workspace's to name.
 */
@ApplicationScoped
public class ApsWorkspaceKeys {

    /** The operation whose request names a workspace's customer managed key. */
    static final String CREATE_WORKSPACE = "CreateWorkspace";

    private final CallerKeyRequests requests;
    private final KmsService kms;

    @Inject
    ApsWorkspaceKeys(CallerKeyRequests requests, KmsService kms) {
        this.requests = requests;
        this.kms = kms;
    }

    /**
     * {@link #authorize}, then {@link #make}, for the workspace {@code workspaceArn} that {@code caller} creates with
     * the key {@code keyArn}. A null {@code caller} is one nobody checks, with IAM enforcement off.
     */
    public Runnable create(String keyArn, String workspaceArn, Caller caller) {
        authorize(CREATE_WORKSPACE, keyArn, workspaceArn, caller);
        return make(CREATE_WORKSPACE, keyArn, workspaceArn);
    }

    /**
     * Checks the caller {@code authorization} names for each request {@code operation} has AMP make to AWS KMS for the
     * key {@code keyArn}, a KMS key's ARN as the model's pattern has it, in the order the table gives them, then the
     * key itself. Nothing for a request naming no key, and the key alone with IAM enforcement off. The guide gives no
     * error for either, so each is the one the model gives the operation for it.
     *
     * @param workspaceArn the workspace the key is for, whose Region AMP sends the requests from
     * @throws AwsException {@code AccessDeniedException} with AWS KMS's message where the caller's policies or the
     *         key's refuse one of the requests, or IAM cannot tell the caller; {@code ValidationException} with AWS
     *         KMS's message for a key AWS KMS holds nothing under, or one that is not a symmetric encryption key or
     *         not enabled
     */
    void authorize(String operation, String keyArn, String workspaceArn, String authorization) {
        authorize(operation, keyArn, workspaceArn, Caller.signer(authorization));
    }

    private void authorize(String operation, String keyArn, String workspaceArn, Caller caller) {
        if (keyArn == null) {
            return;
        }
        requests.authorize(namespaced(operation), caller, keyArn, workspaceArn, Map.of(),
                ApsWorkspaceKeys::unusable);
        AwsArnUtils.Arn key = AwsArnUtils.parse(keyArn);
        kms.dataKeyRefusal(keyArn, key.accountId(), key.region()).ifPresent(refusal -> {
            throw unusable(refusal.error());
        });
    }

    /**
     * Makes, as AMP, each request {@code operation} has AMP make to AWS KMS for the key {@code keyArn}, in the order
     * the table gives them, sent to AWS KMS in the Region of the workspace {@code workspaceArn} names, in the key's
     * account, with none of the caller's credentials, once {@link #authorize} has passed: the DescribeKey that, the
     * guide says, verifies "the AWS KMS customer managed key associated with your workspace exists in the account and
     * region", so a key of another Region is refused as AWS KMS refuses its ARN there, and the grant AMP creates on the
     * key, so ListGrants lists it.
     *
     * @return what retires, as AMP, the grants made, for a workspace that is then not stored
     * @throws AwsException {@code ValidationException} with AWS KMS's message where AWS KMS refuses a request, the
     *         grants made before it retired
     */
    Runnable make(String operation, String keyArn, String workspaceArn) {
        if (keyArn == null) {
            return () -> { };
        }
        try {
            List<String> grants = requests.make(namespaced(operation), keyArn, workspaceArn, Map.of());
            return () -> requests.retire(grants, keyArn, workspaceArn);
        } catch (AwsException e) {
            throw unusable(e);
        }
    }

    /** The error AMP answers a request with whose key AWS KMS refuses with {@code error}, as the model gives it. */
    private static AwsException unusable(AwsException error) {
        return new AwsException("ValidationException",
                AwsErrorMessages.relayed(error.getMessage(), "Kms", error.getHttpStatus()), 400);
    }

    private static String namespaced(String operation) {
        return ApsService.NAMESPACE + ":" + operation;
    }
}
