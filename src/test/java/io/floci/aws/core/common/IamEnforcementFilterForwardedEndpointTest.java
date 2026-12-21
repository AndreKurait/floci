package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.model.CallerContext;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.notNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A call a service makes for its caller with a forward access session is the service's own request: it travels through
 * no VPC endpoint of the caller's, whatever address it reaches Floci from. So the S3 reads and writes Athena makes for a
 * caller on an EC2 guest behind a gateway endpoint carry no {@code aws:SourceVpce}, {@code aws:SourceVpc} or
 * {@code aws:VpcSourceIp}, no {@code aws:SourceIp}, and {@code aws:ViaAWSService} true, and the endpoint's policy does
 * not decide them; nor does it decide the listings and deletes Athena checks for the caller outside its request. Here
 * every S3 request a connection carries is routed through such an endpoint, whose policy refuses every S3 action.
 */
class IamEnforcementFilterForwardedEndpointTest {

    private static final String ACCOUNT = "000000000000";
    private static final String CALLER_KEY = "AKIACALLER";
    private static final String FORWARD_KEY = "ASIAFORWARD";
    private static final String OBJECT = "arn:aws:s3:::data/events/p1.csv";
    private static final IamService.ForwardAccess FORWARD_ACCESS = new IamService.ForwardAccess(CALLER_KEY,
            "athena.amazonaws.com", List.of("data/events/"), List.of("results/q.csv"));
    private static final String DENIES_ALL_OF_S3 = """
            {"Statement":[{"Effect":"Deny","Principal":"*","Action":"s3:*","Resource":"*"}]}""";
    /**
     * The caller may read the data, and is refused any request that carries an endpoint's or a network's keys, or is
     * not a call a service makes for it.
     */
    private static final String READS_DATA_THROUGH_SERVICES_ONLY = """
            {"Version":"2012-10-17","Statement":[
              {"Effect":"Allow","Action":["s3:GetObject","s3:ListBucket","s3:DeleteObject"],"Resource":"*"},
              {"Effect":"Deny","Action":"*","Resource":"*","Condition":{"Null":{"aws:SourceVpce":"false"}}},
              {"Effect":"Deny","Action":"*","Resource":"*","Condition":{"Null":{"aws:SourceVpc":"false"}}},
              {"Effect":"Deny","Action":"*","Resource":"*","Condition":{"Null":{"aws:VpcSourceIp":"false"}}},
              {"Effect":"Deny","Action":"*","Resource":"*","Condition":{"Null":{"aws:SourceIp":"false"}}},
              {"Effect":"Deny","Action":"*","Resource":"*","Condition":{"Bool":{"aws:ViaAWSService":"false"}}}]}""";
    private static final String READS_DATA = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*"}]}""";
    private static final RequestConnection FROM_A_GUEST = new RequestConnection("10.0.1.25", false, Map.of());

    private AccountResolver accountResolver;
    private IamActionRegistry actionRegistry;
    private IamService iamService;
    private RequestContext requestContext;
    private RequestEndpoints requestEndpoints;
    private ResourceArnBuilder arnBuilder;
    private IamConditionContextResolver conditions;

