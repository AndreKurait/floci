package io.floci.aws.services.batch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.batch.model.BatchJob;
import io.floci.aws.services.ecs.EcsResourceType;
import io.floci.aws.services.ecs.container.ContainerCredentialsEndpoint;
import io.floci.aws.services.ecs.container.EcsRoleTrust;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.iam.model.SessionCredential;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.Map;
import java.util.Optional;

/**
 * Hands a job's container a session of its {@code jobRoleArn}, "the IAM role that the container can assume for AWS
 * permissions". The page refers to the IAM roles of Amazon ECS tasks for it, as AWS Batch runs a job as one, so the
 * session is handed as a task's is: through the container credentials endpoint, whose path is in one variable, and as
 * keys where the job's Docker network cannot serve the endpoint. It ends with the attempt.
 *
 * <p>With IAM enforcement on, a role that does not exist or does not let {@code ecs-tasks.amazonaws.com} assume it
 * fails the attempt before its container is made. With enforcement off, the trust policy is not evaluated, and a job
 * whose role does not exist runs without a session.
 *
 * @see <a href="https://docs.aws.amazon.com/batch/latest/APIReference/API_ContainerProperties.html">AWS's page</a>
 */
@ApplicationScoped
public class BatchJobRoleCredentials {

    private static final Logger LOG = Logger.getLogger(BatchJobRoleCredentials.class);

    /**
     * What a container is given of its job role.
     *
     * @param env the variables that hand it its session, none without one
     * @param linkLocalAddress its own address on its network, from which it reaches the endpoint; null without one
     */
    record JobCredentials(Map<String, String> env, String linkLocalAddress) {

        static final JobCredentials NONE = new JobCredentials(Map.of(), null);
    }

    private final EmulatorConfig config;
    private final EcsTaskRoleCredentials sessions;
    private final ContainerCredentialsEndpoint endpoint;
    private final EcsRoleTrust trust;

    @Inject
    public BatchJobRoleCredentials(EmulatorConfig config, EcsTaskRoleCredentials sessions,
                                   ContainerCredentialsEndpoint endpoint, EcsRoleTrust trust) {
        this.config = config;
        this.sessions = sessions;
        this.endpoint = endpoint;
        this.trust = trust;
    }

    /**
     * Mints the session of one container of {@code job} and readies what serves it, before the container is made.
     *
     * @param run     the one attempt, of one node, that the session belongs to until {@link #revoke}
     * @param roleArn the container's job role, null for none
     * @param network the Docker network the container joins, empty for the default bridge
     * @throws AwsException with the reason the attempt fails for, when the role cannot be assumed
     */
    JobCredentials provision(BatchJob job, String run, String roleArn, Optional<String> network) {
        if (roleArn == null || roleArn.isBlank()) {
            return JobCredentials.NONE;
        }
        String account = AwsArnUtils.parse(job.getJobArn()).accountId();
        String task = taskArn(job);
        boolean enforced = config.services().iam().enforcementEnabled();
        if (enforced) {
            trust.requireAssumable(task, roleArn, account);
        }
        Optional<String> path = sessions.issue(run, roleArn, account, job.getJobId(), Instant.now());
        if (path.isEmpty()) {
            if (enforced) {
                throw EcsRoleTrust.notAssumable(roleArn);
            }
            LOG.warnv("Batch job {0} names the job role {1}, which does not exist: it runs without its credentials",
                    job.getJobId(), roleArn);
            return JobCredentials.NONE;
        }
        sessions.requireTrustOnRenewal(run, () -> !config.services().iam().enforcementEnabled()
                || trust.stillAssumable(task, roleArn, account));
        try {
            Optional<String> address = endpoint.serve(network, run);
            if (address.isPresent()) {
                return new JobCredentials(Map.of(ContainerCredentialsEndpoint.RELATIVE_URI, path.get()),
                        address.get());
            }
        } catch (IllegalStateException e) {
            LOG.warnv("Batch job {0}: the container credentials endpoint cannot be served on network {1} ({2}), so its "
                    + "role''s session is handed as keys", job.getJobId(), network.orElse(null), e.getMessage());
        }
        SessionCredential session = sessions.resolveByPath(path.get(), Instant.now())
                .orElseThrow(() -> EcsRoleTrust.notAssumable(roleArn));
        return new JobCredentials(ContainerCredentialsEndpoint.asKeys(session), null);
    }

    /** Ends the session of {@code run}, however the attempt ended. */
    void revoke(String run) {
        sessions.revoke(run);
    }

    /** Gives back the address of {@code run}, once no container has it. */
    void releaseAddress(String run) {
        endpoint.release(run);
    }

    /**
     * The ECS task that AWS Batch runs {@code job} as, for {@code aws:SourceArn} of its roles' trust policies: the
     * Amazon ECS guide has {@code arn:aws:ecs:us-west-2:111122223333:*} there, and no more specific value is supported.
     */
    static String taskArn(BatchJob job) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(job.getJobArn());
        return new AwsArnUtils.Arn(arn.partition(), "ecs", arn.region(), arn.accountId(),
                EcsResourceType.TASK.prefix() + job.getJobId()).toString();
    }
}
