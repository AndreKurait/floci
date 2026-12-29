package io.floci.aws.testing;

import java.util.Arrays;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Policy documents for tests whose subject is not the document, and the one grant a service's IAM test gives its
 * caller ({@link #allow}).
 *
 * <p>Every IAM write that takes one holds it to being a policy document, so a test that needs a
 * role, a managed policy or an inline policy to exist cannot hand in a placeholder like
 * {@code "{}"}: that is a document IAM refuses with {@code MalformedPolicyDocument}, as
 * {@code docs/services/iam.md} records. These are the smallest documents that are policies, so a
 * test naming one says that the document is beside its point.
 */
public final class IamTestPolicies {

    /**
     * The smallest document that is a policy: the element the grammar requires, carrying no
     * statement, so it describes no permission. A trust policy and an inline policy accept it; a
     * managed policy does not, because it must carry at least one statement, so a test that
     * needs a managed policy to exist uses {@link #IDENTITY_POLICY}.
     */
    public static final String EMPTY_POLICY_DOCUMENT = "{\"Version\":\"2012-10-17\",\"Statement\":[]}";

    /** A trust policy a service principal can assume the role under. */
    public static final String TRUST_POLICY =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";

    /** A trust policy Lambda can assume a function's execution role under. */
    public static final String LAMBDA_TRUST_POLICY =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Principal\":{\"Service\":\"lambda.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";

    /** An identity policy that allows one action on every resource. */
    public static final String IDENTITY_POLICY =
            "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
            + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";

    /**
     * A policy document distinct for each {@code marker} and refused by nothing, for a test that
     * needs several documents and is about none of them. The marker rides in the statement's
     * {@code Sid}, so what differs between two of them is a value the language defines, and the
     * document stays short because an inline policy set is bounded by the characters it carries,
     * 2048 for a user. {@code Version} is left out, which the language allows.
     */
    public static String policyDocument(Object marker) {
        return "{\"Statement\":[{\"Sid\":\"s" + marker + "\",\"Effect\":\"Allow\","
                + "\"Action\":\"s3:Get\",\"Resource\":\"*\"}]}";
    }

    /**
     * An identity policy that allows {@code actions}, one action as a JSON string or several as a JSON array, on
     * {@code resources}: the grant an IAM test of a service gives its caller.
     */
    public static String allow(String actions, String... resources) {
        String resource = resources.length == 1
                ? "\"" + resources[0] + "\""
                : Arrays.stream(resources).map(value -> "\"" + value + "\"").collect(Collectors.joining(",", "[", "]"));
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":" + actions
                + ",\"Resource\":" + resource + "}]}";
    }

    /** {@link #allow} on every resource, where the condition block {@code condition} holds. */
    public static String allowIf(String condition, String actions) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":" + actions
                + ",\"Resource\":\"*\",\"Condition\":" + condition + "}]}";
    }

    /** A trust policy that lets {@code principal}, an account or an ARN, do {@code actions}. */
    public static String trust(String principal, String actions) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + principal
                + "\"},\"Action\":" + actions + "}]}";
    }

    /** A trust policy that lets the service principal {@code service} assume the role. */
    public static String trustService(String service) {
        return trust(service, "\"sts:AssumeRole\"").replace("{\"AWS\":", "{\"Service\":");
    }

    /** {@link #trust}, where the condition block {@code condition} holds. */
    public static String trustIf(String condition, String principal, String actions) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + principal
                + "\"},\"Action\":" + actions + ",\"Condition\":" + condition + "}]}";
    }

    /** {@code policy}, whose statements are on every resource, on {@code resource} alone. */
    public static String on(String resource, String policy) {
        return policy.replace("\"Resource\":\"*\"", "\"Resource\":\"" + resource + "\"");
    }

    /** {@code policy} with each {@code Allow} turned into a {@code Deny}. */
    public static String deny(String policy) {
        return policy.replace("\"Effect\":\"Allow\"", "\"Effect\":\"Deny\"");
    }

    /** One policy with the statements of two that these methods gave. */
    public static String both(String first, String second) {
        return first.substring(0, first.length() - "]}".length()) + ","
                + second.substring(second.indexOf('[') + 1);
    }

    /** The condition block that asks {@code key} for {@code value}. */
    public static String equal(String key, String value) {
        return "{\"StringEquals\":{\"" + key + "\":\"" + value + "\"}}";
    }

    /**
     * An identity policy that allows {@code action}, and each of {@code alsoAllowed}, on every resource but denies
     * {@code action} on {@code resource}: the grant an IAM test gives its caller to show that one resource of a
     * request is checked.
     */
    public static String allowAllBut(String action, String resource, String... alsoAllowed) {
        String actions = Stream.concat(Stream.of(action), Arrays.stream(alsoAllowed)).distinct()
                .map(value -> "\"" + value + "\"").collect(Collectors.joining(",", "[", "]"));
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Action\":" + actions
                + ",\"Resource\":\"*\"},{\"Effect\":\"Deny\",\"Action\":\"" + action + "\",\"Resource\":\""
                + resource + "\"}]}";
    }

    private IamTestPolicies() {
    }
}
