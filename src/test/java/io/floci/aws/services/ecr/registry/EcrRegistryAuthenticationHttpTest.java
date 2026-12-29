package io.floci.aws.services.ecr.registry;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ecr.EcrService;
import io.floci.aws.services.ecr.model.Repository;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.testing.ClientAnswers;
import io.floci.aws.testing.ParallelLocks;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientRequest;
import io.vertx.core.http.HttpClientResponse;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpServer;
import io.vertx.core.http.RequestOptions;
import io.vertx.ext.web.Router;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.ObjectMapper;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class EcrRegistryAuthenticationHttpTest {
    private Vertx vertx;
    private HttpServer frontend;
    private EcrRegistryManager manager;
    private EcrRegistryAuthorization auth;
    private EmulatorConfig config;
    private IamService iam;
    private final AtomicInteger backendRequests = new AtomicInteger();
    private final AtomicReference<String> forwardedAuthorization = new AtomicReference<>();
    private final AtomicReference<String> forwardedUri = new AtomicReference<>();
    private final AtomicReference<String> forwardedContentType = new AtomicReference<>();
    private final AtomicReference<String> forwardedBody = new AtomicReference<>();
    private static final String ALLOW = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"ecr:*\",\"Resource\":\"*\"}}";

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        HttpServer backend = vertx.createHttpServer().requestHandler(r -> {
            backendRequests.incrementAndGet();
            forwardedAuthorization.set(r.getHeader("Authorization"));
            forwardedUri.set(r.uri());
            forwardedContentType.set(String.join(",", r.headers().getAll("Content-Type")));
            r.body().onSuccess(body -> {
                forwardedBody.set(body.toString());
                r.response().setStatusCode(200).end("{}");
            });
        }).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
        manager = mock(EcrRegistryManager.class);
        when(manager.tryAcquireWriteAdmission()).thenReturn(true);
        when(manager.isCatalogReconciled()).thenReturn(true);
        when(manager.httpClient()).thenReturn(RegistryHttpClient.withoutCredential("http://127.0.0.1:" + backend.actualPort()));
        config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().ecr().enabled()).thenReturn(true);
        when(config.services().ecr().uriStyle()).thenReturn("hostname");
        when(config.services().iam().enforcementEnabled()).thenReturn(true);
        when(config.defaultAccountId()).thenReturn("111111111111");
        RequestContext request = mock(RequestContext.class);
        when(request.getAccessKeyId()).thenReturn("ISSUED");
        when(request.isSignatureVerifiedFor("ISSUED")).thenReturn(true);
        iam = mock(IamService.class);
        String arn = "arn:aws:iam::111111111111:user/publisher";
        when(iam.resolveCallerArns("ISSUED")).thenReturn(Optional.of(new IamService.CallerArns(
                arn, arn, "User", "AIDAISSUED", "publisher", false, Map.of())));
        when(iam.resolveCallerContext("ISSUED")).thenReturn(CallerContext.of(List.of(ALLOW)));
        when(iam.resolveCallerContext(eq("ISSUED"), any())).thenReturn(CallerContext.of(List.of(ALLOW)));
        auth = new EcrRegistryAuthorization(AccountAwareStorageBackend.inMemory("111111111111"),
                iam, new IamPolicyEvaluator(JacksonConfig.jsonMapper()), request, config, Clock.systemUTC());
        EcrService ecr = mock(EcrService.class);
        when(ecr.registryRepositoryName(anyString(), anyString(), anyString())).thenAnswer(call ->
                call.getArgument(1) + "/" + call.getArgument(2) + "/" + call.getArgument(0));
        when(ecr.tryLockRepositoryWrites(anyString())).thenReturn(true);
        when(ecr.registryRepository(anyString(), anyString(), anyString())).thenAnswer(call -> {
            Repository repository = new Repository();
            repository.setRepositoryName(call.getArgument(0));
            return Optional.of(repository);
        });
        EcrRegistryDataPlane plane = new EcrRegistryDataPlane(manager, ecr, config, vertx);
        plane.authorization = auth;
        Router router = Router.router(vertx);
        plane.register(router);
        frontend = vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1")
                .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    @AfterEach
    void close() throws Exception {
        vertx.close().toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
    }

    private int request(HttpMethod method, String path, String token) throws Exception {
        return request(method, path, token, "us-east-1");
    }

    private int request(HttpMethod method, String path, String token, String region) throws Exception {
        return requestToHost(method, path, token, "111111111111.dkr.ecr." + region + ".localhost:4566");
    }

    private int requestToHost(HttpMethod method, String path, String token, String host) throws Exception {
        return requestWithContentTypes(method, path, token, host, List.of(), "");
    }

    private int requestToHost(HttpMethod method, String path, String token, String host,
                              String contentType, String body) throws Exception {
        return requestWithContentTypes(method, path, token, host,
                contentType == null ? List.of() : List.of(contentType), body);
    }

    /** Sends {@code contentTypes} as one Content-Type header each, every second one spelled in lower case. */
    private int requestWithContentTypes(HttpMethod method, String path, String token, String host,
                                        List<String> contentTypes, String body) throws Exception {
        HttpClient client = vertx.createHttpClient();
        try {
            HttpClientRequest req = client.request(new RequestOptions().setHost("127.0.0.1").setPort(frontend.actualPort())
                    .setMethod(method).setURI(path)).toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            req.putHeader("Host", host);
            if (token != null) {
                req.putHeader("Authorization", token);
            }
            for (int i = 0; i < contentTypes.size(); i++) {
                req.headers().add(i % 2 == 0 ? "Content-Type" : "content-type", contentTypes.get(i));
            }
            HttpClientResponse response = ClientAnswers.answer(req, Buffer.buffer(body),
                            answered -> answered.body().map(ignored -> answered))
                    .toCompletionStage().toCompletableFuture().get(5, TimeUnit.SECONDS);
            if (response.statusCode() == 401) {
                assertTrue(response.getHeader("WWW-Authenticate").startsWith("Basic "));
            }
            return response.statusCode();
        } finally {
            client.close();
        }
    }

    @Test
    void anonymousAndWrongTokenCannotStartRegistryOrForwardBodies() throws Exception {
        assertEquals(401, request(HttpMethod.GET, "/v2/", null));
        assertEquals(401, request(HttpMethod.PUT, "/v2/app/manifests/latest", "Basic QVdTOmZsb2Np"));
        assertEquals(0, backendRequests.get());
        verifyNoInteractions(manager);
    }

    @Test
    void malformedQueryNamesRetainTheLoginChallenge() throws Exception {
        for (String name : List.of("%zz", "%", "%2")) {
            assertEquals(401, requestToHost(HttpMethod.GET, "/v2/?" + name + "=1", null, "localhost:4566"));
        }
        assertEquals(0, backendRequests.get());
        verifyNoInteractions(manager);
    }

    @Test
    void malformedNamespaceValuesRetainTheLoginChallenge() throws Exception {
        for (String value : List.of("%zz", "%", "%2")) {
            assertEquals(401, requestToHost(HttpMethod.GET, "/v2/?ns=" + value, null, "localhost:4566"));
        }
        assertEquals(0, backendRequests.get());
        verifyNoInteractions(manager);
    }

    @Test
    void malformedQueryNamesDoNotBreakIamOffRequests() throws Exception {
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        for (String name : List.of("%zz", "%", "%2")) {
            assertEquals(200, requestToHost(HttpMethod.GET, "/v2/?" + name + "=1", null, "localhost:4566"));
        }
        assertEquals(3, backendRequests.get());
    }

    @Test
    void malformedMountQueryNamesDoNotBreakAuthorizedUploads() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        for (String name : List.of("%zz", "%", "%2")) {
            assertEquals(200, request(HttpMethod.POST,
                    "/v2/app/blobs/uploads/?" + name + "=1&from=source&mount=sha256%3Aabc", token));
            assertEquals("/v2/111111111111/us-east-1/app/blobs/uploads/"
                    + "?from=111111111111%2Fus-east-1%2Fsource&mount=sha256%3Aabc", forwardedUri.get());
        }
        assertEquals(3, backendRequests.get());
        assertNull(forwardedAuthorization.get());
    }

    @Test
    void encodedNamespaceNameStillSelectsTheRegistry() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        assertEquals(200, requestToHost(HttpMethod.GET,
                "/v2/app/manifests/latest?%6es=111111111111.dkr.ecr.us-east-1.localhost",
                token, "localhost:4566"));
        assertEquals(1, backendRequests.get());
        assertNull(forwardedAuthorization.get());
    }

    @Test
    void encodedMountNamesStillUseTheAuthorizedStorageNamespace() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        assertEquals(200, request(HttpMethod.POST,
                "/v2/app/blobs/uploads/?%66rom=source&%6dount=sha256%3Aabc", token));
        assertEquals("/v2/111111111111/us-east-1/app/blobs/uploads/"
                + "?from=111111111111%2Fus-east-1%2Fsource&mount=sha256%3Aabc", forwardedUri.get());
        assertNull(forwardedAuthorization.get());
    }

    @Test
    void manifestDeletionIsUnsupportedBeforeBackendInEnforcedMode() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        assertEquals(403, request(HttpMethod.DELETE, "/v2/app/manifests/latest", token));
        assertEquals(0, backendRequests.get());
        verifyNoInteractions(manager);
    }

    @Test
    void uploadStatusAndCancellationAreUnsupportedBeforeBackend() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.DELETE)) {
            assertEquals(403, request(method, "/v2/app/blobs/uploads/id", token));
        }
        assertEquals(0, backendRequests.get());
        verifyNoInteractions(manager);
    }

    @Test
    void issuedTokenPermitsOrdinaryUploadPostAndIsNeverForwarded() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        assertEquals(200, request(HttpMethod.GET, "/v2/", token));
        assertEquals(200, request(HttpMethod.POST, "/v2/app/blobs/uploads/", token));
        assertEquals("/v2/111111111111/us-east-1/app/blobs/uploads/", forwardedUri.get());
        assertNull(forwardedAuthorization.get());
    }

    // Catches: a percent-encoded mount or from, which the backing registry decodes, mounting another account's layer.
    @Test
    void anEncodedOrBareMountNeverReachesTheRegistryFromAnotherAccount() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        String layer = "sha256:" + "a".repeat(64);

        assertEquals(200, request(HttpMethod.POST, "/v2/app/blobs/uploads/?%6Dount=" + layer
                + "&%66rom=222222222222/us-east-1/app", token));
        assertMountless(forwardedUri.get());
        assertEquals(200, request(HttpMethod.POST, "/v2/app/blobs/uploads/?mount&from=222222222222/us-east-1/app",
                token));
        assertMountless(forwardedUri.get());
        assertEquals(200, request(HttpMethod.POST, "/v2/app/blobs/uploads/?mount=" + layer
                + "&from=222222222222%2Fus-east-1%2Fapp", token));
        assertMountless(forwardedUri.get());
        assertEquals(200, request(HttpMethod.POST, "/v2/app/blobs/uploads/?m%6Funt=" + layer + "&mount=" + layer
                + "&from=222222222222/us-east-1/app", token));
        assertMountless(forwardedUri.get());
        assertEquals(200, request(HttpMethod.POST, "/v2/app/blobs/uploads/?mount=" + layer + "&mount=" + layer
                + "&from=111111111111/us-east-1/app&from=222222222222/us-east-1/app", token));
        assertMountless(forwardedUri.get());
    }

    // Catches: a mount or from hidden behind ';', which a registry built with Go 1.16 or older splits a query on.
    @Test
    void aMountBehindASemicolonNeverReachesTheRegistry() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        String layer = "sha256:" + "a".repeat(64);
        String plain = "/v2/111111111111/us-east-1/app/blobs/uploads/";

        assertEquals(200, request(HttpMethod.POST, "/v2/app/blobs/uploads/?digest=" + layer + ";mount=" + layer
                + "&from=222222222222/us-east-1/app", token));
        assertEquals(plain, forwardedUri.get());
        assertEquals(200, request(HttpMethod.POST, "/v2/app/blobs/uploads/?digest=" + layer + ";mount=" + layer
                + ";from=222222222222/us-east-1/app", token));
        assertEquals(plain, forwardedUri.get());
        assertEquals(200, request(HttpMethod.POST, "/v2/app/blobs/uploads/?mount=" + layer
                + "&digest=" + layer + ";from=222222222222/us-east-1/app", token));
        assertEquals(plain, forwardedUri.get());
    }

    // Catches: a form body the registry reads a mount from, under a Content-Type only Go's media type rules call a form.
    @Test
    void anUploadReachesTheRegistryAsOctetStreamWhateverTypeItNamed() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        String body = "mount=sha256%3Aabc&from=222222222222%2Fus-east-1%2Fapp";
        for (String contentType : List.of("text/plain", "application/x-www-form-urlencoded\u00c2\u00a0",
                "appl\u00c4\u00b0cation/x-www-form-urlencoded")) {
            assertEquals(200, requestToHost(HttpMethod.POST, "/v2/app/blobs/uploads/", token,
                    "111111111111.dkr.ecr.us-east-1.localhost:4566", contentType, body), contentType);
            assertEquals("application/octet-stream", forwardedContentType.get(), contentType);
        }
        assertEquals(200, request(HttpMethod.POST, "/v2/app/blobs/uploads/", token));
        assertEquals("application/octet-stream", forwardedContentType.get());
        for (List<String> contentTypes : List.of(List.of("application/octet-stream", "application/x-www-form-urlencoded"),
                List.of("text/plain", "multipart/form-data; boundary=b"))) {
            assertEquals(200, requestWithContentTypes(HttpMethod.POST, "/v2/app/blobs/uploads/", token,
                    "111111111111.dkr.ecr.us-east-1.localhost:4566", contentTypes, body), contentTypes.toString());
            assertEquals("application/octet-stream", forwardedContentType.get(), contentTypes.toString());
        }
    }

    // Catches: the octet-stream type breaking a monolithic upload, whose POST body is the layer itself.
    @Test
    void aMonolithicUploadStillSendsItsLayer() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        String layer = "sha256:" + "b".repeat(64);

        assertEquals(200, requestToHost(HttpMethod.POST, "/v2/app/blobs/uploads/?digest=" + layer, token,
                "111111111111.dkr.ecr.us-east-1.localhost:4566", "application/octet-stream", "layer-bytes"));

        assertEquals("/v2/111111111111/us-east-1/app/blobs/uploads/?digest=" + layer, forwardedUri.get());
        assertEquals("application/octet-stream", forwardedContentType.get());
        assertEquals("layer-bytes", forwardedBody.get());
    }

    // Catches: a path the registry decodes to another repository or operation than the one that was checked.
    @Test
    void anEscapedPathIsRefusedBeforeTheRegistryDecodesIt() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        for (HttpMethod method : List.of(HttpMethod.GET, HttpMethod.HEAD, HttpMethod.PUT)) {
            assertEquals(403, request(method, "/v2/app/manifests/v1%2Fmanifests%2Flatest", token));
            assertEquals(403, request(method, "/v2/app/manifests/l%61test", token));
        }
        assertEquals(403, request(HttpMethod.POST, "/v2/app/blobs/uploads/v1%2fblobs%2fuploads%2f", token));
        assertEquals(403, request(HttpMethod.GET, "/v2/app/blobs/uploads%2Fid", token));
        assertEquals(0, backendRequests.get());
        verifyNoInteractions(manager);
    }

    // Catches: refusing a digest whose colon the client escaped, which names the same blob or manifest.
    @Test
    void aDigestWithAnEscapedColonIsStillServed() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        for (String colon : List.of(":", "%3A", "%3a")) {
            for (String path : List.of("/blobs/sha256", "/manifests/sha256")) {
                assertEquals(200, request(HttpMethod.GET, "/v2/app" + path + colon + "a".repeat(64), token));
                assertEquals("/v2/111111111111/us-east-1/app" + path + colon + "a".repeat(64), forwardedUri.get());
            }
        }
    }

    /** A mount the registry is sent reads only the request's own account's storage, whatever the client named. */
    private static void assertMountless(String uri) {
        String query = uri.contains("?") ? uri.substring(uri.indexOf('?') + 1) : "";
        for (String parameter : query.split("&")) {
            String[] pair = parameter.split("=", 2);
            String name = URLDecoder.decode(pair[0], StandardCharsets.UTF_8);
            if (name.equals("from")) {
                String from = URLDecoder.decode(pair.length > 1 ? pair[1] : "",
                        StandardCharsets.UTF_8);
                assertTrue(from.startsWith("111111111111/us-east-1/"), uri);
            }
        }
        assertFalse(uri.contains("from=222222222222"), uri);
    }

    // Catches: one account's password pulling or pushing another account's repository that grants it nothing.
    // Catches: a push to a repository ECR creates refused over its name.
    @ParameterizedTest
    @ValueSource(strings = {"edge__scan", "team/edge--v1.0_rc"})
    void aNameWithTwoUnderscoresOrHyphensInARowIsServed(String repository) throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();

        assertEquals(200, request(HttpMethod.POST, "/v2/" + repository + "/blobs/uploads/", token));
        assertEquals("/v2/111111111111/us-east-1/" + repository + "/blobs/uploads/", forwardedUri.get());
        assertEquals(403, request(HttpMethod.POST, "/v2/" + repository + "___x/blobs/uploads/", token));
    }

    @Test
    void anotherAccountsRepositoryWithoutAGrantRefusesPullAndPush() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        String other = "222222222222.dkr.ecr.us-east-1.localhost:4566";

        assertEquals(403, requestToHost(HttpMethod.GET, "/v2/app/manifests/latest", token, other));
        assertEquals(403, requestToHost(HttpMethod.HEAD, "/v2/app/blobs/sha256:" + "a".repeat(64), token, other));
        assertEquals(403, requestToHost(HttpMethod.PUT, "/v2/app/manifests/latest", token, other));
        assertEquals(403, requestToHost(HttpMethod.POST, "/v2/app/blobs/uploads/", token, other));
        assertEquals(0, backendRequests.get());
    }

    // Catches: the backing registry's catalog, every account's repository names, listed through the data plane.
    @Test
    void theRegistryCatalogIsNeverListed() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();

        assertNotEquals(200, request(HttpMethod.GET, "/v2/_catalog", token));
        assertNotEquals(200, requestToHost(HttpMethod.GET, "/v2/_catalog", token, "localhost:4566"));
        assertNotEquals(200, requestToHost(HttpMethod.GET, "/v2/_catalog?n=1000", token, "localhost:4566"));
        assertEquals(0, backendRequests.get());
    }

    @Test
    void crossRegionPasswordCannotReachRegistryButRemainsUsableInItsRegion() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        assertEquals(401, request(HttpMethod.GET, "/v2/", token, "us-west-2"));
        assertEquals(401, request(HttpMethod.PUT, "/v2/app/manifests/latest", token, "us-west-2"));
        assertEquals(0, backendRequests.get());
        verifyNoInteractions(manager);
        assertEquals(200, request(HttpMethod.GET, "/v2/", token));
        assertNull(forwardedAuthorization.get());
    }

    @Test
    void pathStyleLoginAcceptsRegionalPasswordWithoutWeakeningRepositoryScope() throws Exception {
        when(config.services().ecr().uriStyle()).thenReturn("path");
        String token = "Basic " + auth.issue("us-west-2").authorizationToken();
        String host = "localhost.floci.io:4566";
        assertEquals(200, requestToHost(HttpMethod.GET, "/v2/", token, host));
        assertEquals(200, requestToHost(HttpMethod.GET, "/v2", token, host));
        assertNull(forwardedAuthorization.get());
        assertEquals(2, backendRequests.get());
        assertEquals(401, requestToHost(HttpMethod.PUT,
                "/v2/111111111111/us-east-1/app/manifests/latest", token, host));
        assertEquals(401, requestToHost(HttpMethod.POST, "/v2/", token, host));
        assertEquals(2, backendRequests.get());
        assertEquals(200, requestToHost(HttpMethod.GET,
                "/v2/111111111111/us-west-2/app/manifests/latest", token, host));
        assertNull(forwardedAuthorization.get());
    }

    @Test
    void pathStyleLoginStillRejectsMissingWrongAndRevokedPasswords() throws Exception {
        when(config.services().ecr().uriStyle()).thenReturn("path");
        String host = "localhost.floci.io:4566";
        assertEquals(401, requestToHost(HttpMethod.GET, "/v2/", null, host));
        assertEquals(401, requestToHost(HttpMethod.GET, "/v2/", "Basic QVdTOmZsb2Np", host));
        String token = "Basic " + auth.issue("us-west-2").authorizationToken();
        when(iam.isInactiveAccessKey("ISSUED")).thenReturn(true);
        assertEquals(401, requestToHost(HttpMethod.GET, "/v2/", token, host));
        assertEquals(0, backendRequests.get());
        verifyNoInteractions(manager);
    }

    @Test
    void currentExplicitDenyBlocksManifestMutationBeforeBackend() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        when(iam.resolveCallerContext(eq("ISSUED"), any())).thenReturn(CallerContext.of(List.of(
                "{\"Statement\":{\"Effect\":\"Deny\",\"Action\":\"ecr:PutImage\",\"Resource\":\"*\"}}")));
        assertEquals(403, request(HttpMethod.PUT, "/v2/app/manifests/latest", token));
        assertEquals(0, backendRequests.get());
        verifyNoInteractions(manager);
    }
    @Test
    void optionalMountDeniedSourceFallsBackToAuthorizedOrdinaryUpload() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        when(iam.resolveCallerContext(eq("ISSUED"), any())).thenReturn(CallerContext.of(List.of(
                "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"ecr:InitiateLayerUpload\",\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Action\":\"ecr:GetDownloadUrlForLayer\",\"Resource\":\"*\"}]}")));
        assertEquals(200, request(HttpMethod.POST, "/v2/app/blobs/uploads/?mount=sha256:abc&from=source", token));
        assertEquals("/v2/111111111111/us-east-1/app/blobs/uploads/", forwardedUri.get());
        assertEquals(200, request(HttpMethod.POST, "/v2/app/blobs/uploads/?%6dount=sha256:abc&%66rom=source", token));
        assertEquals("/v2/111111111111/us-east-1/app/blobs/uploads/", forwardedUri.get());
    }

    @Test
    void nestedOperationSegmentsKeepTheFullRepositoryPermissionAndMountSource() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        String repository = "team/manifests/image";
        when(iam.resolveCallerContext(eq("ISSUED"), any())).thenReturn(CallerContext.of(List.of(
                "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"ecr:*\","
                        + "\"Resource\":\"arn:aws:ecr:us-east-1:111111111111:repository/" + repository + "\"}}")));
        assertEquals(200, request(HttpMethod.PUT, "/v2/" + repository + "/manifests/latest", token));
        assertEquals(200, request(HttpMethod.POST, "/v2/" + repository
                + "/blobs/uploads/?mount=sha256:abc&from=" + repository, token));
        assertTrue(forwardedUri.get().contains("from=111111111111%2Fus-east-1%2Fteam%2Fmanifests%2Fimage"));
    }

    @Test
    void enforcedUploadRejectsFormBodyMountsBeforeTheyCanReachDistribution() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        when(iam.resolveCallerContext(eq("ISSUED"), any())).thenReturn(CallerContext.of(List.of(
                "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"ecr:InitiateLayerUpload\",\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Action\":\"ecr:GetDownloadUrlForLayer\",\"Resource\":\"*\"}]}")));
        for (String contentType : List.of("application/x-www-form-urlencoded",
                "application/x-www-form-urlencoded; charset=UTF-8", "Application/X-Www-Form-Urlencoded")) {
            assertEquals(403, requestToHost(HttpMethod.POST, "/v2/app/blobs/uploads/", token,
                    "111111111111.dkr.ecr.us-east-1.localhost:4566", contentType,
                    "mount=sha256%3Aabc&from=source"));
        }
        assertEquals(0, backendRequests.get());
    }

    @Test
    void enforcedUploadRejectsMultipartMountBodyBeforeDistribution() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        when(iam.resolveCallerContext(eq("ISSUED"), any())).thenReturn(CallerContext.of(List.of(
                "{\"Statement\":[{\"Effect\":\"Allow\",\"Action\":\"ecr:InitiateLayerUpload\",\"Resource\":\"*\"},"
                        + "{\"Effect\":\"Deny\",\"Action\":\"ecr:GetDownloadUrlForLayer\",\"Resource\":\"*\"}]}")));
        String body = "--mount-boundary\r\nContent-Disposition: form-data; name=\"mount\"\r\n\r\nsha256:abc\r\n"
                + "--mount-boundary\r\nContent-Disposition: form-data; name=\"from\"\r\n\r\nsource\r\n"
                + "--mount-boundary--\r\n";
        assertEquals(403, requestToHost(HttpMethod.POST, "/v2/app/blobs/uploads/", token,
                "111111111111.dkr.ecr.us-east-1.localhost:4566", "multipart/form-data; boundary=mount-boundary",
                body));
        assertEquals(0, backendRequests.get());
    }

    @Test
    void ordinaryUploadAndIamOffFormBodyKeepTheirExistingPaths() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        assertEquals(200, requestToHost(HttpMethod.POST, "/v2/app/blobs/uploads/", token,
                "111111111111.dkr.ecr.us-east-1.localhost:4566", "application/octet-stream", "blob"));
        when(config.services().iam().enforcementEnabled()).thenReturn(false);
        assertEquals(200, requestToHost(HttpMethod.POST, "/v2/app/blobs/uploads/", null,
                "111111111111.dkr.ecr.us-east-1.localhost:4566", "application/x-www-form-urlencoded",
                "mount=sha256%3Aabc&from=source"));
        assertEquals(2, backendRequests.get());
    }

    @Test
    void permittedMountUsesTheExactAuthorizedSourceStorageNamespace() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        assertEquals(200, request(HttpMethod.POST, "/v2/app/blobs/uploads/?mount=sha256:abc&from=team/source", token));
        assertTrue(forwardedUri.get().contains("from=111111111111%2Fus-east-1%2Fteam%2Fsource"));
        assertNull(forwardedAuthorization.get());
    }


    /** Restored from fork 20945f4cfb: a mount source keeps its storage namespace when the catalog is still unread. */
    @Test
    void authorizedMountKeepsItsSourceAfterCatalogRecovery() throws Exception {
        when(manager.isCatalogReconciled()).thenReturn(false);
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        assertEquals(200, request(HttpMethod.POST,
                "/v2/app/blobs/uploads/?mount=sha256:abc&from=team/source", token));
        assertTrue(forwardedUri.get().contains("from=111111111111%2Fus-east-1%2Fteam%2Fsource"));
        verify(manager).ensureCatalogReconciled();
        assertNull(forwardedAuthorization.get());
    }

    /** Restored from fork 20945f4cfb: an AWS mirror namespace is still checked against the caller's permission. */
    @Test
    void awsMirrorNamespaceStillChecksTheIssuedCallersCurrentPermission() throws Exception {
        String token = "Basic " + auth.issue("us-east-1").authorizationToken();
        String path = "/v2/app/manifests/latest?ns=111111111111.dkr.ecr.us-east-1.amazonaws.com";
        assertEquals(200, requestToHost(HttpMethod.GET, path, token, "floci:4566"));
        assertEquals("/v2/111111111111/us-east-1/app/manifests/latest", forwardedUri.get());
        assertNull(forwardedAuthorization.get());
        int accepted = backendRequests.get();
        clearInvocations(manager);
        when(iam.resolveCallerContext(eq("ISSUED"), any())).thenReturn(CallerContext.of(List.of(
                "{\"Statement\":{\"Effect\":\"Deny\",\"Action\":\"ecr:BatchGetImage\",\"Resource\":\"*\"}}")));
        assertEquals(403, requestToHost(HttpMethod.GET, path, token, "floci:4566"));
        assertEquals(accepted, backendRequests.get());
        verifyNoInteractions(manager);
    }
}
