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
import java.util.Set;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * Operator-supplied local service-account memberships, independent of IAM account aliases.
 * Membership names an account in a policy; it neither authenticates requests nor grants actions. One may bring condition
 * keys of the service's own, which the service would send with its requests, and one may be for named callers of the
 * account or for the trust of named roles only.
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

    /** The last part of a role's ARN, or of a pattern for one. */
    private static final Pattern ROLE = Pattern.compile(IamResourceType.ROLE.prefix() + "[A-Za-z0-9_+=,.@/*?-]{1,512}");
    private static final Pattern ACCOUNT_ID = Pattern.compile("\\d{12}");

    /** What an object holds for a membership beside a plain name. */
    private static final Set<String> MEMBER_FIELDS = Set.of("name", "context", "callers", "roles");

    /** By account root, its memberships by the name of the service principal. */
    private final Map<String, Map<String, Member>> memberships;
    private final boolean bringKeys;

    /**
     * One membership.
     *
     * @param conditionKeys the condition keys it brings, none for most
     * @param callers       patterns for the callers it is for; none where it is for every caller of the account
     * @param roles         patterns for the roles whose trust it is for; none where it is for every policy
     */
    private record Member(Map<String, List<String>> conditionKeys, List<String> callers, List<String> roles) {
        private boolean isFor(String callerArn, String resource) {
            return allows(callers, callerArn) && allows(roles, resource);
        }

        private static boolean allows(List<String> patterns, String arn) {
            return patterns.isEmpty()
                    || patterns.stream().anyMatch(pattern -> IamPolicyEvaluator.caseSensitiveGlobMatches(pattern, arn));
        }
    }

    @Inject
    public ServicePrincipalMemberships(EmulatorConfig config) {
        this(config.services().iam().servicePrincipalMembershipsPath().map(Path::of).orElse(null));
    }

    ServicePrincipalMemberships() {
        this((Path) null);
    }

    public ServicePrincipalMemberships(Path path) {
        memberships = path == null ? Map.of() : load(path);
        bringKeys = memberships.values().stream().flatMap(names -> names.values().stream())
                .anyMatch(member -> !member.conditionKeys().isEmpty());
    }

    /** As {@link #contains(String, String, String)}, in a policy that is no role's trust. */
    public boolean contains(String callerArn, String servicePrincipal) {
        return contains(callerArn, servicePrincipal, null);
    }

    /**
     * Whether the caller's account is a member of {@code servicePrincipal} in a policy on {@code resource}: the ARN of
     * the role for a role's trust, null where it is not known. A membership narrowed to callers or roles is for them only.
     */
    boolean contains(String callerArn, String servicePrincipal, String resource) {
        return contains(callerArn, servicePrincipal, resource, true);
    }

    /**
     * As {@link #contains(String, String, String)}. Not {@code narrowed}, a membership is the account's by name whoever
     * the caller and whichever the resource: for a statement where a match refuses, so that narrowing never lifts a refusal.
     */
    boolean contains(String callerArn, String servicePrincipal, String resource, boolean narrowed) {
        return member(callerArn, servicePrincipal, resource, narrowed) != null;
    }

    /**
     * The condition keys a request of this caller carries as {@code servicePrincipal}, each named after it
     * ({@code <service principal>:<key>}); empty for a membership without any and for no membership.
     */
    Map<String, List<String>> conditionKeys(String callerArn, String servicePrincipal, String resource) {
        return conditionKeys(callerArn, servicePrincipal, resource, true);
    }

    /** As {@link #conditionKeys(String, String, String)}, with {@code narrowed} as {@link #contains(String, String, String, boolean)}. */
    Map<String, List<String>> conditionKeys(String callerArn, String servicePrincipal, String resource, boolean narrowed) {
        Member member = member(callerArn, servicePrincipal, resource, narrowed);
        return member == null ? Map.of() : member.conditionKeys();
    }

    private Member member(String callerArn, String servicePrincipal, String resource, boolean narrowed) {
        Member member = servicePrincipal == null ? null : of(callerArn).get(servicePrincipal);
        return member == null || narrowed && !member.isFor(callerArn, resource) ? null : member;
    }

    /** Whether any membership brings condition keys. */
    boolean bringKeys() {
        return bringKeys;
    }

    /** Uses the current authenticated principal's account, never the account of its previous caller. */
    private Map<String, Member> of(String callerArn) {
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

    private static Map<String, Map<String, Member>> load(Path path) {
        try (InputStream input = Files.newInputStream(path)) {
            byte[] bytes = input.readNBytes(MAX_FILE_BYTES + 1);
            if (bytes.length > MAX_FILE_BYTES) {
                throw new IllegalArgumentException("Service-principal membership file exceeds 1 MiB");
            }
            JsonNode root = MAPPER.readTree(bytes);
            if (root == null || !root.isObject()) {
                throw new IllegalArgumentException("Service-principal memberships must be an account-root object");
            }
            Map<String, Map<String, Member>> result = new HashMap<>();
            for (Map.Entry<String, JsonNode> entry : root.properties()) {
                validateAccount(entry.getKey());
                if (!entry.getValue().isArray()) {
                    throw new IllegalArgumentException("Service-principal memberships must be arrays of names");
                }
                Map<String, Member> names = new HashMap<>();
                for (JsonNode member : entry.getValue()) {
                    JsonNode name = member.isObject() ? member.path("name") : member;
                    if (!name.isString() || !NAME.matcher(name.asString()).matches() || names.putIfAbsent(
                            name.asString(), member(entry.getKey(), name.asString(), member)) != null) {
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

    /** A member written as its name, or as an object that narrows it or brings condition keys. */
    private static Member member(String account, String servicePrincipal, JsonNode member) {
        if (!member.isObject()) {
            return new Member(Map.of(), List.of(), List.of());
        }
        if (member.size() < 2 || !member.propertyNames().stream().allMatch(MEMBER_FIELDS::contains)) {
            throw new IllegalArgumentException("A service principal's object holds its name with " + MEMBER_FIELDS);
        }
        AwsArnUtils.Arn root = AwsArnUtils.parse(account);
        return new Member(
                member.has("context") ? conditionKeys(servicePrincipal, member.get("context")) : Map.of(),
                member.has("callers") ? patterns(member.get("callers"), caller -> isCallerOf(root, caller)) : List.of(),
                member.has("roles") ? patterns(member.get("roles"), ServicePrincipalMemberships::isRole) : List.of());
    }

    /** ARNs as policies write them: {@code *} and {@code ?} may stand in their last part, not in the account. */
    private static List<String> patterns(JsonNode values, Predicate<String> valid) {
        List<String> patterns = new ArrayList<>();
        for (JsonNode value : values) {
            if (!value.isString() || !valid.test(value.asString())) {
                throw new IllegalArgumentException(
                        "Callers of a service principal must be ARNs of its account, and roles be role ARNs");
            }
            patterns.add(value.asString());
        }
        if (!values.isArray() || patterns.isEmpty()) {
            throw new IllegalArgumentException("Callers and roles of a service principal must be arrays with at least one");
        }
        return List.copyOf(patterns);
    }

    private static boolean isRole(String pattern) {
        if (!AwsArnUtils.isArn(pattern)) {
            return false;
        }
        AwsArnUtils.Arn role = AwsArnUtils.parse(pattern);
        return AwsPartitions.ids().contains(role.partition()) && "iam".equals(role.service()) && role.region().isEmpty()
                && ACCOUNT_ID.matcher(role.accountId()).matches() && ROLE.matcher(role.resource()).matches();
    }

    /** Whether {@code pattern} is for principals of the account of {@code root}, as IAM or STS names them. */
    private static boolean isCallerOf(AwsArnUtils.Arn root, String pattern) {
        if (!AwsArnUtils.isArn(pattern)) {
            return false;
        }
        AwsArnUtils.Arn caller = AwsArnUtils.parse(pattern);
        return caller.partition().equals(root.partition()) && caller.accountId().equals(root.accountId())
                && ("iam".equals(caller.service()) || "sts".equals(caller.service())) && caller.region().isEmpty()
                && !caller.resource().isEmpty() && caller.resource().indexOf(':') < 0;
    }

    /**
     * The condition keys that {@code context} says {@code servicePrincipal} sends with its requests. Each begins with
     * the service principal's own name, which has a dot, so that none can be a key of AWS's own such as
     * {@code aws:SourceArn}.
     *
     * @throws IllegalArgumentException when it holds anything else
     */
    public static Map<String, List<String>> conditionKeys(String servicePrincipal, JsonNode context) {
        if (!context.isObject() || context.isEmpty() || servicePrincipal.indexOf('.') < 0) {
            throw new IllegalArgumentException(
                    "A service principal with condition keys must have a name with a dot and at least one key");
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
