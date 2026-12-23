package io.floci.aws.services.iam;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsPartitions;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.common.JacksonConfig;
import io.quarkus.runtime.Startup;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadFeature;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Operator-supplied local service-account memberships, independent of IAM account aliases.
 * Membership names an account in a policy; it neither authenticates requests nor grants actions. One may bring condition
 * keys of the service's own, which the service would send with its requests.
 */
@Startup
@ApplicationScoped
public class ServicePrincipalMemberships {

    static final int MAX_FILE_BYTES = 1024 * 1024;
    private static final Pattern NAME = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_.-]{0,252}");
    /** What follows the service principal and a colon in one of its condition keys. */
    private static final Pattern KEY = Pattern.compile("[A-Za-z0-9_./-]{1,128}");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapperBuilder().enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    /** By account root, its service principals with the condition keys each brings, none for most. */
    private final Map<String, Map<String, Map<String, List<String>>>> memberships;
    private final boolean bringKeys;

    @Inject
    public ServicePrincipalMemberships(EmulatorConfig config) {
        this(config.services().iam().servicePrincipalMembershipsPath().map(Path::of).orElse(null));
    }

    ServicePrincipalMemberships() {
        this((Path) null);
    }

    public ServicePrincipalMemberships(Path path) {
        memberships = path == null ? Map.of() : load(path);
        bringKeys = memberships.values().stream().flatMap(names -> names.values().stream()).anyMatch(keys -> !keys.isEmpty());
    }

    public boolean contains(String callerArn, String servicePrincipal) {
        return servicePrincipal != null && of(callerArn).containsKey(servicePrincipal);
    }

    /**
     * The condition keys a request of this caller carries as {@code servicePrincipal}, each named after it
     * ({@code <service principal>:<key>}); empty for a membership without any and for no membership.
     */
    Map<String, List<String>> conditionKeys(String callerArn, String servicePrincipal) {
        return servicePrincipal == null ? Map.of() : of(callerArn).getOrDefault(servicePrincipal, Map.of());
    }

    /** Whether any membership brings condition keys. */
    boolean bringKeys() {
        return bringKeys;
    }

    /** Uses the current authenticated principal's account, never the account of its previous caller. */
    private Map<String, Map<String, List<String>>> of(String callerArn) {
        if (!AwsArnUtils.isArn(callerArn)) {
            return Map.of();
        }
        AwsArnUtils.Arn caller = AwsArnUtils.parse(callerArn);
        if (!("iam".equals(caller.service()) || "sts".equals(caller.service())) || !caller.region().isEmpty()) {
            return Map.of();
        }
        String account = AwsArnUtils.Arn.global(caller.partition(), "iam", caller.accountId(), IamResourceType.ROOT.prefix()).toString();
        return memberships.getOrDefault(account, Map.of());
    }

    private static Map<String, Map<String, Map<String, List<String>>>> load(Path path) {
        try (InputStream input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
            if (bytes.length > MAX_FILE_BYTES) {
                throw new IllegalArgumentException("Service-principal membership file exceeds 1 MiB");
            }
            JsonNode root = MAPPER.readTree(bytes);
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException("Service-principal memberships must be an account-root object");
            }
            Map<String, Map<String, Map<String, List<String>>>> result = new HashMap<>();
            for (Map.Entry<String, JsonNode> entry : root.properties()) {
                validateAccount(entry.getKey());
                if (!entry.getValue().isArray()) {
                    throw new IllegalArgumentException("Service-principal memberships must be arrays of names");
                }
                Map<String, Map<String, List<String>>> names = new HashMap<>();
                for (JsonNode member : entry.getValue()) {
                    JsonNode name = member.isObject() ? member.path("name") : member;
                    if (!name.isString() || !NAME.matcher(name.asString()).matches() || names.putIfAbsent(name.asString(),
                            member.isObject() ? conditionKeys(name.asString(), member) : Map.of()) != null) {
                        throw new IllegalArgumentException("Service-principal names must be distinct exact identifiers");
                    }
                }
                result.put(entry.getKey(), Map.copyOf(names));
            }
            return Map.copyOf(result);
        } catch (IOException | JacksonException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid service-principal membership file: " + path, e);
        }
    }

    /**
     * The condition keys of a member written as an object. Each begins with the service principal's own name, which has
     * a dot, so that no file can set a key of AWS's own such as {@code aws:SourceArn}.
     */
    private static Map<String, List<String>> conditionKeys(String servicePrincipal, JsonNode member) {
        JsonNode context = member.path("context");
        if (member.size() != 2 || !context.isObject() || context.isEmpty() || servicePrincipal.indexOf('.') < 0) {
            throw new IllegalArgumentException(
                    "A service principal with condition keys must have a name with a dot and a context, and nothing else");
        }
        String prefix = servicePrincipal + ":";
        Map<String, List<String>> keys = new HashMap<>();
        for (Map.Entry<String, JsonNode> key : context.properties()) {
            if (!key.getKey().startsWith(prefix) || !KEY.matcher(key.getKey().substring(prefix.length())).matches()) {
                throw new IllegalArgumentException("Condition keys of a service principal must begin with its name");
            }
            List<String> values = new ArrayList<>();
            for (JsonNode value : key.getValue()) {
                if (!value.isString()) {
                    throw new IllegalArgumentException("Values of a condition key must be strings");
                }
                values.add(value.asString());
            }
            if (!key.getValue().isArray() || values.isEmpty()) {
                throw new IllegalArgumentException("Values of a condition key must be an array with at least one");
            }
            keys.put(key.getKey(), List.copyOf(values));
        }
        return Map.copyOf(keys);
    }

    private static void validateAccount(String value) {
        AwsArnUtils.Arn account = AwsArnUtils.parse(value);
        if (!AwsPartitions.ids().contains(account.partition()) || !"iam".equals(account.service())
                || !account.region().isEmpty() || !account.accountId().matches("\\d{12}")
                || !IamResourceType.ROOT.prefix().equals(account.resource())) {
            throw new IllegalArgumentException("Service-principal membership keys must be account-root ARNs");
        }
    }
}