    @BeforeEach
    void setUp() {
        accountResolver = mock(AccountResolver.class);
        iamService = mock(IamService.class);
        when(iamService.effectiveScpLevels(anyString())).thenReturn(null);
        requestContext = new RequestContext();
        requestContext.setAccountId(ACCOUNT);
        requestContext.setRegion("us-east-1");
        requestContext.setPartition("aws");
        actionRegistry = mock(IamActionRegistry.class);
        when(actionRegistry.operationForRoute(any(), any(), any())).thenAnswer(call -> call.getArgument(1));
        when(actionRegistry.routedScope(any())).thenAnswer(call -> call.getArgument(0));
        arnBuilder = mock(ResourceArnBuilder.class);
        when(arnBuilder.buildResources(any(), any(), any(), any(), any(), any())).thenReturn(List.of(OBJECT));
        when(arnBuilder.build(any(), any(), any(), any())).thenReturn(OBJECT);
        conditions = mock(IamConditionContextResolver.class);
        when(conditions.withMadeResources(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> call.getArgument(6));
        when(conditions.withResourceContext(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        // The worst case: whatever connection a request is on, each S3 action is routed through the guest's endpoint.
        requestEndpoints = mock(RequestEndpoints.class);
        when(requestEndpoints.route(any(), anyString(), anyString())).thenAnswer(call ->
                call.getArgument(0) != null && call.<String>getArgument(1).startsWith("s3:")
                        ? FROM_A_GUEST.through(new RequestEndpoint("vpce-0123456789abcdef0", "vpc-0a1b2c3d",
                                "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/vpc-0a1b2c3d", "10.0.1.25", ACCOUNT, null,
                                null, DENIES_ALL_OF_S3))
                        : call.getArgument(0));
    }

    /** A GetObject of {@link #OBJECT} signed with {@code accessKey}, as the filter is given it. */
    private ContainerRequestContext getObjectSignedBy(String accessKey) {
        String authorization = "AWS4-HMAC-SHA256 Credential=" + accessKey
                + "/20261220/us-east-1/s3/aws4_request, SignedHeaders=host, Signature=abc";
        when(accountResolver.extractAccessKeyId(authorization)).thenReturn(accessKey);
        when(accountResolver.resolve(authorization)).thenReturn(ACCOUNT);
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uriInfo.getPathParameters()).thenReturn(new MultivaluedHashMap<>());
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(request.getMethod()).thenReturn("GET");
        when(request.getHeaderString("Authorization")).thenReturn(authorization);
        when(actionRegistry.resolve("s3", request)).thenReturn("s3:GetObject");
        when(conditions.resolveRemainingTargets("s3", "s3:GetObject", request)).thenReturn(List.of());
        return request;
    }

    /**
     * The read Athena's engine makes with the caller's forward access session is decided on the caller's policies with
     * the keys of a call Athena makes for it, never on the endpoint's: the endpoint refusing all of S3, and the caller
     * refused any request carrying an endpoint's or a network's keys, it is still allowed, and its connection is never
     * routed.
     */
    @Test
    void aForwardedReadIsMadeThroughNoEndpointOfTheCallers() {
        when(iamService.forwardAccess(FORWARD_KEY)).thenReturn(Optional.of(FORWARD_ACCESS));
        when(iamService.isKnownAccessKey(FORWARD_KEY)).thenReturn(true);
        when(iamService.resolveCallerContext(eq(FORWARD_KEY), any()))
                .thenReturn(CallerContext.of(List.of(READS_DATA_THROUGH_SERVICES_ONLY)));
        ContainerRequestContext forwarded = getObjectSignedBy(FORWARD_KEY);

        // Arriving from the guest's own address, the worst case: floci-duck's requests arrive from its own.
        filterOn(FROM_A_GUEST).filter(forwarded);

        verify(forwarded, never()).abortWith(any());
        verify(requestEndpoints, never()).route(any(), anyString(), anyString());
    }

    /** The caller's own read on the same connection is routed, and the endpoint's policy refuses it. */
    @Test
    void theCallersOwnReadIsHeldToTheEndpoint() {
        when(iamService.isKnownAccessKey(CALLER_KEY)).thenReturn(true);
        when(iamService.resolveCallerContext(eq(CALLER_KEY), any())).thenReturn(CallerContext.of(List.of(READS_DATA)));
        ContainerRequestContext own = getObjectSignedBy(CALLER_KEY);

        filterOn(FROM_A_GUEST).filter(own);

        verify(own).abortWith(any());
    }

    /**
     * The listings and deletes Athena checks for its caller outside the caller's request (MSCK REPAIR, DROP TABLE,
     * VACUUM) are decided on no connection: through no endpoint, carrying no network keys, whatever request is current.
     */
    @Test
    void aCallCheckedForTheCallerOutsideItsRequestIsMadeThroughNoEndpoint() {
        when(iamService.isKnownAccessKey(CALLER_KEY)).thenReturn(true);
        when(iamService.resolveCallerContext(eq(CALLER_KEY), any()))
                .thenReturn(CallerContext.of(List.of(READS_DATA_THROUGH_SERVICES_ONLY)));
        IamEnforcementFilter onTheGuest = filterOn(FROM_A_GUEST);

        assertTrue(onTheGuest.allowsForwarded(CALLER_KEY, "athena.amazonaws.com", "s3:ListBucket",
                "arn:aws:s3:::data", Map.of("s3:prefix", List.of("events/"))));
        assertTrue(onTheGuest.allowsForwarded(CALLER_KEY, "athena.amazonaws.com", "s3:DeleteObject", OBJECT));
        verify(requestEndpoints, never()).route(notNull(), anyString(), anyString());
    }

    /** A filter whose current request arrived from {@code connection}'s address. */
    private IamEnforcementFilter filterOn(RequestConnection connection) {
        HttpServerRequest http = mock(HttpServerRequest.class);
        when(http.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(43210, connection.sourceIp()));
        RoutingContext routing = mock(RoutingContext.class);
        when(routing.request()).thenReturn(http);
        CurrentVertxRequest current = mock(CurrentVertxRequest.class);
        when(current.getCurrent()).thenReturn(routing);
        return new IamEnforcementFilter(mockConfig(), accountResolver, iamService,
                new IamPolicyEvaluator(new ObjectMapper()), actionRegistry,
                new AwsQueryServiceResolver(mockCatalog()), arnBuilder, requestContext,
                conditions, mock(CloudTrailService.class),
                current, mockCatalog(), mock(SessionAccountLookup.class), null, null,
                Clock.systemUTC(), null, null, requestEndpoints);
    }

    private static EmulatorConfig mockConfig() {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.IamServiceConfig iamConfig = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.partitions()).thenReturn(mock(EmulatorConfig.PartitionsConfig.class));
        when(config.services()).thenReturn(services);
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(services.iam()).thenReturn(iamConfig);
        when(iamConfig.enforcementEnabled()).thenReturn(true);
        return config;
    }

    private static ResolvedServiceCatalog mockCatalog() {
        ResolvedServiceCatalog catalog = mock(ResolvedServiceCatalog.class);
        when(catalog.canonicalCredentialScope(anyString())).thenAnswer(call -> call.getArgument(0));
        return catalog;
    }
}
