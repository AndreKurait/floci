package io.floci.aws.services.codebuild;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.codebuild.model.Project;
import io.floci.aws.services.ecs.container.ContainerCredentialsEndpoint;
import io.floci.aws.services.ecs.container.EcsTaskRoleCredentials;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.ServiceRoleRequestAuthorizer.ServiceRole;
import io.floci.aws.services.iam.model.SessionCredential;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Hands a build a session of its project's service role, as CodeBuild does: "CodeBuild uses the
 * service role for all operations that are performed on your behalf" (AWS CodeBuild User Guide,
 * Allow CodeBuild to interact with other AWS services). CodeBuild hands it through the container
 * credentials provider, one variable, {@code AWS_CONTAINER_CREDENTIALS_RELATIVE_URI}, whose path
 * the SDKs read at {@code http://169.254.170.2}, and no keys in the build's environment.
 *
 * <p>The session is the role's, minted in the project's account and named
 * {@code AWSCodeBuild-<the build id after the project's name>}, as CodeBuild names it, so
 * {@code GetCallerIdentity} answers its {@code assumed-role} ARN and IAM enforcement evaluates the
 * role's policies. It is served by the same credentials server and per-network proxy as an ECS
 * task's role, which start on a build's need whatever ECS's own setting says. On Docker's default
 * bridge no container can hold the link-local address that reaches the proxy, so there the same
 * session is handed as keys instead, and the build still runs as its role.
 *
 * <p>With IAM enforcement on, the role's trust policy is evaluated as CodeBuild's: a role that does not
 * allow {@code codebuild.amazonaws.com} to assume it for the build's project, the policy's
 * {@code aws:SourceArn} and {@code aws:SourceAccount} conditions included, mints nothing, as a role
 * that does not exist mints nothing. Either way the build fails before its first command, as CodeBuild
 * cannot assume the role, and with the one message, so the failure does not say which it was. With
 * enforcement off the trust policy is not evaluated: like an ECS task's, the session is minted for any
 * role that exists. A network whose endpoint cannot be served hands the session as keys.
 */
@ApplicationScoped
public class CodeBuildRoleCredentials {

    private static final Logger LOG = Logger.getLogger(CodeBuildRoleCredentials.class);
    private static final String SESSION_PREFIX = "AWSCodeBuild-";

    private final EcsTaskRoleCredentials sessions;
    private final ContainerCredentialsEndpoint endpoint;
    private final ServiceRoleAuthorizer roles;
    private final EmulatorConfig config;

    @Inject
    public CodeBuildRoleCredentials(EcsTaskRoleCredentials sessions, ContainerCredentialsEndpoint endpoint,
                                    ServiceRoleAuthorizer roles, EmulatorConfig config) {
        this.sessions = sessions;
        this.endpoint = endpoint;
        this.roles = roles;
        this.config = config;
    }

    /**
     * Mints the build's session and readies what serves it on the build's network, before the
     * build's container is made.
     *
     * @param project  the project the build is of, whose ARN is the source CodeBuild assumes the role for
     * @param buildArn the build's ARN, which owns the session and its address until {@link #releaseAddress}
     * @param roleArn  the service role the build was started with, the project's or StartBuild's
     * @param network  the Docker network the build's container joins, empty for the default bridge
     * @throws RoleNotFoundException when the role names no role in the account, or with IAM enforcement on does not
     *                               trust CodeBuild for the project; nothing is minted
     */
    public BuildCredentials provision(Project project, String buildArn, String buildId, String roleArn,
                                      String accountId, Optional<String> network) {
        Optional<String> refusal = refusal(project, roleArn);
        if (refusal.isPresent()) {
            LOG.debugv("Build {0}: CodeBuild may not assume its service role: {1}", buildId, refusal.get());
            throw new RoleNotFoundException(notAuthorized(roleArn));
        }
        String sessionName = SESSION_PREFIX + buildId.substring(buildId.indexOf(':') + 1);
        Optional<String> path = sessions.issue(buildArn, roleArn, accountId, sessionName, Instant.now());
        if (path.isEmpty()) {
            throw new RoleNotFoundException(notAuthorized(roleArn));
        }
        sessions.requireTrustOnRenewal(buildArn, () -> refusal(project, roleArn).isEmpty());
        try {
            Optional<String> address = endpoint.serve(network, buildArn);
            if (address.isPresent()) {
                return new BuildCredentials(Map.of(ContainerCredentialsEndpoint.RELATIVE_URI, path.get()),
                        address.get());
            }
        } catch (IllegalStateException e) {
            LOG.warnv("Build {0}: the container credentials endpoint cannot be served on network {1} ({2}), "
                    + "so the build''s session is handed as keys instead", buildId, network.orElse(null),
                    e.getMessage());
        }
        SessionCredential session = sessions.resolveByPath(path.get(), Instant.now()).orElseThrow(() ->
                new IllegalStateException("The session of " + roleArn + " was revoked as it was minted"));
        return new BuildCredentials(ContainerCredentialsEndpoint.asKeys(session), null);
    }

    /**
     * Why CodeBuild may not assume {@code roleArn} for {@code project}: with IAM enforcement on, a role in another
     * account, one that does not trust {@code codebuild.amazonaws.com} for the project, or a project whose identity
     * is not a CodeBuild project's. Empty when it may, and always with enforcement off. A role that does not exist
     * is left to {@code EcsTaskRoleCredentials.issue}, which mints nothing for it.
     */
    private Optional<String> refusal(Project project, String roleArn) {
        if (!config.services().iam().enforcementEnabled() || roleArn == null || roleArn.isBlank()) {
            return Optional.empty();
        }
        ServiceRole role;
        try {
            role = CodeBuildServiceRole.of(project, roleArn);
        } catch (AwsException e) {
            return Optional.of(e.getMessage());
        }
        return roles.refusal(role.arn(), role.accountId(), role.servicePrincipal(), role.sourceArn(), List.of());
    }

    private static String notAuthorized(String roleArn) {
        return "CodeBuild is not authorized to perform: sts:AssumeRole on " + roleArn;
    }

    /** Revokes every generation of the build's session, however the build ended. */
    public void revoke(String buildArn) {
        sessions.revoke(buildArn);
    }

    /** Returns the build's address to its network's pool, once its container is gone. */
    public void releaseAddress(String buildArn) {
        endpoint.release(buildArn);
    }

    /**
     * What the build's container is given: the variables that hand it its session, and its own
     * link-local address on the network, null on the default bridge.
     */
    public record BuildCredentials(Map<String, String> env, String linkLocalAddress) {
    }

    /** A build's service role that names no role in the project's account, or that CodeBuild may not assume. */
    public static final class RoleNotFoundException extends RuntimeException {
        RoleNotFoundException(String message) {
            super(message);
        }
    }
}
