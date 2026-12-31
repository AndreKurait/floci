package io.floci.aws.services.iam;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.testing.CfnRequests;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.CloudControlWaits;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testing.ServicesOffSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.ExtractableResponse;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Optional;

import static io.floci.aws.testing.UniqueNames.Hex8.unique;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The long-term half of temporary delegation: the partner guide says long-term permissions "limit
 * the permissions of any roles that are created or managed through temporary access" and are
 * "implemented as IAM permissions boundaries", registered for the partner out of band, by email,
 * with no API at all.
 *
 * <p>So the boundaries come from configuration here, keyed by the partner account AWS registered
 * them for, and the chain is the one AWS describes: a request a registered partner files reports
 * the boundaries on itself, which is where {@code RolePermissionRestrictionArns} comes from on AWS
 * rather than from any input, the credentials exchanged for that request's token carry them, and a
 * role created with those credentials is bounded by one. Without a registration nothing carries
 * anything, which is the partner that never onboarded.
 */
@QuarkusTest
@TestProfile(ServicesOffSettingsProfile.class)
class DelegationRoleBoundaryIntegrationTest {

    /** One double quote, so a template can be written without escaping every quote twice. */
    private static final String Q = "\"";

    private static final String CUSTOMER = "222233334444";
    private static final String PARTNER = "000000000001";
    private static final String UNREGISTERED_PARTNER = "000000000002";
    private static final String TOPIC = "arn:aws:sns:us-east-1:000000000001:partner-notifications";
    private static final String TEMPLATE = "arn:aws:iam::partner:policy/template/example";
    private static final String BOUNDARY =
            "arn:aws:iam::partner:policy/permission_boundary/example.com/ReadOnlyAccess_20261101";
    /** What GetRole's answer reads as for a role without one. */
    private static final String NO_BOUNDARY = "";
    private static final String CODE = "ErrorResponse.Error.Code";
    private static final String ALLOW_NOTHING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Action":"*","Resource":"*"}]}""";
    private static final String TRUST_JSON =
            "{" + Q + "Version" + Q + ":" + Q + "2012-10-17" + Q + ","
            + Q + "Statement" + Q + ":[{" + Q + "Effect" + Q + ":" + Q + "Allow" + Q + ","
            + Q + "Principal" + Q + ":{" + Q + "Service" + Q + ":" + Q + "ec2.amazonaws.com" + Q + "},"
            + Q + "Action" + Q + ":" + Q + "sts:AssumeRole" + Q + "}]}";
    private static final String TRUST = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Principal":{"Service":"ec2.amazonaws.com"},"Action":"sts:AssumeRole"}]}""";

    private static final String JSON_1_0 = "application/x-amz-json-1.0";
    /** The customer signing for itself: its account ID is an access key of its own, with no session token. */
    private static final String[] THE_CUSTOMER = {CUSTOMER, null, ""};

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Inject
    DelegationRequestService delegationRequests;

    @Inject
    IamService iamService;

    @BeforeAll
    static void configureRestAssured() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aRequestFiledByARegisteredPartnerReportsTheBoundariesRegisteredForIt() {
        String id = partnerCreate(PARTNER);

        assertEquals(List.of(BOUNDARY), RequestScopes.callAs(CUSTOMER,
                () -> delegationRequests.get(CUSTOMER, id).getRolePermissionRestrictionArns()));
    }

    @Test
    void aRequestFiledByAPartnerWithNoRegistrationReportsNone() {
        String id = partnerCreate(UNREGISTERED_PARTNER);

        assertEquals(List.of(), RequestScopes.callAs(CUSTOMER,
                () -> delegationRequests.get(CUSTOMER, id).getRolePermissionRestrictionArns()));
    }

    @Test
    void aRoleCreatedWithDelegatedCredentialsCarriesTheRegisteredBoundary() {
        String id = approved(partnerCreate(PARTNER));
        String[] credentials = delegatedCredentials(PARTNER, id);

        // The session is where the cap travels: the request named it and the exchange carried it.
        assertEquals(Optional.of(BOUNDARY), RequestScopes.callAs(CUSTOMER,
                () -> iamService.delegatedRoleBoundaryArn(credentials[0])));

        given().header("Authorization", sessionAuth(credentials[0]))
                .header("X-Amz-Security-Token", credentials[2])
                .formParam("Action", "CreateRole")
                .formParam("Version", "2010-05-08")
                .formParam("RoleName", unique("delegated"))
                .formParam("AssumeRolePolicyDocument", TRUST)
            .when().post("/").then().statusCode(200)
                .body("CreateRoleResponse.CreateRoleResult.Role.PermissionsBoundary"
                        + ".PermissionsBoundaryArn", equalTo(BOUNDARY));
    }

