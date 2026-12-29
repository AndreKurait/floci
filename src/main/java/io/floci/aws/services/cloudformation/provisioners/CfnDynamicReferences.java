package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnReadAccess;
import io.floci.aws.services.secretsmanager.SecretsManagerResourceType;
import io.floci.aws.services.ssm.SessionParameterReader.ParameterValue;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Resolves CloudFormation dynamic references ({@code {{resolve:secretsmanager:...}}},
 * {@code {{resolve:ssm:...}}}, {@code {{resolve:ssm-secure:...}}}) against the live services.
 *
 * <p>This is CloudFormation-wide behaviour that happens to be reached only from RDS today, and it
 * needs both Secrets Manager and SSM. Keeping it here rather than inside a per-service provisioner
 * lets {@code RdsCfnProvisioner} inject one collaborator instead of two unrelated services, and
 * lets any later provisioner reuse it without copying ~190 lines.
 *
 * <p>Each secret and parameter is read through {@link CfnReadAccess}, as the stack's execution role or the caller of
 * the operation, so a reference reads only what that identity may.
 */
@ApplicationScoped
public class CfnDynamicReferences {

    private static final Logger LOG = Logger.getLogger(CfnDynamicReferences.class);
    private static final String SSM = "ssm";
    private static final Set<String> PARAMETER_GONE = Set.of("ParameterNotFound", "ParameterVersionNotFound");

    private final CfnReadAccess reads;
    private final ObjectMapper objectMapper;

    @Inject
    public CfnDynamicReferences(CfnReadAccess reads, ObjectMapper objectMapper) {
        this.reads = reads;
        this.objectMapper = objectMapper;
    }

    private static final Pattern DYNAMIC_REF = Pattern.compile("\\{\\{resolve:([a-z-]+):(.*?)\\}\\}");
    /** Whether a string holds the start of a dynamic reference, closed or not. */
    public static boolean holdsDynamicReference(String value) {
        return value.contains("{{resolve:");
    }

    /** The dynamic reference texts a string holds, without the text around them; never a resolved value. */
    public static List<String> referencesIn(String value) {
        return DYNAMIC_REF.matcher(value).results().map(MatchResult::group).toList();
    }

    private static final Pattern SSM_DYNAMIC_REF_BODY =
            Pattern.compile("([a-zA-Z0-9_.\\-/]+)(?::([0-9]+))?");

    /**
     * Resolves CloudFormation dynamic references embedded in a string. Supports
     * {@code {{resolve:secretsmanager:<secret-id-or-arn>:SecretString:<json-key>:<stage>:<version>}}}
     * and {@code {{resolve:ssm:<name>:<version>}}} / {@code {{resolve:ssm-secure:<name>:<version>}}},
     * which CloudFormation substitutes with the live value at deploy time (e.g. an RDS
     * MasterUserPassword sourced from a generated secret). Unsupported services are left verbatim.
     */
    public String resolveDynamicReferences(String value, String region, boolean allowSsmSecure) {
        return resolve(value, region, allowSsmSecure, Map.of(), false);
    }

    /**
     * As {@link #resolveDynamicReferences} without {@code ssm-secure}, for a value of the template that is deployed: a
     * reference to a parameter, or a version of one, that is gone resolves to what {@code kept} has for it, the value
     * of the deployment ({@link #plainParameters}). A parameter the reader may not read is refused as ever.
     */
    public String resolveDeployed(String value, String region, Map<String, String> kept) {
        return resolve(value, region, false, kept, false);
    }

    /**
     * As {@link #resolveDynamicReferences}, for what a rollback puts back: each reference that {@code kept} has the
     * value of the deployment for resolves to that, and the parameter, which may hold another by now, is not read. Any
     * other reference is read as ever.
     */
    public String resolveAsDeployed(String value, String region, boolean allowSsmSecure, Map<String, String> kept) {
        return resolve(value, region, allowSsmSecure, kept, true);
    }

    /** Whether {@code text} holds no dynamic reference but those that {@code kept} has a value for. */
    public static boolean holdsOnlyKept(String text, Map<String, String> kept) {
        return !holdsDynamicReference(DYNAMIC_REF.matcher(text).replaceAll(reference ->
                kept.containsKey(reference.group()) ? "-" : Matcher.quoteReplacement(reference.group())));
    }

