package io.floci.aws.core.common;

import io.floci.aws.services.iam.IamAuthorizedActions;
import tools.jackson.databind.JsonNode;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * The service condition keys each action takes that Floci reads from the request or from the resource it acts on,
 * and the request members that carry them, generated from the AWS Service Reference and pinned botocore by
 * {@code tools/aws/regen_request_condition_keys.py}.
 */
final class RequestConditionKeys {

    private static final JsonNode TABLE = VendoredResources.read("aws/request-condition-keys.json",
            "request condition keys", input -> {
                JsonNode document = JacksonConfig.jsonMapper().readTree(input);
                if (!document.path("actions").isObject() || document.path("actions").isEmpty()
                        || !document.path("members").isObject() || document.path("members").isEmpty()) {
                    throw new IllegalStateException("Malformed request condition key table");
                }
                return document;
            });

    private static final Pattern WHOLE_NUMBER = Pattern.compile("[+-]?\\d+");

    private static final Map<String, PseudoAction> PSEUDO_ACTIONS = pseudoActions();

    private RequestConditionKeys() {}

    /**
     * An action no request is made for: what another action's request holds, which AWS checks with the policies as if
     * it were one (Amazon SWF's decisions). {@code members} is the member of its attributes giving each of its keys a
     * value, and {@code notCarried} the global keys, in any letter case, that are not available for it.
     */
    record PseudoAction(Map<String, String> members, Set<String> notCarried) {}

    private static Map<String, PseudoAction> pseudoActions() {
        Map<String, PseudoAction> found = new HashMap<>();
        for (JsonNode request : TABLE.path("pseudoActions")) {
            Set<String> notCarried = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
            request.path("notCarried").forEach(key -> notCarried.add(JsonNodes.asText(key)));
            request.path("actions").properties().forEach(action -> {
                Map<String, String> members = new LinkedHashMap<>();
                action.getValue().properties().forEach(member ->
                        members.put(member.getKey(), JsonNodes.asText(member.getValue())));
                found.put(action.getKey(), new PseudoAction(Collections.unmodifiableMap(members),
                        Collections.unmodifiableSet(notCarried)));
            });
        }
        return Map.copyOf(found);
    }

    /** What the table says of {@code action}, one no request is made for ({@link PseudoAction}); null for another. */
    static PseudoAction pseudoAction(String action) {
        return action == null ? null : PSEUDO_ACTIONS.get(action);
    }

    /** The table's section {@code name} as the generator writes it; a missing node when it has none. */
    static JsonNode section(String name) {
        return TABLE.path(name);
    }

    /** The action {@code operation}, one AWS does not model, is authorized as ({@code airflow:CheckAuthorization}). */
    static String authorizedAs(String operation) {
        JsonNode action = TABLE.path("operationActions").path(operation);
        if (!action.isString()) {
            throw new IllegalArgumentException("No action is known for " + operation);
        }
        return JsonNodes.asText(action);
    }

    /**
     * {@code value} as the documentation writes it among the values {@code key} supports, letter case and underscores
     * aside: Airflow's {@code asset_alias} is the {@code AssetAlias} of {@code airflow:ResourceType}, and an RDS
     * {@code Engine} of {@code MySQL}, which RDS reads in any letter case, the {@code mysql} of
     * {@code rds:DatabaseEngine}. As it is where the key's values are not listed, or none is it.
     */
    static String supportedValue(String key, String value) {
        String plain = value.replace("_", "");
        for (JsonNode supported : TABLE.path("keyValues").path(key)) {
            String listed = JsonNodes.asText(supported);
            if (listed.replace("_", "").equalsIgnoreCase(plain)) {
                return listed;
            }
        }
        return value;
    }

    static boolean takes(String action, String key) {
        for (JsonNode taken : TABLE.path("actions").path(action)) {
            if (key.equals(JsonNodes.asText(taken))) {
                return true;
            }
        }
        return false;
    }

    /**
     * The name the table gives a request's members under: its operation's, {@code <namespace>:<Operation>}, where the
     * table gives an operation AWS authorizes under another action's name apart, with the keys its own request carries,
     * none included (Bedrock's Converse, authorized as {@code bedrock:InvokeModel}, carries its guardrail and its tier
     * in its body, not InvokeModel's headers, and StartAsyncInvoke no tier at all); else its action's. A version
     * action's ({@link IamAuthorizedActions#isVersionedAction}) is its own, which the table reads from the requests of
     * the operations checked as it when they name a version: {@code s3:PutObjectVersionAcl}'s, PutObjectAcl's request
     * with its {@code s3:versionid}.
     */
    static String entry(String action, String operation) {
        return operation != null && !operation.equals(action) && TABLE.path("actions").has(operation)
                && !IamAuthorizedActions.isVersionedAction(action) ? operation : action;
    }

    /**
     * The values of the request member at {@code member} that leave its place in a format of members, and the
     * separator before it, out ({@code DRAFT}, of a guardrail's version); empty when none.
     */
    static Set<String> omitted(String entry, String member) {
        Set<String> values = new HashSet<>();
        TABLE.path("omittedPlaces").path(entry).path(member).forEach(value -> values.add(JsonNodes.asText(value)));
        return values;
    }

    /**
     * The separator a request's string value of {@code member} of {@code action} is split on, where AWS documents the
     * member as a list in one string, its values separated by a comma or a space (the table's
     * {@code memberSeparators}); null for none.
     */
    static String memberSeparator(String action, String member) {
        JsonNode separator = TABLE.path("memberSeparators").path(action).path(member);
        return separator.isString() ? JsonNodes.asText(separator) : null;
    }

