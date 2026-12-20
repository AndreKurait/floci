package io.floci.aws.services.aps;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.SignedRestRequests.denied;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * With IAM enforcement on, each Prometheus-compatible API is authorized as its own action, {@code aps:QueryMetrics}
 * and the rest, on the ARN of the workspace its path names, as the Service Authorization Reference gives them: a
 * permission on the workspace's control plane grants none of them, an explicit deny of one refuses it whatever else
 * allows, an {@code aws:ResourceTag} condition reads the workspace's tags, and a path beneath a workspace no API is
 * served on is refused, never authorized as the control plane's DescribeWorkspace or DeleteWorkspace. What a request
 * reaches is the tenant of the workspace it was authorized on, whatever tenant it names.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class ApsDataPlaneIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "000000000000";

    private final AwsRequestSigner admin = AwsRequestSigner.signedAs("test", "test", "aps");

    @TestHTTPResource("/")
    URI endpoint;

    @InjectMock
    CortexSidecarClient cortex;

    @BeforeEach
    void cortexAnswers() {
        when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any())).thenAnswer(invocation ->
                new CortexSidecarClient.Reply(200, Map.of("Content-Type", List.of("application/json")),
                        new ByteArrayInputStream("{\"status\":\"success\"}".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void aCallerAllowedTheWorkspacesControlPlaneReadsAndWritesNoMetrics() throws Exception {
        String workspace = createWorkspace("{}");
        String data = "/workspaces/" + workspace;
        String actions = "[\"aps:DescribeWorkspace\",\"aps:DeleteWorkspace\"]";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-ctl-", "access",
                allow(actions, workspaceArn(workspace)))) {
            AwsRequestSigner caller = user.signer("aps");
            send(caller, "GET", data, null, null).then().statusCode(200);
            denied(send(caller, "GET", data + "/api/v1/query?query=up", null, null), "aps:QueryMetrics");
            denied(send(caller, "GET", data + "/api/v1/labels", null, null), "aps:GetLabels");
            denied(send(caller, "POST", data + "/api/v1/remote_write", "x", "application/x-protobuf"),
                    "aps:RemoteWrite");
            denied(send(caller, "DELETE", data + "/alertmanager/api/v2/silence/s-1", null, null),
                    "aps:DeleteAlertManagerSilence");
            // Beneath the workspace's own path, where its GET and DELETE once took every path, no API is served: such a
            // path is not routed to the data plane at all, and S3 answers it as any request it takes.
            send(caller, "GET", data + "/api/v1/status/config", null, null).then().statusCode(not(equalTo(200)));
            // Sent to the data plane, straight to its internal prefix or with a method its API does not take, it is
            // no operation, never DescribeWorkspace or DeleteWorkspace.
            unknown(send(caller, "GET", ApsDataPlaneRouteFilter.INTERNAL_PREFIX + data + "/api/v1/status/config", null,
                    null));
            unknown(send(caller, "DELETE", data + "/api/v1/series", null, null));
            send(admin, "GET", data, null, null).then().statusCode(200);
        } finally {
            send(admin, "DELETE", data, null, null);
        }

        verify(cortex, never()).forward(any(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void eachApiIsAllowedByItsOwnActionOnTheWorkspaceItsPathNames() throws Exception {
        String allowed = createWorkspace("{}");
        String other = createWorkspace("{}");
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-query-", "access",
                allow("\"aps:QueryMetrics\"", workspaceArn(allowed)))) {
            AwsRequestSigner caller = user.signer("aps");
            String data = "/workspaces/" + allowed;
            send(caller, "GET", data + "/api/v1/query?query=up", null, null).then().statusCode(200);
            send(caller, "POST", data + "/api/v1/query_range", "query=up&start=1&end=2&step=1",
                    "application/x-www-form-urlencoded").then().statusCode(200);
            denied(send(caller, "GET", "/workspaces/" + other + "/api/v1/query?query=up", null, null),
                    "aps:QueryMetrics");
            denied(send(caller, "POST", data + "/api/v1/remote_write", "x", "application/x-protobuf"),
                    "aps:RemoteWrite");
            denied(send(caller, "GET", data + "/api/v1/series?match%5B%5D=up", null, null), "aps:GetSeries");
            denied(send(caller, "GET", data + "/api/v1/label/job/values", null, null), "aps:GetLabels");
            denied(send(caller, "GET", data + "/alertmanager/api/v2/alerts/groups", null, null),
                    "aps:ListAlertManagerAlertGroups");
        } finally {
            send(admin, "DELETE", "/workspaces/" + allowed, null, null);
            send(admin, "DELETE", "/workspaces/" + other, null, null);
        }

        verify(cortex, times(2)).forward(any(), eq(ACCOUNT + "_" + allowed), anyString(), anyString(), any(), any(),
                any());
        verify(cortex, never()).forward(any(), eq(ACCOUNT + "_" + other), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void aDenyOfOneApiRefusesItWhateverElseAllowsIt() throws Exception {
        String workspace = createWorkspace("{}");
        String data = "/workspaces/" + workspace;
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"aps:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"aps:QueryMetrics\",\"Resource\":\"*\"}]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-deny-", "access", policy)) {
            AwsRequestSigner caller = user.signer("aps");
            denied(send(caller, "GET", data + "/api/v1/query?query=up", null, null), "aps:QueryMetrics");
            denied(send(caller, "POST", data + "/api/v1/query", "query=up", "application/x-www-form-urlencoded"),
                    "aps:QueryMetrics");
            send(caller, "GET", data + "/api/v1/labels", null, null).then().statusCode(200);
            send(caller, "POST", data + "/api/v1/remote_write", "x", "application/x-protobuf").then()
                    .statusCode(200);
        } finally {
            send(admin, "DELETE", data, null, null);
        }

        verify(cortex, never()).forward(any(), anyString(), anyString(), eq("api/v1/query"), any(), any(), any());
    }

    @Test
    void aDenyOfRemoteWriteRefusesItWhateverElseAllowsIt() throws Exception {
        String workspace = createWorkspace("{}");
        String data = "/workspaces/" + workspace;
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":["
                + "{\"Effect\":\"Allow\",\"Action\":\"aps:*\",\"Resource\":\"*\"},"
                + "{\"Effect\":\"Deny\",\"Action\":\"aps:RemoteWrite\",\"Resource\":\"*\"}]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-deny-write-", "access", policy)) {
            AwsRequestSigner caller = user.signer("aps");
            denied(send(caller, "POST", data + "/api/v1/remote_write", "x", "application/x-protobuf"),
                    "aps:RemoteWrite");
            send(caller, "GET", data + "/api/v1/query?query=up", null, null).then().statusCode(200);
        } finally {
            send(admin, "DELETE", data, null, null);
        }

        verify(cortex, never()).forward(any(), anyString(), anyString(), eq("api/v1/remote_write"), any(), any(),
                any());
    }

    @Test
    void aResourceTagConditionReadsTheTagsOfTheWorkspaceTheDataPlanePathNames() throws Exception {
        String tagged = createWorkspace("{\"tags\":{\"team\":\"metrics\"}}");
        String untagged = createWorkspace("{}");
        String policy = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Action\":\"aps:QueryMetrics\",\"Resource\":\"*\","
                + "\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/team\":\"metrics\"}}}]}";
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-tag-", "access", policy)) {
            AwsRequestSigner caller = user.signer("aps");
            send(caller, "GET", "/workspaces/" + tagged + "/api/v1/query?query=up", null, null).then()
                    .statusCode(200);
            denied(send(caller, "GET", "/workspaces/" + untagged + "/api/v1/query?query=up", null, null),
                    "aps:QueryMetrics");
        } finally {
            send(admin, "DELETE", "/workspaces/" + tagged, null, null);
            send(admin, "DELETE", "/workspaces/" + untagged, null, null);
        }
    }

    /**
     * A request for one workspace that names another's tenant reads the workspace it was authorized on: the tenant
     * Cortex is sent is that workspace's, and the client's {@code X-Scope-OrgID} is not passed on.
     */
    @Test
    void aRequestNamingAnotherWorkspacesTenantReadsOnlyItsOwn() throws Exception {
        String allowed = createWorkspace("{}");
        String other = createWorkspace("{}");
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-tenant-", "access",
                allow("\"aps:QueryMetrics\"", workspaceArn(allowed)))) {
            SignedRestRequests.send(endpoint, user.signer("aps"), "GET",
                    "/workspaces/" + allowed + "/api/v1/query?query=up", null, null,
                    Map.of("X-Scope-OrgID", ACCOUNT + "_" + other)).then().statusCode(200);
        } finally {
            send(admin, "DELETE", "/workspaces/" + allowed, null, null);
            send(admin, "DELETE", "/workspaces/" + other, null, null);
        }

        verify(cortex).forward(any(), eq(ACCOUNT + "_" + allowed), eq("GET"), eq("api/v1/query"), eq("query=up"), any(),
                any());
        verify(cortex, never()).forward(any(), eq(ACCOUNT + "_" + other), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void anUnsignedRequestReachesTheDataPlaneByNeitherPath() {
        String route = "/workspaces/ws-00000000-0000-4000-8000-000000000000/api/v1/labels";
        // Sent straight to the internal prefix, it is refused before any route matches.
        given().when().get(ApsDataPlaneRouteFilter.INTERNAL_PREFIX + route)
                .then().statusCode(anyOf(equalTo(400), equalTo(403)));
        // On the public path it is not routed to the data plane at all.
        given().when().get(route).then().statusCode(not(equalTo(200)));

        verify(cortex, never()).forward(any(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    /** Refused as no operation: the path is no API's, so no action could allow it. */
    private static void unknown(Response response) {
        response.then().statusCode(403).header("X-Amzn-Errortype", equalTo("AccessDeniedException"))
                .body(containsString("not authorized to perform: Unknown"));
    }

    private String createWorkspace(String body) throws Exception {
        return send(admin, "POST", "/workspaces", body, "application/json").then().statusCode(202)
                .extract().path("workspaceId");
    }

    private String workspaceArn(String workspace) throws Exception {
        return send(admin, "GET", "/workspaces/" + workspace, null, null).then().statusCode(200)
                .extract().path("workspace.arn");
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body, String contentType)
            throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, contentType);
    }
}
