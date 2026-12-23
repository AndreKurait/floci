package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The policy lockout safety check as the KMS pages state it: a key policy must allow the calling principal
 * to make a later PutKeyPolicy request on the key.
 */
class KmsPolicyLockoutTest {

    private static final String ACCOUNT = "111111111111";
    private static final String ROOT = "arn:aws:iam::" + ACCOUNT + ":root";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/deployer";
    private static final String SESSION = "arn:aws:sts::" + ACCOUNT + ":assumed-role/deployer/build";
    private static final String OTHER_ROLE = "arn:aws:iam::" + ACCOUNT + ":role/reader";

    private static final KmsService.GrantCaller ROOT_CALLER =
            new KmsService.GrantCaller(ACCOUNT, ROOT, Set.of(ROOT));
    private static final KmsService.GrantCaller ROLE_CALLER =
            new KmsService.GrantCaller(ACCOUNT, SESSION, new LinkedHashSet<>(List.of(SESSION, ROLE, ROOT)));

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private static String allow(String principal, String action) {
        return "{\"Effect\":\"Allow\",\"Principal\":" + principal + ",\"Action\":" + action + ",\"Resource\":\"*\"}";
    }

    private static String aws(String principal) {
        return "{\"AWS\":\"" + principal + "\"}";
    }

    private static void refused(String policy, KmsService.GrantCaller caller) {
        AwsException refusal = assertThrows(AwsException.class, () -> KmsPolicyLockout.require(policy, caller));
        assertEquals("MalformedPolicyDocumentException", refusal.getErrorCode());
        assertEquals(400, refusal.getHttpStatus());
        assertEquals("The key policy must allow the calling principal to make a subsequent PutKeyPolicy request "
                + "on the KMS key.", refusal.getMessage());
    }

    private static void accepted(String policy, KmsService.GrantCaller caller) {
        assertDoesNotThrow(() -> KmsPolicyLockout.require(policy, caller));
    }

    @Test
    void rootGrantedEveryKmsActionKeepsTheCaller() {
        accepted(policy(allow(aws(ROOT), "\"kms:*\"")), ROOT_CALLER);
    }

    @Test
    void rootGrantedOnlyDecryptLocksTheCallerOut() {
        refused(policy(allow(aws(ROOT), "\"kms:Decrypt\"")), ROOT_CALLER);
    }

    @Test
    void policyWithNoStatementLocksTheCallerOut() {
        refused(policy(), ROOT_CALLER);
    }

    @Test
    void aSingleStatementObjectIsReadAsTheOnlyStatement() {
        accepted("{\"Statement\":" + allow(aws(ROOT), "\"kms:PutKeyPolicy\"") + "}", ROOT_CALLER);
        refused("{\"Statement\":" + allow(aws(ROOT), "\"kms:Decrypt\"") + "}", ROOT_CALLER);
    }

    @ParameterizedTest
    @ValueSource(strings = {"kms:PutKeyPolicy", "kms:*", "kms:Put*", "kms:Put???Policy", "KMS:PUTKEYPOLICY", "*"})
    void anActionPatternThatMatchesPutKeyPolicyKeepsTheCaller(String action) {
        accepted(policy(allow(aws(ROOT), "\"" + action + "\"")), ROOT_CALLER);
    }

    @ParameterizedTest
    @ValueSource(strings = {"kms:GetKeyPolicy", "kms:Get*", "kms:PutKeyPolic", "s3:*", "kms:Decrypt"})
    void anActionPatternThatMissesPutKeyPolicyLocksTheCallerOut(String action) {
        refused(policy(allow(aws(ROOT), "\"" + action + "\"")), ROOT_CALLER);
    }

    @Test
    void anActionListWithPutKeyPolicyInItKeepsTheCaller() {
        accepted(policy(allow(aws(ROOT), "[\"kms:Decrypt\",\"kms:PutKeyPolicy\"]")), ROOT_CALLER);
    }

    @Test
    void notActionLeavingPutKeyPolicyInKeepsTheCallerAndNamingItDoesNot() {
        accepted(policy("{\"Effect\":\"Allow\",\"Principal\":" + aws(ROOT)
                + ",\"NotAction\":\"kms:Decrypt\",\"Resource\":\"*\"}"), ROOT_CALLER);
        refused(policy("{\"Effect\":\"Allow\",\"Principal\":" + aws(ROOT)
                + ",\"NotAction\":\"kms:Put*\",\"Resource\":\"*\"}"), ROOT_CALLER);
    }

