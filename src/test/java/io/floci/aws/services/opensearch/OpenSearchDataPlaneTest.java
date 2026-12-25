package io.floci.aws.services.opensearch;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.config.ProxyPeerAddresses;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.CallerCallAuthorizer;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.ServiceConfigAccess;
import io.floci.aws.core.common.docker.BridgeGatewayRelay;
import io.floci.aws.core.common.docker.PortAllocator;
import io.floci.aws.core.common.docker.VpcResource;
import io.floci.aws.services.iam.IamPolicyEvaluator.ResourcePolicyDecision;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.IamService.OwnedSecretKey;
import io.floci.aws.services.opensearch.model.Domain;
import io.floci.aws.services.opensearch.model.VpcOptions;
import io.floci.aws.testing.NamedVpcs;
import io.floci.aws.testing.ParallelLocks;
import io.floci.aws.testing.RecordingVpcAdmission;
import io.floci.aws.testutil.AwsRequestSigner;
import io.floci.aws.testutil.FreePorts;
import io.vertx.core.Future;
import io.vertx.core.MultiMap;
import io.vertx.core.Vertx;
import io.vertx.core.buffer.Buffer;
import io.vertx.core.http.HttpClient;
import io.vertx.core.http.HttpClientOptions;
import io.vertx.core.http.HttpMethod;
import io.vertx.core.http.HttpVersion;
import io.vertx.core.http.RequestOptions;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.Router;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceLock;

import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

// Binds ephemeral ports for Floci's own, a node and its front.
@ResourceLock(ParallelLocks.PORTS)
class OpenSearchDataPlaneTest {

    private static final String REGION = "us-east-1";
    private static final String BODY = "{\"a\":1}";
    private static final String CONTAINER = "172.17.0.9";

    private final OpenSearchService service = mock(OpenSearchService.class);
    private final IamService iamService = mock(IamService.class);
    private final IamEnforcementFilter enforcement = mock(IamEnforcementFilter.class);
    private final OpenSearchDomainAccess access = new OpenSearchDomainAccess(iamService, enforcement,
            mock(CallerCallAuthorizer.class), mock(IamConditionContextResolver.class));
    private final ServiceConfigAccess serviceConfigAccess = mock(ServiceConfigAccess.class);
    private final EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
    private final OpenSearchVpcEndpointService vpcEndpoints = mock(OpenSearchVpcEndpointService.class);
    private final RecordingVpcAdmission admission = new RecordingVpcAdmission();
    private final AtomicReference<String> nodeSaw = new AtomicReference<>();
    private final AtomicReference<MultiMap> nodeHeaders = new AtomicReference<>();
    private final Domain domain = new Domain();
    private final RecordingClients ownClients = new RecordingClients();
    private Vertx vertx;
    private HttpClient client;
    private OpenSearchSecurityFronts fronts;
    private OpenSearchDataPlane dataPlane;
    private int flociPort;
    private int nodePort;
    private String host;

    private record Answered(int status, String body) {
    }

