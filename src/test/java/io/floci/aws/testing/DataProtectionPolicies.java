package io.floci.aws.testing;

import java.util.stream.Collectors;
import java.util.stream.Stream;

/** Data protection policy documents as CloudWatch Logs takes them. */
public final class DataProtectionPolicies {

    private DataProtectionPolicies() {
    }

    /** A policy that masks the managed data {@code identifiers}, as {@code EmailAddress}. */
    public static String masking(String... identifiers) {
        return document(Stream.of(identifiers)
                .map(each -> "\"arn:aws:dataprotection::aws:data-identifier/" + each + "\"")
                .collect(Collectors.joining(",")), "");
    }

    /** A policy that masks what {@code regex}, written as in JSON, finds. */
    public static String maskingCustom(String name, String regex) {
        return document("\"" + name + "\"", """
                "Configuration":{"CustomDataIdentifier":[{"Name":"%s","Regex":"%s"}]},""".formatted(name, regex));
    }

    private static String document(String identifiers, String configuration) {
        return """
                {"Name":"data-protection-policy","Description":"","Version":"2021-06-01",%s"Statement":[\
                {"Sid":"audit-policy","DataIdentifier":[%s],"Operation":{"Audit":{"FindingsDestination":{}}}},\
                {"Sid":"redact-policy","DataIdentifier":[%s],"Operation":{"Deidentify":{"MaskConfig":{}}}}]}\
                """.formatted(configuration, identifiers, identifiers);
    }
}
