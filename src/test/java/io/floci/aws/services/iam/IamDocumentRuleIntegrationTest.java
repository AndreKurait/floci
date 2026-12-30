package io.floci.aws.services.iam;

import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import static io.floci.aws.testing.UniqueNames.Base36Nanos.unique;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

/**
 * Three rules AWS holds a policy document to that no write here read: an identity policy may not
 * name a principal, and a trust policy has to name one and may only grant STS's actions. All three
 * are 400 {@code MalformedPolicyDocument} with the sentence recorded for the rule, and all three
 * are applied before the document is stored.
 *
 * <p>{@code docs/services/iam.md} carries the recordings and the places this reading is
 * deliberately narrower than AWS.
 */
@QuarkusTest
class IamDocumentRuleIntegrationTest {

    private static final String IAM_AUTH =
            "AWS4-HMAC-SHA256 Credential=test/20261118/us-east-1/iam/aws4_request";

    private static final String CODE = "ErrorResponse.Error.Code";
    private static final String MESSAGE = "ErrorResponse.Error.Message";

    private static final String WITH_PRINCIPAL = "{\"Version\":\"2012-10-17\",\"Statement\":"
            + "[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"*\"},"
            + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";

    private static final String IDENTITY = "{\"Version\":\"2012-10-17\",\"Statement\":"
            + "[{\"Effect\":\"Allow\",\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";

    private static final String TRUST = "{\"Version\":\"2012-10-17\",\"Statement\":"
            + "[{\"Effect\":\"Allow\",\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},"
            + "\"Action\":\"sts:AssumeRole\"}]}";

    private static final String TRUST_WITHOUT_PRINCIPAL = "{\"Version\":\"2012-10-17\","
            + "\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"sts:AssumeRole\"}]}";

    private static final String TRUST_WITH_FOREIGN_ACTION = "{\"Version\":\"2012-10-17\","
            + "\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"*\"},"
            + "\"Action\":\"s3:GetObject\"}]}";

    private static final String TRUST_EXCLUDING_PRINCIPALS = "{\"Version\":\"2012-10-17\","
            + "\"Statement\":[{\"Effect\":\"Deny\","
            + "\"NotPrincipal\":{\"AWS\":\"arn:aws:iam::000000000000:root\"},"
            + "\"Action\":\"sts:AssumeRole\"}]}";

    private static final String TRUST_WITH_NULL_PRINCIPAL = "{\"Version\":\"2012-10-17\","
            + "\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":null,"
            + "\"Action\":\"sts:AssumeRole\"}]}";

    private static final String IDENTITY_EXCLUDING_PRINCIPALS = "{\"Version\":\"2012-10-17\","
            + "\"Statement\":[{\"Effect\":\"Deny\","
            + "\"NotPrincipal\":{\"AWS\":\"arn:aws:iam::000000000000:root\"},"
            + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";

    private static final String NO_PRINCIPAL = "Missing required field Principal";
    private static final String FOREIGN_ACTION =
            "AssumeRole policy may only specify STS AssumeRole actions.";
    private static final String DENY_WITH_NOT_PRINCIPAL = "AssumeRole policy must not contain NotPrincipal field.";
    private static final String IDENTITY_PRINCIPAL = "Policy document should not specify a principal.";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private static RequestSpecification iam(String action) {
        return given().header("Authorization", IAM_AUTH).formParam("Action", action);
    }

    private static void expectMalformed(RequestSpecification request, String message) {
        request.when().post("/").then().statusCode(400)
                .body(CODE, equalTo("MalformedPolicyDocument"))
                .body(MESSAGE, equalTo(message));
    }

    private String createUser() {
        String userName = unique("document-rule-user");
        iam("CreateUser").formParam("UserName", userName).when().post("/").then().statusCode(200);
        cleanup.register(() -> iam("DeleteUser").formParam("UserName", userName)
                .when().post("/").then().statusCode(200));
        return userName;
    }

    private String createRole() {
        return createRoleWith(unique("document-rule-role"), TRUST);
    }

    /** A role of {@code roleName} under {@code trustPolicy}, registered for removal. */
    private String createRoleWith(String roleName, String trustPolicy) {
        iam("CreateRole").formParam("RoleName", roleName)
                .formParam("AssumeRolePolicyDocument", trustPolicy)
                .when().post("/").then().statusCode(200);
        cleanup.register(() -> iam("DeleteRole").formParam("RoleName", roleName)
                .when().post("/").then().statusCode(200));
        return roleName;
    }

