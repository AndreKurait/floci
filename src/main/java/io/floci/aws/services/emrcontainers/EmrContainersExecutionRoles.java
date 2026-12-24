package io.floci.aws.services.emrcontainers;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnShapes;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.services.eks.EksService;
import io.floci.aws.services.eks.EksServiceAccountRoles;
import io.floci.aws.services.eks.model.Cluster;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Optional;

/**
 * Decides, with IAM enforcement on, whether the pods of a job run, an interactive endpoint or one of its kernels get a
 * session of their job execution role. On EMR on EKS no service assumes that role: its pods do, each as a service
 * account EMR makes for the role in the virtual cluster's namespace, so "an administrator must create a trust
 * relationship between the job execution role and the identity of the EMR managed service account"
 * (https://docs.aws.amazon.com/emr/latest/EMR-on-EKS-DevelopmentGuide/setting-up-trust-policy.html).
 */
@ApplicationScoped
public class EmrContainersExecutionRoles {

    // "Each job execution role - namespace mapping will require 3 associations for job submitter, driver and executor
    // pods" (EMR on EKS Development Guide, "Enable EKS Pod Identity on the EKS Cluster"). Floci's container is all
    // three, so its role has to be one each of them gets. The guide names no service accounts of an endpoint's pods.
    private static final List<String> COMPONENTS = List.of("client", "driver", "executor");

    private final EmulatorConfig config;
    private final EksService eksService;
    private final EksServiceAccountRoles serviceAccountRoles;

    @Inject
    public EmrContainersExecutionRoles(EmulatorConfig config, EksService eksService,
                                       EksServiceAccountRoles serviceAccountRoles) {
        this.config = config;
        this.eksService = eksService;
        this.serviceAccountRoles = serviceAccountRoles;
    }

    /**
     * Why what runs in {@code namespace} of {@code accountId}'s EKS cluster {@code eksCluster} may not have a session
     * of the job execution role {@code roleArn}, or empty when it may, as with IAM enforcement off.
     */
    public Optional<String> refusal(String roleArn, String accountId, String region, String eksCluster,
                                    String namespace) {
        if (!config.services().iam().enforcementEnabled()) {
            return Optional.empty();
        }
        Optional<Cluster> cluster = eksService.findAuthenticationCluster(accountId, region, eksCluster);
        if (cluster.isEmpty()) {
            return Optional.of("Cluster " + eksCluster + " does not exist.");
        }
        if (namespace == null) {
            return Optional.of("The virtual cluster names no namespace whose service accounts could assume "
                    + roleArn + ".");
        }
        for (String component : COMPONENTS) {
            Optional<String> refusal = serviceAccountRoles.refusal(cluster.get(), accountId, namespace,
                    serviceAccount(component, accountId, roleArn), roleArn);
            if (refusal.isPresent()) {
                return refusal;
            }
        }
        return Optional.empty();
    }

    /**
     * The service account of a Spark job's {@code component} for a role: "Construct Service Account Name:
     * emr-containers-sa-spark-%(SPARK_ROLE)s-%(AWS_ACCOUNT_ID)s-%(BASE36_ENCODED_ROLE_NAME)s", the role's name encoded
     * as the AWS CLI's {@code update-role-trust-policy} does, its characters the bytes of one number.
     */
    static String serviceAccount(String component, String accountId, String roleArn) {
        String roleName = Optional.ofNullable(roleArn).filter(AwsArnUtils::isArn).map(AwsArnUtils::parse)
                .flatMap(AwsArnShapes::roleName).orElse("");
        return "emr-containers-sa-spark-" + component + "-" + accountId + "-"
                + new BigInteger(1, roleName.getBytes(StandardCharsets.UTF_8)).toString(36);
    }
}
