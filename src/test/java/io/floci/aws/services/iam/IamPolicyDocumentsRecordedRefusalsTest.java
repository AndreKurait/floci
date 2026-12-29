package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The documents AWS's evaluation suite records CreatePolicy, CreateRole and UpdateAssumeRolePolicy refusing, in
 * wire/iam and behavioral/iam, with the message of each, and the documents next to them that are taken.
 */
class IamPolicyDocumentsRecordedRefusalsTest {

    private static final String SYNTAX = "Syntax errors in policy.";
    private static final String READ = "\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\",\"Resource\":\"*\"";
    private static final String ASSUME = "\"Effect\":\"Allow\",\"Action\":\"sts:AssumeRole\"";
    private static final String LAMBDA = "\"Principal\":{\"Service\":\"lambda.amazonaws.com\"}";

    @ParameterizedTest
    @ValueSource(strings = {"\"NotAction\":\"iam:*\"", "\"NotResource\":\"arn:aws:s3:::bucket/secret/*\"",
            "\"Condtion\":{\"Bool\":{\"aws:SecureTransport\":\"true\"}}", "\"Condition\":\"aws:SecureTransport\"",
            "\"Condition\":{\"StringEquals\":\"aws:username\"}",
            "\"Condition\":{\"StringEquals\":{\"aws:username\":{\"a\":\"b\"}}}"})
    void aStatementHasTheElementsOfTheLanguage(String element) {
        assertRefused(SYNTAX, () -> IamPolicyDocuments.checkManagedPolicy(policy(READ + "," + element)));
    }