    /** A managed identity policy carrying a principal is refused and nothing is stored. */
    @Test
    void aManagedIdentityPolicyMayNotNameAPrincipal() {
        String policyName = unique("document-rule-policy");
        expectMalformed(iam("CreatePolicy").formParam("PolicyName", policyName)
                .formParam("PolicyDocument", WITH_PRINCIPAL), IDENTITY_PRINCIPAL);

        iam("GetPolicy")
                .formParam("PolicyArn", "arn:aws:iam::000000000000:policy/" + policyName)
                .when().post("/").then().statusCode(404);
    }

    /** The inline writes answer the same rule, on all three principal types. */
    @Test
    void theInlineWritesMayNotNameAPrincipalEither() {
        expectMalformed(iam("PutUserPolicy").formParam("UserName", createUser())
                .formParam("PolicyName", "inline").formParam("PolicyDocument", WITH_PRINCIPAL),
                IDENTITY_PRINCIPAL);
        expectMalformed(iam("PutRolePolicy").formParam("RoleName", createRole())
                .formParam("PolicyName", "inline").formParam("PolicyDocument", WITH_PRINCIPAL),
                IDENTITY_PRINCIPAL);

        String groupName = unique("document-rule-group");
        iam("CreateGroup").formParam("GroupName", groupName).when().post("/").then().statusCode(200);
        cleanup.register(() -> iam("DeleteGroup").formParam("GroupName", groupName)
                .when().post("/").then().statusCode(200));
        expectMalformed(iam("PutGroupPolicy").formParam("GroupName", groupName)
                .formParam("PolicyName", "inline").formParam("PolicyDocument", WITH_PRINCIPAL),
                IDENTITY_PRINCIPAL);
    }

    /** An empty object names nobody, so the document is stored, and its statement works. */
    @ParameterizedTest
    @CsvSource({"Allow,Principal,allowed", "Allow,NotPrincipal,allowed", "Deny,Principal,explicitDeny",
            "Deny,NotPrincipal,explicitDeny"})
    void anIdentityPolicyMayHoldAnEmptyPrincipal(String effect, String element, String decision) {
        String document = "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"s3:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"" + effect + "\",\"" + element + "\":{},"
                + "\"Action\":\"s3:GetObject\",\"Resource\":\"*\"}]}";
        String roleName = createRole();
        iam("PutRolePolicy").formParam("RoleName", roleName)
                .formParam("PolicyName", "inline").formParam("PolicyDocument", document)
                .when().post("/").then().statusCode(200);
        cleanup.register(() -> iam("DeleteRolePolicy").formParam("RoleName", roleName)
                .formParam("PolicyName", "inline").when().post("/").then().statusCode(200));

        iam("SimulatePrincipalPolicy")
                .formParam("PolicySourceArn", "arn:aws:iam::000000000000:role/" + roleName)
                .formParam("ActionNames.member.1", "s3:GetObject")
                .when().post("/").then().statusCode(200)
                .body("**.find { it.name() == 'EvalDecision' }", equalTo(decision));
    }

    @ParameterizedTest
    @ValueSource(strings = {"Principal", "NotPrincipal"})
    void anEmptyListOfPrincipalsIsRefusedAsOneWithAnEntry(String element) {
        String document = IDENTITY.replace("\"Action\"", "\"" + element + "\":{\"AWS\":[]},\"Action\"");
        expectMalformed(iam("CreatePolicy").formParam("PolicyName", unique("document-rule-empty-list"))
                .formParam("PolicyDocument", document), IDENTITY_PRINCIPAL);
    }

    /** A trust policy has to name a principal, on the create and on the update alike. */
    @Test
    void aTrustPolicyHasToNameAPrincipal() {
        expectMalformed(iam("CreateRole").formParam("RoleName", unique("document-rule-trust"))
                .formParam("AssumeRolePolicyDocument", TRUST_WITHOUT_PRINCIPAL), NO_PRINCIPAL);
        expectMalformed(iam("UpdateAssumeRolePolicy").formParam("RoleName", createRole())
                .formParam("PolicyDocument", TRUST_WITHOUT_PRINCIPAL), NO_PRINCIPAL);
    }