    /** The services, as {@code secretsmanager}, of the references in {@code text} that {@code kept} has no value for. */
    public static Set<String> kindsIn(String text, Map<String, String> kept) {
        return DYNAMIC_REF.matcher(text).results().filter(reference -> !kept.containsKey(reference.group()))
                .map(reference -> reference.group(1)).collect(Collectors.toCollection(TreeSet::new));
    }

    /**
     * The {@code {{resolve:ssm:...}}} references in {@code value} with what each resolves to now, but those that do not
     * resolve. Parameter Store holds such a value in plain text; one of an {@code ssm-secure} or a
     * {@code secretsmanager} reference is not here.
     */
    public Map<String, String> plainParameters(String value, String region) {
        Map<String, String> values = new LinkedHashMap<>();
        for (MatchResult reference : DYNAMIC_REF.matcher(value).results().toList()) {
            if (!SSM.equals(reference.group(1))) {
                continue;
            }
            try {
                values.put(reference.group(), resolveDynamicRef(SSM, reference.group(2), region, false));
            } catch (AwsException e) {
                LOG.debugv("The dynamic reference {0} does not resolve, so no value is kept for it: {1}",
                        reference.group(), e.getErrorCode());
            }
        }
        return values;
    }

    /** @param keptFirst whether a kept value counts for a parameter that is still there, too */
    private String resolve(String value, String region, boolean allowSsmSecure, Map<String, String> kept,
                           boolean keptFirst) {
        if (value == null || !holdsDynamicReference(value)) {
            return value;
        }
        Matcher m = DYNAMIC_REF.matcher(value);
        StringBuilder sb = new StringBuilder();
        int previousEnd = 0;
        while (m.find()) {
            rejectUnclosedDynamicReference(value.substring(previousEnd, m.start()));
            String former = SSM.equals(m.group(1)) ? kept.get(m.group()) : null;
            String replacement;
            try {
                replacement = keptFirst && former != null ? former
                        : resolveDynamicRef(m.group(1), m.group(2), region, allowSsmSecure);
            } catch (AwsException e) {
                if (former == null || !PARAMETER_GONE.contains(e.getErrorCode())) {
                    throw e;
                }
                replacement = former;
            }
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
            previousEnd = m.end();
        }
        rejectUnclosedDynamicReference(value.substring(previousEnd));
        m.appendTail(sb);
        return sb.toString();
    }