    @Test
    void aRoleCreatedByAnyoneElseCarriesOnlyTheBoundaryTheCallAsksFor() {
        given().header("Authorization", auth(CUSTOMER, "iam"))
                .formParam("Action", "CreateRole")
                .formParam("Version", "2010-05-08")
                .formParam("RoleName", unique("undelegated"))
                .formParam("AssumeRolePolicyDocument", TRUST)
            .when().post("/").then().statusCode(200)
                .body(not(containsString("PermissionsBoundary")));
    }


    @Test
    void theCapCannotBeLiftedWithTheCredentialsThatSetIt() {
        String id = approved(partnerCreate(PARTNER));
        String[] credentials = delegatedCredentials(PARTNER, id);
        String roleName = createdRole(credentials);
        String other = managedPolicy();

        // The guide limits roles "created or managed through temporary access", and a registered
        // boundary is immutable, so these credentials cannot move the cap they were given.
        delegated(credentials, "PutRolePermissionsBoundary", "RoleName", roleName,
                "PermissionsBoundary", other).statusCode(403)
                .body(CODE, equalTo("AccessDenied"));
        delegated(credentials, "DeleteRolePermissionsBoundary", "RoleName", roleName)
                .statusCode(403).body(CODE, equalTo("AccessDenied"));

        // And the role still carries it.
        delegated(credentials, "GetRole", "RoleName", roleName).statusCode(200)
                .body("GetRoleResponse.GetRoleResult.Role.PermissionsBoundary.PermissionsBoundaryArn",
                        equalTo(BOUNDARY));
    }

    @Test
    void theRegisteredCapWinsOverABoundaryTheCallNames() {
        String id = approved(partnerCreate(PARTNER));
        String[] credentials = delegatedCredentials(PARTNER, id);
        String other = managedPolicy();

        delegated(credentials, "CreateRole",
                "RoleName", unique("delegated-other"),
                "AssumeRolePolicyDocument", TRUST,
                "PermissionsBoundary", other).statusCode(200)
                .body("CreateRoleResponse.CreateRoleResult.Role.PermissionsBoundary"
                        + ".PermissionsBoundaryArn", equalTo(BOUNDARY));
    }

    @Test
    void aRegisteredBoundaryIsAPolicyNowhere() {
        // It caps and does nothing else: no read, no attach and no version of it exists, so no
        // document stored under its ARN can shadow the registration either.
        String userName = unique("boundary-reader");
        byCustomer2("CreateUser", "UserName", userName);

        byCustomer2Expecting("GetPolicy", 404, "PolicyArn", BOUNDARY);
        byCustomer2Expecting("AttachUserPolicy", 404, "UserName", userName, "PolicyArn", BOUNDARY);
        // An identity document, so the write's own reading of the document cannot answer first:
        // what is under test is that the ARN resolves to no policy of this account.
        byCustomer2Expecting("CreatePolicyVersion", 404, "PolicyArn", BOUNDARY,
                "PolicyDocument", ALLOW_NOTHING, "SetAsDefault", "true");

        byCustomer2("DeleteUser", "UserName", userName);
    }