    /** A statement says what it does and which actions it is about, or the role keeps the policy it had. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "\"Effect\":\"Allow\", | `` | Missing required field Effect",
            "\"Effect\":\"Allow\", | \"Effect\":null, | Missing required field Effect",
            ",\"Action\":\"sts:AssumeRole\" | `` | Missing required field Action",
            ",\"Action\":\"sts:AssumeRole\" | ,\"Action\":null | Missing required field Action"})
    void aTrustPolicyHasToSayItsEffectAndItsActions(String element, String instead, String message) {
        String document = TRUST.replace(element, instead);
        assertNotEquals(TRUST, document);
        String refused = unique("document-rule-element");
        expectMalformed(iam("CreateRole").formParam("RoleName", refused)
                .formParam("AssumeRolePolicyDocument", document), message);
        iam("GetRole").formParam("RoleName", refused).when().post("/").then().statusCode(404);

        String roleName = createRole();
        String before = trustPolicyOf(roleName);
        expectMalformed(iam("UpdateAssumeRolePolicy").formParam("RoleName", roleName)
                .formParam("PolicyDocument", document), message);
        assertEquals(before, trustPolicyOf(roleName));
    }

    /**
     * AWS's evaluation suite records both refusals (check cognito-trust-without-an-aud-condition-rejected-by-iam), that
     * no role is made and that the role updated keeps the policy it had.
     */
    @Test
    void aTrustPolicyForIdentityPoolsNamesThePool() {
        String pools = "cognito-identity.amazonaws.com";
        String open = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"Federated\":\""
                + pools + "\"},\"Action\":\"sts:AssumeRoleWithWebIdentity\",\"Condition\":{"
                + "\"ForAnyValue:StringLike\":{\"" + pools + ":amr\":\"unauthenticated\"}}}]}";
        String message = "Trust policy with trusted principal " + pools + " must evaluate, using StringEquals, "
                + "StringLike or StringEqualsIgnoreCase, " + pools + ":aud which is not scoped to all.";
        String refused = unique("document-rule-pools");
        expectMalformed(iam("CreateRole").formParam("RoleName", refused)
                .formParam("AssumeRolePolicyDocument", open), message);
        iam("GetRole").formParam("RoleName", refused).when().post("/").then().statusCode(404);

        String roleName = createRoleWith(unique("document-rule-pool"), open.replace("\"Condition\":{",
                "\"Condition\":{\"StringEquals\":{\"" + pools + ":aud\":\"us-east-1:one\"},"));
        String before = trustPolicyOf(roleName);
        expectMalformed(iam("UpdateAssumeRolePolicy").formParam("RoleName", roleName)
                .formParam("PolicyDocument", open), message);
        assertEquals(before, trustPolicyOf(roleName));
    }

    private static String trustPolicyOf(String roleName) {
        return iam("GetRole").formParam("RoleName", roleName).when().post("/").then().statusCode(200)
                .extract().path("GetRoleResponse.GetRoleResult.Role.AssumeRolePolicyDocument");
    }

    /** And may only grant STS's actions, which the namespace decides. */
    @Test
    void aTrustPolicyMayOnlyGrantStsActions() {
        expectMalformed(iam("CreateRole").formParam("RoleName", unique("document-rule-foreign"))
                .formParam("AssumeRolePolicyDocument", TRUST_WITH_FOREIGN_ACTION), FOREIGN_ACTION);
        expectMalformed(iam("UpdateAssumeRolePolicy").formParam("RoleName", createRole())
                .formParam("PolicyDocument", TRUST_WITH_FOREIGN_ACTION), FOREIGN_ACTION);
    }

    /**
     * Nothing stands in for {@code Principal}: the IAM reference says neither policy may carry
     * {@code NotPrincipal} at all, which a trust policy is refused for in the sentence recorded for
     * the element, and an element that names nothing is the element absent. In an identity policy
     * the exclusion is the recorded refusal of a principal.
     */
    @Test
    void neitherExclusionNorAnEmptyPrincipalNamesOne() {
        expectMalformed(iam("CreateRole").formParam("RoleName", unique("document-rule-excluding"))
                .formParam("AssumeRolePolicyDocument", TRUST_EXCLUDING_PRINCIPALS), DENY_WITH_NOT_PRINCIPAL);
        expectMalformed(iam("UpdateAssumeRolePolicy").formParam("RoleName", createRole())
                .formParam("PolicyDocument", TRUST_EXCLUDING_PRINCIPALS), DENY_WITH_NOT_PRINCIPAL);
        expectMalformed(iam("CreateRole").formParam("RoleName", unique("document-rule-null"))
                .formParam("AssumeRolePolicyDocument", TRUST_WITH_NULL_PRINCIPAL), NO_PRINCIPAL);
        expectMalformed(iam("UpdateAssumeRolePolicy").formParam("RoleName", createRole())
                .formParam("PolicyDocument", TRUST_WITH_NULL_PRINCIPAL), NO_PRINCIPAL);
        expectMalformed(iam("CreatePolicy").formParam("PolicyName", unique("document-rule-excl"))
                .formParam("PolicyDocument", IDENTITY_EXCLUDING_PRINCIPALS), IDENTITY_PRINCIPAL);
    }

