package io.floci.aws.services.aps;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.config.EncoderConfig;
import io.restassured.http.ContentType;
import io.restassured.path.json.JsonPath;
import io.restassured.response.Response;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static io.floci.aws.testing.SignedRestRequests.denied;
import static io.restassured.RestAssured.config;
import static io.restassured.RestAssured.given;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The account-root principal, a bare 12-digit account-id access key, is authorized for the Prometheus-compatible APIs
 * as for every other modeled action: no identity policy limits it, and the service control policies of its account's
 * organization do. A deny of {@code aps:QueryMetrics} attached to its OU refuses its query and leaves the APIs it does
 * not deny served.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ApsDataPlaneScpIntegrationTest {

    private static final String MGMT = "000000000000";
    private static final String DENY_QUERY_METRICS = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Deny","Action":"aps:QueryMetrics","Resource":"*"}]}""";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource("/")
    URI endpoint;

    @InjectMock
    CortexSidecarClient cortex;

    @Test
    void aServiceControlPolicyDenyingQueryMetricsRefusesTheAccountRootsQuery() throws Exception {
        when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any())).thenAnswer(invocation ->
                new CortexSidecarClient.Reply(200, Map.of("Content-Type", List.of("application/json")),
                        new ByteArrayInputStream("{\"status\":\"success\"}".getBytes(StandardCharsets.UTF_8))));
        String member = memberUnder(DENY_QUERY_METRICS);
        AwsRequestSigner root = AwsRequestSigner.signedAs(member, "root", "aps");
        String workspace = send(root, "POST", "/workspaces", "{}", "application/json").then().statusCode(202)
                .extract().path("workspaceId");
        cleanup.register(() -> {
            try {
                send(root, "DELETE", "/workspaces/" + workspace, null, null).then().statusCode(202);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        String data = "/workspaces/" + workspace;

        denied(send(root, "GET", data + "/api/v1/query?query=up", null, null), "aps:QueryMetrics");
        denied(send(root, "POST", data + "/api/v1/query_range", "query=up&start=1&end=2&step=1",
                "application/x-www-form-urlencoded"), "aps:QueryMetrics");
        send(root, "GET", data + "/api/v1/labels", null, null).then().statusCode(200);
        send(root, "POST", data + "/api/v1/remote_write", "x", "application/x-protobuf").then().statusCode(200);

        verify(cortex, never()).forward(any(), anyString(), anyString(), eq("api/v1/query"), any(), any(), any());
        verify(cortex, never()).forward(any(), anyString(), anyString(), eq("api/v1/query_range"), any(), any(), any());
        verify(cortex).forward(any(), eq(member + "_" + workspace), eq("GET"), eq("api/v1/labels"), any(), any(), any());
    }

    /**
     * A member account of a new organization, in an OU the service control policy {@code scp} is attached to beside
     * the root's {@code FullAWSAccess}; all of it removed after the test.
     */
    private String memberUnder(String scp) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        org("CreateOrganization", "{\"FeatureSet\":\"ALL\"}").then().statusCode(200);
        cleanup.register(() -> org("DeleteOrganization", "{}").then().statusCode(200));
        String rootId = JsonPath.from(org("ListRoots", "{}").asString()).getString("Roots[0].Id");
        org("EnablePolicyType", "{\"RootId\":\"" + rootId + "\",\"PolicyType\":\"SERVICE_CONTROL_POLICY\"}")
                .then().statusCode(200);
        String policyId = JsonPath.from(org("CreatePolicy", "{\"Name\":\"deny-query-" + suffix + "\","
                + "\"Type\":\"SERVICE_CONTROL_POLICY\",\"Description\":\"deny query\",\"Content\":"
                + jsonString(scp) + "}").asString()).getString("Policy.PolicySummary.Id");
        cleanup.register(() -> org("DeletePolicy", "{\"PolicyId\":\"" + policyId + "\"}").then().statusCode(200));
        String ouId = JsonPath.from(org("CreateOrganizationalUnit",
                "{\"ParentId\":\"" + rootId + "\",\"Name\":\"Denied-" + suffix + "\"}").asString())
                .getString("OrganizationalUnit.Id");
        cleanup.register(() -> org("DeleteOrganizationalUnit", "{\"OrganizationalUnitId\":\"" + ouId + "\"}")
                .then().statusCode(200));
        org("AttachPolicy", "{\"PolicyId\":\"" + policyId + "\",\"TargetId\":\"" + ouId + "\"}")
                .then().statusCode(200);
        cleanup.register(() -> org("DetachPolicy", "{\"PolicyId\":\"" + policyId + "\",\"TargetId\":\"" + ouId
                + "\"}").then().statusCode(200));
        String memberId = JsonPath.from(org("CreateAccount", "{\"AccountName\":\"member-" + suffix
                + "\",\"Email\":\"member-" + suffix + "@floci.test\"}").asString())
                .getString("CreateAccountStatus.AccountId");
        cleanup.register(() -> org("RemoveAccountFromOrganization", "{\"AccountId\":\"" + memberId + "\"}")
                .then().statusCode(200));
        org("MoveAccount", "{\"AccountId\":\"" + memberId + "\",\"SourceParentId\":\"" + rootId
                + "\",\"DestinationParentId\":\"" + ouId + "\"}").then().statusCode(200);
        return memberId;
    }

    private Response org(String action, String body) {
        return given()
                .port(endpoint.getPort())
                .config(config().encoderConfig(EncoderConfig.encoderConfig()
                        .encodeContentTypeAs("application/x-amz-json-1.1", ContentType.JSON)))
                .header("Authorization", "AWS4-HMAC-SHA256 Credential=" + MGMT
                        + "/20260629/us-east-1/organizations/aws4_request, SignedHeaders=host, Signature=abc")
                .header("X-Amz-Target", "AWSOrganizationsV20161128." + action)
                .contentType("application/x-amz-json-1.1")
                .body(body)
                .when()
                .post("/");
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body, String contentType)
            throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, contentType);
    }

    /** {@code value} as a JSON string literal. */
    private static String jsonString(String value) {
        return "\"" + value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    }
}
