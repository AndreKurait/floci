package io.floci.aws.core.common;

import com.sun.net.httpserver.HttpServer;
import io.floci.aws.config.TlsProxyServer;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.ParallelLocks;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.InOrder;
import software.amazon.awssdk.awscore.internal.AwsErrorCode;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ResourceLock(ParallelLocks.PORTS)
class SdkActionCallerTest {

    private static final String ACCOUNT = "111111111111";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/path/Scheduler";
    private static final SdkActionCaller.Caller CALLER = new SdkActionCaller.Caller(ROLE, "session",
            "222222222222");

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final IamService iam = mock(IamService.class);
    // Quarkus and the JDK test server share the HttpServer simple name.
    private final io.quarkus.vertx.http.HttpServer listener = mock(io.quarkus.vertx.http.HttpServer.class);
    private final TlsProxyServer proxy = mock(TlsProxyServer.class);
    private final SdkActionCaller actions = new SdkActionCaller(iam, listener, proxy, mapper);
    private final AtomicReference<String> target = new AtomicReference<>();
    private final AtomicReference<String> authorization = new AtomicReference<>();
    private HttpServer server;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            target.set(exchange.getRequestHeaders().getFirst("x-amz-target"));
            authorization.set(exchange.getRequestHeaders().getFirst("Authorization"));
            byte[] answer = "{\"ConsumedCapacity\":{\"TableName\":\"t\"}}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, answer.length);
            exchange.getResponseBody().write(answer);
            exchange.close();
        });
        server.start();
        when(iam.findRole(ACCOUNT, "Scheduler")).thenReturn(Optional.empty());
        // Nothing listens there: with TLS on, only the proxy may connect to the listener itself.
        when(listener.getLocalBaseUri()).thenReturn(URI.create("http://127.0.0.1:1"));
    }

    @AfterEach
    void stopServer() {
        actions.close();
        server.stop(0);
    }

    // Catches: a call sent to the listener past the proxy, which it takes no connection from but the proxy's with TLS
    // on, or a session of the role that outlives the call.
    @Test
    void aCallGoesThroughTheProxyAsASessionOfTheRoleThatEndsWithIt() {
        when(proxy.localApiEndpoint(URI.create("http://127.0.0.1:1")))
                .thenReturn(URI.create("http://127.0.0.1:" + server.getAddress().getPort()));

        assertEquals("t", actions.call("dynamodb", "putItem", mapper.readTree("{\"TableName\":\"t\"}"), "eu-west-1",
                CALLER).path("ConsumedCapacity").path("TableName").stringValue());

        assertEquals("DynamoDB_20120810.PutItem", target.get());
        assertTrue(authorization.get().contains("/eu-west-1/dynamodb/aws4_request"), authorization.get());
        InOrder session = inOrder(iam);
        session.verify(iam).registerSession(anyString(), anyString(), anyString(), eq(ROLE), any(), isNull(),
                eq(ACCOUNT), eq("session"), eq("Scheduler:session"));
        session.verify(iam).registerServiceCallSession(anyString(), eq("222222222222"));
        session.verify(iam).unregisterSession(eq(ACCOUNT), anyString());
    }

    // Catches: a call made, or a session of the role opened, before the listener takes one.
    @Test
    void aCallBeforeTheListenerIsReadyIsRefusedWithoutASession() {
        AwsException refused = assertThrows(AwsException.class, () -> actions.call("dynamodb", "putItem",
                mapper.createObjectNode(), "eu-west-1", CALLER));

        assertEquals("ServiceUnavailable", refused.getErrorCode());
        assertEquals(503, refused.getHttpStatus());
        verify(iam, never()).registerSession(any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    private static String sdkMessage(String service, String code, String message) {
        return new SdkActionCaller.ServiceException(service, code, message, 404, "r", "x").sdkMessage();
    }

    @Test
    void theErrorOfAService_isWordedAsTheSdkWordsIt() {
        assertEquals("No table (Service: DynamoDb, Status Code: 404, Request ID: r) (SDK Attempt Count: 1)",
                sdkMessage("dynamodb", "ResourceNotFoundException", "No table"));
        assertEquals("No stream (Service: Kinesis, Status Code: 404, Request ID: r, Extended Request ID: x) "
                + "(SDK Attempt Count: 1)", sdkMessage("kinesis", "ResourceNotFoundException", "No stream"));
        assertEquals("Service returned error code ResourceNotFound (Service: CloudWatch, Status Code: 404, "
                + "Request ID: r) (SDK Attempt Count: 1)", sdkMessage("cloudwatch", "ResourceNotFound", ""));
    }

    @ParameterizedTest
    @CsvSource({
            "kms, NotFoundException, Kms.NotFoundException", "ssm, ParameterNotFound, Ssm.ParameterNotFoundException",
            "sqs, QueueDoesNotExist, Sqs.QueueDoesNotExistException", "kms, ValidationException, Kms.KmsException",
            "dynamodb, ValidationException, DynamoDb.DynamoDbException",
            "ssm, AccessDeniedException, Ssm.AccessDeniedException", "kms, AccessDeniedException, Kms.KmsException"
    })
    void anError_isNamedAsTheExceptionOfTheSdk(String service, String code, String expected) {
        assertEquals(expected,
                new SdkActionCaller.ServiceException(service, code, "m", 400, "r", null).exceptionName());
    }

    @Test
    void anErrorWithoutAnExtendedRequestId_doesNotNameOne() {
        assertEquals("m (Service: Kinesis, Status Code: 400, Request ID: r) (SDK Attempt Count: 1)",
                new SdkActionCaller.ServiceException("kinesis", "X", "m", 400, "r", null).sdkMessage());
    }

    @Test
    void anActionOfAJsonProtocol_answers() {
        assertTrue(SdkActionCaller.answers("sqs", "listQueues"));
        assertFalse(SdkActionCaller.answers("sqs", "nope"));
        assertFalse(SdkActionCaller.answers("kinesis", "subscribeToShard"));
        assertFalse(SdkActionCaller.answers("iam", "getRole"));
    }

    @Test
    void theThrottlingCodes_areThoseOfTheSdk() {
        JsonNode codes = VendoredResources.read("aws/eventbridgev2-universal-targets.json", "universal target index",
                input -> JacksonConfig.jsonMapper().readTree(input)).path("throttlingCodes");

        assertEquals(AwsErrorCode.THROTTLING_ERROR_CODES,
                codes.valueStream().map(JsonNode::stringValue).collect(Collectors.toSet()));
    }

    @ParameterizedTest
    @CsvSource({"TooManyRequestsException, 429, true", "Anything, 429, true", "ThrottlingException, 400, true",
            "RequestLimitExceeded, 503, true", "ServiceUnavailable, 503, false", "LimitExceededException, 400, false"})
    void aThrottledCall_isToldByItsStatusOrItsCode(String code, int status, boolean throttled) {
        assertEquals(throttled, new SdkActionCaller.ServiceException("ec2", code, "", status, "r", "x").isThrottling());
    }

    @Test
    void anActionOfAServiceWithAModel_isSupported() {
        assertTrue(SdkActionCaller.supports("sqs", "sendMessage"));
        assertFalse(SdkActionCaller.supports("sqs", "nope"));
        assertFalse(SdkActionCaller.supports("appflow", "startFlow"));
    }
}
