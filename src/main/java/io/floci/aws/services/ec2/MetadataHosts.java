package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ContainerNetworkSettings;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.core.common.docker.ContainerStorageHelper;
import io.floci.aws.services.ec2.Ec2InstanceCredentials.RoleDelivery;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.services.iam.model.SessionCredential;
import io.floci.core.docker.FlociLabels;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;

import java.time.Clock;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Collectors;

/**
 * The containers Floci did not start that stand for hosts with roles of their own: an EC2 instance, a container task, or a
 * host outside EC2 to which another service hands a role's credentials. None of these holds a key on AWS, and none has to
 * here: whoever runs such a container names its roles in the label {@code io.floci.host}, and the instance metadata
 * service gives it sessions of them.
 *
 * <p>Which container asks is decided by the address its connection comes from, as Docker gives it at that moment. A header
 * never counts, nor does an address remembered from an earlier container. The label is read from Docker, and counts only
 * where the operator set it:
 * <ul>
 *   <li>not on a container Floci made, as a workload may choose labels of those (an ECS task definition's
 *   {@code dockerLabels}, the image a task runs), so that no workload gives itself a role;</li>
 *   <li>not when it comes from the container's image, whose labels Docker copies onto the container.</li>
 * </ul>
 * The role's trust policy decides as it does on AWS: it has to let the service the label names assume the role.
 */
@ApplicationScoped
public class MetadataHosts {

    /** The label whose value says which host a container stands for. */
    public static final String LABEL = FlociLabels.key("host");

    private static final Logger LOG = Logger.getLogger(MetadataHosts.class);
    /** As for an instance's credentials: new ones are there "at least five minutes before the expiration". */
    private static final long RENEW_SECONDS = 300;
    /** Docker lists a new container a moment after its first process runs, on a busy machine a second later. */
    private static final int LOOKS = 30;
    private static final long BETWEEN_LOOKS_MILLIS = 100;

    private final DockerClient docker;
    private final IamService iam;
    private final AssumeRolePolicyEvaluator trust;
    private final Ec2InstanceCredentials credentials;
    private final Clock clock;
    private final int looks;
    /** The labelled containers by ID, each read once, as labels never change; empty for one whose label does not count. */
    private final Map<String, Optional<MetadataHost>> hosts = new ConcurrentHashMap<>();
    private final Map<Taken, SessionCredential> sessions = new HashMap<>();

    /** A role that a container took through a version of the metadata service. */
    private record Taken(String containerId, String roleId, RoleDelivery delivery) {}

    @Inject
    public MetadataHosts(DockerClient docker, IamService iam, AssumeRolePolicyEvaluator trust) {
        this(docker, iam, trust, Clock.systemUTC(), LOOKS);
    }

    MetadataHosts(DockerClient docker, IamService iam, AssumeRolePolicyEvaluator trust, Clock clock, int looks) {
        this.docker = docker;
        this.iam = iam;
        this.trust = trust;
        // Only issues sessions here: trusts(...) asks the role's trust policy before each answer.
        this.credentials = new Ec2InstanceCredentials(iam, null);
        this.clock = clock;
        this.looks = looks;
    }

