package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsArnUtils;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The layers AWS publishes for every account to attach, such as the AWS AppConfig agent and Lambda Insights.
 * AWS owns them in one account per region, which its documentation lists, and answers an attach from any account:
 * "a public layer resolves" ({@link LambdaLayerService#isForeignLayerArn}). Floci cannot fetch their content, so
 * each has a {@link Kind} saying what it stands for. A layer of such a name in any other account, or in the owning
 * account of another region, is not one of these and is refused as before.
 */
public final class AwsManagedLayers {

    /** What Floci does for an attached AWS-managed layer. */
    public enum Kind {
        /** The layer's extension has no effect Floci needs to reproduce: it is attached and mounts nothing. */
        NOOP,
        /** The AWS AppConfig agent: the function reaches AppConfig through the agent's local HTTP API. */
        APPCONFIG_AGENT
    }

    /** An attached layer ARN that names one of these layers. */
    public record Match(String layerName, Kind kind, boolean arm64) {
    }

    private static final String ARM64 = "-Arm64";
    private static final String RESOURCE = "lambda/aws-managed-layers.tsv";
    /** Rows by region, owner account and base layer name. */
    private static final Map<String, Kind> ROWS = load();

    private AwsManagedLayers() {
    }

    /** The AWS-managed layer {@code layerVersionArn} names, or empty when it is no layer AWS publishes. */
    public static Optional<Match> find(String layerVersionArn) {
        AwsArnUtils.Arn arn;
        try {
            arn = AwsArnUtils.parse(layerVersionArn);
        } catch (IllegalArgumentException invalid) {
            return Optional.empty();
        }
        String[] resource = arn.resource().split(":");
        if (resource.length != 3 || !"layer".equals(resource[0]) || !resource[2].matches("[1-9][0-9]*")) {
            return Optional.empty();
        }
        String name = resource[1];
        boolean arm64 = name.endsWith(ARM64);
        String base = arm64 ? name.substring(0, name.length() - ARM64.length()) : name;
        Kind kind = ROWS.get(key(arn.region(), arn.accountId(), base));
        return kind == null ? Optional.empty() : Optional.of(new Match(name, kind, arm64));
    }

    private static String key(String region, String account, String name) {
        return region + '\t' + account + '\t' + name;
    }

    private static Map<String, Kind> load() {
        Map<String, Kind> rows = new HashMap<>();
        try (InputStream in = AwsManagedLayers.class.getClassLoader().getResourceAsStream(RESOURCE)) {
            if (in == null) {
                throw new IllegalStateException(RESOURCE + " is missing");
            }
            BufferedReader reader = new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8));
            for (String line = reader.readLine(); line != null; line = reader.readLine()) {
                if (line.isBlank() || line.startsWith("#")) {
                    continue;
                }
                String[] columns = line.split("\t");
                if (columns.length != 4) {
                    throw new IllegalStateException(RESOURCE + ": expected 4 columns in '" + line + "'");
                }
                Kind kind = switch (columns[3]) {
                    case "noop" -> Kind.NOOP;
                    case "appconfig-agent" -> Kind.APPCONFIG_AGENT;
                    default -> throw new IllegalStateException(RESOURCE + ": unknown kind in '" + line + "'");
                };
                if (rows.put(key(columns[0], columns[1], columns[2]), kind) != null) {
                    throw new IllegalStateException(RESOURCE + ": duplicate row '" + line + "'");
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return Map.copyOf(rows);
    }
}
