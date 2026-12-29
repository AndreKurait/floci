package io.floci.aws.services.cloudwatch.logs;

import com.google.re2j.PatternSyntaxException;
import io.floci.aws.core.common.AwsArnUtils;
import tools.jackson.core.JacksonException;
import tools.jackson.core.StreamReadConstraints;
import tools.jackson.core.TokenStreamLocation;
import tools.jackson.core.json.JsonFactory;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The document of a data protection policy, a log group's or an account's: an {@code Audit} statement and a
 * {@code Deidentify} one, which name the same data identifiers. A managed identifier is named by its ARN and a custom
 * one by the name {@code Configuration} gives its expression.
 *
 * @param identifiers the identifiers named, a managed one by its ID
 * @param patterns    what is detected of them
 */
record DataProtectionPolicyDocument(Set<String> identifiers, List<SensitiveDataPattern> patterns) {
    static final int MAX_LENGTH = 30_720;
    private static final String VERSION = "2021-06-01";
    private static final int MAX_CUSTOM_IDENTIFIERS = 10;
    private static final String MANAGED = "data-identifier/";
    private static final Pattern CUSTOM_NAME = Pattern.compile("[a-zA-Z0-9_-]{1,128}");
    /**
     * "The following characters are supported", of which RE2 has every expression, and the colon: that list leaves it
     * out, but stacks with one are reported to deploy on AWS.
     */
    private static final Pattern CUSTOM_REGEX = Pattern.compile("[a-zA-Z0-9_#=@/:;,\\- '\"^$?\\[\\]{}|\\\\*+.]{1,200}");
    private static final ObjectMapper MAPPER = JsonMapper.builder(JsonFactory.builder()
            .streamReadConstraints(StreamReadConstraints.builder().maxNestingDepth(16).build()).build())
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    /** The policy a request sends in {@code document}, refused with {@code InvalidParameterException} if it is none. */
    static DataProtectionPolicyDocument requested(String document) {
        JsonNode policy = read(document);
        if (policy.has("Version") && !VERSION.equals(policy.get("Version").stringValue(""))) {
            throw ParseJsonTransformer.invalid("Policy Version must be " + VERSION);
        }
        return of(policy);
    }

    /** The policy a stored {@code document} holds, of any version: what it masks does not depend on it. */
    static DataProtectionPolicyDocument stored(String document) {
        return of(read(document));
    }

    private static JsonNode read(String document) {
        if (document == null || document.isEmpty() || document.length() > MAX_LENGTH) {
            throw ParseJsonTransformer.invalid("policyDocument must be a JSON document of 1 to " + MAX_LENGTH
                    + " characters.");
        }
        JsonNode policy;
        try {
            policy = MAPPER.readTree(document);
        } catch (JacksonException e) {
            throw ParseJsonTransformer.invalid("Invalid policy JSON: " + e.getOriginalMessage() + placeOf(e));
        }
        if (policy == null || !policy.isObject()) {
            throw ParseJsonTransformer.invalid("policyDocument must be a JSON object.");
        }
        return policy;
    }

    /** Where the document stops being JSON, in the words CloudWatch Logs has for it; none for a limit it exceeds. */
    private static String placeOf(JacksonException failure) {
        TokenStreamLocation at = failure.getLocation();
        return at == null ? "" : "\n at [Source: REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); "
                + "line: " + at.getLineNr() + ", column: " + at.getColumnNr() + "]";
    }

