package io.floci.aws.services.rds;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.iam.IamAuthorizedActions.Forwarded;
import io.floci.aws.services.kms.CallerKeyRequests;
import io.floci.aws.services.kms.KmsService;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;

/**
 * The AWS KMS key an RDS request names for the storage of what it creates: "When RDS uses a customer managed key in
 * cryptographic operations, it acts on behalf of the user who is creating or changing the RDS resource"
 * (https://docs.aws.amazon.com/AmazonRDS/latest/UserGuide/Overview.Encryption.Keys.html). What that user needs on the
 * key comes from the generated table ({@link IamAuthorizedActions#forwarded}). The page says nothing of what RDS's
 * grants hold, so none is made: a policy that limits one by it refuses the request. The same goes for a Neptune DB
 * cluster, for which the user guide of Neptune asks more
 * (https://docs.aws.amazon.com/neptune/latest/userguide/encrypt.html#encrypt-key-permissions).
 */
@ApplicationScoped
public class RdsStorageKeys {

    /** The names the table gives the operations of RDS and those of Neptune. */
    static final String RDS = "rds";
    static final String NEPTUNE = "neptune";

    private final CallerKeyRequests requests;
    private final KmsService kms;

    @Inject
    public RdsStorageKeys(CallerKeyRequests requests, KmsService kms) {
        this.requests = requests;
        this.kms = kms;
    }

    /**
     * Has {@code caller} use the key {@code named} names, by its ID, its ARN or an alias, for {@code resourceArn}. The
     * page asks nothing of who uses the AWS managed key of RDS, the one of the resource's own account, which is
     * Neptune's too.
     *
     * @param service   {@link #RDS} or {@link #NEPTUNE}
     * @param operation the request's operation, {@code CreateDBInstance}
     * @return the ARN of the key itself
     * @throws AwsException AWS KMS's, where the caller may not, or the key cannot encrypt it
     */
    String require(String service, String operation, Caller caller, String named, String resourceArn) {
        AwsArnUtils.Arn resource = AwsArnUtils.parse(resourceArn);
        Optional<String> managed = kms.findKeyArnOfAccount(named, resource.accountId(), resource.region())
                .filter(arn -> kms.isAwsManagedKeyOf(arn, RDS, resource.accountId()));
        List<Forwarded> uses = IamAuthorizedActions.forwarded(service + ":" + operation);
        if (uses.isEmpty()) {
            throw new IllegalStateException("The generated IAM table gives " + operation + " of " + service
                    + " no request to AWS KMS");
        }
        return requests.requireDataKey(managed.isPresent() ? List.of() : uses, caller, managed.orElse(named),
                resourceArn);
    }
}