    /**
     * The host whose container has {@code address} now; empty when no container has it, or none that stands for a host.
     * A container that has just started can ask before Docker lists it, so an address nobody has yet is looked for again
     * for three seconds: on AWS an instance finds the service from its first moment.
     */
    Optional<MetadataHost> at(String address) {
        try {
            for (int look = 1; ; look++) {
                List<Container> labelled = docker.listContainersCmd().withLabelFilter(List.of(LABEL)).exec();
                hosts.keySet().retainAll(labelled.stream().map(Container::getId).collect(Collectors.toSet()));
                List<Container> holders = labelled.stream().filter(container -> hasAddress(container, address)).toList();
                if (holders.size() == 1) {
                    Container container = holders.getFirst();
                    return hosts.computeIfAbsent(container.getId(), id -> read(container, address));
                }
                if (!holders.isEmpty() || look >= looks) {
                    return Optional.empty();
                }
                Thread.sleep(BETWEEN_LOOKS_MILLIS);
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return Optional.empty();
        } catch (RuntimeException e) {
            LOG.warnv("IMDS: {0} gets no answer, as Docker does not say which container has this address: {1}",
                    address, e.getMessage());
            return Optional.empty();
        }
    }

    private static boolean hasAddress(Container container, String address) {
        ContainerNetworkSettings settings = container.getNetworkSettings();
        if (settings == null || settings.getNetworks() == null) {
            return false;
        }
        for (ContainerNetwork network : settings.getNetworks().values()) {
            if (address.equals(network.getIpAddress()) || address.equals(network.getGlobalIPv6Address())) {
                return true;
            }
        }
        return false;
    }

    private Optional<MetadataHost> read(Container container, String address) {
        String refusal;
        if (ContainerStorageHelper.hasReservedLabel(container.getLabels())) {
            refusal = "Floci made this container, and its workload could have chosen the label";
        } else if (imageHasLabel(container.getImageId())) {
            refusal = "it comes from the container's image, not from who runs it";
        } else {
            try {
                MetadataHost host = MetadataHost.parse(container.getLabels().get(LABEL));
                host.setDockerContainerId(container.getId());
                host.setPrivateIpAddress(address);
                if (container.getCreated() != null) {
                    host.setLaunchTime(Instant.ofEpochSecond(container.getCreated()));
                }
                return Optional.of(host);
            } catch (IllegalArgumentException e) {
                refusal = e.getMessage();
            }
        }
        LOG.warnv("IMDS: the label {0} of container {1} does not count: {2}", LABEL, container.getId(), refusal);
        return Optional.empty();
    }

    private boolean imageHasLabel(String imageId) {
        ContainerConfig image = docker.inspectImageCmd(imageId).exec().getConfig();
        return image != null && image.getLabels() != null && image.getLabels().containsKey(LABEL);
    }

    /** The names of the roles this host takes, those its label names that IAM holds. */
    List<String> roleNames(MetadataHost host) {
        return host.roles().stream().flatMap(role -> held(host, role).stream()).map(IamRole::getRoleName).toList();
    }

    /** The role of the host's account that {@code declared} names; empty when there is none, or more than one. */
    private Optional<IamRole> held(MetadataHost host, MetadataHost.Role declared) {
        if (!declared.arn().endsWith("*")) {
            return iam.findRole(host.getOwnerId(), AwsArnUtils.afterLastSlash(declared.arn()))
                    .filter(role -> IamService.roleArnMatches(declared.arn(), role));
        }
        String start = declared.arn().substring(0, declared.arn().length() - 1);
        List<IamRole> found = RequestScopes.callAs(host.getOwnerId(), host.getRegion(), () -> iam.listRoles(null)).stream()
                .filter(role -> role.getArn().startsWith(start) && role.getArn().indexOf('/', start.length()) < 0).toList();
        if (found.size() > 1) {
            LOG.warnv("IMDS: {0} names {1} roles, so {2} gets none of them", declared.arn(), found.size(), host.getInstanceId());
        }
        return found.size() == 1 ? Optional.of(found.getFirst()) : Optional.empty();
    }

    /** What the metadata service answers for a role: its credentials, or that the role's trust policy refuses the service. */
    record Answer(SessionCredential credentials, String refusedService) {}

    /** The answer for the role {@code roleName} of this host; empty when it takes no role of that name. */
    Optional<Answer> credentials(MetadataHost host, String roleName, RoleDelivery delivery) {
        for (MetadataHost.Role declared : host.roles()) {
            Optional<IamRole> role = held(host, declared).filter(found -> found.getRoleName().equals(roleName));
            if (role.isPresent()) {
                return Optional.of(trusts(role.get(), host, declared)
                        ? new Answer(session(host, declared, role.get(), delivery), null)
                        : new Answer(null, declared.servicePrincipal()));
            }
        }
        return Optional.empty();
    }

    private boolean trusts(IamRole role, MetadataHost host, MetadataHost.Role declared) {
        Map<String, List<String>> keys = new HashMap<>(declared.context());
        Map<String, List<String>> tags = IamConditionContextResolver.resourceTagKeys(role.getArn(), role.getTags());
        if (tags != null) {
            keys.putAll(tags);
        }
        return trust.allowsService(role.getAssumeRolePolicyDocument(), declared.servicePrincipal(),
                declared.ofInstance() ? AwsArnUtils.Arn.of("ec2", host.getRegion(), host.getOwnerId(),
                        Ec2ResourceType.INSTANCE.prefix() + host.getInstanceId()).toString() : null,
                host.getOwnerId(), keys, clock.instant());
    }

    /** The host's current session of the role, or a new one when it has none that lasts. */
    private synchronized SessionCredential session(MetadataHost host, MetadataHost.Role declared, IamRole role,
                                                   RoleDelivery delivery) {
        Instant now = clock.instant();
        sessions.values().removeIf(session -> !session.getExpiration().isAfter(now));
        Taken taken = new Taken(host.getDockerContainerId(), role.getRoleId(), delivery);
        SessionCredential current = sessions.get(taken);
        if (current == null || !current.getExpiration().isAfter(now.plusSeconds(RENEW_SECONDS))) {
            current = declared.ofInstance() ? credentials.issue(host, role, delivery, now)
                    : credentials.issue(role, declared.sessionName(), now);
            sessions.put(taken, current);
        }
        return current;
    }
}
