package io.floci.aws.services.ec2;

import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InspectImageCmd;
import com.github.dockerjava.api.command.InspectImageResponse;
import com.github.dockerjava.api.command.ListContainersCmd;
import com.github.dockerjava.api.exception.InternalServerErrorException;
import com.github.dockerjava.api.model.Container;
import com.github.dockerjava.api.model.ContainerConfig;
import com.github.dockerjava.api.model.ContainerNetwork;
import com.github.dockerjava.api.model.ContainerNetworkSettings;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.AssumeRolePolicyEvaluator;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.IamRole;
import io.floci.aws.testing.MutableClock;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_SELF;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** A Docker daemon with containers that carry the host label, and the account whose roles they name. */
final class MetadataHostsFixture {

    static final String ACCOUNT = "111122223333";
    static final Instant CREATED = Instant.parse("2026-01-02T03:04:05Z");
    static final String EC2_TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"ec2.amazonaws.com"},
             "Action":"sts:AssumeRole"}]}
            """;

    private final DockerClient docker = mock(DockerClient.class);
    private final ListContainersCmd list = mock(ListContainersCmd.class, RETURNS_SELF);
    private final IamService iam = mock(IamService.class);
    private final MutableClock clock = new MutableClock();
    /** By name, which is each one's ID and its image's too. */
    private final Map<String, Container> running = new LinkedHashMap<>();
    private final Map<String, Map<String, String>> imageLabels = new HashMap<>();
    private final List<IamRole> roles = new ArrayList<>();
    private int failures;
    private int unlisted;
    private int imageFailures;

    MetadataHostsFixture() {
        when(docker.listContainersCmd()).thenReturn(list);
        when(list.exec()).thenAnswer(ignored -> {
            if (failures > 0) {
                failures--;
                throw new InternalServerErrorException("the daemon does not answer");
            }
            if (unlisted > 0) {
                unlisted--;
                return List.of();
            }
            return List.copyOf(running.values());
        });
        when(docker.inspectImageCmd(anyString())).thenAnswer(asked -> {
            InspectImageCmd inspect = mock(InspectImageCmd.class);
            when(inspect.exec()).thenAnswer(ignored -> {
                if (imageFailures > 0) {
                    imageFailures--;
                    throw new InternalServerErrorException("the daemon does not answer");
                }
                InspectImageResponse image = mock(InspectImageResponse.class);
                when(image.getConfig()).thenReturn(
                        new ContainerConfig().withLabels(imageLabels.get(asked.<String>getArgument(0))));
                return image;
            });
            return inspect;
        });
        when(iam.listRoles(any())).thenAnswer(ignored -> List.copyOf(roles));
        when(iam.findRole(eq(ACCOUNT), anyString())).thenAnswer(asked -> roles.stream()
                .filter(role -> role.getRoleName().equals(asked.getArgument(1))).findFirst());
    }

    MetadataHosts hosts() {
        return new MetadataHosts(docker, iam, new AssumeRolePolicyEvaluator(JacksonConfig.jsonMapper(),
                new IamPolicyEvaluator(JacksonConfig.jsonMapper())), clock, 2);
    }

    IamService iam() {
        return iam;
    }

    MutableClock clock() {
        return clock;
    }

    void verifyAskedForTheLabel() {
        verify(list, atLeastOnce()).withLabelFilter(List.of("io.floci.host"));
    }

    /** The next listing of containers fails. */
    void failOnce() {
        failures = 1;
    }

    /** The next listing does not have the containers yet, although they run. */
    void listNothingOnce() {
        unlisted = 1;
    }

    /** The next look at an image fails. */
    void failOnceForImages() {
        imageFailures = 1;
    }

    /** The label of an EC2 instance whose role is {@code role}. */
    String label(String role) {
        return """
                {"accountId":"%s","region":"eu-west-1","instanceId":"i-0123456789abcdef0","roles":[
                 {"arn":"arn:aws:iam::%s:role/app/%s","servicePrincipal":"ec2.amazonaws.com"}]}
                """.formatted(ACCOUNT, ACCOUNT, role);
    }

    /** The label of a host to which {@code service} hands {@code role}, as a member of {@code fleet}. */
    String label(String role, String service, String sessionName, String fleet) {
        return """
                {"accountId":"%s","region":"eu-west-1","instanceId":"i-0123456789abcdef0","roles":[
                 {"arn":"arn:aws:iam::%s:role/app/%s","servicePrincipal":"%s","sessionName":"%s",
                  "context":{"%s:fleet":["%s"]}}]}
                """.formatted(ACCOUNT, ACCOUNT, role, service, sessionName, service, fleet);
    }

    Map<String, String> labels(String host) {
        return new HashMap<>(Map.of(MetadataHosts.LABEL, host, "com.example.team", "search"));
    }

    void run(String name, String host, String... addresses) {
        runWithLabels(name, labels(host), addresses);
    }

    void runWithLabels(String name, Map<String, String> labels, String... addresses) {
        Map<String, ContainerNetwork> networks = new LinkedHashMap<>();
        for (String address : addresses) {
            ContainerNetwork network = mock(ContainerNetwork.class);
            when(network.getIpAddress()).thenReturn(address);
            networks.put("network-" + networks.size(), network);
        }
        Container container = mock(Container.class);
        when(container.getId()).thenReturn(name);
        when(container.getImageId()).thenReturn(name);
        when(container.getCreated()).thenReturn(CREATED.getEpochSecond());
        when(container.getLabels()).thenReturn(labels);
        when(container.getNetworkSettings()).thenReturn(new ContainerNetworkSettings().withNetworks(networks));
        running.put(name, container);
    }

    void stop(String name) {
        running.remove(name);
    }

    void labelImage(String name, String host) {
        imageLabels.put(name, labels(host));
    }

    IamRole role(String name, String trustPolicy) {
        return role("/app/", name, trustPolicy);
    }

    IamRole role(String path, String name, String trustPolicy) {
        IamRole role = new IamRole("AROA" + name.toUpperCase(), name, path,
                "arn:aws:iam::" + ACCOUNT + ":role" + path + name, trustPolicy);
        roles.add(role);
        return role;
    }
}
