package io.floci.aws.config;

import org.eclipse.microprofile.config.spi.ConfigSource;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The {@code floci.fidelity} profile. {@code default} leaves Floci's own defaults, which favour a quick local setup.
 * {@code aws} sets the options that make a workload see public-AWS semantics: real service names answered by Floci
 * over TLS, security groups and VPC routing enforced, IAM evaluated, AWS-shaped URLs and DNS names, the global S3
 * bucket namespace, and no stubbed resources. A key set anywhere else the user configures still wins.
 *
 * <p>The profile is chosen by {@code FLOCI_FIDELITY} or {@code -Dfloci.fidelity}: it has to be known before the
 * configuration is built, so {@code application.yml} cannot select it. The ordinal (260) sits just above the bundled
 * {@code application.yml} (255) and below {@code config/application.yml} (265), {@code .env} (295), environment
 * variables (300) and system properties (400), as {@link HostDefaultsConfigSource} does.
 */
public class FidelityConfigSource implements ConfigSource {

    /** A value from a source above this ordinal is one the user set, which wins over the profile. */
    public static final int ORDINAL = 260;
    static final String PROPERTY = "floci.fidelity";
    static final String ENVIRONMENT = "FLOCI_FIDELITY";

    /** What the {@code aws} profile sets, in the order {@code /_floci/health} reports it. */
    public static final Map<String, String> AWS = awsSettings();

    private final Map<String, String> properties;

    public FidelityConfigSource() {
        this(System.getProperty(PROPERTY), System.getenv(ENVIRONMENT));
    }

    FidelityConfigSource(String systemProperty, String environment) {
        this.properties = settingsFor(profile(systemProperty, environment));
    }

    /** The profile the process was started with, {@code default} or {@code aws}. */
    public static String activeProfile() {
        return profile(System.getProperty(PROPERTY), System.getenv(ENVIRONMENT));
    }

    public static String profile(String systemProperty, String environment) {
        String chosen = systemProperty != null && !systemProperty.isBlank() ? systemProperty : environment;
        if (chosen == null || chosen.isBlank()) {
            return "default";
        }
        String normal = chosen.trim().toLowerCase(Locale.ROOT);
        if (!normal.equals("default") && !normal.equals("aws")) { // partition-literal: a fidelity profile name, not a partition
            throw new IllegalArgumentException("floci.fidelity must be default or aws, not '" + chosen + "'");
        }
        return normal;
    }

    public static Map<String, String> settingsFor(String profile) {
        return "aws".equals(profile) ? AWS : Map.of(); // partition-literal: a fidelity profile name, not a partition
    }

    private static Map<String, String> awsSettings() {
        Map<String, String> aws = new LinkedHashMap<>();
        // Network and DNS: real AWS names answered by Floci, and the VPC as the boundary of what a workload reaches.
        aws.put("floci.network.security-group-enforcement.enabled", "true");
        aws.put("floci.network.vpc-routing.enabled", "true");
        aws.put("floci.network.vpc-routing.public-aws-api", "true");
        aws.put("floci.dns.spoof-aws-endpoints", "true");
        aws.put("floci.dns.resolver-cache", "true");
        aws.put("floci.tls.enabled", "true");
        // IAM
        aws.put("floci.services.iam.enforcement-enabled", "true");
        aws.put("floci.services.iam.issued-session-verification-enabled", "true");
        aws.put("floci.services.iam.lambda-identity-verification-enabled", "true");
        // EC2 and load balancing
        aws.put("floci.services.ec2.aws-faithful-private-ip", "true");
        aws.put("floci.services.ec2.vpc-networks.isolate-address-spaces", "true");
        aws.put("floci.services.ec2.guest-tls-endpoint", "true");
        aws.put("floci.services.ec2.publish-security-group-ports", "false");
        aws.put("floci.services.ec2.privileged", "false");
        aws.put("floci.services.elb.vpc-frontends", "true");
        aws.put("floci.services.elbv2.dns-name-strategy", "aws");
        aws.put("floci.services.elbv2.alb-zone-rule", "aws");
        // Other services
        aws.put("floci.services.dynamodb.table-key-refresh-seconds", "300");
        aws.put("floci.services.sqs.endpoint-strategy", "aws");
        aws.put("floci.services.opensearch.endpoint-strategy", "aws");
        aws.put("floci.services.cloudformation.allow-stub-unsupported-resource-types", "false");
        aws.put("floci.services.cloudformation.allow-stub-lambda-code", "false");
        aws.put("floci.services.acm.expiry-sweep-enabled", "true");
        aws.put("floci.services.ecs.task-role-credentials.enabled", "true");
        aws.put("floci.services.s3.global-bucket-namespace", "true");
        aws.put("floci.services.lambda.honour-architectures", "true");
        return Collections.unmodifiableMap(aws);
    }

    @Override
    public Map<String, String> getProperties() {
        return properties;
    }

    @Override
    public Set<String> getPropertyNames() {
        return properties.keySet();
    }

    @Override
    public String getValue(String propertyName) {
        return properties.get(propertyName);
    }

    @Override
    public String getName() {
        return "floci-fidelity";
    }

    @Override
    public int getOrdinal() {
        return ORDINAL;
    }
}