    @Test
    void aStatementWithoutResourceHasNoEffect() {
        refused(policy("{\"Effect\":\"Allow\",\"Principal\":" + aws(ROOT) + ",\"Action\":\"kms:*\"}"), ROOT_CALLER);
    }

    @Test
    void aStatementWithoutActionHasNoEffect() {
        refused(policy("{\"Effect\":\"Allow\",\"Principal\":" + aws(ROOT) + ",\"Resource\":\"*\"}"), ROOT_CALLER);
    }

    @Test
    void notResourceStandsForTheResourceElement() {
        accepted(policy("{\"Effect\":\"Allow\",\"Principal\":" + aws(ROOT)
                + ",\"Action\":\"kms:*\",\"NotResource\":\"arn:aws:kms:*:*:key/none\"}"), ROOT_CALLER);
    }

    @Test
    void aDenyIsNotAnAllow() {
        refused(policy("{\"Effect\":\"Deny\",\"Principal\":" + aws(ROOT) + ",\"Action\":\"kms:*\",\"Resource\":\"*\"}"),
                ROOT_CALLER);
    }

    @Test
    void aStatementCountsWhateverItsConditionSays() {
        accepted(policy("{\"Effect\":\"Allow\",\"Principal\":" + aws(ROOT) + ",\"Action\":\"kms:*\","
                + "\"Resource\":\"*\",\"Condition\":{\"Bool\":{\"aws:SecureTransport\":\"true\"}}}"), ROOT_CALLER);
    }

    @Test
    void theAccountIdAloneNamesTheAccountRoot() {
        accepted(policy(allow(aws(ACCOUNT), "\"kms:*\"")), ROOT_CALLER);
        accepted(policy(allow("\"" + ACCOUNT + "\"", "\"kms:*\"")), ROOT_CALLER);
    }

    @Test
    void everyoneNamesTheCallerInEitherSpelling() {
        accepted(policy(allow("\"*\"", "\"kms:*\"")), ROOT_CALLER);
        accepted(policy(allow(aws("*"), "\"kms:*\"")), ROOT_CALLER);
    }

    @Test
    void aPrincipalListNamesTheCallerWhenOneEntryDoes() {
        accepted(policy(allow("{\"AWS\":[\"" + OTHER_ROLE + "\",\"" + ROOT + "\"]}", "\"kms:*\"")), ROOT_CALLER);
    }

    @Test
    void anotherAccountsRootDoesNotNameTheCaller() {
        refused(policy(allow(aws("arn:aws:iam::999999999999:root"), "\"kms:*\"")), ROOT_CALLER);
        refused(policy(allow(aws("999999999999"), "\"kms:*\"")), ROOT_CALLER);
    }

    /** Default credentials say which account calls. On AWS the caller is the role or user that the policy names. */
    @Test
    void anyPrincipalOfItsAccountKeepsACallerKnownByItsAccountAlone() {
        accepted(policy(allow(aws(OTHER_ROLE), "\"kms:*\"")), ROOT_CALLER);
        accepted(policy(allow(aws("arn:aws:iam::" + ACCOUNT + ":user/admin"), "\"kms:Put*\"")), ROOT_CALLER);
        refused(policy(allow(aws(OTHER_ROLE), "\"kms:Decrypt\"")), ROOT_CALLER);
        refused(policy(allow(aws("arn:aws:iam::999999999999:role/reader"), "\"kms:*\"")), ROOT_CALLER);
    }

    @Test
    void aRoleSessionIsNamedByItsRoleItsSessionOrItsAccountRoot() {
        accepted(policy(allow(aws(ROLE), "\"kms:*\"")), ROLE_CALLER);
        accepted(policy(allow(aws(SESSION), "\"kms:*\"")), ROLE_CALLER);
        accepted(policy(allow(aws(ROOT), "\"kms:*\"")), ROLE_CALLER);
    }