    @BeforeEach
    void setUp() throws Exception {
        vertx = Vertx.vertx();
        nodePort = vertx.createHttpServer().requestHandler(request -> request.body().onSuccess(body -> {
            nodeSaw.set(request.method() + " " + request.uri() + " " + body);
            nodeHeaders.set(MultiMap.caseInsensitiveMultiMap().addAll(request.headers()));
            request.response().setStatusCode(201).end("indexed");
        })).listen(0, "127.0.0.1").toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS).actualPort();
        domain.setDomainName("logs");
        domain.setArn(AwsArnUtils.Arn.of("es", REGION, "000000000000", "domain/logs").toString());
        domain.setEndpoint("http://127.0.0.1:" + nodePort);
        host = OpenSearchDomainHost.of(domain);
        when(service.findDomainByHost(any())).thenReturn(Optional.empty());
        when(service.findDomainByHost(OpenSearchDomainHost.parse(host).orElseThrow())).thenReturn(Optional.of(domain));
        when(serviceConfigAccess.isEnabled("es")).thenReturn(true);
        when(config.hostname()).thenReturn(Optional.empty());
        fronts = new OpenSearchSecurityFronts(vertx, iamService, access, new PortAllocator(), config);
        // The TLS proxy accepted the connection from the relay, and the relay made it for a container.
        SocketAddress accepted = SocketAddress.inetSocketAddress(4000, "172.17.0.1");
        ProxyPeerAddresses peerAddresses = mock(ProxyPeerAddresses.class);
        when(peerAddresses.resolve(any(), any())).thenReturn(accepted);
        BridgeGatewayRelay relay = mock(BridgeGatewayRelay.class);
        when(relay.clientOf(accepted)).thenReturn(SocketAddress.inetSocketAddress(5000, CONTAINER));
        dataPlane = new OpenSearchDataPlane(service, fronts, access, serviceConfigAccess, vpcEndpoints,
                instanceOf(ownClients), admission, peerAddresses, relay, vertx);
        Router router = Router.router(vertx);
        dataPlane.register(router);
        router.route().handler(next -> next.response().setStatusCode(404).end("another route"));
        flociPort = vertx.createHttpServer().requestHandler(router).listen(0, "127.0.0.1").toCompletionStage()
                .toCompletableFuture().get(10, TimeUnit.SECONDS).actualPort();
        client = vertx.createHttpClient();
    }

    @AfterEach
    void tearDown() throws Exception {
        fronts.stopAll();
        dataPlane.close();
        vertx.close().toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @Test
    void aRequestForADomainsHostReachesItsNodeAsSent() throws Exception {
        Answered answered = send(host, Map.of("Authorization", "Bearer mine", "X-Opaque-Id", "one"));

        assertEquals(new Answered(201, "indexed"), answered);
        assertEquals("PUT /logs/_doc/1?refresh=true {\"a\":1}", nodeSaw.get());
        assertEquals("one", nodeHeaders.get().get("X-Opaque-Id"));
        assertEquals("Bearer mine", nodeHeaders.get().get("Authorization"));
        assertEquals(List.of(), admission.peers, "any VPC reaches a public domain");
    }

    @Test
    void aDomainInAVpcAnswersOnlyTheVpcsItIsReachedInWithAFrontAndWithout() throws Exception {
        VpcResource inside = NamedVpcs.named("000000000000", REGION, "vpc-1", "subnet-1");
        domain.setVpcOptions(new VpcOptions());
        when(vpcEndpoints.vpcOf(domain.getArn())).thenReturn(inside);
        host = OpenSearchDomainHost.of(domain);
        assertTrue(host.startsWith("vpc-logs-"), host);
        when(service.findDomainByHost(OpenSearchDomainHost.parse(host).orElseThrow())).thenReturn(Optional.of(domain));

        for (boolean front : List.of(false, true)) {
            if (front) {
                startFront();
            }
            nodeSaw.set(null);
            admission.peersVpc = NamedVpcs.named("000000000000", REGION, "vpc-2", "subnet-2");
            assertThrows(ExecutionException.class, () -> send(host, Map.of("X-Forwarded-For", "10.0.0.5")),
                    "front " + front);
            assertNull(nodeSaw.get());

            admission.peersVpc = inside;
            assertEquals(new Answered(201, "indexed"), send(host, Map.of()), "front " + front);
            assertEquals("PUT /logs/_doc/1?refresh=true {\"a\":1}", nodeSaw.get());
        }
        assertEquals(1, admission.admissions.get(), "the domain's one, which knows the connections it let in");
        assertEquals(Set.of(CONTAINER), Set.copyOf(admission.peers), "not the relay, nor what a header names");
        assertEquals(Set.of(Optional.of(inside)), Set.copyOf(admission.resources));
    }

    // Catches: a client Floci runs, such as a managed collector's exporter, that reaches a domain it may not reach any
    // longer, or one whose refusals by the domain nobody is told of. Every other client is as it was.
    @Test
    void aClientFlociRunsReachesTheDomainOnlyWhileItMay() throws Exception {
        for (boolean inVpc : List.of(false, true)) {
            if (inVpc) {
                VpcResource inside = NamedVpcs.named("000000000000", REGION, "vpc-1", "subnet-1");
                domain.setVpcOptions(new VpcOptions());
                when(vpcEndpoints.vpcOf(domain.getArn())).thenReturn(inside);
                admission.peersVpc = inside;
            }
            ownClients.address = CONTAINER;
            ownClients.mayReach = true;
            assertEquals(new Answered(201, "indexed"), send(host, Map.of()), "in a VPC " + inVpc);
            assertEquals(List.of(), ownClients.refusals);

            nodeSaw.set(null);
            ownClients.mayReach = false;
            assertThrows(ExecutionException.class, () -> send(host, Map.of()), "in a VPC " + inVpc);
            assertNull(nodeSaw.get());

            ownClients.address = "172.17.0.10";
            assertEquals(new Answered(201, "indexed"), send(host, Map.of()), "another client, in a VPC " + inVpc);
        }
        assertEquals(Set.of(domain.getArn()), ownClients.asked);
    }

    @Test
    void aClientFlociRunsIsToldOfWhatTheDomainRefusesItWithAFrontAndWithout() throws Exception {
        when(enforcement.enforces()).thenReturn(true);
        when(enforcement.anonymousCallerDecision(any(), any(), any(), any()))
                .thenReturn(ResourcePolicyDecision.NEUTRAL);
        ownClients.address = CONTAINER;
        ownClients.mayReach = true;

        assertEquals(403, send(host, Map.of()).status());
        startFront();
        assertEquals(403, send(host, Map.of()).status());
        when(enforcement.anonymousCallerDecision(any(), any(), any(), any())).thenReturn(ResourcePolicyDecision.ALLOW);
        assertEquals(201, send(host, Map.of()).status());

        assertEquals(List.of(403, 403), ownClients.refusals);
        assertNull(ownClients.unknown, "told of another client's");
    }

    @Test
    void aDomainWithASigV4FrontIsReachedThroughItOnly() throws Exception {
        runsThePlugin();
        assertEquals(503, send(host, Map.of()).status(), "never the node behind a front that isn't up");
        assertNull(nodeSaw.get());

        startFront();
        assertEquals(new Answered(201, "indexed"), send(host, Map.of("Authorization", "Bearer mine")));
        assertNull(nodeHeaders.get().get("Authorization"), "the front takes a client's own token away");
    }

    /** HTTP/2 has no Host header, which every signature covers: the host is the request's authority. */
    @Test
    void aSignedRequestOverHttp2ReachesTheNodeAsItsSigner() throws Exception {
        String key = "AKIAUSERKEY000000001";
        when(iamService.findSecretKeyInAnyAccount(key, null))
                .thenReturn(Optional.of(new OwnedSecretKey("user-secret", "000000000000")));
        when(iamService.resolveCallerArns(key)).thenReturn(Optional.of(new CallerArns(
                "arn:aws:iam::000000000000:user/alice", "arn:aws:iam::000000000000:user/alice", CallerArns.TYPE_USER,
                "AIDAEXAMPLE", "alice", false, Map.of())));
        startFront();
        URI uri = URI.create("https://" + host + "/logs/_doc/1?refresh=true");
        Map<String, String> signed = AwsRequestSigner.signedAs(key, "user-secret", "es").inRegion(REGION)
                .headersFor("PUT", uri, Map.of(), BODY.getBytes(StandardCharsets.UTF_8));

        for (HttpVersion version : List.of(HttpVersion.HTTP_1_1, HttpVersion.HTTP_2)) {
            nodeHeaders.set(null);
            RequestOptions options = new RequestOptions().setMethod(HttpMethod.PUT)
                    .setServer(SocketAddress.inetSocketAddress(flociPort, "127.0.0.1")).setHost(host).setPort(80)
                    .setURI("/logs/_doc/1?refresh=true");
            signed.forEach(options::putHeader);
            HttpClient over = vertx.createHttpClient(new HttpClientOptions().setProtocolVersion(version)
                    .setHttp2ClearTextUpgrade(false));
            assertEquals(new Answered(201, "indexed"), answer(over, options), version.name());
            assertTrue(nodeHeaders.get().get("Authorization").startsWith("Bearer "), version.name());
        }
    }

    @Test
    void aBodyOverTheNodesOwnLimitIsRefusedWithAFrontAndWithout() throws Exception {
        for (boolean front : List.of(false, true)) {
            if (front) {
                startFront();
            }
            String answer;
            try (Socket socket = new Socket("127.0.0.1", flociPort)) {
                socket.setSoTimeout(10_000);
                socket.getOutputStream().write(("POST /_bulk HTTP/1.1\r\nHost: " + host + "\r\nContent-Length: "
                        + (OpenSearchRequestBody.MAX_BYTES + 1L) + "\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
                answer = new String(socket.getInputStream().readAllBytes(), StandardCharsets.US_ASCII);
            }
            assertTrue(answer.startsWith("HTTP/1.1 413 "), "front " + front + ": " + answer);
        }
        assertNull(nodeSaw.get());
    }

    @Test
    void aDomainWithNoNodeYetIsUnavailable() throws Exception {
        domain.setEndpoint("");
        assertEquals(503, send(host, Map.of()).status());

        domain.setEndpoint(host);
        assertEquals(503, send(host, Map.of()).status(), "a simulated domain has no node at all");
    }

    @Test
    void anyOtherRequestGoesOnToTheNextRoute() throws Exception {
        Answered another = new Answered(404, "another route");

        assertEquals(another, send("localhost:4566", Map.of()));
        assertEquals(another, send(host.replace("search-logs-", "search-unknown-"), Map.of()));
        when(serviceConfigAccess.isEnabled("es")).thenReturn(false);
        assertEquals(another, send(host, Map.of()), "the service is off");
        assertNull(nodeSaw.get());
    }

    private void runsThePlugin() {
        domain.setEngineVersion("OpenSearch_2.19");
        domain.setSecurityPluginEnabled(true);
        domain.setSecurityPluginMasterArn("arn:aws:iam::000000000000:role/Master");
        domain.setSecurityPluginSigningKey("a2V5");
    }

    private void startFront() throws Exception {
        runsThePlugin();
        int port = FreePorts.anyInterfacePort();
        when(config.services().opensearch().fineGrainedAccessControl().proxyBasePort()).thenReturn(port);
        when(config.services().opensearch().fineGrainedAccessControl().proxyMaxPort()).thenReturn(port);
        fronts.start(domain);
    }

    private Answered send(String hostHeader, Map<String, String> headers) throws Exception {
        RequestOptions options = new RequestOptions().setMethod(HttpMethod.PUT).setHost("127.0.0.1").setPort(flociPort)
                .setURI("/logs/_doc/1?refresh=true").putHeader("Host", hostHeader);
        headers.forEach(options::putHeader);
        return answer(client, options);
    }

    private static Answered answer(HttpClient client, RequestOptions options) throws Exception {
        return client.request(options).compose(request -> {
            // Asks for the body before the request is sent. On a pooled connection this is the test's own thread, and
            // what a response has received by the time it is asked for its body is not in it.
            Future<Answered> answered = request.response().compose(response -> response.body()
                    .map(body -> new Answered(response.statusCode(), body.toString())));
            return request.end(Buffer.buffer(BODY)).compose(sent -> answered);
        }).toCompletionStage().toCompletableFuture().get(10, TimeUnit.SECONDS);
    }

    @SuppressWarnings("unchecked")
    private static Instance<OpenSearchDomainClients> instanceOf(OpenSearchDomainClients clients) {
        Instance<OpenSearchDomainClients> instance = mock(Instance.class);
        when(instance.iterator()).thenAnswer(call -> List.of(clients).iterator());
        return instance;
    }

    /** The client at {@code address}, null for none, reading any domain, and what the domain's host asks and tells. */
    private static final class RecordingClients implements OpenSearchDomainClients {

        private volatile String address;
        private volatile boolean mayReach;
        private volatile String unknown;
        private final Set<String> asked = ConcurrentHashMap.newKeySet();
        private final List<Integer> refusals = new CopyOnWriteArrayList<>();

        @Override
        public boolean holds(String domainArn, String client) {
            asked.add(domainArn);
            return client.equals(address);
        }

        @Override
        public boolean mayReach(Domain domain, String client) {
            return mayReach && client.equals(address);
        }

        @Override
        public void refused(Domain domain, String client, int status) {
            if (client.equals(address)) {
                refusals.add(status);
            } else {
                unknown = client;
            }
        }
    }
}