    @Test
    void aDocumentHasTheElementsOfTheLanguage() {
        assertRefused(SYNTAX, () -> IamPolicyDocuments.checkManagedPolicy(
                policy(READ).replace("{\"Version\"", "{\"Foo\":\"bar\",\"Version\"")));
        assertDoesNotThrow(() -> IamPolicyDocuments.checkManagedPolicy(
                policy(READ).replace("{\"Version\"", "{\"Id\":\"one\",\"Version\"")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"StringEquals\":{\"aws:username\":\"one\"}}",
            "{\"StringEquals\":{\"aws:username\":[\"one\",\"two\"]},\"Bool\":{\"aws:SecureTransport\":true}}",
            "{}", "null"})
    void aConditionMapsAnOperatorToItsKeys(String condition) {
        assertDoesNotThrow(() -> IamPolicyDocuments.checkManagedPolicy(policy(READ + ",\"Condition\":" + condition)));
    }

    @Test
    void aStatementsIdIsOneOfItsPolicyInLettersAndDigits() {
        assertRefused("Statement IDs (SID) must be alpha-numeric. Check that your input satisfies the regular "
                + "expression [0-9A-Za-z]*", () -> IamPolicyDocuments.checkManagedPolicy(sids("read-objects", "Two")));
        assertRefused("Statement IDs (SID) in a single policy must be unique.",
                () -> IamPolicyDocuments.checkManagedPolicy(sids("ReadObjects", "ReadObjects")));
        assertDoesNotThrow(() -> IamPolicyDocuments.checkManagedPolicy(sids("ReadObjects", "Readobjects")));
        assertDoesNotThrow(() -> IamPolicyDocuments.checkManagedPolicy(sids("", "")));
    }

    /** The version before the current one is taken inline, which is recorded too, and no version at all everywhere. */
    @Test
    void aManagedPolicyIsOfTheCurrentVersion() {
        String earlier = policy(READ).replace("2012-10-17", "2008-10-17");
        assertRefused("Policy document must be version 2012-10-17 or greater.",
                () -> IamPolicyDocuments.checkManagedPolicy(earlier));
        assertRefused(SYNTAX, () -> IamPolicyDocuments.checkManagedPolicy(earlier.replace("2008", "2013")));
        assertDoesNotThrow(() -> IamPolicyDocuments.checkInlinePolicy(earlier));
        assertDoesNotThrow(() -> IamPolicyDocuments.checkManagedPolicy("{\"Statement\":[{" + READ + "}]}"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "\"Principal\":{\"AWS\":\"123\"} | Invalid principal in policy: \"AWS\":\"123\"",
            "\"Principal\":{\"AWS\":[\"*\",\"someone\"]} | Invalid principal in policy: \"AWS\":\"someone\"",
            "\"Principal\":{\"Service\":\"lambda\"} | Invalid principal in policy: \"SERVICE\":\"lambda\"",
            "\"NotPrincipal\":{\"AWS\":\"*\"} | Allow with NotPrincipal is not allowed.",
            "\"Principal\":{\"AWS\":\"*\"},\"Resource\":\"*\" | Has prohibited field Resource"})
    void aTrustPolicyNamesPrincipalsAndNoResource(String elements, String message) {
        assertRefused(message, () -> IamPolicyDocuments.checkTrustPolicy(policy(ASSUME + "," + elements)));
    }

    @Test
    void aTrustPolicyDeniesNobodyByLeavingOthersOut() {
        assertRefused("AssumeRole policy must not contain NotPrincipal field.",
                () -> IamPolicyDocuments.checkTrustPolicy(policy(ASSUME + "," + LAMBDA + "},{"
                        + ASSUME.replace("Allow", "Deny")
                        + ",\"NotPrincipal\":{\"AWS\":\"arn:aws:iam::123456789012:role/one\"}")));
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"*\"", "{\"AWS\":\"*\"}", "{\"AWS\":\"123456789012\"}",
            "{\"AWS\":\"AROAEXAMPLE0000000001\"}",
            "{\"AWS\":[\"arn:aws:iam::123456789012:root\",\"arn:aws-cn:iam::123456789012:user/one\"]}",
            "{\"Service\":[\"ec2.amazonaws.com\",\"ec2.amazonaws.com.cn\"]}",
            "{\"service\":\"lambda.amazonaws.com\"}",
            "{\"Federated\":\"cognito-identity.amazonaws.com\"}",
            "{\"CanonicalUser\":\"79a59df900b949e55d96a1e698fbaced\"}"})
    void aPrincipalOfTheLanguageIsTaken(String principal) {
        assertDoesNotThrow(() -> IamPolicyDocuments.checkTrustPolicy(policy(ASSUME + ",\"Principal\":" + principal)));
    }

    /** The position is the line and the column the value begins at, 1,79 in the document AWS recorded. */
    @Test
    void aPrincipalOfNoTypeIsRefusedWithItsPosition() {
        String recorded = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Lambda\":\"lambda.amazonaws.com\"},\"Action\":\"sts:AssumeRole\"}]}";
        assertRefused("Syntax error at position (1,79)", () -> IamPolicyDocuments.checkTrustPolicy(recorded));
        assertRefused("Syntax error at position (3,11)", () -> IamPolicyDocuments.checkTrustPolicy(recorded
                .replace("[{\"Effect", "{\n\"Effect").replace("}]}", "}}").replace("{\"Lambda", "{\n\"Lambda")));
    }

    /** A name of that kind elsewhere in a statement is no principal type. */
    @Test
    void onlyAStatementsPrincipalHasPrincipalTypes() {
        assertDoesNotThrow(() -> IamPolicyDocuments.checkTrustPolicy(policy(ASSUME + "," + LAMBDA
                + ",\"Condition\":{\"StringEquals\":{\"sts:ExternalId\":\"one\"},"
                + "\"Principal\":{\"Lambda\":\"one\"}}")));
    }

    private static String policy(String elements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{" + elements + "}]}";
    }

    private static String sids(String first, String second) {
        return policy("\"Sid\":\"" + first + "\"," + READ + "},{\"Sid\":\"" + second + "\"," + READ);
    }

    private static void assertRefused(String message, Runnable check) {
        AwsException refused = assertThrows(AwsException.class, check::run);
        assertEquals("MalformedPolicyDocument", refused.getErrorCode());
        assertEquals(message, refused.getMessage());
        assertEquals(400, refused.getHttpStatus());
    }
}
