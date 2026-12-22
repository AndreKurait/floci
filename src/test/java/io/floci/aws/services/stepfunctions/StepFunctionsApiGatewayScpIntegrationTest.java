package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import tools.jackson.databind.ObjectMapper;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

import static io.restassured.RestAssured.given;
import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * Step Functions signs an API Gateway task's request as the state machine's role and API Gateway authorizes it, so a
 * service control policy of the role's account decides there as it does for any signed request: with a Deny on
 * {@code execute-api:Invoke} the task fails though the role's own policy allows the call, and it succeeds once the
 * policy is detached.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class StepFunctionsApiGatewayScpIntegrationTest {
    private static final String MGMT = "000000000000";
    private static final String DENY_INVOKE = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Deny","Action":"execute-api:Invoke","Resource":"*"}]}""";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void contentTypes() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @Test
    void aServiceControlPolicyDenyingInvokeRefusesTheTasksSignedRequestAtTheApi() throws Exception {
        String name = "sfn-api-scp-" + UUID.randomUUID().toString().substring(0, 8);
        AtomicBoolean attached = new AtomicBoolean();
        Scp scp = memberUnder(DENY_INVOKE, name, attached);
        String member = scp.account();

        String api = as(member, "apigateway").contentType(ContentType.JSON).body(Map.of("name", name))
                .post("/restapis").then().statusCode(201).extract().path("id");
        cleanup.register(() -> as(member, "apigateway").delete("/restapis/" + api).then().statusCode(202));
        String root = as(member, "apigateway").get("/restapis/" + api + "/resources")
                .then().statusCode(200).extract().path("item[0].id");
        String resource = as(member, "apigateway").contentType(ContentType.JSON).body(Map.of("pathPart", "invoke"))
                .post("/restapis/" + api + "/resources/" + root).then().statusCode(201).extract().path("id");
        String method = "/restapis/" + api + "/resources/" + resource + "/methods/POST";
        as(member, "apigateway").contentType(ContentType.JSON).body(Map.of("authorizationType", "AWS_IAM"))
                .put(method).then().statusCode(201);
        as(member, "apigateway").contentType(ContentType.JSON).body(Map.of("responseParameters", Map.of()))
                .put(method + "/responses/200").then().statusCode(201);
        as(member, "apigateway").contentType(ContentType.JSON).body(Map.of("type", "MOCK", "requestTemplates",
                Map.of("application/json", "{\"statusCode\":200}"))).put(method + "/integration")
                .then().statusCode(201);
        as(member, "apigateway").contentType(ContentType.JSON).body(Map.of("selectionPattern", "",
                "responseTemplates", Map.of("application/json", "{\"owned\":true}")))
                .put(method + "/integration/responses/200").then().statusCode(201);
        String deployment = as(member, "apigateway").contentType(ContentType.JSON)
                .body(Map.of("description", "owned")).post("/restapis/" + api + "/deployments")
                .then().statusCode(201).extract().path("id");
        as(member, "apigateway").contentType(ContentType.JSON)
                .body(Map.of("stageName", "gamma", "deploymentId", deployment))
                .post("/restapis/" + api + "/stages").then().statusCode(201);

        // The role's own policy allows the call, so only the service control policy can refuse it.
        iam(member, Map.of("Action", "CreateRole", "RoleName", name, "AssumeRolePolicyDocument", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                "Principal":{"Service":"states.amazonaws.com"},"Action":"sts:AssumeRole"}]}"""))
                .then().statusCode(200);
        cleanup.register(() -> iam(member, Map.of("Action", "DeleteRole", "RoleName", name)).then().statusCode(200));
        iam(member, Map.of("Action", "PutRolePolicy", "RoleName", name, "PolicyName", "invoke", "PolicyDocument",
                MAPPER.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", List.of(Map.of(
                        "Effect", "Allow", "Action", "execute-api:Invoke", "Resource",
                        "arn:aws:execute-api:us-east-1:" + member + ":" + api + "/gamma/POST/invoke"))))))
                .then().statusCode(200);
        cleanup.register(() -> iam(member, Map.of("Action", "DeleteRolePolicy", "RoleName", name,
                "PolicyName", "invoke")).then().statusCode(200));

        String definition = MAPPER.writeValueAsString(Map.of("StartAt", "Invoke", "States", Map.of("Invoke",
                Map.of("Type", "Task", "Resource", "arn:aws:states:::apigateway:invoke", "End", true,
                        "Parameters", Map.of("ApiEndpoint", api + ".execute-api.us-east-1.amazonaws.com",
                                "Stage", "gamma", "Path", "invoke", "Method", "POST", "AuthType", "IAM_ROLE",
                                "RequestBody", Map.of("owned", true))))));
        String machine = sfn(member, "CreateStateMachine", Map.of("name", name,
                "roleArn", "arn:aws:iam::" + member + ":role/" + name, "definition", definition))
                .then().statusCode(200).extract().path("stateMachineArn");
        cleanup.register(() -> sfn(member, "DeleteStateMachine", Map.of("stateMachineArn", machine))
                .then().statusCode(200));

        Response refused = execute(member, machine);
        assertEquals("FAILED", refused.jsonPath().getString("status"), refused.asString());
        assertEquals("ApiGateway.403", refused.jsonPath().getString("error"), refused.asString());

        org("DetachPolicy", "{\"PolicyId\":\"" + scp.policy() + "\",\"TargetId\":\"" + scp.unit() + "\"}")
                .then().statusCode(200);
        attached.set(false);
        Response allowed = execute(member, machine);
        assertEquals("SUCCEEDED", allowed.jsonPath().getString("status"), allowed.asString());
    }

    /** The member account, the policy and the organizational unit the policy is attached to. */
    private record Scp(String account, String policy, String unit) {
    }

    /**
     * A member account of a new organization, in an organizational unit the service control policy {@code scp} is
     * attached to beside the root's {@code FullAWSAccess}; all of it removed after the test. {@code attached} says
     * whether the policy is still attached, for the cleanup of a test that detaches it.
     */
    private Scp memberUnder(String scp, String name, AtomicBoolean attached) {
        org("CreateOrganization", "{\"FeatureSet\":\"ALL\"}").then().statusCode(200);
        cleanup.register(() -> org("DeleteOrganization", "{}").then().statusCode(200));
        String rootId = JsonPath.from(org("ListRoots", "{}").asString()).getString("Roots[0].Id");
        org("EnablePolicyType", "{\"RootId\":\"" + rootId + "\",\"PolicyType\":\"SERVICE_CONTROL_POLICY\"}")
                .then().statusCode(200);
        String policyId = JsonPath.from(org("CreatePolicy", "{\"Name\":\"" + name + "\","
                + "\"Type\":\"SERVICE_CONTROL_POLICY\",\"Description\":\"deny invoke\",\"Content\":"
                + jsonString(scp) + "}").asString()).getString("Policy.PolicySummary.Id");
        cleanup.register(() -> org("DeletePolicy", "{\"PolicyId\":\"" + policyId + "\"}").then().statusCode(200));
        String unitId = JsonPath.from(org("CreateOrganizationalUnit",
                "{\"ParentId\":\"" + rootId + "\",\"Name\":\"" + name + "\"}").asString())
                .getString("OrganizationalUnit.Id");
        cleanup.register(() -> org("DeleteOrganizationalUnit", "{\"OrganizationalUnitId\":\"" + unitId + "\"}")
                .then().statusCode(200));
        org("AttachPolicy", "{\"PolicyId\":\"" + policyId + "\",\"TargetId\":\"" + unitId + "\"}")
                .then().statusCode(200);
        attached.set(true);
        cleanup.register(() -> {
            if (attached.get()) {
                org("DetachPolicy", "{\"PolicyId\":\"" + policyId + "\",\"TargetId\":\"" + unitId + "\"}")
                        .then().statusCode(200);
            }
        });
        String memberId = JsonPath.from(org("CreateAccount", "{\"AccountName\":\"" + name
                + "\",\"Email\":\"" + name + "@floci.test\"}").asString()).getString("CreateAccountStatus.AccountId");
        cleanup.register(() -> org("RemoveAccountFromOrganization", "{\"AccountId\":\"" + memberId + "\"}")
                .then().statusCode(200));
        org("MoveAccount", "{\"AccountId\":\"" + memberId + "\",\"SourceParentId\":\"" + rootId
                + "\",\"DestinationParentId\":\"" + unitId + "\"}").then().statusCode(200);
        return new Scp(memberId, policyId, unitId);
    }

    private static Response execute(String account, String machine) throws Exception {
        String arn = sfn(account, "StartExecution", Map.of("stateMachineArn", machine, "input", "{}"))
                .then().statusCode(200).extract().path("executionArn");
        return await("API workflow " + arn + " to terminate")
                .atMost(Duration.ofSeconds(10))
                .pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10))
                .until(() -> {
                    Response response = sfn(account, "DescribeExecution", Map.of("executionArn", arn));
                    response.then().statusCode(200);
                    return response;
                }, response -> !"RUNNING".equals(response.jsonPath().getString("status")));
    }

    /** A request signed as the root of {@code account}. */
    private static RequestSpecification as(String account, String service) {
        return given().filter(AwsRequestSigner.signedAs(account, "test", service));
    }

    private static Response iam(String account, Map<String, String> parameters) {
        return as(account, "iam").contentType("application/x-www-form-urlencoded").formParams(parameters).post("/");
    }

    private static Response sfn(String account, String action, Map<String, String> body) {
        return as(account, "states").contentType("application/x-amz-json-1.0")
                .header("X-Amz-Target", "AWSStepFunctions." + action)
                .body(MAPPER.writeValueAsString(body)).post("/");
    }

    private static Response org(String action, String body) {
        return as(MGMT, "organizations").contentType("application/x-amz-json-1.1")
                .header("X-Amz-Target", "AWSOrganizationsV20161128." + action)
                .body(body).post("/");
    }

    /** {@code value} as a JSON string literal. */
    private static String jsonString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
