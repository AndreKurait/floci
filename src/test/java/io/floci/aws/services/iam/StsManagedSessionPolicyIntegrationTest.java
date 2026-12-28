package io.floci.aws.services.iam;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.EnforcementFixtures.Session;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.json.JsonPath;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The managed policies a request for a session names in {@code PolicyArns} restrict that session: "The resulting
 * session's permissions are the intersection of the role's identity-based policy and the session policies".
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StsManagedSessionPolicyIntegrationTest {

    private static final String ACCOUNT = "727272727273";
    private static final String OTHER_ACCOUNT = "838383838384";
    /** AWS's answers to an ARN of no such policy, and to one of something else than a policy. */
    private static final String NO_POLICY = "At least one Policy ARN in the PolicyArns parameter does not match an "
            + "existing IAM Managed Policy ARN.";
    private static final String NO_POLICY_ARN = "At least one ARN in the request is not an IAM Managed Policy ARN.";
    private static final String DESCRIBE_PARAMETERS = "DescribeParameters";
    private static final String LIST_DOCUMENTS = "ListDocuments";
    private static final String DELETE_PARAMETERS = "DeleteParameters";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @ParameterizedTest
    @ValueSource(strings = {"AssumeRole", "GetFederationToken"})
    void aManagedPolicyRestrictsTheSession(String operation) {
        String policy = policy(ACCOUNT, statement("Allow", "ssm:" + DESCRIBE_PARAMETERS, "*"));
        Session session = "AssumeRole".equals(operation)
                ? roleSession(ACCOUNT, null, policy) : federatedSession(policy);

        assertServed(session, DESCRIBE_PARAMETERS);
        assertRefused(session, LIST_DOCUMENTS);
    }

    @Test
    void anInlineAndAManagedPolicyEachAllowAndEachDeny() {
        String inline = policyOf(statement("Allow", "ssm:" + LIST_DOCUMENTS, "*"));
        String managed = policy(ACCOUNT, statement("Allow", "ssm:" + DESCRIBE_PARAMETERS, "*"));
        String denying = policy(ACCOUNT, statement("Deny", "ssm:" + LIST_DOCUMENTS, "*"));

        Session both = roleSession(ACCOUNT, inline, managed);
        assertServed(both, LIST_DOCUMENTS);
        assertServed(both, DESCRIBE_PARAMETERS);
        assertRefused(both, DELETE_PARAMETERS);

        Session denied = roleSession(ACCOUNT, inline, managed, denying);
        assertServed(denied, DESCRIBE_PARAMETERS);
        assertRefused(denied, LIST_DOCUMENTS);
    }

    @Test
    void aPolicyManagedByAwsRestrictsTheSessionOfACallerFromAnotherAccount() {
        Session session = roleSession(OTHER_ACCOUNT, null, "arn:aws:iam::aws:policy/AmazonSSMReadOnlyAccess");

        assertServed(session, DESCRIBE_PARAMETERS);
        assertRefused(session, DELETE_PARAMETERS);
    }

    /** "The policies must exist in the same account as the role", which the caller's account is not here. */
    @Test
    void aPolicyOfTheCallersAccountMakesNoSession() {
        String policy = policy(OTHER_ACCOUNT, statement("Allow", "ssm:" + DESCRIBE_PARAMETERS, "*"));

        assertNoSession(NO_POLICY, OTHER_ACCOUNT, "AssumeRole", policy);
    }

    @ParameterizedTest
    @CsvSource({"arn:aws:iam::" + ACCOUNT + ":policy/missing, " + NO_POLICY, "arn:aws:iam::aws:policy/missing, "
            + NO_POLICY, "arn:aws:iam::" + ACCOUNT + ":user/managed, " + NO_POLICY_ARN})
    void anArnOfNoPolicyMakesNoSession(String arn, String message) {
        assertNoSession(message, ACCOUNT, "AssumeRole", arn);
        assertNoSession(message, ACCOUNT, "GetFederationToken", arn);
    }

    /** The Query protocol's short form of a list restricts the session as the long one does. */
    @Test
    void aPolicyNamedInTheShortFormOfTheListRestrictsTheSession() {
        String policy = policy(ACCOUNT, statement("Allow", "ssm:" + DESCRIBE_PARAMETERS, "*"));
        Session session = session(request(ACCOUNT, "AssumeRole", new ArrayList<>(List.of("RoleArn", role(ACCOUNT),
                "RoleSessionName", "managed", "PolicyArns.1.arn", policy))), "AssumeRole");

        assertServed(session, DESCRIBE_PARAMETERS);
        assertRefused(session, LIST_DOCUMENTS);
    }

    @Test
    void aSessionFollowsItsManagedPolicy() {
        String policy = policy(ACCOUNT, statement("Allow", "ssm:" + DESCRIBE_PARAMETERS, "*"));
        Session session = roleSession(ACCOUNT, null, policy);
        assertServed(session, DESCRIBE_PARAMETERS);

        EnforcementFixtures.query(baseUri.getPort(), auth(ACCOUNT, "iam"), "CreatePolicyVersion", "PolicyArn", policy,
                "SetAsDefault", "true", "PolicyDocument", policyOf(statement("Allow", "ssm:" + LIST_DOCUMENTS, "*")))
                .statusCode(200);
        assertServed(session, LIST_DOCUMENTS);
        assertRefused(session, DESCRIBE_PARAMETERS);

        EnforcementFixtures.query(baseUri.getPort(), auth(ACCOUNT, "iam"), "DeletePolicyVersion", "PolicyArn", policy,
                "VersionId", "v1").statusCode(200);
        EnforcementFixtures.removePolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), policy);
        assertRefused(session, LIST_DOCUMENTS);
    }

    @Test
    void aPolicyCreatedAgainUnderTheArnIsNotTheOneTheSessionWasMadeWith() {
        String policy = policy(ACCOUNT, statement("Allow", "ssm:" + DESCRIBE_PARAMETERS, "*"));
        Session session = roleSession(ACCOUNT, null, policy);
        assertServed(session, DESCRIBE_PARAMETERS);

        EnforcementFixtures.removePolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), policy);
        assertEquals(policy, policy(ACCOUNT, policy.substring(policy.lastIndexOf('/') + 1),
                statement("Allow", "ssm:*", "*")));

        assertRefused(session, DESCRIBE_PARAMETERS);
        assertServed(roleSession(ACCOUNT, null, policy), DESCRIBE_PARAMETERS);
    }

    /** A role of {@link #ACCOUNT} that may do everything in Systems Manager and that {@code caller} may assume. */
    private String role(String caller) {
        String trust = policyOf("{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"" + caller
                + "\"},\"Action\":\"sts:AssumeRole\"}");
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), ACCOUNT, "/", uniqueName("managed"),
                trust, policyOf(statement("Allow", "ssm:*", "*")));
    }

    private Session roleSession(String caller, String inline, String... policyArns) {
        List<String> params = new ArrayList<>(List.of("RoleArn", role(caller), "RoleSessionName", "managed"));
        if (inline != null) {
            params.addAll(List.of("Policy", inline));
        }
        return session(caller, "AssumeRole", params, policyArns);
    }

    private Session federatedSession(String... policyArns) {
        return session(federatingUser(), "GetFederationToken", new ArrayList<>(List.of("Name", "managed")), policyArns);
    }

    /** The access key of a user who may do everything. */
    private String federatingUser() {
        String user = uniqueName("managed");
        String accessKeyId = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(ACCOUNT, "iam"), user, "all",
                policyOf(statement("Allow", "*", "*")));
        return accessKeyId;
    }

    private Session session(String caller, String operation, List<String> params, String... policyArns) {
        for (int index = 0; index < policyArns.length; index++) {
            params.addAll(List.of("PolicyArns.member." + (index + 1) + ".arn", policyArns[index]));
        }
        return session(request(caller, operation, params), operation);
    }

    private ValidatableResponse request(String caller, String operation, List<String> params) {
        return EnforcementFixtures.query(baseUri.getPort(), auth(caller, "sts"), operation,
                params.toArray(String[]::new));
    }

    private static Session session(ValidatableResponse made, String operation) {
        XmlPath answer = made.statusCode(200).extract().xmlPath();
        String credentials = operation + "Response." + operation + "Result.Credentials.";
        return new Session(answer.getString(credentials + "AccessKeyId"),
                answer.getString(credentials + "SessionToken"));
    }

    private String policy(String account, String statement) {
        return policy(account, uniqueName("managed"), statement);
    }

    private String policy(String account, String name, String statement) {
        String arn = EnforcementFixtures.query(baseUri.getPort(), auth(account, "iam"), "CreatePolicy",
                        "PolicyName", name, "PolicyDocument", policyOf(statement))
                .statusCode(200).extract().path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> EnforcementFixtures.removePolicy(baseUri.getPort(), auth(account, "iam"), arn));
        return arn;
    }

    private void assertNoSession(String message, String caller, String operation, String policyArn) {
        List<String> params = "AssumeRole".equals(operation)
                ? List.of("RoleArn", role(caller), "RoleSessionName", "managed", "PolicyArns.member.1.arn", policyArn)
                : List.of("Name", "managed", "PolicyArns.member.1.arn", policyArn);
        XmlPath answer = request("AssumeRole".equals(operation) ? caller : federatingUser(), operation, params)
                .statusCode(400).extract().xmlPath();
        assertEquals("ValidationError", answer.getString("ErrorResponse.Error.Code"));
        assertEquals(message, answer.getString("ErrorResponse.Error.Message"));
    }

    private void assertServed(Session session, String operation) {
        ssm(session, operation, 200);
    }

    private void assertRefused(Session session, String operation) {
        assertEquals("AccessDeniedException", ssm(session, operation, 400).getString("__type"));
    }

    private JsonPath ssm(Session session, String operation, int status) {
        return new JsonPath(given().port(baseUri.getPort())
                .header("Authorization", auth(session.accessKeyId(), "ssm"))
                .header("X-Amz-Security-Token", session.sessionToken())
                .header("X-Amz-Target", "AmazonSSM." + operation)
                .contentType("application/x-amz-json-1.1")
                .body("{}".getBytes(StandardCharsets.UTF_8))
                .when().post("/").then().statusCode(status).extract().asString());
    }
}
