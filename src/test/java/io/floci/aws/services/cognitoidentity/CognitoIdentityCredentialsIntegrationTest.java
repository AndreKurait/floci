package io.floci.aws.services.cognitoidentity;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CognitoRequests;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.path.json.JsonPath;
import io.restassured.path.xml.XmlPath;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.createRole;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.hasSize;

/** The enhanced flow with IAM enforced: what the credentials an identity pool gives its identities may do. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CognitoIdentityCredentialsIntegrationTest {

    private static final String ACCOUNT = "615243342518";
    private static final String ISSUER = "cognito-identity.amazonaws.com";
    private static final String DEVELOPER = "login.example.com";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private String poolId;

    @BeforeEach
    void createPool() {
        poolId = cognito("CreateIdentityPool", """
                {"IdentityPoolName":"enhanced","AllowUnauthenticatedIdentities":true,"AllowClassicFlow":false,
                 "DeveloperProviderName":"%s"}""".formatted(DEVELOPER)).statusCode(200).extract()
                .path("IdentityPoolId");
        cleanup.register(() -> cognito("DeleteIdentityPool", "{\"IdentityPoolId\":\"" + poolId + "\"}"));
    }

    @Test
    void aGuestIsHeldToTheSessionPolicyAndAMemberOnlyToItsRole() {
        String guestRole = role("unauthenticated", "");
        String memberRole = role("authenticated", "");
        setRoles(guestRole, memberRole);

        String guest = guest();
        JsonPath guestSession = credentials(guest, "");
        listBucket(guestSession).statusCode(404);
        describeVpcs(guestSession).statusCode(403);

        JsonPath memberSession = memberSession(developer());
        listBucket(memberSession).statusCode(404);
        describeVpcs(memberSession).statusCode(200);
    }

    // Catches: a session of the basic flow, which its role alone limits, refused as one of the enhanced flow is.
    @Test
    void onlyASessionOfTheEnhancedFlowCallsNoSignedOperationOfCognitoIdentity() {
        String role = role("authenticated", "");
        setRoles(role, role);
        JsonPath user = developer();
        JsonPath session = memberSession(user);

        listPools(session.getString("Credentials.AccessKeyId"), session.getString("Credentials.SessionToken"))
                .statusCode(400)
                .body("__type", equalTo("AccessDeniedException"))
                .body("Message", equalTo("These credentials are not valid for accessing this resource"));

        XmlPath basic = given().formParam("Action", "AssumeRoleWithWebIdentity").formParam("Version", "2011-06-15")
                .formParam("RoleArn", role).formParam("RoleSessionName", "web")
                .formParam("WebIdentityToken", user.getString("Token")).post("/").then()
                .statusCode(200).extract().xmlPath();
        String issued = "AssumeRoleWithWebIdentityResponse.AssumeRoleWithWebIdentityResult.Credentials.";
        listPools(basic.getString(issued + "AccessKeyId"), basic.getString(issued + "SessionToken"))
                .statusCode(200).body("IdentityPools", hasSize(1));
    }

    // Catches: an operation of Cognito Identity the service refuses these credentials, made for them by another one.
    @Test
    void noOtherServiceCallsCognitoIdentityForTheSession() {
        String role = role("authenticated", "");
        setRoles(role, role);
        JsonPath session = memberSession(developer());
        String token = session.getString("Credentials.SessionToken");
        String key = session.getString("Credentials.AccessKeyId");
        String pool = "arn:aws:cognito-identity:us-east-1:" + ACCOUNT + ":identitypool/" + poolId;

        given().header("Authorization", auth(key, "tagging")).header("X-Amz-Security-Token", token)
                .header("X-Amz-Target", "ResourceGroupsTaggingAPI_20170126.TagResources")
                .contentType("application/x-amz-json-1.1")
                .body("{\"ResourceARNList\":[\"" + pool + "\"],\"Tags\":{\"team\":\"a\"}}").post("/").then()
                .statusCode(200)
                .body("FailedResourcesMap.'" + pool + "'.ErrorMessage",
                        containsString("is not authorized to perform: cognito-identity:TagResource"));

        String stack = uniqueName("enhanced");
        cleanup.register(() -> stacks(ACCOUNT, "", "DeleteStack", stack, null));
        stacks(key, token, "CreateStack", stack, """
                {"Resources":{"Pool":{"Type":"AWS::Cognito::IdentityPool",
                  "Properties":{"AllowUnauthenticatedIdentities":true}}}}""").statusCode(200);
        assertThat(CfnStackWaits.awaitTerminal(stack, auth(ACCOUNT, "cloudformation")).status(),
                equalTo("ROLLBACK_COMPLETE"));
        stacks(ACCOUNT, "", "DescribeStackEvents", stack, null).statusCode(200)
                .body(containsString("is not authorized to perform: cognito-identity:CreateIdentityPool"));
    }

    @Test
    void aRoleThatDoesNotTrustTheIdentityIsAMisconfiguredPool() {
        String guest = guest();
        assertMisconfigured(guest);
        for (String role : List.of(role("authenticated", ""), role("unauthenticated", """
                ,"IpAddress":{"aws:SourceIp":["0.0.0.0/0","::/0"]}"""))) {
            setRoles(role, null);
            assertMisconfigured(guest);
        }
    }

    @Test
    void cloudTrailRecordsTheAssumeAsCognitosOwnCall() {
        String role = role("unauthenticated", "");
        setRoles(role, null);
        String guest = guest();
        credentials(guest, "");

        List<String> records = given().header("Authorization", auth(ACCOUNT, "cloudtrail"))
                .header("X-Amz-Target", "CloudTrail_20131101.LookupEvents")
                .contentType("application/x-amz-json-1.1")
                .body("""
                        {"LookupAttributes":[{"AttributeKey":"EventName",
                          "AttributeValue":"AssumeRoleWithWebIdentity"}]}""").post("/").then()
                .statusCode(200).extract().jsonPath().getList("Events.CloudTrailEvent", String.class).stream()
                .filter(record -> record.contains(role)).toList();

        assertThat(records, hasSize(1));
        JsonPath record = JsonPath.from(records.getFirst());
        assertThat(record.getString("sourceIPAddress"), equalTo(ISSUER));
        assertThat(record.getString("userAgent"), equalTo(ISSUER));
        assertThat(record.getString("userIdentity.type"), equalTo("WebIdentityUser"));
        assertThat(record.getString("userIdentity.identityProvider"), equalTo(ISSUER));
        assertThat(record.getString("userIdentity.principalId"), equalTo(ISSUER + ":" + poolId + ":" + guest));
        assertThat(record.getString("requestParameters.roleSessionName"), equalTo("CognitoIdentityCredentials"));
        assertThat(record.getString("responseElements.assumedRoleUser.arn"),
                containsString("/CognitoIdentityCredentials"));
    }

    private String role(String amr, String condition) {
        String trust = policyOf("""
                {"Effect":"Allow","Principal":{"Federated":"%1$s"},"Action":"sts:AssumeRoleWithWebIdentity",
                 "Condition":{"StringEquals":{"%1$s:aud":"%2$s"},"ForAnyValue:StringLike":{"%1$s:amr":"%3$s"}%4$s}}"""
                .formatted(ISSUER, poolId, amr, condition));
        return createRole(cleanup, RestAssured.port, ACCOUNT, "/", uniqueName("enhanced"), trust,
                policyOf(statement("Allow", "*", "*")));
    }

    private void setRoles(String guestRole, String memberRole) {
        String member = memberRole == null ? "" : ",\"authenticated\":\"" + memberRole + "\"";
        cognito("SetIdentityPoolRoles", """
                {"IdentityPoolId":"%s","Roles":{"unauthenticated":"%s"%s}}""".formatted(poolId, guestRole, member))
                .statusCode(200);
    }

    private JsonPath developer() {
        return cognito("GetOpenIdTokenForDeveloperIdentity", """
                {"IdentityPoolId":"%s","Logins":{"%s":"user"}}""".formatted(poolId, DEVELOPER))
                .statusCode(200).extract().jsonPath();
    }

    private static JsonPath memberSession(JsonPath user) {
        return credentials(user.getString("IdentityId"), """
                ,"Logins":{"%s":"%s"}""".formatted(ISSUER, user.getString("Token")));
    }

    private static ValidatableResponse listPools(String accessKeyId, String sessionToken) {
        return given().header("Authorization", auth(accessKeyId, "cognito-identity"))
                .header("X-Amz-Security-Token", sessionToken)
                .header("X-Amz-Target", "AWSCognitoIdentityService.ListIdentityPools")
                .contentType("application/x-amz-json-1.1").body("{\"MaxResults\":1}").post("/").then();
    }

    private static ValidatableResponse stacks(String accessKeyId, String sessionToken, String action, String stack,
                                              String template) {
        RequestSpecification request = given().header("Authorization", auth(accessKeyId, "cloudformation"))
                .formParam("Action", action).formParam("Version", "2010-05-15").formParam("StackName", stack);
        if (!sessionToken.isEmpty()) {
            request.header("X-Amz-Security-Token", sessionToken);
        }
        return (template == null ? request : request.formParam("TemplateBody", template)).post("/").then();
    }

    private String guest() {
        return cognito("GetId", "{\"IdentityPoolId\":\"" + poolId + "\"}").statusCode(200).extract()
                .path("IdentityId");
    }

    private static JsonPath credentials(String identityId, String logins) {
        return cognito("GetCredentialsForIdentity", "{\"IdentityId\":\"" + identityId + "\"" + logins + "}")
                .statusCode(200).body("IdentityId", equalTo(identityId)).extract().jsonPath();
    }

    private static void assertMisconfigured(String identityId) {
        cognito("GetCredentialsForIdentity", "{\"IdentityId\":\"" + identityId + "\"}").statusCode(400)
                .body("__type", equalTo("InvalidIdentityPoolConfigurationException"));
    }

    private static ValidatableResponse listBucket(JsonPath session) {
        return given().header("Authorization", auth(session.getString("Credentials.AccessKeyId"), "s3"))
                .header("X-Amz-Security-Token", session.getString("Credentials.SessionToken"))
                .get("/absent-enhanced-flow-bucket").then();
    }

    private static ValidatableResponse describeVpcs(JsonPath session) {
        return given().header("Authorization", auth(session.getString("Credentials.AccessKeyId"), "ec2"))
                .header("X-Amz-Security-Token", session.getString("Credentials.SessionToken"))
                .formParam("Action", "DescribeVpcs").formParam("Version", "2016-11-15").post("/").then();
    }

    private static ValidatableResponse cognito(String action, String body) {
        return CognitoRequests.identityPools(ACCOUNT, action, body);
    }
}
