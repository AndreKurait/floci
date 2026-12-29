package io.floci.aws.services.redshift;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import io.floci.aws.services.iam.IamAuthorizedActions;
import io.floci.aws.services.kms.CallerKeyRequests;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.util.List;

/**
 * Whether whoever has Amazon Redshift or Redshift Serverless encrypt with the AWS KMS key a request names may use it.
 * AWS's own CloudFormation handlers call Redshift as whom the stack acts as and list what that needs of AWS KMS, so
 * with IAM enforcement on the caller of an operation is asked for it, by the generated table
 * ({@link IamAuthorizedActions#forwarded}). The request handlers and the stack types ask here before they make or
 * change anything. Redshift's own AWS managed key needs nothing of the caller, and a request without a key is not
 * checked.
 *
 * <p>"Amazon Redshift supports only symmetric encryption KMS keys"
 * (https://docs.aws.amazon.com/kms/latest/developerguide/services-redshift.html), so a key of another kind is refused
 * with enforcement off too. No AWS source gives the answer for a key that is not enabled, nor, for anything but a new
 * cluster and a snapshot copy grant, for one that is not there: with enforcement off those are taken.
 */
@ApplicationScoped
public class RedshiftKeyAccess {

    /** The service the AWS managed key {@code aws/redshift} is named after. */
    private static final String REDSHIFT = "redshift";
    private static final String SERVERLESS = "redshift-serverless";
    private static final String CREATE_CLUSTER = "CreateCluster";
    private static final String MODIFY_CLUSTER = "ModifyCluster";
    private static final String GRANT_KEY =
            "Unable to create snapshot copy grant. The KMS key '%s' does not exist or is inaccessible.";

    /**
     * How an operation answers a caller who may not use the key and a key it cannot use. The errors are those of the
     * operation's API model, for a refused caller the ones the password that Redshift manages is refused with. The model
     * of {@code CreateIntegration} has none for a refused caller, so it answers as a restore. AWS's text is recorded
     * for a create, of a cluster and of a snapshot copy grant, with a key AWS KMS does not hold.
     */
    private enum Answers {
        CREATE("DependentServiceAccessDenied", 403, "InvalidParameterValue",
                "Unable to create encrypted cluster. The key '%s' is inaccessible."),
        RESTORE_OR_JOIN("DependentServiceAccessDenied", 403, "InvalidParameterValue", "The key '%s' is inaccessible."),
        MODIFY("UnauthorizedOperation", 400, "InvalidParameterValue", "The key '%s' is inaccessible."),
        NAMESPACE("AccessDeniedException", 403, "ValidationException", "The key '%s' is inaccessible.");

        private final String denied;
        private final int deniedStatus;
        private final String unusable;
        private final String text;

        Answers(String denied, int deniedStatus, String unusable, String text) {
            this.denied = denied;
            this.deniedStatus = deniedStatus;
            this.unusable = unusable;
            this.text = text;
        }
    }

    private static final Logger LOG = Logger.getLogger(RedshiftKeyAccess.class);

    private final EmulatorConfig config;
    private final CallerKeyRequests requests;
    private final RegionResolver regions;

    @Inject
    public RedshiftKeyAccess(EmulatorConfig config, CallerKeyRequests requests, RegionResolver regions) {
        this.config = config;
        this.requests = requests;
        this.regions = regions;
    }

    /**
     * Checks that {@code caller} may have the cluster {@code identifier} encrypted with {@code key}, by its ID, its ARN
     * or an alias.
     *
     * @param operation {@code CreateCluster}, {@code RestoreFromClusterSnapshot} or {@code ModifyCluster}
     * @throws AwsException {@code DependentServiceAccessDenied} for a caller who may not, or for a modify, which has no
     *         such error, {@code UnauthorizedOperation}; {@code InvalidParameterValue} for a key that cannot be used
     */
    public void requireForCluster(String operation, Caller caller, String identifier, String key, String region) {
        Answers answers = switch (operation) {
            case CREATE_CLUSTER -> Answers.CREATE;
            case MODIFY_CLUSTER -> Answers.MODIFY;
            default -> Answers.RESTORE_OR_JOIN;
        };
        require(REDSHIFT, operation, caller, key, RedshiftResourceType.CLUSTER.resource(identifier), region, answers);
    }

    /** As {@link #requireForCluster}, for the integration that {@code CreateIntegration} makes. */
    public void requireForIntegration(Caller caller, String key, String region) {
        require(REDSHIFT, "CreateIntegration", caller, key, RedshiftResourceType.INTEGRATION.resource("*"), region,
                Answers.RESTORE_OR_JOIN);
    }

    /**
     * As {@link #requireForCluster}, for a Redshift Serverless namespace.
     *
     * @param operation {@code CreateNamespace} or {@code UpdateNamespace}
     * @throws AwsException {@code AccessDeniedException}, or {@code ValidationException} for a key that cannot be used
     */
    public void requireForNamespace(String operation, Caller caller, String key, String region) {
        require(SERVERLESS, operation, caller, key, "*", region, Answers.NAMESPACE);
    }

    /**
     * Checks that {@code key} can encrypt the snapshots copied under the grant {@code name}. AWS's handler of the stack
     * type lists nothing of AWS KMS that its caller needs, so {@code caller} is asked for nothing.
     *
     * @throws AwsException {@code InvalidParameterValue}
     */
    public void requireForCopyGrant(Caller caller, String name, String key, String region) {
        if (isNamed(key)) {
            try {
                requests.requireKey(List.of(), caller, key, regions.buildArn(REDSHIFT, region,
                        RedshiftResourceType.SNAPSHOT_COPY_GRANT.resource(name)));
            } catch (AwsException refusal) {
                throw unusable("InvalidParameterValue", GRANT_KEY.formatted(key), refusal);
            }
        }
    }

    private void require(String service, String operation, Caller caller, String key, String resource, String region,
                         Answers answers) {
        if (!isNamed(key)) {
            return;
        }
        try {
            requests.requireKey(service + ":" + operation, REDSHIFT, caller, key,
                    regions.buildArn(service, region, resource));
        } catch (AwsException refusal) {
            if (RedshiftManagedSecretAccess.ACCESS_DENIED.equals(refusal.getErrorCode())) {
                throw new AwsException(answers.denied, refusal.getMessage(), answers.deniedStatus);
            }
            boolean missing = "NotFoundException".equals(refusal.getErrorCode());
            if (missing && answers != Answers.CREATE && !config.services().iam().enforcementEnabled()) {
                LOG.debugv("{0} takes a key AWS KMS does not hold: {1}", operation, refusal.getMessage());
                return;
            }
            throw unusable(answers.unusable, answers.text.formatted(key), refusal);
        }
    }

    private static boolean isNamed(String key) {
        return key != null && !key.isBlank();
    }

    private static AwsException unusable(String code, String text, AwsException refusal) {
        LOG.infov("{0} AWS KMS: {1}", text, refusal.getMessage());
        return new AwsException(code, text, 400);
    }
}