    /** The dotted paths of the request members that carry {@code key} for {@code action}; empty when none. */
    static List<String> members(String action, String key) {
        List<String> members = new ArrayList<>();
        TABLE.path("members").path(action).path(key).forEach(member -> members.add(JsonNodes.asText(member)));
        return members;
    }

    /**
     * The keys holding the pairs of a member of a request: {@code names} every pair's name, and {@code prefix} followed
     * by a pair's name its value.
     */
    record PairKeys(String names, String prefix) {}

    /**
     * The keys that hold the pairs a request for {@code action} gives a member, one whose variable each pair's name
     * fills and one taking every name ({@code kms:EncryptionContext:${EncryptionContextKey}} and
     * {@code kms:EncryptionContextKeys}, of an Encrypt's {@code EncryptionContext}); null when it carries none.
     */
    static PairKeys pairKeys(String action) {
        List<String> keys = requestKeys(action);
        for (String filled : keys) {
            int variable = filled.indexOf("${");
            List<String> members = members(action, filled);
            if (variable < 0 || members.stream()
                    .noneMatch(member -> member.contains(IamConditionContextResolver.FILLING_STEP))) {
                continue;
            }
            for (String names : keys) {
                if (!names.contains("${") && memberNames(names).isEmpty() && members(action, names).equals(members)) {
                    return new PairKeys(names, filled.substring(0, variable));
                }
            }
        }
        return null;
    }

    /**
     * The keys a request for {@code action} carries in its own members, or in the lines of a raw message one holds
     * ({@link #memberHeaders}: SendRawEmail's {@code ses:FeedbackAddress}, its message's {@code Return-Path}); empty
     * when none.
     */
    static List<String> requestKeys(String action) {
        List<String> keys = new ArrayList<>();
        TABLE.path("members").path(action).properties().forEach(key -> keys.add(key.getKey()));
        TABLE.path("memberHeaders").path(action).properties().forEach(key -> {
            if (!keys.contains(key.getKey())) {
                keys.add(key.getKey());
            }
        });
        return keys;
    }

    /** A wire member's SDK input path, or its own path where its name and layout are unchanged. */
    static String inputMember(String action, String member) {
        JsonNode path = TABLE.path("inputMembers").path(action).path(member);
        return path.isString() ? JsonNodes.asText(path) : member;
    }

    /**
     * The keys {@code action} takes that hold the caller's account, read from no member: the Service Authorization
     * Reference gives {@code kms:CallerAccount} as "based on the AWS account ID of the caller", and the EventBridge
     * user guide {@code events:creatorAccount} as "the account ID for the account that created the rule", the
     * caller's on the {@code PutRule} creating one. Empty when none.
     */
    static List<String> callerAccountKeys(String action) {
        List<String> keys = new ArrayList<>();
        for (JsonNode key : TABLE.path("callerAccountKeys")) {
            if (takes(action, JsonNodes.asText(key))) {
                keys.add(JsonNodes.asText(key));
            }
        }
        return keys;
    }

    /**
     * The keys {@code action} takes that hold the value of a global key, each with that key, read from no member:
     * the EC2 user guide has "All Amazon EC2 actions support the aws:RequestedRegion and ec2:Region condition keys".
     * So an action of the key's service that the Service Reference does not list yet, and the table with it, such as
     * {@code ec2:CreateSecondaryNetworkAcl}, takes it too. Empty when none.
     */
    static Map<String, String> equatedKeys(String action) {
        Map<String, String> keys = new LinkedHashMap<>();
        boolean unlisted = TABLE.path("actions").path(action).isMissingNode();
        TABLE.path("equatedKeys").properties().forEach(key -> {
            String service = key.getKey().substring(0, key.getKey().indexOf(':') + 1);
            if (takes(action, key.getKey()) || unlisted && action.startsWith(service)) {
                keys.put(key.getKey(), JsonNodes.asText(key.getValue()));
            }
        });
        return keys;
    }

    /**
     * The keys {@code action} takes that hold what the resource it acts on is configured with, each with the stored
     * member it holds: the Service Authorization Reference gives {@code lambda:Resource/WebFunctionAuthType} as "the
     * auth type configured on the web function endpoint resource". Empty when none.
     */
    static Map<String, String> storedMembers(String action) {
        Map<String, String> members = new LinkedHashMap<>();
        TABLE.path("storedMembers").properties().forEach(entry -> {
            if (takes(action, entry.getKey())) {
                members.put(entry.getKey(), JsonNodes.asText(entry.getValue().path("member")));
            }
        });
        return members;
    }