    /** A managed policy of the customer's own, for the cases that need a second boundary ARN. */
    private String managedPolicy() {
        return given().header("Authorization", auth(CUSTOMER, "iam"))
                .formParam("Action", "CreatePolicy")
                .formParam("Version", "2010-05-08")
                .formParam("PolicyName", unique("other-boundary"))
                .formParam("PolicyDocument", ALLOW_NOTHING)
            .when().post("/").then().statusCode(200)
                .extract().path("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
    }

    /** A role created with the delegated credentials, which the cap is applied to. */
    private String createdRole(String[] credentials) {
        String roleName = unique("delegated");
        delegated(credentials, "CreateRole", "RoleName", roleName,
                "AssumeRolePolicyDocument", TRUST).statusCode(200);
        return roleName;
    }

    private static ValidatableResponse delegated(String[] credentials,
                                                                        String action,
                                                                        String... params) {
        return query(given().header("Authorization", sessionAuth(credentials[0]))
                .header("X-Amz-Security-Token", credentials[2]), "2010-05-08", action, params);
    }

    private static ValidatableResponse query(RequestSpecification signed, String version, String action,
                                             String... params) {
        RequestSpecification request = signed.formParam("Action", action).formParam("Version", version);
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        return request.when().post("/").then();
    }

    private static void byCustomer2(String action, String... params) {
        byCustomer2Expecting(action, 200, params);
    }

    private static void byCustomer2Expecting(String action, int status, String... params) {
        RequestSpecification request = given().header("Authorization", auth(CUSTOMER, "iam"))
                .formParam("Action", action)
                .formParam("Version", "2010-05-08");
        for (int i = 0; i < params.length; i += 2) {
            request = request.formParam(params[i], params[i + 1]);
        }
        request.when().post("/").then().statusCode(status);
    }

    @Test
    void aRoleAStackProvisionsForADelegatedCallerCarriesTheCapToo() {
        String id = approved(partnerCreate(PARTNER));
        String[] credentials = delegatedCredentials(PARTNER, id);
        String stackName = unique("delegated-stack");
        String roleName = unique("stack-role");
        String template = "{\"Resources\":{\"R\":{\"Type\":\"AWS::IAM::Role\",\"Properties\":{"
                + "\"RoleName\":\"" + roleName + "\",\"AssumeRolePolicyDocument\":" + TRUST_JSON + "}}}}";

        // The stack is created with the delegated credentials, so the roles it provisions are
        // created through temporary access and the guide caps them.
        // The router dispatches on the service the credential scope names, so a stack call signs
        // for cloudformation while the same session's IAM calls sign for iam.
        given().header("Authorization", auth(credentials[0], "cloudformation"))
                .header("X-Amz-Security-Token", credentials[2])
                .formParam("Action", "CreateStack")
                .formParam("Version", "2010-05-15")
                .formParam("StackName", stackName)
                .formParam("TemplateBody", template)
            .when().post("/").then().statusCode(200);

        // The session acts in the customer's account, so that is where the stack and its role live.
        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", auth(CUSTOMER, "cloudformation"));
        try {
            given().header("Authorization", auth(CUSTOMER, "iam"))
                    .formParam("Action", "GetRole")
                    .formParam("Version", "2010-05-08")
                    .formParam("RoleName", roleName)
                .when().post("/").then().statusCode(200)
                    .body("GetRoleResponse.GetRoleResult.Role.PermissionsBoundary.PermissionsBoundaryArn",
                            equalTo(BOUNDARY));
        } finally {
            CfnStackWaits.deleteStack(stackName, auth(CUSTOMER, "cloudformation"));
        }
    }

    /** The cap goes with the change set to whoever executes it, and with an execution whoever made the change set. */
    @ParameterizedTest(name = "made by the delegation: {0}, executed by it: {1}")
    @CsvSource({"true,true", "true,false", "false,true"})
    void aRoleAChangeSetProvisionsCarriesTheCap(boolean madeByTheDelegation, boolean executedByIt) {
        String[] delegation = delegation();
        String stackName = unique("delegated-changes");
        String roleName = unique("changed-role");

        cloudFormation(madeByTheDelegation ? delegation : THE_CUSTOMER, "CreateChangeSet", "StackName", stackName,
                "ChangeSetName", "made", "ChangeSetType", "CREATE", "Capabilities.member.1", "CAPABILITY_NAMED_IAM",
                "TemplateBody", template("R", role(roleName))).statusCode(200);
        cleanup.register(() -> deleteStack(stackName));
        cloudFormation(executedByIt ? delegation : THE_CUSTOMER, "ExecuteChangeSet", "StackName", stackName,
                "ChangeSetName", "made").statusCode(200);

        awaitStatus(stackName, "CREATE_COMPLETE");
        assertBoundary(roleName, BOUNDARY);
    }

    @Test
    void theRolesOfANestedStackCarryTheCapFromItsCreationAndFromAnUpdate() {
        String[] delegation = delegation();
        String createdStack = unique("delegated-parent");
        String createdRole = unique("nested-role");
        cloudFormation(delegation, "CreateStack", "StackName", createdStack, "Capabilities.member.1",
                "CAPABILITY_NAMED_IAM", "TemplateBody", template("Child", nested(template("R", role(createdRole)))))
                .statusCode(200);
        cleanup.register(() -> deleteStack(createdStack));
        awaitStatus(createdStack, "CREATE_COMPLETE");
        assertBoundary(createdRole, BOUNDARY);

        String updatedStack = unique("customers-parent");
        String kept = unique("kept-role");
        String added = unique("added-role");
        CfnRequests.deploy("CreateStack", updatedStack, template("Child", nested(template("R", role(kept)))),
                auth(CUSTOMER, "cloudformation"), "CREATE_COMPLETE", "CAPABILITY_NAMED_IAM");
        cleanup.register(() -> deleteStack(updatedStack));
        assertBoundary(kept, NO_BOUNDARY);
        cloudFormation(delegation, "UpdateStack", "StackName", updatedStack, "Capabilities.member.1",
                "CAPABILITY_NAMED_IAM", "TemplateBody",
                template("Child", nested(template("R", role(kept), "Added", role(added))))).statusCode(200);
        awaitStatus(updatedStack, "UPDATE_COMPLETE");
        assertBoundary(added, BOUNDARY);
    }

    /** The cap goes with the stack set to whoever deploys it, and with a deployment whoever made the stack set. */
    @ParameterizedTest(name = "made by the delegation: {0}, deployed by it: {1}")
    @CsvSource({"true,true", "true,false", "false,true"})
    void aRoleAStackSetDeploysCarriesTheCap(boolean madeByTheDelegation, boolean deployedByIt) {
        String[] delegation = delegation();
        String stackSet = unique("delegated-set");
        String roleName = unique("instance-role");

        cloudFormation(madeByTheDelegation ? delegation : THE_CUSTOMER, "CreateStackSet", "StackSetName", stackSet,
                "Capabilities.member.1", "CAPABILITY_NAMED_IAM", "TemplateBody", template("R", role(roleName)))
                .statusCode(200);
        cleanup.register(() -> cloudFormation(THE_CUSTOMER, "DeleteStackSet", "StackSetName", stackSet)
                .statusCode(200));
        cloudFormation(deployedByIt ? delegation : THE_CUSTOMER, "CreateStackInstances", "StackSetName", stackSet,
                "Accounts.member.1", CUSTOMER, "Regions.member.1", "us-east-1").statusCode(200);
        cleanup.register(() -> cloudFormation(THE_CUSTOMER, "DeleteStackInstances", "StackSetName", stackSet,
                "Accounts.member.1", CUSTOMER, "Regions.member.1", "us-east-1", "RetainStacks", "false")
                .statusCode(200));

        assertBoundary(roleName, BOUNDARY);
    }

    @Test
    void aRoleCloudControlMakesCarriesTheCapAndAnUpdateDoesNotLiftIt() {
        String[] delegation = delegation();
        String roleName = unique("resource-role");
        cloudControl(delegation, "CreateResource", "DesiredState", role(roleName).path("Properties").toString());
        cleanup.register(() -> cloudControl(THE_CUSTOMER, "DeleteResource", "Identifier", roleName));
        assertBoundary(roleName, BOUNDARY);

        cloudControl(delegation, "UpdateResource", "Identifier", roleName, "PatchDocument", """
                [{"op":"add","path":"/PermissionsBoundary","value":"%s"}]""".formatted(managedPolicy()));
        assertBoundary(roleName, BOUNDARY);

        // The customer's own update that names no boundary leaves the one the role has.
        cloudControl(THE_CUSTOMER, "UpdateResource", "Identifier", roleName, "PatchDocument", """
                [{"op":"add","path":"/Description","value":"the customer's"}]""");
        assertBoundary(roleName, BOUNDARY);
    }

    @Test
    void aRoleOfTheCustomersCarriesTheCapOnceCloudControlUpdatesItForTheDelegation() {
        String roleName = unique("customers-role");
        cloudControl(THE_CUSTOMER, "CreateResource", "DesiredState", role(roleName).path("Properties").toString());
        cleanup.register(() -> cloudControl(THE_CUSTOMER, "DeleteResource", "Identifier", roleName));
        assertBoundary(roleName, NO_BOUNDARY);

        cloudControl(delegation(), "UpdateResource", "Identifier", roleName, "PatchDocument", """
                [{"op":"add","path":"/Description","value":"managed through temporary access"}]""");

        assertBoundary(roleName, BOUNDARY);
    }

    /** The role is gone by then, so the rollback makes it again. */
    @Test
    void aRoleOfANestedStackCarriesTheCapOnceTheDelegationRollsItsRootBack() {
        String stackName = unique("customers-root");
        String roleName = unique("rolled-back-role");
        String authorization = auth(CUSTOMER, "cloudformation");
        CfnRequests.deploy("CreateStack", stackName, template("Child", nested(template("R", role(roleName)))),
                authorization, "CREATE_COMPLETE", "CAPABILITY_NAMED_IAM");
        cleanup.register(() -> deleteStack(stackName));
        ObjectNode described = (ObjectNode) role(roleName);
        ((ObjectNode) described.path("Properties")).put("Description", "changed");
        ObjectNode failing = JacksonConfig.jsonMapper().createObjectNode().put("Type", "AWS::IAM::InstanceProfile")
                .put("DependsOn", "Child");
        failing.putObject("Properties").putArray("Roles").add(unique("no-such-role"));
        cloudFormation(THE_CUSTOMER, "UpdateStack", "StackName", stackName, "DisableRollback", "true",
                "Capabilities.member.1", "CAPABILITY_NAMED_IAM", "TemplateBody",
                template("Child", nested(template("R", described)), "Failing", failing)).statusCode(200);
        awaitStatus(stackName, "UPDATE_FAILED");
        byCustomer2("DeleteRole", "RoleName", roleName);

        cloudFormation(delegation(), "RollbackStack", "StackName", stackName).statusCode(200);

        awaitStatus(stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertBoundary(roleName, BOUNDARY);
    }

    private String[] delegation() {
        return delegatedCredentials(PARTNER, approved(partnerCreate(PARTNER)));
    }

    /** An {@code AWS::IAM::Role} named {@code roleName}, as a template declares it. */
    private static JsonNode role(String roleName) {
        ObjectNode role = JacksonConfig.jsonMapper().createObjectNode().put("Type", "AWS::IAM::Role");
        role.putObject("Properties").put("RoleName", roleName)
                .set("AssumeRolePolicyDocument", JacksonConfig.jsonMapper().readTree(TRUST));
        return role;
    }

    /** A nested stack of {@code template}, which a bucket of the customer's holds. */
    private JsonNode nested(String template) {
        String bucket = unique("nested-templates");
        String object = "/" + bucket + "/child.json";
        given().header("Authorization", auth(CUSTOMER, "s3")).when().put("/" + bucket).then().statusCode(200);
        given().header("Authorization", auth(CUSTOMER, "s3")).contentType("application/json").body(template)
                .when().put(object).then().statusCode(200);
        cleanup.register(() -> {
            given().header("Authorization", auth(CUSTOMER, "s3")).when().delete(object).then().statusCode(204);
            given().header("Authorization", auth(CUSTOMER, "s3")).when().delete("/" + bucket).then().statusCode(204);
        });
        ObjectNode child = JacksonConfig.jsonMapper().createObjectNode().put("Type", "AWS::CloudFormation::Stack");
        child.putObject("Properties").put("TemplateURL", "http://localhost" + object);
        return child;
    }

    /** A template of logical IDs and their resources in turn. */
    private static String template(Object... resources) {
        ObjectNode template = JacksonConfig.jsonMapper().createObjectNode();
        ObjectNode declared = template.putObject("Resources");
        for (int i = 0; i < resources.length; i += 2) {
            declared.set((String) resources[i], (JsonNode) resources[i + 1]);
        }
        return template.toString();
    }

    private static ValidatableResponse cloudFormation(String[] credentials, String action, String... params) {
        return query(signed(credentials, "cloudformation"), "2010-05-15", action, params);
    }

    /** Sends a request about an {@code AWS::IAM::Role} and waits until it has succeeded. */
    private static void cloudControl(String[] credentials, String operation, String... members) {
        ObjectNode body = JacksonConfig.jsonMapper().createObjectNode().put("TypeName", "AWS::IAM::Role");
        for (int i = 0; i < members.length; i += 2) {
            body.put(members[i], members[i + 1]);
        }
        String token = signed(credentials, "cloudcontrolapi").contentType(JSON_1_0)
                .header("X-Amz-Target", "CloudApiService." + operation).body(body.toString())
                .when().post("/").then().statusCode(200).extract().path("ProgressEvent.RequestToken");
        JsonNode done = CloudControlWaits.awaitCreateProgress(token, JSON_1_0, auth(CUSTOMER, "cloudcontrolapi"),
                Duration.ofSeconds(10));
        assertEquals("SUCCESS", done.path("OperationStatus").asString(), done::toString);
    }

    private static RequestSpecification signed(String[] credentials, String service) {
        RequestSpecification request = given().header("Authorization", auth(credentials[0], service));
        return credentials[2].isEmpty() ? request : request.header("X-Amz-Security-Token", credentials[2]);
    }

    private static void awaitStatus(String stackName, String status) {
        CfnStackWaits.awaitStatus(stackName, status, auth(CUSTOMER, "cloudformation"));
    }

    private static void deleteStack(String stackName) {
        CfnStackWaits.deleteStack(stackName, auth(CUSTOMER, "cloudformation"));
    }

    /** Asserts that the customer's role has {@code boundary}, {@link #NO_BOUNDARY} standing for none. */
    private static void assertBoundary(String roleName, String boundary) {
        assertEquals(boundary, given().header("Authorization", auth(CUSTOMER, "iam"))
                .formParam("Action", "GetRole").formParam("Version", "2010-05-08").formParam("RoleName", roleName)
                .when().post("/").then().statusCode(200).extract().xmlPath()
                .getString("GetRoleResponse.GetRoleResult.Role.PermissionsBoundary.PermissionsBoundaryArn"),
                roleName);
    }

    private String approved(String id) {
        byCustomer("AssociateDelegationRequest", id);
        byCustomer("AcceptDelegationRequest", id);
        byCustomer("SendDelegationToken", id);
        return id;
    }

    /** The access key, secret and session token the partner gets for the released token. */
    private String[] delegatedCredentials(String partnerAccountId, String id) {
        String token = RequestScopes.callAs(CUSTOMER,
                () -> delegationRequests.get(CUSTOMER, id).getExchangeToken());
        ExtractableResponse<Response> exchanged = given()
                .header("Authorization", auth(partnerAccountId, "sts"))
                .formParam("Action", "GetDelegatedAccessToken")
                .formParam("Version", "2011-06-15")
                .formParam("TradeInToken", token)
            .when().post("/").then().statusCode(200).extract();
        String result = "GetDelegatedAccessTokenResponse.GetDelegatedAccessTokenResult.Credentials.";
        return new String[] {
            exchanged.path(result + "AccessKeyId"),
            exchanged.path(result + "SecretAccessKey"),
            exchanged.path(result + "SessionToken"),
        };
    }

    private static String partnerCreate(String partnerAccountId) {
        return given().header("Authorization", auth(partnerAccountId, "iam"))
                .formParam("Action", "CreateDelegationRequest")
                .formParam("Version", "2010-05-08")
                .formParam("Description", "Set up the integration")
                .formParam("NotificationChannel", TOPIC)
                .formParam("RequestorWorkflowId", "workflow-" + Long.toString(System.nanoTime(), 36))
                .formParam("SessionDuration", "3600")
                .formParam("OwnerAccountId", CUSTOMER)
                .formParam("Permissions.PolicyTemplateArn", TEMPLATE)
            .when().post("/").then().statusCode(200)
                .extract().path("CreateDelegationRequestResponse.CreateDelegationRequestResult"
                        + ".DelegationRequestId");
    }

    private static void byCustomer(String action, String id) {
        given().header("Authorization", auth(CUSTOMER, "iam"))
                .formParam("Action", action)
                .formParam("Version", "2010-05-08")
                .formParam("DelegationRequestId", id)
            .when().post("/").then().statusCode(200);
    }

    private static String auth(String accessKeyId, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + accessKeyId + "/20261002/us-east-1/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }

    private static String sessionAuth(String accessKeyId) {
        return auth(accessKeyId, "iam");
    }
}
