package io.floci.aws.services.cloudwatch.logs;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.testing.DataProtectionPolicies;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.Set;
import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** Which documents are a data protection policy, by the rules of PutDataProtectionPolicy's API reference. */
class DataProtectionPolicyDocumentTest {

    private static final String EMAIL = DataProtectionPolicies.masking("EmailAddress");
    private static final String CUSTOM = DataProtectionPolicies.maskingCustom("EmployeeId", "EID-[0-9]{4}");

    @Test
    void aPolicyNamesManagedAndCustomIdentifiers() {
        assertEquals(Set.of("EmailAddress", "Ssn-US"), DataProtectionPolicyDocument.requested(
                DataProtectionPolicies.masking("EmailAddress", "Ssn-US")).identifiers());
        assertEquals(Set.of("EmployeeId"), DataProtectionPolicyDocument.requested(CUSTOM).identifiers());
        // The partition of the ARN is the one the policy is written in.
        assertEquals(Set.of("EmailAddress"),
                DataProtectionPolicyDocument.requested(EMAIL.replace("arn:aws:", "arn:aws-us-gov:")).identifiers());
    }

    @Test
    void theAuditMayNameNoDestinationForItsFindings() {
        assertEquals(Set.of("EmailAddress"), DataProtectionPolicyDocument.requested(
                EMAIL.replace("{\"Audit\":{\"FindingsDestination\":{}}}", "{\"Audit\":{}}")).identifiers());
    }

    /** The answers AWS gives. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', textBlock = """
            arn:aws:dataprotection::aws:data-identifier/ | '' | EmailAddress is not a valid Data Identifier
            2021-06-01 | 2012-10-17 | Policy Version must be 2021-06-01
            {"MaskConfig":{}} | {} | Only one de-identify config is allowed
            "arn:aws:dataprotection::aws:data-identifier/EmailAddress" | '' | Statement DataIdentifier cannot be empty
            """)
    void aRefusalSaysWhatIsWrong(String part, String changed, String message) {
        assertRefused(EMAIL.replace(part, changed), message);
    }

    @Test
    void aPolicyHasExactlyTwoStatements() {
        String message = "Policy can only have two statements. One for Audit Operation and one for Deidentify Operation";
        assertRefused(EMAIL.replaceFirst("(\"Statement\":\\[)", "$1{},"), message);
        assertRefused(EMAIL.replaceFirst(",\\{\"Sid\":\"redact-policy\".*", "]}"), message);
    }

    /** An account policy an older Floci took unread is not to hide more than it names. */
    @Test
    void theVersionOfAStoredPolicyIsNotAsked() {
        String other = EMAIL.replace("2021-06-01", "2012-10-17");
        assertEquals(Set.of("EmailAddress"), DataProtectionPolicyDocument.stored(other).identifiers());
    }

    @Test
    void aDocumentThatIsNoJsonIsRefusedWithWhatIsWrong() {
        assertRefused("{\"Name\": not valid json here}", """
                Invalid policy JSON: Unrecognized token 'not': was expecting (JSON String, Number, Array, Object or \
                token 'null', 'true' or 'false')
                 at [Source: REDACTED (`StreamReadFeature.INCLUDE_SOURCE_IN_LOCATION` disabled); line: 1, column: 10]""");
    }

    private static void assertRefused(String document, String message) {
        AwsException refused = assertThrows(AwsException.class, () -> DataProtectionPolicyDocument.requested(document));
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
    }

    static Stream<String> refused() {
        String elevenIdentifiers = IntStream.range(0, 11).mapToObj(i -> "{\"Name\":\"n" + i + "\",\"Regex\":\"a\"}")
                .collect(Collectors.joining(","));
        return Stream.of("", "{}", "[]", "{", EMAIL + "x", EMAIL.replace("\"Description\":\"\"",
                        "\"Description\":\"" + "d".repeat(30_720) + "\""),
                EMAIL.replace("EmailAddress", "EMailAddress"),
                EMAIL.replace("arn:aws:dataprotection:", "arn:aws:macie2:"),
                EMAIL.replaceFirst("EmailAddress", "IpAddress"),
                EMAIL.replace("{\"FindingsDestination\":{}}", "{\"FindingsDestination\":\"audit\"}"),
                EMAIL.replace("{\"FindingsDestination\":{}}", "[]"),
                EMAIL.replace("{\"Audit\":{\"FindingsDestination\":{}}}", "{\"Deidentify\":{\"MaskConfig\":{}}}"),
                EMAIL.replace("{\"MaskConfig\":{}}", "{\"MaskConfig\":{\"MaskWithCharacter\":\"#\"}}"),
                EMAIL.replace("{\"MaskConfig\":{}}", "{\"MaskConfig\":[]}"),
                CUSTOM.replace("\"Name\":\"EmployeeId\"", "\"Name\":\"Other\""),
                CUSTOM.replace("EmployeeId", "Employee Id"),
                CUSTOM.replace("EmployeeId", "EmailAddress"),
                CUSTOM.replace("EID-[0-9]{4}", "EID-("),
                CUSTOM.replace("EID-[0-9]{4}", "[0-9"),
                CUSTOM.replace("EID-[0-9]{4}", "EID%[0-9]{4}"),
                CUSTOM.replace("EID-[0-9]{4}", "a".repeat(201)),
                CUSTOM.replace("EID-[0-9]{4}", ""),
                CUSTOM.replace("[{\"Name\"", "[" + elevenIdentifiers + ",{\"Name\""),
                CUSTOM.replace("[{\"Name\"", "[{\"Name\":\"EmployeeId\",\"Regex\":\"a\"},{\"Name\""));
    }

    @ParameterizedTest
    @MethodSource("refused")
    void anyOtherDocumentIsRefused(String document) {
        AwsException refused = assertThrows(AwsException.class, () -> DataProtectionPolicyDocument.requested(document));
        assertEquals("InvalidParameterException", refused.getErrorCode());
        assertEquals(400, refused.getHttpStatus());
    }
}
