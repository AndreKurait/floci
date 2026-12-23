package io.floci.aws.services.s3;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AccountResolver;
import io.floci.aws.core.common.AwsCanonicalUserId;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamService;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.AsyncResult;
import io.vertx.core.Future;
import io.vertx.core.Handler;
import io.vertx.core.MultiMap;
import io.vertx.core.http.HttpConnection;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.http.HttpServerResponse;
import io.vertx.core.http.HttpVersion;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ContainerResponseContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.MockMakers;
import org.mockito.MockedStatic;

import javax.net.ssl.SSLSession;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.withSettings;

class S3AccessLogBufferedMergeTest {
    private static final Instant RECEIVED = Instant.parse("2026-11-12T23:59:58Z");

    @Test
    void actualSocketCompletionIsRecordedOnceWithoutReadingEntities() {
        Fixture fixture = new Fixture();
        when(fixture.wire.version()).thenReturn(HttpVersion.HTTP_2);
        fixture.filter.filter(fixture.request);
        fixture.observe("GetObject");
        fixture.observe("GetObject");
        verify(fixture.logs, never()).record(any(), any());
        when(fixture.sent.getStatusCode()).thenReturn(206);
        when(fixture.sent.bytesWritten()).thenReturn(3L);
        fixture.headers.set("Content-Length", "3").set("Content-Range", "bytes 1-3/100");
        fixture.headers.set("x-amz-request-id", "sent-id").set("x-amz-id-2", "sent-extended-id");

        fixture.finish(true);

        S3AccessLogRecord record = fixture.record();
        assertEquals(RECEIVED, record.time());
        assertEquals(206, record.status());
        assertEquals(3L, record.bytesSent());
        assertEquals(100L, record.objectSize());
        assertEquals("sent-id", record.requestId());
        assertEquals("sent-extended-id", record.hostId());
        assertEquals("GET /source/key HTTP/2.0", record.requestLine());
        assertTrue(record.totalMillis() >= 0);
        assertEquals(1, fixture.handlers.size());
        verify(fixture.response, never()).getEntity();
        verify(fixture.request, never()).getEntityStream();
    }

    @Test
    void anHttp2RequestOnATlsConnectionRecordsItsTlsVersionWhateverSchemeItNames() {
        assertEquals("TLSv1.3", tlsVersionRecordedForHttp2(false, true));
    }

    @Test
    void anHttp2RequestOnAPlainConnectionRecordsNoTlsVersionWhateverSchemeItNames() {
        assertNull(tlsVersionRecordedForHttp2(true, false));
    }

    private static String tlsVersionRecordedForHttp2(boolean namesHttps, boolean overTls) {
        Fixture fixture = new Fixture();
        HttpConnection connection = mock(HttpConnection.class);
        SSLSession session = mock(SSLSession.class);
        when(fixture.wire.version()).thenReturn(HttpVersion.HTTP_2);
        when(fixture.wire.isSSL()).thenReturn(namesHttps);
        when(fixture.wire.connection()).thenReturn(connection);
        when(connection.isSsl()).thenReturn(overTls);
        when(fixture.wire.sslSession()).thenReturn(session);
        when(session.getProtocol()).thenReturn("TLSv1.3");
        fixture.filter.filter(fixture.request);
        fixture.observe("GetObject");
        fixture.finish(true);
        return fixture.record().tlsVersion();
    }

