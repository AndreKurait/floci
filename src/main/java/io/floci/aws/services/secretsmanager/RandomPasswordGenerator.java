package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JsonBooleanCoercion;
import io.floci.aws.core.common.JsonNodes;
import tools.jackson.databind.JsonNode;

import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

/**
 * Generates random passwords following the same rules as the AWS Secrets Manager
 * {@code GetRandomPassword} API. Reused by both the JSON handler and CloudFormation
 * {@code GenerateSecretString} provisioning.
 *
 * @see <a href="https://docs.aws.amazon.com/secretsmanager/latest/apireference/API_GetRandomPassword.html">
 *     AWS Secrets Manager – GetRandomPassword</a>
 */
public final class RandomPasswordGenerator {

    private static final String LOWERCASE = "abcdefghijklmnopqrstuvwxyz";
    private static final String UPPERCASE = "ABCDEFGHIJKLMNOPQRSTUVWXYZ";
    private static final String DIGITS = "0123456789";
    private static final String PUNCTUATION = "!\"#$%&'()*+,-./:;<=>?@[\\]^_`{|}~";

    private RandomPasswordGenerator() {
    }

    /**
     * Generate a random password from a JSON node that may contain:
     * {@code PasswordLength}, {@code ExcludeCharacters}, {@code ExcludeLowercase},
     * {@code ExcludeUppercase}, {@code ExcludeNumbers}, {@code ExcludePunctuation},
     * {@code IncludeSpace}, {@code RequireEachIncludedType}.
     *
     * @param node JSON object with optional password-generation fields
     * @return the generated password
     * @throws AwsException as GetRandomPassword answers a selection no password can be made of
     */
    public static String generate(JsonNode node) {
        boolean excludeLower = boolField(node, "ExcludeLowercase");
        boolean excludeUpper = boolField(node, "ExcludeUppercase");
        boolean excludeNumbers = boolField(node, "ExcludeNumbers");
        boolean excludePunctuation = boolField(node, "ExcludePunctuation");
        boolean includeSpace = boolField(node, "IncludeSpace");
        String excludeChars = stringField(node, "ExcludeCharacters");
        if (excludeChars != null && excludeChars.length() > 4096) {
            throw refusal("ExcludeCharacters must be at most 4096 characters.");
        }

        JsonNode passwordLengthNode = node == null ? null : node.get("PasswordLength");
        int length = (passwordLengthNode != null && !passwordLengthNode.isNull())
                ? JsonNodes.asInt(passwordLengthNode, 32) : 32;
        if (length < 1 || length > 4096) {
            throw refusal("PasswordLength must be between 1 and 4096.");
        }

        JsonNode reqNode = node == null ? null : node.get("RequireEachIncludedType");
        boolean requireEach = reqNode == null || reqNode.isNull() || flag(reqNode);

        // The space is no type of its own: it is neither required nor enough by itself.
        List<String> types = new ArrayList<>();
        if (!excludeLower) {
            types.add(without(LOWERCASE, excludeChars));
        }
        if (!excludeUpper) {
            types.add(without(UPPERCASE, excludeChars));
        }
        if (!excludeNumbers) {
            types.add(without(DIGITS, excludeChars));
        }
        if (!excludePunctuation) {
            types.add(without(PUNCTUATION, excludeChars));
        }
        String charset = String.join("", types) + (includeSpace ? without(" ", excludeChars) : "");
        if (types.isEmpty() || charset.isEmpty()) {
            throw new AwsException("InvalidRequestException", "All characters have been excluded from selection.", 400);
        }

        SecureRandom random = new SecureRandom();
        StringBuilder password = new StringBuilder(length);

        if (requireEach) {
            if (types.stream().anyMatch(String::isEmpty)) {
                throw refusal("All characters of the desired type have been excluded.");
            }
            if (length < types.size()) {
                throw refusal("Password length is too short based on the required types.");
            }
            for (String type : types) {
                password.append(type.charAt(random.nextInt(type.length())));
            }
        }

        for (int i = password.length(); i < length; i++) {
            password.append(charset.charAt(random.nextInt(charset.length())));
        }

        // Shuffle so required seed chars aren't always at the start
        for (int i = length - 1; i > 0; i--) {
            int j = random.nextInt(i + 1);
            char tmp = password.charAt(i);
            password.setCharAt(i, password.charAt(j));
            password.setCharAt(j, tmp);
        }

        return password.toString();
    }

    private static String without(String characters, String excluded) {
        return excluded == null ? characters : characters.chars().filter(c -> excluded.indexOf(c) < 0)
                .mapToObj(Character::toString).collect(Collectors.joining());
    }

    private static AwsException refusal(String message) {
        return new AwsException("InvalidParameterException", message, 400);
    }

    private static boolean boolField(JsonNode node, String name) {
        if (node == null) return false;
        JsonNode f = node.get(name);
        return f != null && !f.isNull() && flag(f);
    }

    /**
     * {@code node} as a boolean, false where it names none: text as {@link JsonBooleanCoercion#checked} reads it, the
     * reader of Secrets Manager's other booleans, so {@code true} or {@code false} in any case as the request check
     * passes it to GetRandomPassword, and anything else, a number from a caller the check does not reach, as
     * {@link JsonNodes#asBoolean} reads it.
     */
    private static boolean flag(JsonNode node) {
        return node.isString() ? JsonBooleanCoercion.checked(node) : JsonNodes.asBoolean(node, false);
    }

    private static String stringField(JsonNode node, String name) {
        if (node == null) return null;
        JsonNode f = node.get(name);
        return (f != null && !f.isNull()) ? JsonNodes.asText(f) : null;
    }
}
