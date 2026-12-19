package io.floci.aws.services.aps;

import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;

import java.net.URI;
import java.util.List;

import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.anyOf;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * With IAM enforcement on, the Prometheus-compatible APIs are refused: their IAM actions are not checked yet, and
 * nothing is served unchecked while enforcement is on. The control plane, whose actions are checked, still answers.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class ApsDataPlaneIamEnforcementIntegrationTest {

    private final AwsRequestSigner admin = AwsRequestSigner.signedAs("test", "test", "aps");

    @TestHTTPResource("/")
    URI endpoint;

    @InjectMock
    CortexSidecarClient cortex;

    @Test
    void theDataPlaneIsRefusedWhateverTheCallersPoliciesAllow() throws Exception {
        String workspace = SignedRestRequests.send(endpoint, admin, "POST", "/workspaces", "{}", "application/json")
                .then().statusCode(202).extract().path("workspaceId");
        String data = "/workspaces/" + workspace;
        try (SignedIamUsers.User user = SignedIamUsers.createUser(endpoint, "aps-data-", "access",
                allow("\"aps:*\"", "*"))) {
            SignedRestRequests.send(endpoint, admin, "GET", data + "/api/v1/labels", null, null)
                    .then().statusCode(403).header("X-Amzn-Errortype", equalTo("AccessDeniedException"));
            for (AwsRequestSigner signer : List.of(admin, user.signer("aps"))) {
                SignedRestRequests.send(endpoint, signer, "GET", data + "/api/v1/query?query=up", null, null)
                        .then().statusCode(403);
                SignedRestRequests.send(endpoint, signer, "POST", data + "/api/v1/remote_write", "x",
                        "application/x-protobuf").then().statusCode(403);
            }
            SignedRestRequests.send(endpoint, admin, "GET", data, null, null).then().statusCode(200);
        } finally {
            SignedRestRequests.send(endpoint, admin, "DELETE", data, null, null);
        }

        verify(cortex, never()).forward(anyString(), anyString(), anyString(), any(), any(), any());
    }

    @Test
    void anUnsignedRequestReachesTheDataPlaneByNeitherPath() {
        String route = "/workspaces/ws-00000000-0000-4000-8000-000000000000/api/v1/labels";
        // Sent straight to the internal prefix, it is refused before any route matches.
        given().when().get(ApsDataPlaneRouteFilter.INTERNAL_PREFIX + route)
                .then().statusCode(anyOf(equalTo(400), equalTo(403)));
        // On the public path it is not routed to the data plane at all.
        given().when().get(route).then().statusCode(not(equalTo(200)));

        verify(cortex, never()).forward(anyString(), anyString(), anyString(), any(), any(), any());
    }
}
