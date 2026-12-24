package io.floci.aws.services.mwaa;

import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.aws.services.mwaa.model.Environment;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.List;
import java.util.Optional;

/**
 * The session of its {@code ExecutionRoleArn} that an environment's DAG code runs with, minted and rotated as an ECS
 * task's is and owned by the environment, whose containers can keep it across a restart of Floci. With IAM enforcement
 * on the role has to trust Amazon MWAA for the environment, else there is no session.
 */
@ApplicationScoped
public class MwaaExecutionRole {

    /** The session name Amazon MWAA gives, as CloudTrail shows it (AWS re:Post, "mwaa-secrets-integration-issues"). */
    static final String SESSION_NAME = "AmazonMWAA-airflow";

    private static final Logger LOG = Logger.getLogger(MwaaExecutionRole.class);

    private final EcsTaskRoleCredentials sessions;
    private final ServiceRoleAuthorizer serviceRoles;

    @Inject
    public MwaaExecutionRole(EcsTaskRoleCredentials sessions, ServiceRoleAuthorizer serviceRoles) {
        this.sessions = sessions;
        this.serviceRoles = serviceRoles;
    }

    /**
     * The environment's execution role as Amazon MWAA assumes it: as the principal of its environments, one of the two
     * AWS has the role trust, with the environment's ARN as {@code aws:SourceArn}.
     */
    static ServiceRole assumedFor(Environment environment) {
        return new ServiceRole(environment.getExecutionRoleArn(),
                MwaaEnvironmentManager.environmentAccount(environment), ServicePrincipals.of("airflow-env"),
                environment.getArn());
    }

    /**
     * The environment's current session, a new one when there is none or it nears its end. Empty when its account has
     * no such role or Amazon MWAA may not assume it. One at a time, so a renewal that read the role before an update
     * changed it cannot end the new role's session.
     */
    synchronized Optional<SessionCredential> current(Environment environment) {
        ServiceRole role = assumedFor(environment);
        Optional<String> refusal = serviceRoles.refusal(role.arn(), role.accountId(), role.servicePrincipal(),
                role.sourceArn(), List.of());
        if (refusal.isPresent()) {
            LOG.warnv("MWAA environment {0} gets no session of its execution role: {1}", environment.getName(),
                    refusal.get());
            return Optional.empty();
        }
        Instant now = Instant.now();
        return sessions.issueAcrossRestarts(environment.getArn(), environment.getExecutionRoleArn(),
                        MwaaEnvironmentManager.environmentAccount(environment), SESSION_NAME, now)
                .flatMap(path -> sessions.resolveByPath(path, now));
    }

    /** How often to ask for the current session, so that a failed attempt is repeated before the last one ends. */
    long renewalIntervalSeconds() {
        return Math.max(1, sessions.rotationWindowSeconds() / 4);
    }

    void revoke(Environment environment) {
        sessions.revokeAcrossRestarts(environment.getArn(), MwaaEnvironmentManager.environmentAccount(environment));
    }
}
