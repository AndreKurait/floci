package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.LocalStackParity;
import io.floci.aws.config.TlsConfigSource;
import io.floci.aws.core.common.dns.EmbeddedDnsServer;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.HostAndPort;
import jakarta.ws.rs.container.ContainerRequestContext;

import java.net.InetAddress;
import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The host a client addressed. HTTP/2 (RFC 9113 section 8.3.1) sends {@code :authority} and no
 * {@code Host} header, and curl and browsers use HTTP/2 over HTTPS.
 */
public final class RequestHost {

    /** The name containers reach a Floci that runs on the host by, through Docker's host gateway. */
    private static final String DOCKER_HOST_NAME = "host.docker.internal";

    private RequestHost() {
    }

    public static String of(ContainerRequestContext requestContext) {
        String hostHeader = requestContext.getHeaderString("Host");
        if (hostHeader != null && !hostHeader.isBlank()) {
            return hostHeader.trim();
        }
        return of(hostHeader, requestContext.getUriInfo().getRequestUri());
    }

    /**
     * The {@code Host} header when present, else the request URI authority, which the container
     * builds from {@code :authority} on HTTP/2.
     */
    public static String of(String hostHeader, URI requestUri) {
        if (hostHeader != null && !hostHeader.isBlank()) {
            return hostHeader.trim();
        }
        return requestUri != null ? requestUri.getAuthority() : null;
    }

    public static String of(HttpServerRequest request) {
        String hostHeader = request.getHeader("Host");
        if (hostHeader != null && !hostHeader.isBlank()) {
            return hostHeader.trim();
        }
        HostAndPort authority = request.authority();
        return authority != null ? authority.toString() : null;
    }

    /** {@code host} without a {@code :<digits>} at its end, and unchanged when it has none or nothing before it. */
    public static String withoutPort(String host) {
        int colon = host.lastIndexOf(':');
        if (colon <= 0 || colon == host.length() - 1) {
            return host;
        }
        for (int i = colon + 1; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c < '0' || c > '9') {
                return host;
            }
        }
        return host.substring(0, colon);
    }

    /** API endpoint names remain with the API when a service resolves public DNS aliases. */
    public static boolean isEmulatorHost(String name, EmulatorConfig config) {
        String host = normalizedHost(name);
        if (isIpLiteral(host)) {
            return true;
        }
        return emulatorNames(config).stream().anyMatch(domain -> DomainNames.isWithin(host, domain));
    }

    /**
     * Whether {@code host}, which may have a port, is a name of Floci itself, and not one under it. A client that
     * names it wants the API of whichever account it signs for, so no site is served there. An IP address in any
     * spelling is Floci's own too, and so is an IPv6 literal in brackets.
     */
    public static boolean isOwnName(String host, EmulatorConfig config) {
        if (host == null) {
            return false;
        }
        String name = normalizedHost(hostName(host.trim()));
        return isIpLiteral(name) || isNumericSpelling(name)
                || ownNames(config).stream().anyMatch(name::equals);
    }

    private static boolean isIpLiteral(String host) {
        if (host.indexOf(':') >= 0 || host.chars().allMatch(c -> c == '.' || c >= '0' && c <= '9')) {
            try {
                InetAddress.ofLiteral(host);
                return true;
            } catch (IllegalArgumentException ignored) {
                // A malformed IP spelling remains subject to the ordinary HTTP route validation.
            }
        }
        return false;
    }

    /**
     * An IPv4 address spelled the way {@code inet_aton} reads it ({@code 127.1}, {@code 0x7f.0.0.1},
     * {@code 2130706433}): its last label is decimal or hexadecimal digits. No top-level domain is all digits.
     */
    private static boolean isNumericSpelling(String host) {
        String last = host.substring(host.lastIndexOf('.') + 1);
        if (last.startsWith("0x")) {
            return last.substring(2).chars().allMatch(RequestHost::isHexDigit);
        }
        return !last.isEmpty() && last.chars().allMatch(c -> c >= '0' && c <= '9');
    }

    private static boolean isHexDigit(int c) {
        return c >= '0' && c <= '9' || c >= 'a' && c <= 'f';
    }

    /** {@code authority} without its port. A bracketed IPv6 literal loses its brackets, a bare one keeps its colons. */
    private static String hostName(String authority) {
        if (authority.startsWith("[")) {
            int close = authority.indexOf(']');
            return close > 0 ? authority.substring(1, close) : authority;
        }
        int colon = authority.indexOf(':');
        return colon >= 0 && colon == authority.lastIndexOf(':') ? authority.substring(0, colon) : authority;
    }

    /** The names {@link #isEmulatorHost} matches with their subdomains: Floci's own and the configured DNS suffixes. */
    private static List<String> emulatorNames(EmulatorConfig config) {
        List<String> names = builtInNames(config);
        LocalStackParity.withDnsSuffixes(config.dns().extraSuffixes()).ifPresent(names::addAll);
        names.addAll(awsSpoofNames(config));
        return names.stream().map(RequestHost::normalizedHost).toList();
    }

    /**
     * The names {@link #isOwnName} matches exactly: Floci's own, the Docker host name that containers reach a native
     * Floci by, and AWS's endpoint suffixes when spoofing. A configured DNS suffix is not one of them, since a custom
     * domain may take it.
     */
    private static List<String> ownNames(EmulatorConfig config) {
        List<String> names = builtInNames(config);
        names.add(DOCKER_HOST_NAME);
        names.addAll(awsSpoofNames(config));
        return names.stream().map(RequestHost::normalizedHost).toList();
    }

    private static List<String> builtInNames(EmulatorConfig config) {
        List<String> names = new ArrayList<>(List.of("localhost",
                EmbeddedDnsServer.DEFAULT_SUFFIX, EmbeddedDnsServer.LOCALSTACK_SUFFIX));
        config.hostname().ifPresent(names::add);
        String baseHost = URI.create(config.baseUrl()).getHost();
        if (baseHost != null) {
            names.add(baseHost);
        }
        return names;
    }

    private static List<String> awsSpoofNames(EmulatorConfig config) {
        return config.dns().spoofAwsEndpoints() ? List.copyOf(TlsConfigSource.awsEndpointSuffixes()) : List.of();
    }

    private static String normalizedHost(String name) {
        String host = name.toLowerCase(Locale.ROOT);
        return host.endsWith(".") ? host.substring(0, host.length() - 1) : host;
    }
}