    /**
     * The places this reading stays narrower than AWS on purpose, so none of them can refuse a
     * document AWS accepts: a statement excluding actions grants the assume actions among the
     * rest, any action of the STS namespace passes whether or not this emulator models it, and the
     * namespace is read whatever case the document spells it in, as AWS reads an action.
     */
    @Test
    void theNarrowReadingsAreAccepted() {
        String sessionActions = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},"
                + "\"Action\":[\"sts:AssumeRole\",\"sts:TagSession\",\"sts:SetSourceIdentity\"]}]}";
        createRoleWith(unique("document-rule-session"), sessionActions);

        String excludingActions = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},"
                + "\"NotAction\":\"s3:GetObject\"}]}";
        createRoleWith(unique("document-rule-excluding-actions"), excludingActions);

        String otherCase = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"Service\":\"ec2.amazonaws.com\"},"
                + "\"Action\":[\"STS:AssumeRole\",\"Sts:TagSession\"]}]}";
        createRoleWith(unique("document-rule-case"), otherCase);
    }

    /** A new version of a managed policy is held to what the policy was, and the one it has stays its default. */
    @Test
    void aVersionOfAManagedPolicyIsHeldToWhatThePolicyIs() {
        String repeated = IDENTITY.replace("\"Statement\":[", "\"Statement\":[{\"Sid\":\"Read\",\"Effect\":\"Allow\","
                + "\"Action\":\"s3:ListBucket\",\"Resource\":\"*\"},{\"Sid\":\"Read\",\"Effect\":\"Deny\","
                + "\"Action\":\"s3:ListBucket\",\"Resource\":\"*\"},");
        String message = "Statement IDs (SID) in a single policy must be unique.";
        expectMalformed(iam("CreatePolicy").formParam("PolicyName", unique("document-rule-sid"))
                .formParam("PolicyDocument", repeated), message);

        String arn = iam("CreatePolicy").formParam("PolicyName", unique("document-rule-version"))
                .formParam("PolicyDocument", IDENTITY).when().post("/").then().statusCode(200)
                .extract().path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> iam("DeletePolicy").formParam("PolicyArn", arn)
                .when().post("/").then().statusCode(200));
        expectMalformed(iam("CreatePolicyVersion").formParam("PolicyArn", arn).formParam("SetAsDefault", "true")
                .formParam("PolicyDocument", repeated), message);
        iam("GetPolicy").formParam("PolicyArn", arn).when().post("/").then().statusCode(200)
                .body("GetPolicyResponse.GetPolicyResult.Policy.DefaultVersionId", equalTo("v1"));
    }

    /** A trust policy with a value AWS records as refused leaves the role the policy it had. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "{\"AWS\":\"123\"} | Invalid principal in policy: \"AWS\":\"123\"",
            "{\"Service\":\"lambda\"} | Invalid principal in policy: \"SERVICE\":\"lambda\"",
            "{\"Lambda\":\"lambda.amazonaws.com\"} | Syntax error at position (1,79)"})
    void aTrustPolicyNamesPrincipalsOfTheLanguage(String principal, String message) {
        String document = TRUST.replace("{\"Service\":\"ec2.amazonaws.com\"}", principal);
        expectMalformed(iam("CreateRole").formParam("RoleName", unique("document-rule-principal"))
                .formParam("AssumeRolePolicyDocument", document), message);
        String roleName = createRole();
        expectMalformed(iam("UpdateAssumeRolePolicy").formParam("RoleName", roleName)
                .formParam("PolicyDocument", document), message);
        iam("GetRole").formParam("RoleName", roleName).when().post("/").then().statusCode(200)
                .body("GetRoleResponse.GetRoleResult.Role.AssumeRolePolicyDocument",
                        containsString("ec2.amazonaws.com"));
    }

    /** The control: the documents every other test here uses are still stored. */
    @Test
    void validDocumentsAreUntouched() {
        iam("PutUserPolicy").formParam("UserName", createUser())
                .formParam("PolicyName", "inline").formParam("PolicyDocument", IDENTITY)
                .when().post("/").then().statusCode(200);
        createRole();
    }
}