    private String resolveDynamicRef(String service, String body, String region, boolean allowSsmSecure) {
        if ("secretsmanager".equals(service)) {
            // body = <secret-id-or-arn>:SecretString:<json-key>:<version-stage>:<version-id>. The
            // secret id may be an ARN (which itself contains colons), so split on the ":SecretString"
            // marker rather than on ":". AWS also accepts <secret-id-or-arn>:::: as shorthand for
            // retrieving the whole current SecretString with the optional fields omitted.
            String secretId;
            String[] parts;
            if (body.endsWith("::::")) {
                secretId = body.substring(0, body.length() - 4);
                parts = new String[0];
            } else if (isValidSecretsManagerSecretId(body)) {
                secretId = body;
                parts = new String[0];
            } else {
                int marker = body.lastIndexOf(":SecretString");
                if (marker < 0) {
                    throw invalidSecretsManagerDynamicReference();
                }
                secretId = body.substring(0, marker);
                String rest = body.substring(marker + ":SecretString".length());
                if (!rest.isEmpty() && !rest.startsWith(":")) {
                    throw invalidSecretsManagerDynamicReference();
                }
                parts = rest.startsWith(":")
                        ? rest.substring(1).split(":", -1)
                        : new String[0];
            }
            if (!isValidSecretsManagerSecretId(secretId) || parts.length > 3) {
                throw invalidSecretsManagerDynamicReference();
            }
            String jsonKey = parts.length > 0 ? parts[0] : "";
            String versionStage = parts.length > 1 && !parts[1].isBlank() ? parts[1] : null;
            String versionId = parts.length > 2 && !parts[2].isBlank() ? parts[2] : null;
            if (versionStage != null && versionId != null) {
                throw new AwsException("ValidationError",
                        "version-stage and version-id cannot both be specified", 400);
            }
            String secretRegion = AwsArnUtils.regionOrDefault(secretId, region);
            String secretString = reads.secretString(secretId, versionId, versionStage, secretRegion);
            if (secretString == null) {
                // A binary-only secret has no SecretString to substitute, so resource creation fails.
                throw new IllegalStateException(
                        "secret " + secretId + " has no SecretString value to resolve");
            }
            if (jsonKey.isBlank()) {
                return secretString;
            }
            JsonNode json;
            try {
                json = objectMapper.readTree(secretString);
            } catch (Exception e) {
                throw new AwsException("ValidationError",
                        "secret " + secretId + " does not contain valid JSON", 400);
            }
            if (!json.has(jsonKey)) {
                // A missing key would otherwise resolve to "" — silently provisioning e.g. a blank
                // MasterUserPassword. Fail resource creation instead.
                throw new IllegalStateException(
                        "JSON key '" + jsonKey + "' not found in secret " + secretId);
            }
            return JsonNodes.documentText(json.get(jsonKey));
        }
        if ("ssm".equals(service) || "ssm-secure".equals(service)) {
            if ("ssm-secure".equals(service) && !allowSsmSecure) {
                throw new AwsException("ValidationError",
                        "ssm-secure dynamic references are supported only for MasterUserPassword "
                                + "on AWS::RDS::DBInstance and AWS::RDS::DBCluster", 400);
            }
            Matcher reference = SSM_DYNAMIC_REF_BODY.matcher(body);
            if (!reference.matches()) {
                throw invalidSsmDynamicReference();
            }
            String parameterName = reference.group(1);
            String version = reference.group(2);
            if (version != null) {
                long wantedVersion;
                try {
                    wantedVersion = Long.parseLong(version);
                } catch (NumberFormatException e) {
                    throw new AwsException("ValidationError",
                            "SSM parameter version must be a positive integer: " + version, 400);
                }
                if (wantedVersion < 1) {
                    throw new AwsException("ValidationError",
                            "SSM parameter version must be a positive integer: " + version, 400);
                }
                ParameterValue parameter = reads.parameterVersion(parameterName, wantedVersion, region);
                return validatedSsmParameterValue(service, parameterName, parameter.type(), parameter.value());
            }
            ParameterValue parameter = reads.parameter(parameterName, true, region);
            return validatedSsmParameterValue(service, parameterName, parameter.type(), parameter.value());
        }
        // Other dynamic-reference services are not resolved here; leave verbatim.
        return "{{resolve:" + service + ":" + body + "}}";
    }

    private static boolean isValidSecretsManagerSecretId(String secretId) {
        if (secretId == null || secretId.isBlank()) {
            return false;
        }
        if (!secretId.contains(":")) {
            return true;
        }
        try {
            AwsArnUtils.Arn arn = AwsArnUtils.parse(secretId);
            String resource = arn.resource();
            return "secretsmanager".equals(arn.service())
                    && !arn.region().isBlank()
                    && !arn.accountId().isBlank()
                    && resource.startsWith(SecretsManagerResourceType.SECRET.prefix())
                    && resource.length() > SecretsManagerResourceType.SECRET.prefix().length()
                    && !resource.substring(SecretsManagerResourceType.SECRET.prefix().length()).contains(":");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static AwsException invalidSecretsManagerDynamicReference() {
        return new AwsException("ValidationError",
                "Invalid Secrets Manager dynamic reference", 400);
    }

    private static void rejectUnclosedDynamicReference(String value) {
        if (value.contains("{{resolve:secretsmanager:")) {
            throw invalidSecretsManagerDynamicReference();
        }
        if (value.contains("{{resolve:ssm:") || value.contains("{{resolve:ssm-secure:")) {
            throw invalidSsmDynamicReference();
        }
    }

    private static String validatedSsmParameterValue(
            String service, String parameterName, String parameterType, String value) {
        boolean validType = "ssm-secure".equals(service)
                ? "SecureString".equals(parameterType)
                : "String".equals(parameterType) || "StringList".equals(parameterType);
        if (!validType) {
            String expectedType = "ssm-secure".equals(service)
                    ? "SecureString"
                    : "String or StringList";
            throw new AwsException("ValidationError",
                    "SSM parameter " + parameterName + " must be type " + expectedType
                            + " for an " + service + " dynamic reference", 400);
        }
        return value;
    }

    private static AwsException invalidSsmDynamicReference() {
        return new AwsException("ValidationError",
                "Invalid SSM dynamic reference", 400);
    }
}