    private static DataProtectionPolicyDocument of(JsonNode policy) {
        Map<String, SensitiveDataPattern> custom = customIdentifiers(policy.path("Configuration"));
        JsonNode statements = policy.path("Statement");
        if (!statements.isArray() || statements.size() != 2) {
            throw ParseJsonTransformer.invalid("Policy can only have two statements. One for Audit Operation and one "
                    + "for Deidentify Operation");
        }
        JsonNode audit = statements.get(0).path("Operation");
        JsonNode findings = audit.path("Audit").path("FindingsDestination");
        if (audit.size() != 1 || !audit.path("Audit").isObject() || !findings.isMissingNode() && !findings.isObject()) {
            throw ParseJsonTransformer.invalid("The Operation of the first statement must be an Audit, and its "
                    + "FindingsDestination an object.");
        }
        JsonNode deidentify = statements.get(1).path("Operation");
        JsonNode mask = deidentify.path("Deidentify").path("MaskConfig");
        if (deidentify.path("Deidentify").isObject() && mask.isMissingNode()) {
            throw ParseJsonTransformer.invalid("Only one de-identify config is allowed");
        }
        if (deidentify.size() != 1 || !mask.isObject() || !mask.isEmpty()) {
            throw ParseJsonTransformer.invalid("The Operation of the second statement must be a Deidentify with an "
                    + "empty MaskConfig object.");
        }
        Set<String> audited = names(statements.get(0).path("DataIdentifier"));
        if (!audited.equals(names(statements.get(1).path("DataIdentifier")))) {
            throw ParseJsonTransformer.invalid("The DataIdentifier arrays of the two statements must match exactly.");
        }
        Set<String> identifiers = new LinkedHashSet<>();
        List<SensitiveDataPattern> patterns = new ArrayList<>();
        for (String name : audited) {
            SensitiveDataPattern own = custom.get(name);
            if (own != null) {
                identifiers.add(name);
                patterns.add(own);
            } else {
                String id = managedId(name);
                identifiers.add(id);
                patterns.addAll(ManagedDataIdentifiers.patterns(id));
            }
        }
        return new DataProtectionPolicyDocument(Set.copyOf(identifiers), List.copyOf(patterns));
    }

    private static Set<String> names(JsonNode identifiers) {
        if (!identifiers.isArray() || identifiers.isEmpty()) {
            throw ParseJsonTransformer.invalid("Statement DataIdentifier cannot be empty");
        }
        Set<String> names = new LinkedHashSet<>();
        for (JsonNode identifier : identifiers) {
            names.add(identifier.stringValue(""));
        }
        return names;
    }

    private static String managedId(String name) {
        if (AwsArnUtils.isArnFor(name, "dataprotection")) {
            String resource = AwsArnUtils.parse(name).resource();
            String id = resource.startsWith(MANAGED) ? resource.substring(MANAGED.length()) : "";
            if (ManagedDataIdentifiers.contains(id)) {
                return id;
            }
        }
        throw ParseJsonTransformer.invalid(name + " is not a valid Data Identifier");
    }

    private static Map<String, SensitiveDataPattern> customIdentifiers(JsonNode configuration) {
        Map<String, SensitiveDataPattern> custom = new LinkedHashMap<>();
        if (configuration.isMissingNode()) {
            return custom;
        }
        JsonNode identifiers = configuration.path("CustomDataIdentifier");
        if (!identifiers.isArray() || identifiers.size() > MAX_CUSTOM_IDENTIFIERS) {
            throw ParseJsonTransformer.invalid("Configuration must have a CustomDataIdentifier array of at most "
                    + MAX_CUSTOM_IDENTIFIERS + " data identifiers.");
        }
        for (JsonNode identifier : identifiers) {
            String name = identifier.path("Name").stringValue("");
            String regex = identifier.path("Regex").stringValue("");
            if (!CUSTOM_NAME.matcher(name).matches() || ManagedDataIdentifiers.contains(name)) {
                throw ParseJsonTransformer.invalid("The Name of a custom data identifier must be 1 to 128 letters, "
                        + "digits, underscores and hyphens and not that of a managed data identifier: " + name);
            }
            if (!CUSTOM_REGEX.matcher(regex).matches()) {
                throw ParseJsonTransformer.invalid("The Regex of the custom data identifier " + name
                        + " must be 1 to 200 of the supported characters.");
            }
            try {
                if (custom.put(name, SensitiveDataPattern.custom(regex)) != null) {
                    throw ParseJsonTransformer.invalid("The policy has two custom data identifiers named " + name + ".");
                }
            } catch (PatternSyntaxException e) {
                throw ParseJsonTransformer.invalid("The Regex of the custom data identifier " + name
                        + " is not a regular expression.");
            }
        }
        return custom;
    }
}
