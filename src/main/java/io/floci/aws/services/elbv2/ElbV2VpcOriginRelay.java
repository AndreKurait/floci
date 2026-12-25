package io.floci.aws.services.elbv2;

import jakarta.enterprise.context.ApplicationScoped;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Marks a request that a CloudFront distribution sends to a listener of a load balancer that is its VPC origin. It goes
 * to Floci's own listener, which finds the load balancer's by the mark and not by the {@code Host}, as that may be the
 * viewer's. The mark starts with a secret drawn when Floci starts, so nobody else can choose a listener with it.
 */
@ApplicationScoped
public class ElbV2VpcOriginRelay {

    public static final String HEADER = "X-Floci-Vpc-Origin";

    private final byte[] token;

    public ElbV2VpcOriginRelay() {
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        this.token = HexFormat.of().formatHex(bytes).getBytes(StandardCharsets.UTF_8);
    }

    /** A request for a listener; {@code source} is the address the listener sees it come from, null for its own. */
    record Relayed(String listenerArn, String source) {
    }

    /** The value of {@link #HEADER} for a request to {@code listenerArn} from CloudFront's address {@code source}. */
    public String mark(String listenerArn, String source) {
        return new String(token, StandardCharsets.UTF_8) + " " + listenerArn + (source == null ? "" : " " + source);
    }

    /** What {@code headerValue} says, if this process wrote it. */
    Optional<Relayed> read(String headerValue) {
        String[] parts = headerValue.split(" ");
        return (parts.length == 2 || parts.length == 3)
                && MessageDigest.isEqual(token, parts[0].getBytes(StandardCharsets.UTF_8))
                ? Optional.of(new Relayed(parts[1], parts.length == 3 ? parts[2] : null)) : Optional.empty();
    }
}
