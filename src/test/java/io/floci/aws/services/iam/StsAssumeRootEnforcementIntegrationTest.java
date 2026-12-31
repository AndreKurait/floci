package io.floci.aws.services.iam;

import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsFixture;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.node.JsonNodeFactory;

import java.net.URI;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * What a privileged session may do, under IAM enforcement. The session is the member account's
 * root user, which no identity policy grants or denies, so what bounds it, beside the policies on
 * its account, is the task policy the request named: "you must define TaskPolicyArn to scope the
 * session to the privileged action to be performed during the session".
 *
 * <p>{@code IAMAuditRootUserCredentials} is the one used here. It denies every action it does not
 * name and then denies the ones it does on any resource but {@code arn:aws:iam::*:root}, so one
 * policy shows both halves of the scope: the audit reads it allows on the root user, and
 * everything else refused.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StsAssumeRootEnforcementIntegrationTest {

    private static final String MANAGEMENT = "777777777771";
    private static final String CALLER_KEY = "AssumeRoleResponse.AssumeRoleResult.Credentials.AccessKeyId";
    private static final String TASK_POLICY = "arn:aws:iam::aws:policy/root-task/IAMAuditRootUserCredentials";

    @TestHTTPResource("/")
    static URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    IamService iam;

    private final OrganizationsFixture organizations = new OrganizationsFixture();

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @AfterEach
    void removeTheOrganization() {
        organizations.cleanup();
    }

    @Test
    void aPrivilegedSessionMayAuditTheRootUserAndNothingElse() {
        String member = memberAccountWithRootSessions();
        ExtractableResponse<Response> session = privilegedSession(member, callerWithAssumeRoot(), Map.of());
        String accessKeyId = session.path("AssumeRootResponse.AssumeRootResult.Credentials.AccessKeyId");
        String sessionToken = session.path("AssumeRootResponse.AssumeRootResult.Credentials.SessionToken");

        // Allowed: the policy's first statement denies every action it does not name, and the
        // account summary is one it names, on no particular resource.
        privileged(accessKeyId, sessionToken, "GetAccountSummary")
                .when().post("/").then().statusCode(200);

        // Denied on any resource but the root user, which is the policy's second statement. The
        // audit reads it allows with no UserName name that root user here, since a root caller's
        // self-resource is its root ARN, but Floci keeps no user record for the root user, so
        // those calls answer NoSuchEntity rather than the credentials report AWS gives.
        privileged(accessKeyId, sessionToken, "GetUser")
                .formParam("UserName", "someone-else")
                .when().post("/").then().statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
        // And denied outright for an action the policy does not name, which is its first.
        privileged(accessKeyId, sessionToken, "CreateUser")
                .formParam("UserName", "made-by-a-privileged-session")
                .when().post("/").then().statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
    }

    /**
     * AssumeRoot answers "the source identity specified by the principal that is calling the AssumeRoot operation",
     * by which {@code aws:SourceIdentity} controls access: a service control policy of the member account denies the
     * session of one caller and not that of another, nor that of a caller without a source identity.
     */
    @Test
    void aPrivilegedSessionCarriesItsCallersSourceIdentity() {
        String member = memberAccountWithRootSessions();
        denyAccountSummaryTo("aws:SourceIdentity", "alice", member);
        String role = roleWithAssumeRoot();

        assertAccountSummary(403, List.of("alice"), member, roleSession(role, Map.of("SourceIdentity", "alice")));
        assertAccountSummary(200, List.of("bob"), member, roleSession(role, Map.of("SourceIdentity", "bob")));
        assertAccountSummary(200, List.of(), member, roleSession(role, Map.of()));
    }

    /**
     * The session of IAM Roles Anywhere has a source identity Floci does not know, and an origin identity where its
     * profile propagates it. The privileged session it opens has them too, so a policy that denies one value of them
     * denies that session. It does not have the caller's session tags.
     */
    @ParameterizedTest
    @CsvSource({"aws:SourceIdentity,aws:SourceIdentity,403", "aws:OriginIdentity/*,aws:OriginIdentity/Subject,403",
            "aws:PrincipalTag/x509Subject/*,aws:PrincipalTag/x509Subject/CN,200",
            "aws:SourceIdentity aws:OriginIdentity/*,aws:OriginIdentity/Subject,403"})
    void aPrivilegedSessionHasItsCallersUnknownIdentities(String unknown, String denied, int status) {
        String member = memberAccountWithRootSessions();
        denyAccountSummaryTo(denied, "alice", member);
        XmlPath caller = roleSession(roleWithAssumeRoot(), Map.of());
        RequestScopes.runAs(MANAGEMENT, () -> iam.recordUnknownKeys(caller.getString(CALLER_KEY),
                List.of(unknown.split(" "))));

        assertAccountSummary(status, List.of(), member, caller);
    }

    private String roleWithAssumeRoot() {
        return EnforcementFixtures.createRole(cleanup, baseUri.getPort(), MANAGEMENT, "/",
                uniqueName("root-session-role"), policyOf("""
                        {"Effect":"Allow","Principal":{"AWS":"%s"},
                          "Action":["sts:AssumeRole","sts:SetSourceIdentity"]}"""
                        .formatted(MANAGEMENT)), policyOf(statement("Allow", "sts:AssumeRoot", "*")));
    }

    private static XmlPath roleSession(String role, Map<String, String> assumedWith) {
        return given()
                .header("Authorization", EnforcementFixtures.auth(MANAGEMENT, "sts"))
                .formParam("Action", "AssumeRole")
                .formParam("RoleArn", role)
                .formParam("RoleSessionName", "root-session-caller")
                .formParams(assumedWith)
                .when().post("/").then().statusCode(200).extract().xmlPath();
    }

    /** Opens a privileged session as {@code caller}, a role's session, and reads the account summary with it. */
    private void assertAccountSummary(int status, List<String> sourceIdentity, String member, XmlPath caller) {
        XmlPath session = privilegedSession(member, caller.getString(CALLER_KEY),
                Map.of("X-Amz-Security-Token",
                        caller.getString("AssumeRoleResponse.AssumeRoleResult.Credentials.SessionToken"))).xmlPath();

        privileged(session.getString("AssumeRootResponse.AssumeRootResult.Credentials.AccessKeyId"),
                session.getString("AssumeRootResponse.AssumeRootResult.Credentials.SessionToken"), "GetAccountSummary")
                .when().post("/").then().statusCode(status);
        assertEquals(sourceIdentity,
                session.getList("AssumeRootResponse.AssumeRootResult.SourceIdentity", String.class));
    }

    /** A service control policy on {@code member}, gone with the organization. */
    private void denyAccountSummaryTo(String key, String value, String member) {
        String rootId = organizations.request(MANAGEMENT, "ListRoots", "{}")
                .when().post("/").then().statusCode(200).extract().jsonPath().getString("Roots[0].Id");
        organizations.request(MANAGEMENT, "EnablePolicyType",
                "{\"RootId\":\"" + rootId + "\",\"PolicyType\":\"SERVICE_CONTROL_POLICY\"}")
                .when().post("/").then().statusCode(200);
        String content = policyOf("""
                {"Effect":"Deny","Action":"iam:GetAccountSummary","Resource":"*",
                  "Condition":%s}""".formatted(
                EnforcementFixtures.condition("StringEquals", key, value)));
        String policyId = organizations.request(MANAGEMENT, "CreatePolicy", JsonNodeFactory.instance.objectNode()
                .put("Name", uniqueName("deny-summary")).put("Description", "").put("Content", content)
                .put("Type", "SERVICE_CONTROL_POLICY").toString())
                .when().post("/").then().statusCode(200).extract().jsonPath().getString("Policy.PolicySummary.Id");
        organizations.request(MANAGEMENT, "AttachPolicy",
                "{\"PolicyId\":\"" + policyId + "\",\"TargetId\":\"" + member + "\"}")
                .when().post("/").then().statusCode(200);
    }

    /** An organization with one member account and {@code RootSessions} enabled. */
    private String memberAccountWithRootSessions() {
        organizations.request(MANAGEMENT, "CreateOrganization", "{\"FeatureSet\":\"ALL\"}")
                .when().post("/").then().statusCode(200);
        String member = organizations.createAccount(MANAGEMENT, "audit@example.com", "Audit");
        organizations.request(MANAGEMENT, "EnableAWSServiceAccess",
                "{\"ServicePrincipal\":\"iam.amazonaws.com\"}")
                .when().post("/").then().statusCode(200);
        given().header("Authorization", EnforcementFixtures.auth(MANAGEMENT, "iam"))
                .formParam("Action", "EnableOrganizationsRootSessions")
                .formParam("Version", "2010-05-08")
                .when().post("/").then().statusCode(200);
        return member;
    }

    /**
     * An IAM user of the management account allowed {@code sts:AssumeRoot}, which is the caller the
     * guide's prerequisites ask for. The account root cannot be it, AssumeRoot refusing root
     * credentials, so under enforcement the permission is granted to somebody rather than
     * inherited from the account's own allow-all.
     */
    private String callerWithAssumeRoot() {
        String userName = "root-session-caller-" + UUID.randomUUID();
        String authorization = EnforcementFixtures.auth(MANAGEMENT, "iam");
        String accessKeyId = EnforcementFixtures
                .createUser(cleanup, baseUri.getPort(), authorization, userName).accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), authorization, userName, "assume-root",
                "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                        + "\"Action\":\"sts:AssumeRoot\",\"Resource\":\"*\"}]}");
        return accessKeyId;
    }

    private ExtractableResponse<Response> privilegedSession(String member, String callerKey,
                                                            Map<String, String> callerToken) {
        return given()
                .header("Authorization", EnforcementFixtures.auth(callerKey, "sts"))
                .headers(callerToken)
                .formParam("Action", "AssumeRoot")
                .formParam("Version", "2011-06-15")
                .formParam("TargetPrincipal", member)
                .formParam("TaskPolicyArn.arn", TASK_POLICY)
                .when().post("/").then().statusCode(200).extract();
    }

    private static RequestSpecification privileged(String accessKeyId, String sessionToken, String action) {
        return given()
                .header("Authorization", EnforcementFixtures.auth(accessKeyId, "iam"))
                .header("X-Amz-Security-Token", sessionToken)
                .formParam("Action", action)
                .formParam("Version", "2010-05-08");
    }
}
