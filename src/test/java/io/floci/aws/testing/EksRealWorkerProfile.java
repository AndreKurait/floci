package io.floci.aws.testing;

import io.quarkus.test.junit.QuarkusTestProfile;

import java.io.IOException;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Real worker checks with a supplied catalog, pinned control plane and private controller endpoint. With
 * {@value #BOUNDED_PROPERTY} {@code true}, the checks also run without any host-published SSH or security-group port,
 * with an agentless, unprivileged control plane and with no capability added for any worker; every other setting, and
 * every assertion, stays the same.
 *
 * <p>{@value #HTTP_HOST_PROPERTY} moves only the listener ({@code quarkus.http.host} and {@code quarkus.http.test-host});
 * every address Floci advertises, its base URL and Docker host override among them, stays the private controller
 * address. Unset, the listener is that address too; set, it is that address or {@code 0.0.0.0}, and the 0.0.0.0
 * listener is allowed only inside a controller netns with no published port (constraints.md bind-all ruling), which
 * is why it needs {@value #GUEST_VM_KVM_PROPERTY} {@code true}.
 *
 * <p>Only the private worker harness sets these properties. JUnit resolves a class's profile while it discovers the
 * tests, before the class's own conditions can skip it, so a runner without the harness, such as the hosted nightly
 * selection, would otherwise fail discovery for every test in the fork. With none of the
 * {@value #PROPERTY_PREFIX}* properties set, the profile therefore returns no overrides and the class's
 * {@value #NAMESPACE_PROPERTY} condition skips it. With any one of them set the harness is taken to be running, and
 * each property the checks need is required, so a half-configured harness fails loudly instead of skipping.
 */
public final class EksRealWorkerProfile implements QuarkusTestProfile {

    public static final String KUBERNETES_VERSION = "1.36";
    /** Every property the private worker harness sets starts with this. */
    public static final String PROPERTY_PREFIX = "eks.worker.integration.";
    public static final String BIND_ADDRESS_PROPERTY = PROPERTY_PREFIX + "bind-address";
    public static final String HTTP_PORT_PROPERTY = PROPERTY_PREFIX + "http-port";
    public static final String HTTP_HOST_PROPERTY = PROPERTY_PREFIX + "http-host";
    public static final String CATALOG_PROPERTY = PROPERTY_PREFIX + "catalog";
    public static final String NETWORK_PROPERTY = PROPERTY_PREFIX + "network";
    public static final String NAMESPACE_PROPERTY = PROPERTY_PREFIX + "namespace";
    public static final String CONTROL_PLANE_IMAGE_PROPERTY = PROPERTY_PREFIX + "control-plane-image";
    public static final String BOUNDED_PROPERTY = PROPERTY_PREFIX + "bounded";
    public static final String GUEST_VM_KVM_PROPERTY = PROPERTY_PREFIX + "guest-vm-kvm";
    public static final String GUEST_VM_KVM_GROUP_PROPERTY = PROPERTY_PREFIX + "guest-vm-kvm-group";
    private static final String ALL_IPV4_INTERFACES = "0.0.0.0";

    @Override
    public Map<String, String> getConfigOverrides() {
        if (!harnessRequested()) {
            return Map.of();
        }
        String address = privateControllerAddress();
        String listener = listenerHost(address);
        String port = controllerPort();
        String namespace = requiredProperty(NAMESPACE_PROPERTY);
        if (!namespace.matches("recovery-eks-worker-[a-z0-9-]+")) {
            throw new IllegalArgumentException("Worker checks require their own recovery-eks-worker namespace");
        }
        String image = requiredProperty(CONTROL_PLANE_IMAGE_PROPERTY);
        if (!image.matches("(?:docker\\.io/)?rancher/k3s(?::v1\\.36\\.0-k3s1)?@sha256:[0-9a-f]{64}")) {
            throw new IllegalArgumentException("Worker checks require the pinned Kubernetes 1.36 control-plane image");
        }
        Path catalog = Path.of(requiredProperty(CATALOG_PROPERTY));
        if (!catalog.isAbsolute() || !Files.isRegularFile(catalog) || !Files.isReadable(catalog)) {
            throw new IllegalArgumentException("Worker checks require a readable, absolute catalog path");
        }
        Map<String, String> overrides = new LinkedHashMap<>(Map.ofEntries(
                Map.entry("quarkus.http.host", listener),
                Map.entry("quarkus.http.test-host", listener),
                Map.entry("quarkus.http.port", port),
                Map.entry("quarkus.http.test-port", port),
                Map.entry("floci.base-url", "http://" + address + ":" + port),
                Map.entry("floci.docker.host-override", address),
                Map.entry("floci.docker.resource-namespace", namespace),
                Map.entry("floci.auth.validate-signatures", "true"),
                Map.entry("floci.services.iam.enforcement-enabled", "true"),
                Map.entry("floci.services.iam.issued-session-verification-enabled", "true"),
                Map.entry("floci.services.ec2.mock", "false"),
                Map.entry("floci.services.ec2.privileged", "false"),
                Map.entry("floci.services.ec2.image-catalog-path", catalog.toString()),
                Map.entry("floci.services.ec2.vpc-networks.enabled", "true"),
                Map.entry("floci.services.ec2.aws-faithful-private-ip", "true"),
                Map.entry("floci.network.vpc-routing.enabled", "true"),
                Map.entry("floci.network.security-group-enforcement.enabled", "true"),
                Map.entry("floci.services.eks.mock", "false"),
                Map.entry("floci.services.eks.default-image", image),
                Map.entry("floci.services.eks.image-template", image),
                Map.entry("floci.services.eks.docker-network", requiredProperty(NETWORK_PROPERTY)),
                Map.entry("floci.services.eks.endpoint-mode", "network"),
                Map.entry("floci.services.eks.disable-cni", "true"),
                Map.entry("floci.services.eks.iam-auth-webhook", "true"),
                Map.entry("floci.services.eks.control-plane-runs-pods-without-nodes", "false")));
        boolean bounded = Boolean.parseBoolean(System.getProperty(BOUNDED_PROPERTY, "false"));
        if (bounded) {
            // No capability is added for any worker: a guest VM worker gets only its own bounding-set capabilities,
            // as a non-root user, whatever the operator's cap-add.
            overrides.put("floci.services.ec2.disable-ssh-host-publishing", "true");
            overrides.put("floci.services.ec2.publish-security-group-ports", "false");
            overrides.put("floci.services.eks.agentless-control-plane", "true");
        } else {
            // The container workers' systemd needs it.
            overrides.put("floci.services.ec2.cap-add", "SYS_ADMIN");
        }
        if (Boolean.parseBoolean(System.getProperty(GUEST_VM_KVM_PROPERTY, "false"))) {
            overrides.put("floci.services.ec2.guest-vm-kvm", "true");
            String group = System.getProperty(GUEST_VM_KVM_GROUP_PROPERTY, "");
            if (!group.isBlank()) {
                overrides.put("floci.services.ec2.guest-vm-kvm-group", group);
            }
        }
        return Map.copyOf(overrides);
    }

    /** Whether the private worker harness set any of its properties, a blank one included. */
    private static boolean harnessRequested() {
        return System.getProperties().stringPropertyNames().stream().anyMatch(name -> name.startsWith(PROPERTY_PREFIX));
    }

    private static String privateControllerAddress() {
        String value = requiredProperty(BIND_ADDRESS_PROPERTY);
        String[] parts = value.split("\\.", -1);
        if (parts.length != 4) {
            throw new IllegalArgumentException("Worker controller binding must be a private IPv4 literal");
        }
        byte[] octets = new byte[4];
        for (int index = 0; index < parts.length; index++) {
            if (!parts[index].matches("[0-9]{1,3}")) {
                throw new IllegalArgumentException("Worker controller binding must be a private IPv4 literal");
            }
            int octet = Integer.parseInt(parts[index]);
            if (octet > 255) {
                throw new IllegalArgumentException("Worker controller binding contains an invalid IPv4 octet");
            }
            octets[index] = (byte) octet;
        }
        try {
            InetAddress address = InetAddress.getByAddress(octets);
            if (!address.isSiteLocalAddress() || NetworkInterface.getByInetAddress(address) == null) {
                throw new IllegalArgumentException("Worker controller must bind an assigned private interface address");
            }
            return address.getHostAddress();
        } catch (IOException error) {
            throw new IllegalStateException("Cannot inspect the worker controller's private interface", error);
        }
    }

    /**
     * The listener's host: the private controller address unless {@value #HTTP_HOST_PROPERTY} names {@code 0.0.0.0},
     * which only a KVM guest lane may.
     */
    private static String listenerHost(String privateAddress) {
        String value = System.getProperty(HTTP_HOST_PROPERTY);
        if (value == null) {
            return privateAddress;
        }
        if (value.equals(privateAddress)) {
            return privateAddress;
        }
        if (!value.equals(ALL_IPV4_INTERFACES)) {
            throw new IllegalArgumentException("Worker controller listener must be " + ALL_IPV4_INTERFACES
                    + " or the private controller address");
        }
        if (!Boolean.parseBoolean(System.getProperty(GUEST_VM_KVM_PROPERTY, "false"))) {
            throw new IllegalArgumentException("Worker controller listener " + ALL_IPV4_INTERFACES
                    + " is allowed only with " + GUEST_VM_KVM_PROPERTY + "=true");
        }
        return ALL_IPV4_INTERFACES;
    }

    private static String controllerPort() {
        String value = requiredProperty(HTTP_PORT_PROPERTY);
        if (!value.matches("[0-9]{1,5}")) {
            throw new IllegalArgumentException("Worker controller port must be an explicit TCP port");
        }
        int port = Integer.parseInt(value);
        if (port < 1 || port > 65535) {
            throw new IllegalArgumentException("Worker controller port is outside the TCP port range");
        }
        return Integer.toString(port);
    }

    private static String requiredProperty(String name) {
        String value = System.getProperty(name);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("Worker checks require system property " + name);
        }
        return value;
    }
}
