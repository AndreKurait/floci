package io.floci.aws.services.ecs.container;

import com.github.dockerjava.api.model.AuthConfig;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.core.common.docker.ContainerLogSink;
import io.floci.aws.services.ec2.Ec2ResourceType;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.services.ecr.registry.EcrWorkloadImagePull;
import io.floci.aws.services.ecs.EcsResourceType;
import io.floci.aws.services.ecs.model.EcsTask;
import io.floci.aws.services.ecs.model.LaunchType;
import io.floci.aws.services.ecs.model.TaskDefinition;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ServiceRoleAuthorizer;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.InstanceProfile;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/** Selects the agent's image-pull and log-writing identities independently of the task's application credentials. */
@ApplicationScoped
public class EcsImagePullService {
    private record PullRole(String arn, String servicePrincipal, String sourceArn) {}

    private final EmulatorConfig config;
    private final Ec2Service ec2;
    private final IamService iam;
    private final ServiceRoleAuthorizer roles;
    private final EcrWorkloadImagePull pulls;

    @Inject
    public EcsImagePullService(EmulatorConfig config, Ec2Service ec2, IamService iam,
                              ServiceRoleAuthorizer roles, EcrWorkloadImagePull pulls) {
        this.config = config;
        this.ec2 = ec2;
        this.iam = iam;
        this.roles = roles;
        this.pulls = pulls;
    }

    public <T> T pull(EcsTask task, TaskDefinition definition, String containerInstanceId,
                      String imageUri, Function<Supplier<AuthConfig>, T> operation) {
        if (!config.services().iam().enforcementEnabled() || EcrRegistryManager.ecrImage(imageUri, config).isEmpty()) {
            return operation.apply(null);
        }
        if (!AwsArnUtils.isArnFor(task.getTaskArn(), "ecs")) {
            throw denied("The task identity is unavailable.");
        }
        AwsArnUtils.Arn source = AwsArnUtils.parse(task.getTaskArn());
        if (!source.resource().startsWith(EcsResourceType.TASK.prefix())) {
            throw denied("The task identity is unavailable.");
        }
        PullRole role = switch (task.getLaunchType()) {
            case EC2 -> instanceRole(source, containerInstanceId, EcsImagePullService::denied);
            case FARGATE, EXTERNAL, MANAGED_INSTANCES -> new PullRole(executionRole(task, definition),
                    ServicePrincipals.of("ecs-tasks"), task.getTaskArn());
            case null, default -> throw denied("The image-pull identity for this launch type is unavailable.");
        };
        Optional<String> refusal = roles.refusal(role.arn(), source.accountId(),
                role.servicePrincipal(), role.sourceArn(), List.of());
        if (refusal.isPresent()) {
            throw denied(refusal.get());
        }
        return pulls.withAuthenticatedRolePull(imageUri, role.arn(), task.getTaskArn(), operation);
    }

    private static String executionRole(EcsTask task, TaskDefinition definition) {
        String role = executionRoleArn(task, definition);
        if (role == null || role.isBlank()) {
            throw denied("The task execution role is unavailable.");
        }
        return role;
    }

    /** The role RunTask's {@code overrides.executionRoleArn} names, else the task definition's, null for neither. */
    public static String executionRoleArn(EcsTask task, TaskDefinition definition) {
        String override = task.getOverrides() == null ? null : task.getOverrides().getExecutionRoleArn();
        return override != null ? override : definition.getExecutionRoleArn();
    }

