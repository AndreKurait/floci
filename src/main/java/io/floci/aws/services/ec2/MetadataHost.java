package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.ec2.model.Instance;
import io.floci.aws.services.ec2.model.Placement;
import io.floci.aws.services.iam.ServicePrincipalMemberships;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * A container that stands for a host outside EC2, as {@link MetadataHosts} finds it: the metadata service describes it as
 * an instance and hands it sessions of the roles its label names.
 */
final class MetadataHost extends Instance {

    /**
     * A role the host takes.
     *
     * @param arn              the role's ARN, whose last character may be {@code *} for the end a stack gave its name
     * @param servicePrincipal the service that hands the host the role's credentials, which its trust policy has to name
     * @param sessionName      the name of the role's sessions
     * @param context          the service's own condition keys, which it would send with its request
     */
    record Role(String arn, String servicePrincipal, String sessionName, Map<String, List<String>> context) {

        /** Whether EC2 hands out the credentials, as those of an instance profile. */
        boolean ofInstance() {
            return ServicePrincipals.of("ec2").equals(ServicePrincipals.canonical(servicePrincipal));
        }
    }

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder()
            .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();
    private static final Set<String> HOST_FIELDS = Set.of("accountId", "region", "instanceId", "roles");
    private static final Set<String> ROLE_FIELDS = Set.of("arn", "servicePrincipal", "sessionName", "context");
    private static final Pattern ACCOUNT_ID = Pattern.compile("[0-9]{12}");
    private static final Pattern INSTANCE_ID = Pattern.compile("i-[0-9a-f]{8,17}");
    /** A role's path and name; {@code *} may stand for the end of the name, not for all of it. */
    private static final Pattern ROLE = Pattern.compile(IamResourceType.ROLE.prefix() + "(?:[^*/\\s]+/)*[\\w+=,.@-]+\\*?");
    private static final Pattern SERVICE_PRINCIPAL = Pattern.compile("[A-Za-z0-9-]+(?:\\.[A-Za-z0-9-]+)+");
    private static final Pattern SESSION_NAME = Pattern.compile("[\\w+=,.@-]{2,64}");

    private final List<Role> roles;

    private MetadataHost(String accountId, String region, String instanceId, List<Role> roles) {
        setOwnerId(accountId);
        setRegion(region);
        setPlacement(new Placement(region + "a"));
        setInstanceId(instanceId);
        this.roles = List.copyOf(roles);
    }

    List<Role> roles() {
        return roles;
    }

    /**
     * Reads a label's value. A host without {@code roles} is one that has none, as an instance without a profile.
     *
     * @throws IllegalArgumentException saying what is wrong with it
     */
    static MetadataHost parse(String label) {
        JsonNode host;
        try {
            host = MAPPER.readTree(label);
        } catch (JacksonException e) {
            throw new IllegalArgumentException("it is no JSON object", e);
        }
        requireFields(host, HOST_FIELDS, "the host");
        String accountId = text(host, "accountId", ACCOUNT_ID);
        String region = string(host, "region");
        if (!RegionResolver.isKnownRegion(region)) {
            throw new IllegalArgumentException("region is none AWS publishes");
        }
        String instanceId = text(host, "instanceId", INSTANCE_ID);
        List<Role> roles = new ArrayList<>();
        for (JsonNode role : host.path("roles")) {
            roles.add(role(role, accountId, region, instanceId));
        }
        if (host.has("roles") && !host.path("roles").isArray()) {
            throw new IllegalArgumentException("roles must be an array");
        }
        return new MetadataHost(accountId, region, instanceId, roles);
    }

    private static Role role(JsonNode node, String accountId, String region, String instanceId) {
        requireFields(node, ROLE_FIELDS, "a role");
        String arn = string(node, "arn");
        if (!AwsArnUtils.isArn(arn) || !isRoleOf(AwsArnUtils.parse(arn), accountId, region)) {
            throw new IllegalArgumentException("arn must name a role of the host's own account and partition,"
                    + " with * at most for the end of its name");
        }
        String servicePrincipal = text(node, "servicePrincipal", SERVICE_PRINCIPAL);
        String sessionName = node.has("sessionName") ? text(node, "sessionName", SESSION_NAME) : instanceId;
        Role role = new Role(arn, servicePrincipal, sessionName, node.has("context")
                ? ServicePrincipalMemberships.conditionKeys(servicePrincipal, node.get("context")) : Map.of());
        if (role.ofInstance() && !sessionName.equals(instanceId)) {
            throw new IllegalArgumentException("EC2 names a role's sessions after the instance, so sessionName does not go with it");
        }
        return role;
    }

    private static boolean isRoleOf(AwsArnUtils.Arn arn, String accountId, String region) {
        return arn.partition().equals(AwsRegions.partitionFor(region)) && "iam".equals(arn.service())
                && arn.region().isEmpty() && arn.accountId().equals(accountId) && ROLE.matcher(arn.resource()).matches();
    }

    private static void requireFields(JsonNode node, Set<String> allowed, String what) {
        if (!node.isObject() || !allowed.containsAll(node.propertyNames())) {
            throw new IllegalArgumentException(what + " must be an object with only " + allowed.stream().sorted().toList());
        }
    }

    private static String string(JsonNode node, String field) {
        return node.path(field).isString() ? node.path(field).asString() : "";
    }

    private static String text(JsonNode node, String field, Pattern form) {
        String value = string(node, field);
        if (!form.matcher(value).matches()) {
            throw new IllegalArgumentException(field + " must match " + form);
        }
        return value;
    }
}
