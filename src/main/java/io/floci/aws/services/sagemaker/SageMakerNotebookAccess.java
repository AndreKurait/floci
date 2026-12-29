package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.secretsmanager.ManagedSecretCallerAccess;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

/**
 * What a caller needs outside SageMaker for a notebook instance, with IAM enforcement on: the developer guide's
 * <a href="https://docs.aws.amazon.com/sagemaker/latest/dg/api-permissions-reference.html">API permissions
 * reference</a> lists, for the calls that create, start and delete one, the actions on its network interface, on the
 * KMS key of its volume and on the secret of a Git repository. The key's are asked as SageMaker's calls for the caller.
 */
@ApplicationScoped
public class SageMakerNotebookAccess {

    private static final String SAGEMAKER = "sagemaker";
    private static final List<String> LOOKUPS = List.of("ec2:DescribeSecurityGroups", "ec2:DescribeSubnets",
            "ec2:DescribeVpcs");

    private final ManagedSecretCallerAccess callerAccess;
    private final ForwardedRequestAuthorizer requests;
    private final RegionResolver regions;

    @Inject
    public SageMakerNotebookAccess(ManagedSecretCallerAccess callerAccess, ForwardedRequestAuthorizer requests,
                                   RegionResolver regions) {
        this.callerAccess = callerAccess;
        this.requests = requests;
        this.regions = regions;
    }

    /**
     * Refuses a caller that may not launch an instance in {@code subnetId} with {@code securityGroupIds}, null for one
     * in no VPC of its own, its volume encrypted with {@code kmsKeyId}, null for none, reading {@code secretArns}.
     *
     * @param again whether the instance was launched before, and has its interface
     */
    void requireMayLaunch(Caller caller, String region, String subnetId, List<String> securityGroupIds,
                          String kmsKeyId, Collection<String> secretArns, boolean again) {
        if (!callerAccess.enforces()) {
            return;
        }
        if (subnetId != null) {
            MultivaluedMap<String, String> made = new MultivaluedHashMap<>(Map.of("SubnetId", subnetId));
            for (int position = 0; position < securityGroupIds.size(); position++) {
                made.putSingle("SecurityGroupId." + (position + 1), securityGroupIds.get(position));
            }
            requireMaySend(caller, "ec2:CreateNetworkInterface", made, region);
            List<String> lookups = new ArrayList<>(LOOKUPS);
            if (again) {
                lookups.add("ec2:DescribeNetworkInterfaces");
            }
            lookups.forEach(lookup -> requireMaySend(caller, lookup, new MultivaluedHashMap<>(), region));
        }
        if (kmsKeyId != null) {
            asSageMaker(() -> callerAccess.requireMayUseKey(caller, SAGEMAKER,
                    keyActions(again ? "StartNotebookInstance" : "CreateNotebookInstance"), kmsKeyId, region));
        }
        secretArns.forEach(secret -> asSageMaker(() -> callerAccess.requireMay(caller, SAGEMAKER,
                "secretsmanager:GetSecretValue", secret)));
    }

    /** Refuses a caller that may not delete the instance with this interface and key, null for either it lacks. */
    void requireMayDelete(Caller caller, String region, String networkInterfaceId, String kmsKeyId) {
        if (!callerAccess.enforces()) {
            return;
        }
        if (networkInterfaceId != null) {
            requireMaySend(caller, "ec2:DeleteNetworkInterface",
                    new MultivaluedHashMap<>(Map.of("NetworkInterfaceId", networkInterfaceId)), region);
        }
        if (kmsKeyId != null) {
            asSageMaker(() -> callerAccess.requireMayUseKey(caller, SAGEMAKER, keyActions("DeleteNotebookInstance"),
                    kmsKeyId, region));
        }
    }

    /** What the reference lists of AWS KMS for {@code operation}; listing nothing would leave the key unchecked. */
    private static List<String> keyActions(String operation) {
        List<Forwarded> uses = IamAuthorizedActions.forwarded(SAGEMAKER + ":" + operation);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives " + operation + " no request to AWS KMS");
        }
        return uses.stream().map(Forwarded::action).toList();
    }

    private void requireMaySend(Caller caller, String operation, MultivaluedMap<String, String> request,
                                String region) {
        requests.requestRefusal(caller, operation, SentRequest.form(request), regions.partitionForRegion(region),
                region, regions.getAccountId()).ifPresent(refusal -> {
                    throw new AwsException("AccessDeniedException", refusal, 403);
                });
    }

    /** Runs a check of Secrets Manager's and KMS's callers, whose refusals take the codes SageMaker answers with. */
    private static void asSageMaker(Runnable check) {
        try {
            check.run();
        } catch (AwsException e) {
            throw "AccessDenied".equals(e.getErrorCode())
                    ? new AwsException("AccessDeniedException", e.getMessage(), 403)
                    : SageMakerService.validation(e.getMessage());
        }
    }
}
