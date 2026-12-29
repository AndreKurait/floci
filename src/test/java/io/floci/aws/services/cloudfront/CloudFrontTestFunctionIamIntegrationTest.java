package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.quarkus.test.junit.mockito.InjectSpy;
import io.restassured.response.Response;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.CloudFrontClientBuilder;
import software.amazon.awssdk.services.cloudfront.model.CloudFrontException;
import software.amazon.awssdk.services.cloudfront.model.CreateFunctionResponse;
import software.amazon.awssdk.services.cloudfront.model.FunctionConfig;
import software.amazon.awssdk.services.cloudfront.model.Tag;
import software.amazon.awssdk.services.cloudfront.model.Tags;
import software.amazon.awssdk.services.cloudfront.model.TestFunctionRequest;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class CloudFrontTestFunctionIamIntegrationTest {

    private static final String EVENT = "{\"request\":{\"uri\":\"/allowed\",\"headers\":{}}}";
    private static final String CODE = "function handler(event){return event.request;}";

    @RegisterExtension
    final TestAccount account = new TestAccount();

    private final CloudFrontClient root = account.client(cloudFront());
    private final IamClient iam = account.client(IamClient.builder());
    private AccessKey administrator;

    @TestHTTPResource("/")
    URI endpoint;
    @InjectSpy
    DockerCloudFrontFunctionRuntime runtime;

    @BeforeEach
    void makeAdministrator() {
        administrator = user(statement("Allow", "*", "*"));
    }

    @Test
    void absentPermissionRefusesBeforeRuntimeAdmission() {
        Owned function = create();
        AccessKey user = account.user(IamTestPolicies.EMPTY_POLICY_DOCUMENT);
        refused(client(user), function);
    }

    @Test
    void exactFunctionAllowRunsThatFunction() {
        Owned function = create();
        AccessKey user = user(statement("Allow", "cloudfront:TestFunction", function.arn()));
        allowed(client(user), function);
    }

    @Test
    void exactFunctionAllowDoesNotAuthorizeAnotherFunction() {
        answerWithoutAContainer();
        Owned allowed = create();
        Owned other = create();
        AccessKey user = user(statement("Allow", "cloudfront:TestFunction", allowed.arn()));
        allowed(client(user), allowed);
        refused(client(user), other);
    }

    @Test
    void explicitDenyOverridesABroadAllow() {
        Owned function = create();
        AccessKey user = user(statement("Allow", "cloudfront:*", "*") + ","
                + statement("Deny", "cloudfront:TestFunction", function.arn()));
        refused(client(user), function);
    }

    @Test
    void currentResourceTagsGateBothStages() {
        Owned function = create();
        tagOwner(function, "allowed");
        root.publishFunction(r -> r.name(function.name()).ifMatch(function.etag()));
        String live = root.describeFunction(r -> r.name(function.name()).stage("LIVE")).eTag();
        AccessKey user = userOfAllowedOwner(function);
        allowed(client(user), function);
        assertNull(client(user).testFunction(r -> r.name(function.name()).stage("LIVE").ifMatch(live)
                .eventObject(SdkBytes.fromUtf8String(EVENT))).testResult().functionErrorMessage());
    }

    @Test
    void currentResourceTagsAreReadAgainOnTheNextRequest() {
        answerWithoutAContainer();
        Owned function = create();
        AccessKey user = userOfAllowedOwner(function);
        tagOwner(function, "allowed");
        allowed(client(user), function);
        tagOwner(function, "denied");
        refused(client(user), function);
        root.untagResource(r -> r.resource(function.arn()).tagKeys(k -> k.items("owner")));
        refused(client(user), function);
    }

    @Test
    void aPermissionsBoundaryRemainsACeilingOnTheNewAction() {
        answerWithoutAContainer();
        Owned function = create();
        AccessKey user = user(statement("Allow", "cloudfront:*", "*"));
        String boundary = iam.createPolicy(r -> r.policyName("boundary")
                .policyDocument(policyOf(statement("Allow", "cloudfront:DescribeFunction", "*")))).policy().arn();
        iam.putUserPermissionsBoundary(r -> r.userName(user.userName()).permissionsBoundary(boundary));
        refused(client(user), function);
        iam.deleteUserPermissionsBoundary(r -> r.userName(user.userName()));
        allowed(client(user), function);
    }

    @Test
    void anIssuedStsSessionPolicyCanNarrowTheRolesFunctionPermission() {
        answerWithoutAContainer();
        Owned function = create();
        Role role = account.role(IamTestPolicies.trust(account.id(), "\"sts:AssumeRole\""),
                policyOf(statement("Allow", "cloudfront:TestFunction", function.arn())));
        StsClient sts = account.client(StsClient.builder());
        refused(client(sts.assumeRole(r -> r.roleArn(role.arn()).roleSessionName("limited")
                .policy(policyOf(statement("Allow", "cloudfront:DescribeFunction", "*")))).credentials()), function);
        allowed(client(sts.assumeRole(r -> r.roleArn(role.arn()).roleSessionName("allowed")).credentials()), function);
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "<Wrong><EventObject>e30=</EventObject></Wrong>",
            "<TestFunctionRequest><EventObject>e30=</EventObject><EventObject>e30=</EventObject></TestFunctionRequest>",
            "<TestFunctionRequest><Stage>LIVE</Stage><Stage>DEVELOPMENT</Stage><EventObject>e30=</EventObject>"
                    + "</TestFunctionRequest>",
            "<TestFunctionRequest><Other>e30=</Other></TestFunctionRequest>",
            "<TestFunctionRequest><EventObject><Nested/></EventObject></TestFunctionRequest>",
            "<TestFunctionRequest><EventObject>e30=</EventObject></TestFunctionRequest><Extra/>",
            "<TestFunctionRequest><EventObject>e30=</EventObject></TestFunctionRequest>trailing",
            "<!DOCTYPE TestFunctionRequest [<!ENTITY x SYSTEM 'file:///etc/hostname'>]>"
                    + "<TestFunctionRequest><EventObject>&x;</EventObject></TestFunctionRequest>",
            "<!DOCTYPE TestFunctionRequest [<!ENTITY x SYSTEM 'http://127.0.0.1:1/never'>]>"
                    + "<TestFunctionRequest><EventObject>&x;</EventObject></TestFunctionRequest>"
    })
    void malformedAndExternalEntityXmlNeverAdmitsAnInvocation(String body) throws Exception {
        Owned function = create();
        clearInvocations(runtime);
        Response response = send(signer(administrator, "cloudfront"), function, body, Map.of());
        assertEquals(400, response.statusCode(), response.asString());
        assertTrue(response.asString().contains("InvalidArgument"));
        verify(runtime, never()).evaluate(any(), anyString());
    }

    @Test
    void decodedEventLimitsUtf8AndTrailingJsonAreEnforcedBeforeAdmission() throws Exception {
        Owned function = create();
        for (byte[] event : List.of(new byte[] {(byte) 0xc3, (byte) 0x28}, "{}{}".getBytes(StandardCharsets.UTF_8),
                ("{\"padding\":\"" + "x".repeat(40960) + "\"}").getBytes(StandardCharsets.UTF_8))) {
            clearInvocations(runtime);
            Response response = send(signer(administrator, "cloudfront"), function, event(event), Map.of());
            assertEquals(400, response.statusCode(), response.asString());
            verify(runtime, never()).evaluate(any(), anyString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"unsigned", "wrong-service", "forged-target"})
    void actualControllerAuthenticationCannotBeReplacedByASigningScopeOrTarget(String attempt) throws Exception {
        Owned function = create();
        AccessKey user = user(statement("Allow", "lambda:*", "*"));
        clearInvocations(runtime);
        AwsRequestSigner signer = switch (attempt) {
            case "unsigned" -> null;
            case "wrong-service" -> signer(administrator, "lambda");
            default -> signer(user, "cloudfront");
        };
        Map<String, String> extra = attempt.equals("forged-target") ? Map.of("x-amz-target", "Lambda.Invoke")
                : Map.of();
        Response response = send(signer, function, event(EVENT.getBytes(StandardCharsets.UTF_8)), extra);
        assertEquals(403, response.statusCode(), response.asString());
        if (attempt.equals("forged-target")) {
            assertTrue(response.asString().contains("cloudfront:TestFunction"), response.asString());
        }
        verify(runtime, never()).evaluate(any(), anyString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"encoded-name", "matrix-name"})
    void receivingServiceGuardFollowsTheMatchedControllerThroughPathVariants(String variant) throws Exception {
        answerWithoutAContainer();
        Owned function = create();
        String name = variant.equals("encoded-name") ? "%69" + function.name().substring(1)
                : function.name() + ";owned=true";
        URI uri = endpoint.resolve("/2020-05-31/function/" + name + "/test");
        String body = event(EVENT.getBytes(StandardCharsets.UTF_8));
        clearInvocations(runtime);
        Response refused = send(signer(administrator, "lambda"), function, body, Map.of(), uri);
        assertEquals(403, refused.statusCode(), refused.asString());
        assertTrue(refused.asString().contains("SignatureDoesNotMatch"), refused.asString());
        verify(runtime, never()).evaluate(any(), anyString());
        Response allowed = send(signer(administrator, "cloudfront"), function, body, Map.of(), uri);
        assertEquals(200, allowed.statusCode(), allowed.asString());
        assertTrue(allowed.asString().contains("/allowed"), allowed.asString());
    }

    @Test
    void actualHttpTransportConditionsRemainInTheCallerEvaluation() {
        Owned function = create();
        AccessKey user = user(statement("Allow", "cloudfront:TestFunction", function.arn()) + """
                ,{"Effect":"Deny","Action":"cloudfront:TestFunction","Resource":"%s",
                  "Condition":{"Bool":{"aws:SecureTransport":"false"}}}""".formatted(function.arn()));
        refused(client(user), function);
    }

    /**
     * Has the runtime answer an admitted test as the function would, so that a test of who is refused does not depend
     * on a container for the request that is not.
     */
    private void answerWithoutAContainer() {
        doAnswer(invocation -> {
            Supplier<CloudFrontFunctionSnapshot> capture = invocation.getArgument(0);
            return new CloudFrontFunctionRuntime.Result(capture.get(),
                    new CloudFrontFunctionRuntime.Evaluation("{\"request\":{\"uri\":\"/allowed\"}}", null, List.of()));
        }).when(runtime).evaluate(any(), anyString());
    }

    private void tagOwner(Owned function, String owner) {
        root.tagResource(r -> r.resource(function.arn()).tags(Tags.builder()
                .items(Tag.builder().key("owner").value(owner).build()).build()));
    }

    /** A user who may test the function while it is tagged {@code owner=allowed}. */
    private AccessKey userOfAllowedOwner(Owned function) {
        return user("{\"Effect\":\"Allow\",\"Action\":\"cloudfront:TestFunction\",\"Resource\":\"" + function.arn()
                + "\",\"Condition\":{\"StringEquals\":{\"aws:ResourceTag/owner\":\"allowed\"}}}");
    }

    private static void allowed(CloudFrontClient caller, Owned function) {
        assertTrue(caller.testFunction(function.test()).testResult().functionOutput().contains("/allowed"));
    }

    private void refused(CloudFrontClient caller, Owned function) {
        clearInvocations(runtime);
        CloudFrontException error = assertThrows(CloudFrontException.class, () -> caller.testFunction(function.test()));
        assertEquals(403, error.statusCode());
        assertTrue(error.getMessage().contains("cloudfront:TestFunction"), error.getMessage());
        verify(runtime, never()).evaluate(any(), anyString());
    }

    private AccessKey user(String statements) {
        return account.user(policyOf(statements));
    }

    private static AwsRequestSigner signer(AccessKey user, String service) {
        return AwsRequestSigner.signedAs(user.accessKeyId(), user.secretAccessKey(), service);
    }

    private CloudFrontClient client(AccessKey user) {
        return account.client(cloudFront(), user);
    }

    private CloudFrontClient client(Credentials session) {
        return account.client(cloudFront(), session);
    }

    private static CloudFrontClientBuilder cloudFront() {
        return CloudFrontClient.builder().overrideConfiguration(c -> c.apiCallTimeout(Duration.ofSeconds(45)));
    }

    /** The body of a test with {@code event}. */
    private static String event(byte[] event) {
        return "<TestFunctionRequest><EventObject>" + Base64.getEncoder().encodeToString(event)
                + "</EventObject></TestFunctionRequest>";
    }

    private Owned create() {
        String name = "iam-test-" + UUID.randomUUID().toString().replace("-", "");
        CreateFunctionResponse created = root.createFunction(r -> r.name(name)
                .functionCode(SdkBytes.fromUtf8String(CODE))
                .functionConfig(FunctionConfig.builder().comment(name).runtime("cloudfront-js-2.0").build()));
        return new Owned(name, created.eTag(), created.functionSummary().functionMetadata().functionARN());
    }

    private Response send(AwsRequestSigner signer, Owned function, String body, Map<String, String> extra)
            throws Exception {
        URI uri = endpoint.resolve("/2020-05-31/function/" + function.name() + "/test");
        return send(signer, function, body, extra, uri);
    }

    private Response send(AwsRequestSigner signer, Owned function, String body, Map<String, String> extra, URI uri)
            throws Exception {
        Map<String, String> headers = new LinkedHashMap<>(extra);
        headers.put("if-match", function.etag());
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        RequestSpecification request = given().urlEncodingEnabled(false).headers(headers)
                .contentType("application/xml");
        if (signer != null) {
            request.headers(signer.headersFor("POST", uri, headers, bytes));
        }
        return request.body(bytes).post(uri);
    }

    private record Owned(String name, String etag, String arn) {
        TestFunctionRequest test() {
            return TestFunctionRequest.builder().name(name).ifMatch(etag)
                    .eventObject(SdkBytes.fromUtf8String(EVENT)).build();
        }
    }
}
