package io.floci.aws.services.cognito;

import io.floci.aws.services.cognito.model.UserPool;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * What the answers show for a setting that a user pool was never given, or only in part: the value AWS reports,
 * as recorded in its
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/f50b34c641b6bf6672ece25e44e6ac269475d276/wire/cognito-idp/user-pool-minimal-create-defaults-and-mfa-off.json">
 * evaluation suite</a>. Floci already acts by these values, but for {@code AccountRecoverySetting}: a pool that was
 * never given one can still ask for a second factor by email, which AWS rules out for the primary recovery. The stored
 * pool keeps what the caller gave, so that a setting which was never given can still be told from one which was.
 */
final class CognitoReportedSettings {

    /** "By default, the levels are named urn:cognito:loa:1 through urn:cognito:loa:4." */
    static final Map<String, Object> ACR_LEVELS = acrLevels();

    static final Map<String, Object> ORIGINAL_ISSUER = Map.of("Type", "ORIGINAL");

    /** The attribute of linked providers, which DescribeUserPool reports and CreateUserPool doesn't. */
    static final Map<String, Object> IDENTITIES = Map.of("Name", "identities", "AttributeDataType", "String",
            "DeveloperOnlyAttribute", false, "Mutable", true, "Required", false,
            "StringAttributeConstraints", Map.of());

    private static final Map<String, Object> EMAIL_BEFORE_PHONE = Map.of("RecoveryMechanisms", List.of(
            Map.of("Name", "verified_email", "Priority", 1),
            Map.of("Name", "verified_phone_number", "Priority", 2)));

    private CognitoReportedSettings() {}

    static Map<String, Object> accountRecovery(UserPool pool) {
        return isEmpty(pool.getAccountRecoverySetting()) ? EMAIL_BEFORE_PHONE : pool.getAccountRecoverySetting();
    }

    /**
     * Who may sign up and for how long an invitation holds. AWS takes the days of the password policy before
     * {@code UnusedAccountValidityDays}, and what it reports here for a policy with days other than the default is not
     * known, so the member is left out then.
     */
    static Map<String, Object> adminCreateUserConfig(UserPool pool) {
        Map<String, Object> config = copyOf(pool.getAdminCreateUserConfig());
        putDefault(config, "AllowAdminCreateUserOnly", false);
        if (temporaryPasswordDays(pool) == CognitoService.DEFAULT_TEMPORARY_PASSWORD_DAYS) {
            putDefault(config, "UnusedAccountValidityDays", CognitoService.DEFAULT_TEMPORARY_PASSWORD_DAYS);
        }
        return config;
    }

    static Map<String, Object> verificationMessageTemplate(UserPool pool) {
        Map<String, Object> template = copyOf(pool.getVerificationMessageTemplate());
        putDefault(template, "DefaultEmailOption", "CONFIRM_WITH_CODE");
        return template;
    }

    static Map<String, Object> attributeUpdates(UserPool pool) {
        return isEmpty(pool.getUserAttributeUpdateSettings())
                ? Map.of("AttributesRequireVerificationBeforeUpdate", List.of())
                : pool.getUserAttributeUpdateSettings();
    }

    /** The threat protection of a pool that has it, with that of its custom authentication. */
    static Map<String, Object> addOns(UserPool pool) {
        Map<String, Object> addOns = copyOf(pool.getUserPoolAddOns());
        Object mode = addOns.get("AdvancedSecurityMode");
        if ("AUDIT".equals(mode) || "ENFORCED".equals(mode)) {
            putDefault(addOns, "AdvancedSecurityAdditionalFlows", Map.of("CustomAuthMode", "AUDIT"));
        }
        return addOns;
    }

    /** The policies, a password policy with the classes it doesn't require and the days of a temporary password. */
    static Map<String, Object> policies(UserPool pool) {
        Map<String, Object> policies = copyOf(pool.getPolicies());
        if (policies.get("PasswordPolicy") instanceof Map<?, ?> given) {
            Map<String, Object> passwordPolicy = copyOf(given);
            for (String requirement : List.of(
                    "RequireUppercase", "RequireLowercase", "RequireNumbers", "RequireSymbols")) {
                putDefault(passwordPolicy, requirement, false);
            }
            putDefault(passwordPolicy, "TemporaryPasswordValidityDays",
                    CognitoService.temporaryPasswordValidityDays(pool));
            policies.put("PasswordPolicy", passwordPolicy);
        }
        return policies;
    }

    /** The standard attributes and the pool's own, each with every flag and its constraints. */
    static List<Map<String, Object>> schema(UserPool pool) {
        List<Map<String, Object>> schema = new ArrayList<>();
        for (Map<String, Object> given : CognitoStandardAttributes.merge(pool.getSchemaAttributes())) {
            Map<String, Object> attribute = copyOf(given);
            CognitoStandardAttributes.defaultOf(attribute.get("Name")).forEach(
                    (member, value) -> putDefault(attribute, member, value));
            putDefault(attribute, "AttributeDataType", "String");
            putDefault(attribute, "DeveloperOnlyAttribute", false);
            putDefault(attribute, "Mutable", true);
            putDefault(attribute, "Required", false);
            switch (String.valueOf(attribute.get("AttributeDataType"))) {
                case "String" -> putDefault(attribute, "StringAttributeConstraints", Map.of());
                case "Number" -> putDefault(attribute, "NumberAttributeConstraints", Map.of());
                default -> { }
            }
            schema.add(attribute);
        }
        return schema;
    }

    private static int temporaryPasswordDays(UserPool pool) {
        int days = pool.getPolicies() != null && pool.getPolicies().get("PasswordPolicy") instanceof Map<?, ?> policy
                ? CognitoService.policyInt(copyOf(policy), "TemporaryPasswordValidityDays") : 0;
        // AWS reads 0 as not given.
        return days == 0 ? CognitoService.DEFAULT_TEMPORARY_PASSWORD_DAYS : days;
    }

    private static Map<String, Object> acrLevels() {
        Map<String, Object> levels = new LinkedHashMap<>();
        for (int level = 1; level <= 4; level++) {
            levels.put("Level" + level, Map.of("AcrValue", "urn:cognito:loa:" + level));
        }
        return levels;
    }

    /** A member given as null was not given. */
    private static void putDefault(Map<String, Object> setting, String member, Object value) {
        setting.putIfAbsent(member, value);
    }

    private static Map<String, Object> copyOf(Map<?, ?> given) {
        Map<String, Object> copy = new LinkedHashMap<>();
        if (given != null) {
            given.forEach((member, value) -> copy.put(String.valueOf(member), value));
        }
        return copy;
    }

    static boolean isEmpty(Map<?, ?> setting) {
        return setting == null || setting.isEmpty();
    }
}
