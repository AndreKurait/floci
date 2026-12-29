package io.floci.aws.services.aps;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestScopes;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.AccessKey;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.floci.aws.testing.SignedRestRequests;
import io.floci.aws.testing.TestAccounts;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.InjectMock;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import jakarta.inject.Inject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.io.ByteArrayInputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.IamTestPolicies.EMPTY_POLICY_DOCUMENT;
import static io.floci.aws.testing.IamTestPolicies.allow;
import static io.floci.aws.testing.SignedRestRequests.denied;
import static org.hamcrest.Matchers.containsString;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * With IAM enforcement on, an AMP workspace's resource policy shares its Prometheus-compatible APIs, and those alone,
 * with the principals it names: "Only Prometheus-compatible APIs can be used for workspace sharing. You can add
 * non-Prometheus-compatible APIs to the policy, but they will be ignored" (AMP API Reference, PutResourcePolicy). A
 * caller of another account reaches a workspace's API only when the caller's own policies allow it and the
 * workspace's policy grants it to the caller, and then reaches the workspace owner's tenant alone; any other request,
 * the control plane's among them, is decided and served in the caller's own account.
 */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class ApsWorkspaceSharingIamIntegrationTest {

    private static final String DATA_PLANE = "[\"aps:RemoteWrite\",\"aps:QueryMetrics\"]";

    @TestHTTPResource("/")
    URI endpoint;

    @Inject
    IamService iam;

    @InjectMock
    CortexSidecarClient cortex;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String owner = TestAccounts.randomId();
    private final String caller = TestAccounts.randomId();

    @BeforeEach
    void cortexAnswers() {
        when(cortex.forward(any(), anyString(), anyString(), anyString(), any(), any(), any())).thenAnswer(invocation ->
                new CortexSidecarClient.Reply(200, Map.of("Content-Type", List.of("application/json")),
                        new ByteArrayInputStream("{\"status\":\"success\"}".getBytes(StandardCharsets.UTF_8))));
    }

    @Test
    void aSharedApiIsReachedFromTheOtherAccountInTheOwnersTenantAloneWhateverTenantItNames() throws Exception {
        AwsRequestSigner ownerAdmin = user(owner, "owner-admin", allow("\"aps:*\"", "*"));
        String workspace = workspace(ownerAdmin);
        share(ownerAdmin, workspace, root(caller), DATA_PLANE);
        AwsRequestSigner callerAdmin = user(caller, "caller-admin", allow("\"aps:*\"", "*"));
        String own = workspace(callerAdmin);

        send(callerAdmin, "POST", data(workspace, "remote_write"), "x", "application/x-protobuf",
                Map.of("X-Scope-OrgID", ApsService.tenant(caller, own))).then().statusCode(200);
        send(callerAdmin, "GET", data(workspace, "query?query=up"), null, null, Map.of()).then().statusCode(200);

        verify(cortex).forward(any(), eq(ApsService.tenant(owner, workspace)), eq("POST"), eq("api/v1/remote_write"),
                any(), any(), any());
        verify(cortex).forward(any(), eq(ApsService.tenant(owner, workspace)), eq("GET"), eq("api/v1/query"),
                eq("query=up"), any(), any());
        // The caller's own tenant, and its workspace of the same API, are never sent the owner's requests.
        verify(cortex, never()).forward(any(), eq(ApsService.tenant(caller, own)), anyString(), anyString(), any(),
                any(), any());
        verify(cortex, never()).forward(any(), eq(ApsService.tenant(caller, workspace)), anyString(), anyString(),
                any(), any(), any());
    }

    @Test
    void withNoPolicyAnotherAccountsCallerIsRefusedOnTheOwnersWorkspace() throws Exception {
        String workspace = workspace(user(owner, "owner-admin", allow("\"aps:*\"", "*")));
        AwsRequestSigner callerAdmin = user(caller, "caller-admin", allow("\"aps:*\"", "*"));

        Response refused = send(callerAdmin, "POST", data(workspace, "remote_write"), "x", "application/x-protobuf",
                Map.of());
        denied(refused, "aps:RemoteWrite");
        refused.then().body(containsString(workspaceArn(owner, workspace)));
        verifyNoForward();
    }

    @Test
    void aPolicyForAnotherAccountOrAnotherApiSharesNothingWithTheCaller() throws Exception {
        AwsRequestSigner ownerAdmin = user(owner, "owner-admin", allow("\"aps:*\"", "*"));
        String workspace = workspace(ownerAdmin);
        AwsRequestSigner callerAdmin = user(caller, "caller-admin", allow("\"aps:*\"", "*"));

        share(ownerAdmin, workspace, root(TestAccounts.randomId()), DATA_PLANE);
        denied(send(callerAdmin, "POST", data(workspace, "remote_write"), "x", "application/x-protobuf", Map.of()),
                "aps:RemoteWrite");
        verifyNoForward();

        share(ownerAdmin, workspace, root(caller), "\"aps:QueryMetrics\"");
        denied(send(callerAdmin, "POST", data(workspace, "remote_write"), "x", "application/x-protobuf", Map.of()),
                "aps:RemoteWrite");
        send(callerAdmin, "GET", data(workspace, "query?query=up"), null, null, Map.of()).then().statusCode(200);
        verify(cortex, never()).forward(any(), anyString(), anyString(), eq("api/v1/remote_write"), any(), any(),
                any());
    }

    @Test
    void theCallersOwnPoliciesMustAllowWhatThePolicySharesAndTheirDenyRefusesIt() throws Exception {
        AwsRequestSigner ownerAdmin = user(owner, "owner-admin", allow("\"aps:*\"", "*"));
        String workspace = workspace(ownerAdmin);
        share(ownerAdmin, workspace, root(caller), DATA_PLANE);

        AwsRequestSigner unpermitted = user(caller, "caller-unpermitted", EMPTY_POLICY_DOCUMENT);
        denied(send(unpermitted, "GET", data(workspace, "query?query=up"), null, null, Map.of()), "aps:QueryMetrics");

        AwsRequestSigner denying = user(caller, "caller-denying", """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"aps:*","Resource":"*"},
                {"Effect":"Deny","Action":"aps:QueryMetrics","Resource":"%s"}]}"""
                .formatted(workspaceArn(owner, workspace)));
        denied(send(denying, "GET", data(workspace, "query?query=up"), null, null, Map.of()), "aps:QueryMetrics");
        verifyNoForward();
    }

    /**
     * A shared request is decided on the owner's workspace, so the caller's own Deny on a tag of it reads that
     * workspace's tags and refuses it there, while the same request to an untagged one the policy shares is allowed.
     */
    @Test
    void theCallersDenyOnATagOfTheWorkspaceReadsTheOwnersTags() throws Exception {
        AwsRequestSigner ownerAdmin = user(owner, "owner-admin", allow("\"aps:*\"", "*"));
        String prod = workspace(ownerAdmin, "{\"tags\":{\"env\":\"prod\"}}");
        String untagged = workspace(ownerAdmin);
        share(ownerAdmin, prod, root(caller), DATA_PLANE);
        share(ownerAdmin, untagged, root(caller), DATA_PLANE);
        AwsRequestSigner guarded = user(caller, "caller-guarded", """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Allow","Action":"aps:RemoteWrite","Resource":"*"},
                {"Effect":"Deny","Action":"aps:*","Resource":"*",
                "Condition":{"StringEquals":{"aws:ResourceTag/env":"prod"}}}]}""");

        denied(send(guarded, "POST", data(prod, "remote_write"), "x", "application/x-protobuf", Map.of()),
                "aps:RemoteWrite");
        send(guarded, "POST", data(untagged, "remote_write"), "x", "application/x-protobuf", Map.of()).then()
                .statusCode(200);

        verify(cortex).forward(any(), eq(ApsService.tenant(owner, untagged)), eq("POST"), eq("api/v1/remote_write"),
                any(), any(), any());
        verify(cortex, never()).forward(any(), eq(ApsService.tenant(owner, prod)), anyString(), anyString(), any(),
                any(), any());
    }

    /** "You can add non-Prometheus-compatible APIs to the policy, but they will be ignored." */
    @Test
    void theControlPlaneIsNeverSharedNorServedFromAnotherAccount() throws Exception {
        AwsRequestSigner ownerAdmin = user(owner, "owner-admin", allow("\"aps:*\"", "*"));
        String workspace = workspace(ownerAdmin);
        share(ownerAdmin, workspace, root(caller), "\"aps:*\"");
        AwsRequestSigner callerAdmin = user(caller, "caller-admin", allow("\"aps:*\"", "*"));

        send(callerAdmin, "GET", "/workspaces/" + workspace, null, null, Map.of()).then().statusCode(404);
        send(callerAdmin, "GET", "/workspaces/" + workspace + "/policy", null, null, Map.of()).then()
                .statusCode(404);
        send(callerAdmin, "POST", "/workspaces/" + workspace + "/rulegroupsnamespaces",
                "{\"name\":\"rules\",\"data\":\"Z3JvdXBzOiBbXQo=\"}", "application/json", Map.of()).then()
                .statusCode(404);
        send(callerAdmin, "DELETE", "/workspaces/" + workspace, null, null, Map.of()).then().statusCode(404);

        send(ownerAdmin, "GET", "/workspaces/" + workspace, null, null, Map.of()).then().statusCode(200);
        send(ownerAdmin, "GET", "/workspaces/" + workspace + "/rulegroupsnamespaces", null, null, Map.of()).then()
                .statusCode(200).body(containsString("\"ruleGroupsNamespaces\":[]"));
    }

    /** Within the owner's own account the policy is read as any resource policy is: its Deny refuses, its Allow lets in. */
    @Test
    void theWorkspacesPolicyDeniesAndAllowsCallersOfItsOwnAccount() throws Exception {
        AwsRequestSigner ownerAdmin = user(owner, "owner-admin", allow("\"aps:*\"", "*"));
        String workspace = workspace(ownerAdmin);
        AwsRequestSigner reader = user(owner, "reader", allow("\"aps:QueryMetrics\"", "*"));
        AwsRequestSigner named = user(owner, "named", EMPTY_POLICY_DOCUMENT);
        put(ownerAdmin, workspace, """
                {"Version":"2012-10-17","Statement":[
                {"Effect":"Deny","Principal":{"AWS":"arn:aws:iam::%1$s:user/reader"},"Action":"aps:QueryMetrics"},
                {"Effect":"Allow","Principal":{"AWS":"arn:aws:iam::%1$s:user/named"},"Action":"aps:QueryMetrics"}]}"""
                .formatted(owner));

        denied(send(reader, "GET", data(workspace, "query?query=up"), null, null, Map.of()), "aps:QueryMetrics");
        send(named, "GET", data(workspace, "query?query=up"), null, null, Map.of()).then().statusCode(200);
        verify(cortex).forward(any(), eq(ApsService.tenant(owner, workspace)), eq("GET"), eq("api/v1/query"),
                eq("query=up"), any(), any());
    }

    /**
     * A policy names a user by its unique ID once it is saved: "The policy no longer applies, even if you recreate the
     * user" (IAM User Guide, "AWS JSON policy elements: Principal").
     */
    @Test
    void aUserMadeAgainUnderItsNameIsNotGrantedWhatThePolicyGrantedTheOneBefore() throws Exception {
        AwsRequestSigner ownerAdmin = user(owner, "owner-admin", allow("\"aps:*\"", "*"));
        String workspace = workspace(ownerAdmin);
        String principal = "arn:aws:iam::" + owner + ":user/named";
        String id = RequestScopes.callAs(owner, () -> iam.createUser("named", "/")).getUserId();
        share(ownerAdmin, workspace, principal, "\"aps:QueryMetrics\"");

        RequestScopes.runAs(owner, () -> iam.deleteUser("named"));
        AwsRequestSigner again = user(owner, "named", EMPTY_POLICY_DOCUMENT);

        send(ownerAdmin, "GET", "/workspaces/" + workspace + "/policy", null, null, Map.of()).then().statusCode(200)
                .body(containsString(id));
        denied(send(again, "GET", data(workspace, "query?query=up"), null, null, Map.of()), "aps:QueryMetrics");
        share(ownerAdmin, workspace, principal, "\"aps:QueryMetrics\"");
        send(again, "GET", data(workspace, "query?query=up"), null, null, Map.of()).then().statusCode(200);
    }

    @Test
    void anIdNoAccountHoldsIsNotFound() throws Exception {
        AwsRequestSigner callerAdmin = user(caller, "caller-admin", allow("\"aps:*\"", "*"));

        send(callerAdmin, "GET", data("ws-00000000-0000-4000-8000-000000000000", "query?query=up"), null, null,
                Map.of()).then().statusCode(404);
        verifyNoForward();
    }

    private void verifyNoForward() {
        verify(cortex, never()).forward(any(), anyString(), anyString(), anyString(), any(), any(), any());
    }

    /** A user of {@code account} with the inline policy {@code policy}, removed after the test, signing for AMP. */
    private AwsRequestSigner user(String account, String name, String policy) {
        AccessKey key = SignedIamUsers.createUser(iam, cleanup, account, name, "access", policy);
        return AwsRequestSigner.signedAs(key.getAccessKeyId(), key.getSecretAccessKey(), "aps");
    }

    /** A workspace {@code admin} creates, deleted after the test. */
    private String workspace(AwsRequestSigner admin) throws Exception {
        return workspace(admin, "{}");
    }

    /** A workspace {@code admin} creates with {@code body}, deleted after the test. */
    private String workspace(AwsRequestSigner admin, String body) throws Exception {
        String id = send(admin, "POST", "/workspaces", body, "application/json", Map.of()).then().statusCode(202)
                .extract().path("workspaceId");
        cleanup.register(() -> {
            try {
                send(admin, "DELETE", "/workspaces/" + id, null, null, Map.of());
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        return id;
    }

    /** Puts a policy on the workspace allowing {@code principal} the {@code actions}, naming no Resource. */
    private void share(AwsRequestSigner admin, String workspace, String principal, String actions) throws Exception {
        put(admin, workspace, "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\""
                + principal + "\"},\"Action\":" + actions + "}]}");
    }

    private void put(AwsRequestSigner admin, String workspace, String policy) throws Exception {
        String body = JacksonConfig.jsonMapper().writeValueAsString(Map.of("policyDocument", policy));
        send(admin, "PUT", "/workspaces/" + workspace + "/policy", body, "application/json", Map.of()).then()
                .statusCode(202);
    }

    private static String root(String account) {
        return "arn:aws:iam::" + account + ":root";
    }

    private static String workspaceArn(String account, String workspace) {
        return "arn:aws:aps:us-east-1:" + account + ":workspace/" + workspace;
    }

    private static String data(String workspace, String api) {
        return "/workspaces/" + workspace + "/api/v1/" + api;
    }

    private Response send(AwsRequestSigner signer, String method, String path, String body, String contentType,
                          Map<String, String> headers) throws Exception {
        return SignedRestRequests.send(endpoint, signer, method, path, body, contentType, headers);
    }
}