    @Test
    void realVendoredRouteLookupRecordsAnOrdinaryObjectRequest() {
        Fixture fixture = new Fixture();
        assertEquals(Optional.of("GetObject"), IamActionRegistry.routeOperation("s3", fixture.request));
        fixture.filter.filter(fixture.request);
        fixture.filter.filter(fixture.request, fixture.response);
        fixture.finish(true);
        assertEquals("REST.GET.OBJECT", fixture.record().operation());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void boundedXmlErrorsAreReadFromStringsOrBytesWithoutConsumingStreams(boolean byteEntity) {
        Fixture fixture = new Fixture();
        String xml = "<Error><Code>AccessDenied</Code></Error>";
        when(fixture.response.getStatus()).thenReturn(403);
        when(fixture.response.getEntity()).thenReturn(byteEntity ? xml.getBytes(StandardCharsets.UTF_8) : xml);
        when(fixture.sent.getStatusCode()).thenReturn(403);
        fixture.filter.filter(fixture.request);
        fixture.observe("GetObject");
        fixture.finish(true);
        assertEquals("AccessDenied", fixture.record().errorCode());
        verify(fixture.request, never()).getEntityStream();
    }

    @Test
    void resetDoesNotProduceACompletedRecord() {
        Fixture fixture = new Fixture();
        fixture.filter.filter(fixture.request);
        fixture.observe("GetObject");
        fixture.finish(false);
        verify(fixture.logs, never()).record(any(), any());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void attributionRequiresVerifierEvidenceEvenForRefusedRequests(boolean verified) {
        Fixture fixture = new Fixture();
        when(fixture.request.getHeaderString("Authorization")).thenReturn("AWS4-HMAC-SHA256 claimed-identity");
        fixture.filter.filter(fixture.request);
        if (verified) {
            fixture.properties.put(S3HeaderSignatureFilter.VERIFIED_SIGV4_PROPERTY,
                    new S3HeaderSignatureFilter.VerifiedSigV4("123456789012"));
        }
        when(fixture.sent.getStatusCode()).thenReturn(403);
        fixture.observe("GetObject");
        fixture.finish(true);
        S3AccessLogRecord record = fixture.record();
        assertEquals(verified, record.headerVerified());
        assertEquals(verified ? AwsCanonicalUserId.forAccount("123456789012") : null, record.requester());
        assertEquals(403, record.status());
    }

    @Test
    void presignedRequestsRemainObservableWithoutRecordingCredentialsOrUserinfo() {
        Fixture fixture = new Fixture();
        String uri = "/source/key?X-Amz-Credential=123456789012&X-Amz-Signature=secret&X-Amz-Security-Token=token";
        when(fixture.wire.uri()).thenReturn(uri);
        fixture.query.putSingle("X-Amz-Credential", "123456789012/scope");
        when(fixture.request.getHeaderString("Referer")).thenReturn("https://user:password@example.test/path");
        fixture.filter.filter(fixture.request);
        fixture.properties.put(PreSignedUrlFilter.VERIFIED_PRESIGNED_PROPERTY,
                new PreSignedUrlFilter.VerifiedPresigned("123456789012"));
        fixture.observe("GetObject");
        fixture.finish(true);
        S3AccessLogRecord record = fixture.record();
        assertEquals("GET /source/key HTTP/1.1", record.requestLine());
        assertEquals("QueryString", record.authenticationType());
        assertEquals("SigV4", record.signatureVersion());
        assertEquals(AwsCanonicalUserId.forAccount("123456789012"), record.requester());
        assertNull(record.referer());
        assertFalse(record.line().contains("secret"));
        assertFalse(record.line().contains("password"));
        assertEquals(uri, fixture.wire.uri());
    }

    @ParameterizedTest
    @ValueSource(ints = {200, 403})
    void onlySuccessfulCopiesRecordTheirSource(int status) {
        Fixture fixture = new Fixture();
        S3AccessLogs.Log source = new S3AccessLogs.Log("000000000000", "us-east-1", "read", fixture.log.target());
        when(fixture.s3.accessLog("read")).thenReturn(Optional.of(source));
        when(fixture.request.getHeaderString("x-amz-copy-source")).thenReturn("/read/a+b.txt?versionId=v1");
        fixture.filter.filter(fixture.request);
        when(fixture.sent.getStatusCode()).thenReturn(status);
        fixture.observe("CopyObject");
        fixture.finish(true);
        ArgumentCaptor<S3AccessLogRecord> records = ArgumentCaptor.forClass(S3AccessLogRecord.class);
        verify(fixture.logs, times(status == 200 ? 2 : 1)).record(any(), records.capture());
        assertEquals("REST.COPY.OBJECT", records.getAllValues().getFirst().operation());
        if (status == 200) {
            S3AccessLogRecord read = records.getAllValues().get(1);
            assertEquals("read", read.bucket());
            assertEquals("REST.COPY.OBJECT_GET", read.operation());
            assertEquals("a%2Bb.txt", read.key());
            assertEquals("v1", read.versionId());
        }
    }

    @Test
    void quietBatchDeleteRecordsExactlyTheDeletedObjects() {
        Fixture fixture = new Fixture();
        fixture.filter.filter(fixture.request);
        fixture.routingProperties.put(S3AccessLogFilter.class.getName() + ".deleted", List.of(
                new S3Service.DeleteResult("a b", null, false, null),
                new S3Service.DeleteResult("folder/key", "v1", false, null)));
        fixture.observe("DeleteObjects");
        fixture.finish(true);
        ArgumentCaptor<S3AccessLogRecord> records = ArgumentCaptor.forClass(S3AccessLogRecord.class);
        verify(fixture.logs, times(2)).record(eq(fixture.log), records.capture());
        assertEquals(List.of("a%20b", "folder/key"), records.getAllValues().stream().map(S3AccessLogRecord::key).toList());
        records.getAllValues().forEach(record -> {
            assertEquals("BATCH.DELETE.OBJECT", record.operation());
            assertNull(record.bytesSent());
        });
    }

    @Test
    void responseUsesTheLoggingTargetCapturedBeforeAuthentication() {
        Fixture fixture = new Fixture();
        fixture.filter.filter(fixture.request);
        when(fixture.s3.accessLog("source")).thenReturn(Optional.empty());
        fixture.observe("GetObject");
        fixture.finish(true);
        fixture.record();
        verify(fixture.s3, times(1)).accessLog("source");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void wireEncodedKeysAndOrdinaryQueryValuesKeepTheirExactSpelling(boolean virtualHost) {
        Fixture fixture = new Fixture();
        String path = (virtualHost ? "/" : "/source/") + "caf%C3%A9+a%2fb";
        when(fixture.wire.path()).thenReturn(path);
        when(fixture.wire.uri()).thenReturn(path + "?x-note=ordinary");
        fixture.request.getUriInfo().getPathParameters().putSingle("key", "café+a/b");
        if (virtualHost) {
            fixture.properties.put(S3VirtualHostFilter.ORIGINAL_REQUEST_URI_PROPERTY,
                    URI.create("http://source.localhost" + path));
        }
        fixture.filter.filter(fixture.request);
        fixture.observe("GetObject");
        fixture.finish(true);
        S3AccessLogRecord record = fixture.record();
        assertEquals("caf%C3%A9+a%2fb", record.key());
        assertEquals("GET " + path + "?x-note=ordinary HTTP/1.1", record.requestLine());
    }

    private static final class Fixture {
        final S3Service s3 = mock(S3Service.class);
        final S3AccessLogs logs = mock(S3AccessLogs.class);
        final ContainerRequestContext request = mock(ContainerRequestContext.class);
        final ContainerResponseContext response = mock(ContainerResponseContext.class);
        final HttpServerRequest wire = mock(HttpServerRequest.class);
        final HttpServerResponse sent = mock(HttpServerResponse.class);
        final RoutingContext routing = mock(RoutingContext.class);
        final Map<String, Object> properties = new HashMap<>();
        final Map<String, Object> routingProperties = new HashMap<>();
        final MultivaluedHashMap<String, String> query = new MultivaluedHashMap<>();
        final MultiMap headers = MultiMap.caseInsensitiveMultiMap();
        final List<Handler<AsyncResult<Void>>> handlers = new ArrayList<>();
        final S3AccessLogs.Log log = new S3AccessLogs.Log("000000000000", "us-east-1", "source",
                new S3AccessLogTarget("target", "logs/", S3AccessLogTarget.KeyFormat.SIMPLE));
        final S3AccessLogFilter filter;

        Fixture() {
            CurrentVertxRequest current = mock(CurrentVertxRequest.class);
            ResourceInfo resource = mock(ResourceInfo.class);
            UriInfo uri = mock(UriInfo.class);
            EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
            when(config.services().s3().serverAccessLogsEnabled()).thenReturn(true);
            when(resource.getResourceClass()).thenAnswer(call -> S3Controller.class);
            when(current.getCurrent()).thenReturn(routing);
            when(routing.request()).thenReturn(wire);
            when(routing.response()).thenReturn(sent);
            when(routing.get(anyString())).thenAnswer(call -> routingProperties.get(call.getArgument(0)));
            MultivaluedHashMap<String, String> paths = new MultivaluedHashMap<>();
            paths.putSingle("bucket", "source");
            paths.putSingle("key", "key");
            when(uri.getPathParameters()).thenReturn(paths);
            when(uri.getRequestUri()).thenReturn(URI.create("http://localhost/source/key"));
            when(uri.getBaseUri()).thenReturn(URI.create("http://localhost/"));
            when(uri.getPath()).thenReturn("source/key");
            when(uri.getQueryParameters()).thenReturn(query);
            when(request.getUriInfo()).thenReturn(uri);
            when(request.getMethod()).thenReturn("GET");
            when(request.getHeaders()).thenReturn(new MultivaluedHashMap<>());
            when(request.getProperty(anyString())).thenAnswer(call -> properties.get(call.getArgument(0)));
            doAnswer(call -> {
                properties.put(call.getArgument(0), call.getArgument(1));
                return null;
            }).when(request).setProperty(anyString(), any());
            when(wire.uri()).thenReturn("/source/key");
            when(wire.path()).thenReturn("/source/key");
            when(wire.version()).thenReturn(HttpVersion.HTTP_1_1);
            when(wire.method()).thenReturn(HttpMethod.GET);
            when(sent.headers()).thenReturn(headers);
            when(sent.getStatusCode()).thenReturn(200);
            when(response.getStatus()).thenReturn(200);
            when(s3.accessLog("source")).thenReturn(Optional.of(log));
            doAnswer(call -> {
                handlers.add(call.getArgument(0));
                return routing;
            }).when(routing).addEndHandler(any());
            filter = new S3AccessLogFilter(s3, mock(S3AccessLogDelivery.class), logs,
                    new RegionResolver("us-east-1", "000000000000"), mock(AccountResolver.class),
                    mock(IamService.class), current, config, Clock.fixed(RECEIVED, ZoneOffset.UTC), resource);
        }

        void observe(String operation) {
            try (MockedStatic<IamActionRegistry> registry = mockStatic(IamActionRegistry.class,
                    withSettings().mockMaker(MockMakers.INLINE))) {
                registry.when(() -> IamActionRegistry.routeOperation("s3", request)).thenReturn(Optional.of(operation));
                filter.filter(request, response);
            }
        }

        void finish(boolean success) {
            assertEquals(1, handlers.size());
            handlers.getFirst().handle(success ? Future.succeededFuture() : Future.failedFuture("reset"));
        }

        S3AccessLogRecord record() {
            ArgumentCaptor<S3AccessLogRecord> record = ArgumentCaptor.forClass(S3AccessLogRecord.class);
            verify(logs).record(eq(log), record.capture());
            return record.getValue();
        }
    }
}