    @Test
    void aRoleSessionIsLockedOutByAPolicyNamingOnlyAnotherRole() {
        refused(policy(allow(aws(OTHER_ROLE), "\"kms:*\"")), ROLE_CALLER);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:iam::" + ACCOUNT + ":role/deploy*",
            "arn:aws:iam::" + ACCOUNT + ":role/deploye?",
            "arn:aws:iam::" + ACCOUNT + ":role/*",
            "arn:aws:iam::" + ACCOUNT + ":user/*",
            "arn:aws:iam::" + ACCOUNT + ":*",
            "arn:aws:iam::*:root",
            "arn:aws:sts::" + ACCOUNT + ":assumed-role/deployer/*",
            "arn:aws:*",
            "1111*",
            "11111111111?"})
    void aPrincipalWithAWildcardOtherThanEveryoneNamesNoOne(String principal) {
        refused(policy(allow(aws(principal), "\"kms:*\"")), ROLE_CALLER);
        refused(policy(allow(aws(principal), "\"kms:*\"")), ROOT_CALLER);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "ARN:AWS:IAM::" + ACCOUNT + ":ROLE/DEPLOYER",
            "arn:aws:iam::" + ACCOUNT + ":role/Deployer",
            "arn:aws:iam::" + ACCOUNT + ":role/deployer ",
            "arn:aws:sts::" + ACCOUNT + ":assumed-role/deployer/BUILD",
            "arn:aws:iam::" + ACCOUNT + ":ROOT"})
    void anArnInAnotherLetterCaseNamesNoOne(String principal) {
        refused(policy(allow(aws(principal), "\"kms:*\"")), ROLE_CALLER);
    }

    @Test
    void aWildcardEntryDoesNotHideAnExactOneInTheSameList() {
        accepted(policy(allow("{\"AWS\":[\"arn:aws:iam::" + ACCOUNT + ":role/deploy*\",\"" + ROLE + "\"]}",
                "\"kms:*\"")), ROLE_CALLER);
    }

    @Test
    void aRoleSessionIsNamedByEveryoneOrItsAccountIdButNotByAnotherSession() {
        accepted(policy(allow(aws(ACCOUNT), "\"kms:*\"")), ROLE_CALLER);
        accepted(policy(allow(aws("*"), "\"kms:*\"")), ROLE_CALLER);
        refused(policy(allow(aws("arn:aws:sts::" + ACCOUNT + ":assumed-role/deployer/other"), "\"kms:*\"")),
                ROLE_CALLER);
    }

    @Test
    void aNotPrincipalNamesTheCallerOnlyAsWrittenToo() {
        String leavesTheRoleOut = "{\"Effect\":\"Allow\",\"NotPrincipal\":" + aws(ROLE)
                + ",\"Action\":\"kms:*\",\"Resource\":\"*\"}";
        String namesAnotherCase = "{\"Effect\":\"Allow\",\"NotPrincipal\":"
                + aws("arn:aws:iam::" + ACCOUNT + ":role/Deployer")
                + ",\"Action\":\"kms:*\",\"Resource\":\"*\"}";
        refused(policy(leavesTheRoleOut), ROLE_CALLER);
        accepted(policy(namesAnotherCase), ROLE_CALLER);
    }

    @Test
    void aSecondStatementCanKeepTheCallerThatTheFirstDoesNot() {
        accepted(policy(allow(aws(ROOT), "\"kms:Decrypt\""), allow(aws(ROOT), "\"kms:PutKeyPolicy\"")), ROOT_CALLER);
    }

    @Test
    void notPrincipalNamingTheCallerLeavesItOut() {
        String leavesCallerOut = "{\"Effect\":\"Allow\",\"NotPrincipal\":" + aws(ROOT)
                + ",\"Action\":\"kms:*\",\"Resource\":\"*\"}";
        String leavesAnotherOut = "{\"Effect\":\"Allow\",\"NotPrincipal\":" + aws(OTHER_ROLE)
                + ",\"Action\":\"kms:*\",\"Resource\":\"*\"}";
        refused(policy(leavesCallerOut), ROOT_CALLER);
        accepted(policy(leavesAnotherOut), ROOT_CALLER);
    }

    @Test
    void aStatementWithNoPrincipalNamesNoOne() {
        refused(policy("{\"Effect\":\"Allow\",\"Action\":\"kms:*\",\"Resource\":\"*\"}"), ROOT_CALLER);
    }

    @Test
    void aServicePrincipalDoesNotNameTheCaller() {
        refused(policy(allow("{\"Service\":\"lambda.amazonaws.com\"}", "\"kms:*\"")), ROOT_CALLER);
    }

    @Test
    void noPolicyAndNoCallerAreNeverRefused() {
        accepted(null, ROOT_CALLER);
        accepted(policy(), null);
        accepted(null, null);
    }

    @Test
    void aPolicyThatIsNoDocumentAllowsNoOne() {
        refused("not json", ROOT_CALLER);
        refused("[]", ROOT_CALLER);
    }
}