    /**
     * Whose permissions the {@code awslogs} driver writes the task's logs with: "The ecsTaskExecutionRole is used when
     * it's assigned to the task", and a task without one on a container instance has the instance's role write them.
     * Empty for a task Floci runs on no EC2 instance it has, where AWS would leave it unplaced: nothing says whose
     * permissions its logs need, so none may be written.
     *
     * @param containerInstanceId the EC2 instance the task's container instance is, null when it has none
     * @throws AwsException when the instance has no role
     */
    Optional<ContainerLogSink.Writer> logWriter(EcsTask task, TaskDefinition definition, String containerInstanceId) {
        AwsArnUtils.Arn source = AwsArnUtils.parse(task.getTaskArn());
        if (!writesLogsAsInstance(task, definition)) {
            return Optional.of(new ContainerLogSink.Writer(source.accountId(), executionRoleArn(task, definition),
                    ServicePrincipals.of("ecs-tasks"), task.getTaskArn()));
        }
        if (containerInstanceId == null
                || ec2.findInstanceForAccount(source.accountId(), source.region(), containerInstanceId).isEmpty()) {
            return Optional.empty();
        }
        PullRole instance = instanceRole(source, containerInstanceId, EcsImagePullService::logsDenied);
        return Optional.of(new ContainerLogSink.Writer(source.accountId(), instance.arn(),
                instance.servicePrincipal(), instance.sourceArn()));
    }

    /** Whether the role of the task's container instance writes its {@code awslogs} logs. */
    public static boolean writesLogsAsInstance(EcsTask task, TaskDefinition definition) {
        String executionRole = executionRoleArn(task, definition);
        return task.getLaunchType() == LaunchType.EC2 && (executionRole == null || executionRole.isBlank())
                && definition.getContainerDefinitions().stream().anyMatch(EcsContainerManager::writesAwsLogs);
    }

    private PullRole instanceRole(AwsArnUtils.Arn task, String instanceId, Function<String, AwsException> denied) {
        if (instanceId == null || instanceId.isBlank()) {
            throw denied.apply("The container instance is unavailable.");
        }
        Instance instance = ec2.findInstanceForAccount(task.accountId(), task.region(), instanceId)
                .orElseThrow(() -> denied.apply("The container instance is unavailable."));
        String profileArn = instance.getIamInstanceProfileArn();
        if (!AwsArnUtils.isArnFor(profileArn, "iam")) {
            throw denied.apply("The container instance profile is unavailable.");
        }
        AwsArnUtils.Arn parsed = AwsArnUtils.parse(profileArn);
        if (!parsed.resource().startsWith(IamResourceType.INSTANCE_PROFILE.prefix()) || !parsed.accountId().equals(task.accountId())
                || !parsed.partition().equals(task.partition())) {
            throw denied.apply("The container instance profile is unavailable.");
        }
        String name = parsed.resource().substring(parsed.resource().lastIndexOf('/') + 1);
        InstanceProfile profile = iam.findInstanceProfile(task.accountId(), name)
                .filter(found -> profileArn.equals(found.getArn()))
                .orElseThrow(() -> denied.apply("The container instance profile is unavailable."));
        if (profile.getRoleNames().size() != 1 || instance.getIamInstanceProfileId() != null
                && !instance.getIamInstanceProfileId().equals(profile.getInstanceProfileId())) {
            throw denied.apply("The container instance profile is unavailable.");
        }
        IamRole role = iam.findRole(task.accountId(), profile.getRoleNames().getFirst())
                .orElseThrow(() -> denied.apply("The container instance role is unavailable."));
        String source = AwsArnUtils.Arn.of("ec2", task.region(), task.accountId(), Ec2ResourceType.INSTANCE.prefix() + instanceId).toString();
        return new PullRole(role.getArn(), ServicePrincipals.of("ec2"), source);
    }

    private static AwsException denied(String reason) {
        return new AwsException("ResourceInitializationError", "Unable to pull container image: " + reason, 400);
    }

    /** What a task stops with when a container cannot open its log stream: ECS's "failed to initialize logging driver". */
    static AwsException logsDenied(String reason) {
        return new AwsException("ResourceInitializationError", "ResourceInitializationError: failed to initialize "
                + "logging driver: failed to create Cloudwatch log stream: " + reason, 400);
    }
}