    /**
     * The value each key {@code action} takes holds where its request gives none: the KMS developer guide gives
     * {@code kms:PolicyName} as {@code default} on a request without a PolicyName, and {@code kms:EncryptionAlgorithm}
     * as {@code SYMMETRIC_DEFAULT}, the algorithm an Encrypt without one and every data key operation uses. Empty when
     * none.
     */
    static Map<String, String> defaults(String action) {
        Map<String, String> defaults = new LinkedHashMap<>();
        TABLE.path("memberDefaults").path(action).properties()
                .forEach(entry -> defaults.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return defaults;
    }

    /**
     * The member of a request for {@code action} at whose value {@code key} has no value even where the table gives it
     * one of its own ({@link #defaults}): the IAM user guide gives {@code sts:SubjectMode} {@code AWSIdentity} on a
     * GetWebIdentityToken without a SubjectMode, and none on one of the {@code TokenType} {@code JWT_SVID}. Empty when
     * none.
     */
    static Map<String, String> defaultExceptions(String action, String key) {
        Map<String, String> exceptions = new LinkedHashMap<>();
        TABLE.path("defaultExceptions").path(action).path(key).properties()
                .forEach(entry -> exceptions.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return exceptions;
    }

    /**
     * The value each key {@code entry} takes holds on a request of one API, by key and by API, its protocol and API
     * version as {@link #memberApis} names one, whatever the request's members hold: the SES developer guide gives
     * {@code ses:ApiVersion} {@code 2} on "the SES actions of API version 2", whose client it names {@code sesv2}, so
     * a request of {@code rest-json/2019-09-27} holds it, and a published measurement on AWS has a request of the
     * {@code ses} client, {@code query/2010-12-01}, hold {@code 1}. Empty when none.
     */
    static Map<String, Map<String, String>> apiValues(String entry) {
        Map<String, Map<String, String>> values = new LinkedHashMap<>();
        TABLE.path("apiValues").path(entry).properties().forEach(key -> {
            Map<String, String> byApi = new LinkedHashMap<>();
            key.getValue().properties().forEach(api -> byApi.put(api.getKey(), JsonNodes.asText(api.getValue())));
            values.put(key.getKey(), byApi);
        });
        return values;
    }

    /**
     * The keys {@code action} takes that the Service Reference lists on some of the resource types the action acts on,
     * neither on all of them nor on the action itself, each with those types: such a key is in the context of a check
     * on a resource of those types alone ({@code ec2:ModifyInstanceAttribute}'s {@code ec2:Attribute/InstanceType}, on
     * its instance and not on the security groups it names). Empty when the action takes no such key.
     */
    static Map<String, List<String>> keyResourceTypes(String action) {
        Map<String, List<String>> keys = new LinkedHashMap<>();
        TABLE.path("keyResourceTypes").path(action).properties().forEach(entry -> {
            List<String> types = new ArrayList<>();
            entry.getValue().forEach(type -> types.add(JsonNodes.asText(type)));
            keys.put(entry.getKey(), List.copyOf(types));
        });
        return keys;
    }

    /**
     * The resource types the Service Reference gives {@code action} a row for, where {@link #keyResourceTypes} gives it
     * keys: a resource of another type is one the reference does not tell the keys of ({@code apigateway:PUT}'s rows
     * name no {@code Method}, though PutMethod puts one). Empty for any other action.
     */
    static List<String> actionResourceTypes(String action) {
        List<String> types = new ArrayList<>();
        TABLE.path("actionResourceTypes").path(action).forEach(type -> types.add(JsonNodes.asText(type)));
        return List.copyOf(types);
    }

    /**
     * The value {@code key} takes for {@code action} for each value of its member that gives it one, the member's value
     * as the request is read ({@code true} for a boolean): the KMS developer guide's page on creating multi-Region
     * primary keys gives {@code kms:MultiRegionKeyType} on CreateKey as {@code PRIMARY} where its MultiRegion is true.
     * Empty when the key holds its member's value as it is.
     */
    static Map<String, String> memberValues(String action, String key) {
        Map<String, String> values = new LinkedHashMap<>();
        TABLE.path("memberValues").path(action).path(key).properties()
                .forEach(entry -> values.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return values;
    }

    /**
     * A value a boolean key takes by what several members of its request hold together: {@code value} where each member
     * of {@code when} holds one of those given for it. {@code ""} is a member left out or blank, {@code *} any value,
     * {@code >1} a whole number above that one, a number that number however it is written, and other text itself, letter
     * case aside.
     */
    record MemberCase(Map<String, List<String>> when, String value) {

        boolean holds(Function<String, List<String>> values) {
            return when.entrySet().stream().allMatch(member -> {
                List<String> given = values.apply(member.getKey()).stream()
                        .filter(value -> value != null && !value.isBlank()).map(String::trim).toList();
                return given.isEmpty() ? member.getValue().contains("") : given.stream()
                        .allMatch(value -> member.getValue().stream().anyMatch(accepted -> accepts(accepted, value)));
            });
        }

        private static boolean accepts(String accepted, String value) {
            boolean above = accepted.startsWith(">");
            String number = above ? accepted.substring(1) : accepted;
            if (WHOLE_NUMBER.matcher(number).matches() && WHOLE_NUMBER.matcher(value).matches()) {
                int compared = new BigInteger(value).compareTo(new BigInteger(number));
                return above ? compared > 0 : compared == 0;
            }
            return "*".equals(accepted) || accepted.equalsIgnoreCase(value);
        }
    }

    /**
     * The cases that give {@code key} its value for {@code action}, the first that holds counting, where it is what
     * several members hold together: the ElastiCache guide gives {@code elasticache:TransitEncryptionEnabled} by a
     * request's {@code TransitEncryptionEnabled} and its {@code TransitEncryptionMode}. Empty for a key each of its
     * members gives alone.
     */
    static List<MemberCase> memberCases(String action, String key) {
        List<MemberCase> cases = new ArrayList<>();
        for (JsonNode each : TABLE.path("memberCases").path(action).path(key)) {
            Map<String, List<String>> when = new LinkedHashMap<>();
            each.path("when").properties().forEach(member -> {
                List<String> accepted = new ArrayList<>();
                member.getValue().forEach(value -> accepted.add(JsonNodes.asText(value)));
                when.put(member.getKey(), List.copyOf(accepted));
            });
            cases.add(new MemberCase(when, JsonNodes.asText(each.path("value"))));
        }
        return cases;
    }

    /**
     * The name of the property {@code member} is, which {@code key} holds for {@code action} in place of the member's
     * value where the request carries it: AWS's managed policies compare {@code ec2:Attribute} on ModifyVpcAttribute to
     * {@code EnableDnsSupport}, the property whose {@code EnableDnsSupport.Value} the request sets. Null when the key
     * holds the member's value.
     */
    static String propertyName(String action, String key, String member) {
        JsonNode name = TABLE.path("propertyNames").path(action).path(key).path(member);
        return name.isMissingNode() ? null : JsonNodes.asText(name);
    }

    /**
     * The members {@code key} takes the names of where its request has them, of those its member holds:
     * {@code kms:GrantConstraintType}, the encryption context constraints of a grant, not its SourceArn. Empty when the
     * key takes every one.
     */
    static Set<String> memberNames(String key) {
        Set<String> names = new HashSet<>();
        TABLE.path("memberNames").path(key).forEach(name -> names.add(JsonNodes.asText(name)));
        return names;
    }

    /**
     * The start of the name {@code key} holds, given by its member as that name or as an ARN ending in it:
     * {@code alias/} for {@code kms:RequestAlias}, a key identifier that is an alias name or alias ARN. Null when the
     * key holds the member's value as it is.
     */
    static String namePrefix(String key) {
        JsonNode prefix = TABLE.path("namePrefixes").path(key);
        return prefix.isString() ? JsonNodes.asText(prefix) : null;
    }

    /**
     * The resource type of its namespace whose ARN's qualifier {@code key} holds: {@code statemachine} for
     * {@code states:StateMachineQualifier}, a state machine's version number or alias name. Null when the key holds
     * its members' values.
     */
    static String qualifiedType(String key) {
        JsonNode type = TABLE.path("qualifiers").path(key).path("type");
        return type.isString() ? JsonNodes.asText(type) : null;
    }

    /**
     * The members of {@code action}'s request that give {@code key}, a qualifier, the name they hold rather than an
     * ARN: the name of the alias a CreateStateMachineAlias request makes. Empty when none does.
     */
    static Set<String> qualifierNames(String action, String key) {
        Set<String> names = new HashSet<>();
        TABLE.path("qualifiers").path(key).path("names").path(action)
                .forEach(member -> names.add(JsonNodes.asText(member)));
        return names;
    }

    /**
     * The keys {@code action}, a part of an operation checked as several, takes whether the operation's parts are
     * checked on the same resource: {@code kms:ReEncryptOnSameKey} on {@code kms:ReEncryptFrom} and
     * {@code kms:ReEncryptTo}. Empty for an action taking none.
     */
    static List<String> sameResourceKeys(String action) {
        List<String> keys = new ArrayList<>();
        TABLE.path("sameResourceKeys").path(action).forEach(key -> keys.add(JsonNodes.asText(key)));
        return keys;
    }

    /**
     * A key a request for {@code action} takes as the VPC its subnets are in (lambda:VpcIds): the member holding the
     * subnets, the member whose absence means the request names no VPC configuration, and whether the key is the
     * stored function's VPC in that case ({@code stored}, the operations the Lambda guide's tip names).
     */
    record VpcOf(String subnets, String absent, boolean stored) {
    }

    static Map<String, VpcOf> vpcOf(String action) {
        Map<String, VpcOf> keys = new LinkedHashMap<>();
        TABLE.path("vpcOf").path(action).properties().forEach(entry -> keys.put(entry.getKey(), new VpcOf(
                JsonNodes.asText(entry.getValue().path("subnets")), JsonNodes.asText(entry.getValue().path("absent")),
                entry.getValue().path("stored").asBoolean())));
        return keys;
    }

    /**
     * A key a request for {@code action} takes as what the resources it names are configured with
     * ({@code glue:SubnetIds}, the subnets of the connections a job names): the member naming them, their type, the
     * member of their record that is read, whether the key holds the VPC of the subnet there, and whether the service
     * refuses a request naming none it has.
     */
    record NamedRecordKey(String names, String type, String member, boolean vpc, boolean refused) {
    }

    static Map<String, NamedRecordKey> namedRecordKeys(String action) {
        Map<String, NamedRecordKey> keys = new LinkedHashMap<>();
        TABLE.path("namedRecordKeys").path(action).properties().forEach(entry -> keys.put(entry.getKey(),
                new NamedRecordKey(JsonNodes.asText(entry.getValue().path("names")),
                        JsonNodes.asText(entry.getValue().path("type")),
                        JsonNodes.asText(entry.getValue().path("member")),
                        entry.getValue().path("vpc").asBoolean(), entry.getValue().path("refused").asBoolean())));
        return keys;
    }

    /**
     * The keys {@code action} takes that hold who its caller is, its {@code aws:userid}, as the request is on what the
     * caller owns ({@code redshift-data:session-owner-iam-userid} on an ExecuteStatement, which opens its session as
     * the caller). Each comes with the boolean member of the request that has it cover what every session of the
     * caller's role owns unless it is false (the {@code RoleLevel} of a ListStatements), or an empty name where the
     * operation has none. Empty for an action taking none.
     */
    static Map<String, String> callerUserKeys(String action) {
        Map<String, String> keys = new LinkedHashMap<>();
        TABLE.path("callerUserKeys").path(action).properties().forEach(entry ->
                keys.put(entry.getKey(), JsonNodes.asText(entry.getValue().path("roleLevel"), "")));
        return keys;
    }

    /**
     * The keys {@code action} takes that hold whether its request has a member, each with that member of the body's top
     * level: {@code secretsmanager:ModifyRotationRules}, "whether the rotation rules of the secret are to be modified",
     * with a RotateSecret's {@code RotationRules}. Empty for an action taking none.
     */
    static Map<String, String> presentMembers(String action) {
        Map<String, String> members = new LinkedHashMap<>();
        TABLE.path("presentMembers").path(action).properties()
                .forEach(entry -> members.put(entry.getKey(), JsonNodes.asText(entry.getValue())));
        return members;
    }

    /**
     * The keys a request for {@code operation}, as {@code <namespace>:<Operation>}, checked as {@code action}, takes
     * from what its upload recorded when it was created rather than from its own request: {@code s3:UploadPart}'s and
     * {@code s3:CompleteMultipartUpload}'s encryption keys for {@code s3:PutObject}, as measured on AWS. Empty for an
     * operation or an action taking none, or a null one.
     */
    static List<String> uploadKeys(String operation, String action) {
        List<String> keys = new ArrayList<>();
        JsonNode entry = operation == null ? null : TABLE.path("uploadKeys").path(operation);
        if (entry != null && entry.path("action").isString() && JsonNodes.asText(entry.path("action")).equals(action)) {
            entry.path("keys").forEach(key -> keys.add(JsonNodes.asText(key)));
        }
        return keys;
    }

    /**
     * The operation entry, as {@code <namespace>:<Operation>}, that created the upload whose recorded keys a request
     * for {@code operation} takes ({@link #uploadKeys}): {@code s3:CreateMultipartUpload} for a part and a completion,
     * whose request's keys the table reads. Null for an operation taking none, and for a null operation.
     */
    static String upload(String operation) {
        JsonNode upload = operation == null ? null : TABLE.path("uploadKeys").path(operation).path("upload");
        return upload != null && upload.isString() ? JsonNodes.asText(upload) : null;
    }

    /**
     * The error AWS answers a request for {@code operation} naming an upload it does not hold before any policy reads
     * the upload's keys ({@link #uploadKeys}): {@code NoSuchUpload} for {@code s3:UploadPart}, as measured. Null where
     * none was measured, and for a null operation.
     */
    static String uploadNotHeld(String operation) {
        JsonNode error = operation == null ? null : TABLE.path("uploadKeys").path(operation).path("notHeld");
        return error != null && error.isString() ? JsonNodes.asText(error) : null;
    }

    /**
     * The protocol a request for {@code action} is read in, the one botocore gives the SDK client whose model gives its
     * members ({@code rest-xml}); null without one.
     */
    static String protocol(String action) {
        JsonNode protocol = TABLE.path("protocols").path(action);
        return protocol.isString() ? JsonNodes.asText(protocol) : null;
    }

    /**
     * The protocol a request for {@code action} of an API {@code reads} accepts ({@link RequestResources.Api#reads})
     * is read in: that of the API the table reads some of the action's members for alone ({@link #memberApis}),
     * where the request is of it (SES's SendEmail, v1's Query form and v2's JSON body); else {@link #protocol}.
     */
    static String protocol(String action, Predicate<String> reads) {
        for (Map.Entry<String, JsonNode> member : TABLE.path("memberApis").path(action).properties()) {
            for (JsonNode api : member.getValue()) {
                String text = JsonNodes.asText(api);
                int slash = text.indexOf('/');
                if (slash > 0 && reads.test(text)) {
                    return text.substring(0, slash);
                }
            }
        }
        return protocol(action);
    }

    /**
     * How each value of {@code key} is read where a vendored source reads it as an address: {@code addrSpec}, the bare
     * address a value names ({@code me@example.com} of {@code "Me" <me@example.com>}), or {@code displayName}, the
     * display name in front of it ({@code Me}); or, for a member that takes an ARN in place of an ID, as that ID
     * ({@code arnId}); null for a key read as its members give it.
     */
    static String addressForm(String key) {
        JsonNode form = TABLE.path("addressForms").path(key);
        return form.isString() ? JsonNodes.asText(form) : null;
    }

    /**
     * The header lines of a raw message {@code action}'s {@code key} is read from where none of its members is in the
     * request, as a vendored source reads them (SES's SendRawEmail, its {@code From} where the request names no
     * {@code Source}); null for a key read from its members alone.
     *
     * @param in    the member carrying the message, as the request carries it ({@code RawMessage.Data})
     * @param names the lines, in the order they are read
     * @param every whether every instance of each line is read, each an address list; else the first instance of the
     *              first line the message has
     */
    record MemberHeaders(String in, List<String> names, boolean every) {
    }

    static MemberHeaders memberHeaders(String action, String key) {
        JsonNode read = TABLE.path("memberHeaders").path(action).path(key);
        if (!read.isObject()) {
            return null;
        }
        List<String> names = new ArrayList<>();
        read.path("names").forEach(name -> names.add(JsonNodes.asText(name)));
        return new MemberHeaders(JsonNodes.asText(read.path("in")), List.copyOf(names),
                "every".equals(JsonNodes.asText(read.path("instances"))));
    }

    /** The members holding the raw message a key of {@code action} is read from ({@link #memberHeaders}). */
    static Set<String> headerMembers(String action) {
        Set<String> members = new HashSet<>();
        TABLE.path("memberHeaders").path(action).forEach(read -> members.add(JsonNodes.asText(read.path("in"))));
        return members;
    }

    /**
     * The list of a request for {@code action} whose entries AWS authorizes one by one ({@code Entries} of
     * {@code events:PutEvents}, whose response gives each entry's own refusal), so a key read from a field of each
     * entry ({@code Entries.*.Source}) holds one entry's value and each entry is checked with its own; null for an
     * action of no such list.
     */
    static String entryList(String action) {
        JsonNode list = TABLE.path("entryLists").path(action);
        return list.isString() ? JsonNodes.asText(list) : null;
    }

    /**
     * What a request for {@code action} holds in its structures that is checked on its own, as each entry of an
     * {@link #entryList} is, each a path from the top level with {@code *} for each entry of a list: the containers of
     * an AWS Batch job definition, {@code containerProperties} and {@code eksProperties.podProperties.containers.*}
     * among them. Empty for an action of no such entries.
     */
    static List<String> nestedEntries(String action) {
        List<String> entries = new ArrayList<>();
        TABLE.path("nestedEntries").path(action).forEach(entry -> entries.add(JsonNodes.asText(entry)));
        return entries;
    }

    /**
     * The keys of {@code action} read from a field of each entry of its {@link #entryList} ({@code events:source},
     * from {@code Entries.*.Source}), which a check of one entry holds that entry's value of alone; every key of one
     * with {@link #nestedEntries}, each read with what the structures around the entry hold. Empty for an action of
     * neither.
     */
    static Set<String> entryKeys(String action) {
        String list = entryList(action);
        if (list == null) {
            return nestedEntries(action).isEmpty() ? Set.of() : Set.copyOf(requestKeys(action));
        }
        String field = list + ".*.";
        Set<String> keys = new LinkedHashSet<>();
        for (String key : requestKeys(action)) {
            if (members(action, key).stream().anyMatch(member -> member.startsWith(field))) {
                keys.add(key);
            }
        }
        return Collections.unmodifiableSet(keys);
    }

    /** Every API the table reads some member of {@code entry} for alone ({@link #memberApis}). */
    static Set<String> entryApis(String entry) {
        Set<String> apis = new HashSet<>();
        TABLE.path("memberApis").path(entry).forEach(member -> member.forEach(api -> apis.add(JsonNodes.asText(api))));
        return apis;
    }

    /**
     * The APIs a request of {@code entry} gives the member at {@code member} in, each its protocol and API version
     * ({@code rest-json/2018-11-29}), where another API serves the operation too and its request carries no such
     * member, or its page names the operation for no key of it: v2's {@code authorizerType}, on a CreateAuthorizer v1
     * serves too. Where one member of an entry is so limited, each other gives the APIs whose request has it. Empty for
     * an entry whose every member every API serving it has.
     */
    static List<String> memberApis(String entry, String member) {
        List<String> apis = new ArrayList<>();
        TABLE.path("memberApis").path(entry).path(member).forEach(api -> apis.add(JsonNodes.asText(api)));
        return apis;
    }

    /** The botocore shape of the request member at {@code member} of {@code action}; null when the table has none. */
    static String shape(String action, String member) {
        JsonNode shape = TABLE.path("memberShapes").path(action).path(member);
        return shape.isString() ? JsonNodes.asText(shape) : null;
    }

    /**
     * The botocore type of the request member at {@code member} of {@code action} ({@code boolean}, an entry of a map
     * of text that holds the text of one included); null when the table has none.
     */
    static String type(String action, String member) {
        JsonNode type = TABLE.path("memberTypes").path(action).path(member);
        return type.isString() ? JsonNodes.asText(type) : null;
    }

    /**
     * The resource {@code action}'s {@code key}, whose value is an ARN, is the ARN of, as the request resources table
     * spells one, where the request names it by a name or an id in the member the key is read from: the cluster ECS's
     * {@code cluster} names, the secret Secrets Manager's {@code SecretId} names. Null when the table gives none.
     */
    static RequestResourceMembers.Resource arnResource(String action, String key) {
        return ArnResources.RESOURCES.getOrDefault(action, Map.of()).get(key);
    }

    /**
     * The resource of another service {@code action}'s {@code key}, whose value is an ARN, is the ARN of, where the
     * request gives it by what that service finds it by: the Cloud Map namespace ECS's {@code ecs:namespace} holds the
     * ARN of, which a Service Connect configuration names by its name, and the KMS key S3's
     * {@code s3:x-amz-server-side-encryption-aws-kms-key-id} holds the ARN of, which a write names by its ID, an alias
     * or an ARN, as a CreateSecret or UpdateSecret does {@code secretsmanager:KmsKeyArn}'s. Null when the table gives none.
     */
    static FoundResource foundResource(String action, String key) {
        return ArnResources.FOUND.getOrDefault(action, Map.of()).get(key);
    }

    /**
     * A resource of type {@code type} of the service of {@code namespace}, which that service finds by what a request
     * gives other than an ARN of that type ({@link StoredResourceArns#findNamedByOtherService}).
     */
    record FoundResource(String namespace, String type) {}

    /**
     * The resource {@code action}'s {@code key}, whose value is an ARN and whose member is a format of members, is the
     * ARN of, where the format's place ({@link PlacedResource#places}) gives it by its ID: the guardrail Bedrock's
     * {@code bedrock:GuardrailIdentifier} holds the ARN of, ahead of its version, which a request names by its ID or
     * its ARN. So is a key whose one member gives the resource by its name alone ({@link PlacedResource#nameAlone}):
     * the thing {@code iot:thingArn} holds the ARN of, by its {@code thingName}. So is one whose members give the
     * resource its request is checked on by its ID or its ARN, the first the request gives being the one its service
     * reads: the namespace {@code servicediscovery:NamespaceArn} holds the ARN of, a CreateService's
     * {@code NamespaceId} or else its {@code DnsConfig.NamespaceId}. And so is one each of whose members names a
     * resource of its own ({@link PlacedResource#every}): the models {@code sagemaker:ModelArn} holds the ARNs of, one
     * for each variant of an endpoint configuration. Null when the table gives none.
     */
    static PlacedResource placedResource(String action, String key) {
        return ArnResources.PLACED.getOrDefault(action, Map.of()).get(key);
    }

    /**
     * A resource of type {@code type} of {@code namespace}, the action's, whose ARN ends in the ID that the first of
     * {@code places} the request gives holds, or each of them where {@code every}: a place of a key's format of
     * members, or the key's members ({@link RequestResources#idArn}).
     */
    record PlacedResource(String namespace, String type, List<String> places, boolean nameAlone, boolean every) {

        /** The places {@code values} is read at: the first it gives a value, or each of them where {@code every}. */
        List<String> given(Function<String, List<String>> values) {
            Stream<String> given = places.stream()
                    .filter(place -> values.apply(place).stream().anyMatch(value -> !value.isBlank()));
            return (every ? given : given.limit(1)).toList();
        }
    }

    /**
     * The keys {@code action} takes that hold the ARN of what the resource it acts on is associated with
     * ({@code associatedKeys}), each with where the action has it beside a member of its request: the function of the
     * event source mapping {@code lambda:UpdateEventSourceMapping} changes, as {@code lambda:FunctionArn}.
     */
    static Map<String, AssociatedKey> associatedKeys(String action) {
        return AssociatedKeys.BY_ACTION.getOrDefault(action, Map.of());
    }

    /**
     * Where an action has a key holding the ARN of what a resource is associated with, beside a member of its request:
     * the resource it is checked on itself ({@code own}, CreateFunctionUrlConfig's function), or the member
     * {@code recordMember} of the record of the resource of type {@code recordType} it is checked on (an event source
     * mapping's {@code FunctionArn}), both null for an action that has it from its request alone.
     */
    record AssociatedKey(boolean own, String recordType, String recordMember) {}

    /** The {@code associatedKeys} section, read once. */
    private static final class AssociatedKeys {

        private static final Map<String, Map<String, AssociatedKey>> BY_ACTION = new LinkedHashMap<>();

        static {
            TABLE.path("associatedKeys").properties().forEach(action -> action.getValue().properties().forEach(key -> {
                JsonNode entry = key.getValue();
                JsonNode kept = entry.path("record");
                AssociatedKey associated = new AssociatedKey(entry.path("own").asBoolean(false),
                        JsonNodes.asText(kept.path("type"), null), JsonNodes.asText(kept.path("member"), null));
                String namespace = action.getKey().substring(0, action.getKey().indexOf(':'));
                if (!takesArns(key.getKey()) || associated.recordType() != null && !RequestResourceMembers.table()
                        .formats().getOrDefault(namespace, Map.of()).containsKey(associated.recordType())
                        || !associated.own() && associated.recordMember() == null
                        && members(action.getKey(), key.getKey()).isEmpty()) {
                    throw new IllegalStateException("The request condition key table gives " + key.getKey() + " of "
                            + action.getKey() + " no value of what its resource is associated with");
                }
                BY_ACTION.computeIfAbsent(action.getKey(), named -> new LinkedHashMap<>())
                        .put(key.getKey(), associated);
            }));
        }

        private AssociatedKeys() {}
    }

    /**
     * The keys {@code action} takes that hold what the resource it is checked on has and that its request gives no
     * value of ({@code recordKeys}), or that hold what it has before the call, each with the resources that have it and
     * the member of their record: the auth type of the function URL {@code lambda:DeleteFunctionUrlConfig} deletes, as
     * {@code lambda:FunctionUrlAuthType}, and the access log destination of the stage {@code apigateway:PATCH} is on,
     * a REST or an HTTP API's, as {@code apigateway:Resource/AccessLoggingDestination}.
     */
    static Map<String, List<RecordKey>> recordKeys(String action) {
        return RecordKeys.BY_ACTION.getOrDefault(action, Map.of());
    }

    /** The member {@code member} of the record of a resource whose ARN fits {@code arn}, which holds a key's value. */
    record RecordKey(Pattern arn, String member) {}

    /** The {@code recordKeys} section, read once. */
    private static final class RecordKeys {

        private static final Map<String, Map<String, List<RecordKey>>> BY_ACTION = new LinkedHashMap<>();

        static {
            TABLE.path("recordKeys").properties().forEach(action -> action.getValue().properties().forEach(key -> {
                List<RecordKey> held = new ArrayList<>();
                for (JsonNode entry : key.getValue()) {
                    String arn = JsonNodes.asText(entry.path("arn"), null);
                    String member = JsonNodes.asText(entry.path("member"), null);
                    if (arn == null || member == null) {
                        throw new IllegalStateException("The request condition key table gives " + key.getKey() + " of "
                                + action.getKey() + " no member of the record of a resource");
                    }
                    held.add(new RecordKey(RequestResourceMembers.segmentPattern(arn), member));
                }
                BY_ACTION.computeIfAbsent(action.getKey(), named -> new LinkedHashMap<>())
                        .put(key.getKey(), List.copyOf(held));
            }));
        }

        private RecordKeys() {}
    }

    /**
     * The {@code arnKeyResources} section, read once, each entry as the request resources table reads a resource, as
     * the type of another service it names, or as a type and the place of a format holding its ID or the members
     * giving it.
     */
    private static final class ArnResources {

        private static final Map<String, Map<String, RequestResourceMembers.Resource>> RESOURCES =
                new LinkedHashMap<>();
        private static final Map<String, Map<String, FoundResource>> FOUND = new LinkedHashMap<>();
        private static final Map<String, Map<String, PlacedResource>> PLACED = new LinkedHashMap<>();

        static {
            TABLE.path("arnKeyResources").properties().forEach(action -> action.getValue().properties().forEach(key -> {
                JsonNode entry = key.getValue();
                List<String> members = members(action.getKey(), key.getKey());
                if (!takesArns(key.getKey()) || members.isEmpty() || members.size() != 1 && !entry.has("ids")
                        && !entry.has("each") && !entry.has("namespace")) {
                    throw new IllegalStateException("The request condition key table gives " + key.getKey()
                            + " of " + action.getKey() + " a resource, no key holding an ARN read from one member");
                }
                if (entry.has("place") || entry.has("name") || entry.has("ids") || entry.has("each")) {
                    boolean placeOfFormat = entry.has("place");
                    List<String> places = new ArrayList<>();
                    if (entry.has("ids") || entry.has("each")) {
                        entry.path(entry.has("each") ? "each" : "ids")
                                .forEach(member -> places.add(JsonNodes.asText(member)));
                    } else {
                        places.add(JsonNodes.asText(entry.path(placeOfFormat ? "place" : "name")));
                    }
                    PlacedResource placed = new PlacedResource(action.getKey().substring(0,
                            action.getKey().indexOf(':')), JsonNodes.asText(entry.path("type")), List.copyOf(places),
                            entry.has("name"), entry.has("each"));
                    if (!RequestResourceMembers.table().formats().getOrDefault(placed.namespace(), Map.of())
                            .containsKey(placed.type()) || !(placeOfFormat
                            ? members.getFirst().contains("{" + places.getFirst() + "}") : members.equals(places))) {
                        throw new IllegalStateException("The request condition key table gives " + key.getKey()
                                + " of " + action.getKey() + " the resource type " + placed.type() + " in "
                                + places + ", which the request resources table or the key's members do not give");
                    }
                    PLACED.computeIfAbsent(action.getKey(), named -> new LinkedHashMap<>()).put(key.getKey(), placed);
                    return;
                }
                if (!entry.has("namespace")) {
                    RESOURCES.computeIfAbsent(action.getKey(), named -> new LinkedHashMap<>())
                            .put(key.getKey(), RequestResourceMembers.resourceOf(action.getKey(), entry));
                    return;
                }
                FoundResource found = new FoundResource(JsonNodes.asText(entry.path("namespace")),
                        JsonNodes.asText(entry.path("type")));
                if (!RequestResourceMembers.table().formats().getOrDefault(found.namespace(), Map.of())
                        .containsKey(found.type())) {
                    throw new IllegalStateException("The request condition key table gives " + key.getKey() + " of "
                            + action.getKey() + " the resource type " + found.type() + " of " + found.namespace()
                            + ", which the request resources table does not give");
                }
                FOUND.computeIfAbsent(action.getKey(), named -> new LinkedHashMap<>()).put(key.getKey(), found);
            }));
        }

        private ArnResources() {}
    }

    /**
     * Whether the Service Reference gives {@code key}, in any letter case, a type of one value ({@code String}), not a
     * list of them ({@code ArrayOfString}); false for a key the table has no type of, and for one named with a variable.
     */
    static boolean holdsOneValue(String key) {
        return OneValueKeys.NAMES.contains(key.toLowerCase(Locale.ROOT));
    }

    /** The keys of {@code keyTypes} that hold one value, read once, in lowercase. */
    private static final class OneValueKeys {

        private static final Set<String> NAMES = new HashSet<>();

        static {
            TABLE.path("keyTypes").properties().forEach(key -> {
                boolean list = false;
                for (JsonNode type : key.getValue()) {
                    list |= JsonNodes.asText(type).startsWith("ArrayOf");
                }
                if (!list && !key.getValue().isEmpty() && !key.getKey().contains("${")) {
                    NAMES.add(key.getKey().toLowerCase(Locale.ROOT));
                }
            });
        }

        private OneValueKeys() {}
    }

    /**
     * What a request for {@code entry} carrying none of a key's members takes the key's value from, by key: the member
     * of the record of a resource it names the key holds, the value it holds where that record holds none of it, and
     * the resources the request may name it by. botocore documents a RestoreDBInstanceFromDBSnapshot leaving out its
     * {@code Engine} as taking "The same as source", the snapshot its {@code DBSnapshotIdentifier} names. Empty when
     * none.
     */
    static Map<String, Source> sources(String entry) {
        return SourceResources.SOURCES.getOrDefault(entry, Map.of());
    }

    /**
     * The member of a named resource's record a key holds, the value it holds where the record holds none of it (null
     * for none), and the resources a request may name the record by ({@link #sources}).
     */
    record Source(String member, String unset, List<RequestResourceMembers.Resource> resources) {}

    private static final class SourceResources {

        private static final Map<String, Map<String, Source>> SOURCES = new LinkedHashMap<>();

        static {
            TABLE.path("sourceMembers").properties().forEach(action -> action.getValue().properties().forEach(key -> {
                JsonNode entry = key.getValue();
                List<RequestResourceMembers.Resource> resources = new ArrayList<>();
                entry.path("sources").forEach(resource ->
                        resources.add(RequestResourceMembers.resourceOf(action.getKey(), resource)));
                if (!takes(action.getKey(), key.getKey()) || resources.isEmpty()
                        || JsonNodes.asText(entry.path("member"), "").isEmpty()) {
                    throw new IllegalStateException("The request condition key table gives " + key.getKey() + " of "
                            + action.getKey() + " a source, no member of a resource the action takes the key from");
                }
                SOURCES.computeIfAbsent(action.getKey(), named -> new LinkedHashMap<>()).put(key.getKey(),
                        new Source(JsonNodes.asText(entry.path("member")), JsonNodes.asText(entry.path("unset"), null),
                                List.copyOf(resources)));
            }));
        }

        private SourceResources() {}
    }

    /** Whether the Service Reference gives {@code key} an ARN, or a list of them, as its value. */
    static boolean takesArns(String key) {
        for (JsonNode type : TABLE.path("keyTypes").path(key)) {
            String name = JsonNodes.asText(type);
            if ("ARN".equals(name) || "ArrayOfARN".equals(name)) {
                return true;
            }
        }
        return false;
    }
}
