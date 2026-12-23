package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.s3.S3Controller;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import io.vertx.core.http.HttpServerRequest;
import io.vertx.core.net.SocketAddress;
import io.vertx.ext.web.RoutingContext;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A request is routed through a VPC gateway endpoint only for its own service: a check the request being served makes
 * of another service's action, such as the Resource Groups Tagging API's S3 or DynamoDB check of a resource it tags,
 * never travelled through the caller's endpoint of that service. So it carries no {@code aws:SourceVpce}, which a
 * "deny unless made through vpce-X" guard then refuses as AWS does, and the endpoint's policy does not cap it. The
 * services a request is made to are recorded before {@code filter()} can return. Which endpoint routes a connection
 * is {@link RequestEndpoints}' to say and is given here: every S3 and DynamoDB action, through vpce-X.
 */
class IamEnforcementFilterServedScopeTest {

    private static final String ACCOUNT = "000000000000";
    private static final String USER_KEY = "AKIAUSER";
    private static final String OBJECT = "arn:aws:s3:::bucket-a/key";
    private static final String TABLE = "arn:aws:dynamodb:us-east-1:000000000000:table/orders";
    private static final String VPCE = "vpce-0123456789abcdef0";
    private static final String ALLOWS_EVERYTHING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""";
    /** The guard a caller puts on S3 and DynamoDB: allowed only through its own endpoint. */
    private static final String DENIES_UNLESS_THROUGH_THE_ENDPOINT = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"},
              {"Effect":"Deny","Action":["s3:*","dynamodb:*"],"Resource":"*",
               "Condition":{"StringNotEquals":{"aws:SourceVpce":"vpce-0123456789abcdef0"}}}]}""";
    private static final String DENIES_ALL_OF_S3_AND_DYNAMODB = """
            {"Statement":[{"Effect":"Deny","Principal":"*","Action":["s3:*","dynamodb:*"],"Resource":"*"}]}""";
    private static final RequestConnection FROM_A_GUEST = new RequestConnection("10.0.1.25", false, Map.of());

    private AccountResolver accountResolver;
    private IamService iamService;
    private RequestContext requestContext;
    private RequestEndpoints requestEndpoints;
    private ResolvedServiceCatalog catalog;
    private EmulatorConfig config;
    private IamActionRegistry actionRegistry;
    private ResourceArnBuilder arnBuilder;
    private IamConditionContextResolver conditions;

    @BeforeEach
    void setUp() {
        config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.IamServiceConfig iamConfig = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.partitions()).thenReturn(mock(EmulatorConfig.PartitionsConfig.class));
        when(config.services()).thenReturn(services);
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(services.iam()).thenReturn(iamConfig);
        when(iamConfig.enforcementEnabled()).thenReturn(true);
        accountResolver = mock(AccountResolver.class);
        iamService = mock(IamService.class);
        when(iamService.effectiveScpLevels(anyString())).thenReturn(null);
        requestContext = new RequestContext();
        requestContext.setAccountId(ACCOUNT);
        requestContext.setRegion("us-east-1");
        requestContext.setPartition("aws");
        catalog = mock(ResolvedServiceCatalog.class);
        when(catalog.canonicalCredentialScope(anyString())).thenAnswer(call -> call.getArgument(0));
        actionRegistry = mock(IamActionRegistry.class);
        when(actionRegistry.operationForRoute(any(), any(), any())).thenAnswer(call -> call.getArgument(1));
        when(actionRegistry.routedScope(any())).thenAnswer(call -> call.getArgument(0));
        arnBuilder = mock(ResourceArnBuilder.class);
        when(arnBuilder.buildResources(any(), any(), any(), any(), any(), any())).thenReturn(List.of(TABLE));
        when(arnBuilder.build(any(), any(), any(), any())).thenReturn(TABLE);
        conditions = mock(IamConditionContextResolver.class);
        when(conditions.withMadeResources(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> call.getArgument(6));
        when(conditions.withResourceContext(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        requestEndpoints = mock(RequestEndpoints.class);
    }

    private IamEnforcementFilter filter(ResourceInfo resourceInfo) {
        return filter(resourceInfo, mock(CurrentVertxRequest.class));
    }

    private IamEnforcementFilter filter(ResourceInfo resourceInfo, CurrentVertxRequest current) {
        return new IamEnforcementFilter(config, accountResolver, iamService,
                new IamPolicyEvaluator(new ObjectMapper()), actionRegistry,
                new AwsQueryServiceResolver(catalog), arnBuilder, requestContext,
                conditions, mock(CloudTrailService.class),
                current, catalog, mock(SessionAccountLookup.class), null, null,
                Clock.systemUTC(), resourceInfo, null, requestEndpoints);
    }

    /** The request being served, from a guest at 10.0.1.25, behind its VPC's gateway endpoint. */
    private static CurrentVertxRequest fromAGuest() {
        HttpServerRequest request = mock(HttpServerRequest.class);
        when(request.remoteAddress()).thenReturn(SocketAddress.inetSocketAddress(43210, "10.0.1.25"));
        RoutingContext context = mock(RoutingContext.class);
        when(context.request()).thenReturn(request);
        CurrentVertxRequest current = mock(CurrentVertxRequest.class);
        when(current.getCurrent()).thenReturn(context);
        return current;
    }

    /** A route of {@link S3Controller}'s, which serves S3 and S3 Express. */
    private ResourceInfo s3Route() {
        ResourceInfo route = mock(ResourceInfo.class);
        doReturn(S3Controller.class).when(route).getResourceClass();
        when(catalog.byResourceClass(S3Controller.class)).thenReturn(Optional.of(
                new ServiceDescriptor("s3", "s3", true, true, null, "memory", 0L, null,
                        ServiceProtocol.REST_XML, Set.of(ServiceProtocol.REST_XML), Set.of(), Set.of("s3", "s3express"),
                        Set.of(), Set.of(S3Controller.class), Set.of())));
        return route;
    }

    /** Every S3 and DynamoDB action, on any connection, is routed through vpce-X with {@code policy}. */
    private void routedThroughTheEndpoint(String policy) {
        RequestConnection through = FROM_A_GUEST.through(new RequestEndpoint(VPCE, "vpc-0a1b2c3d",
                "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/vpc-0a1b2c3d", "10.0.1.25", ACCOUNT, null, null, policy));
        when(requestEndpoints.route(any(), anyString(), anyString())).thenAnswer(call ->
                call.<String>getArgument(1).startsWith("s3:") || call.<String>getArgument(1).startsWith("dynamodb:")
                        ? through : call.getArgument(0));
    }

    private String signedBy(String accessKey, String service) {
        String authorization = "AWS4-HMAC-SHA256 Credential=" + accessKey
                + "/20261221/us-east-1/" + service + "/aws4_request, SignedHeaders=host, Signature=abc";
        when(accountResolver.extractAccessKeyId(authorization)).thenReturn(accessKey);
        when(accountResolver.resolve(authorization)).thenReturn(ACCOUNT);
        return authorization;
    }

    private void callerPolicy(String policy) {
        when(iamService.isKnownAccessKey(USER_KEY)).thenReturn(true);
        when(iamService.resolveCallerContext(eq(USER_KEY), any())).thenReturn(CallerContext.of(List.of(policy)));
    }

    /**
     * A request made to another service (Lambda here, as the Tagging API until its per-resource checks land) checks
     * {@code s3:GetObject} and {@code dynamodb:TagResource} for its caller on a guest behind the endpoint: they carry
     * no {@code aws:SourceVpce}, so the caller's "deny unless through vpce-X" guard refuses them, as on AWS. The same
     * checks made while serving S3 or DynamoDB are routed, carry vpce-X, and pass the guard.
     */
    @Test
    void aCheckOfAnotherServicesActionCarriesNoEndpointKey() {
        callerPolicy(DENIES_UNLESS_THROUGH_THE_ENDPOINT);
        routedThroughTheEndpoint(null);
        IamEnforcementFilter filter = filter(null);
        String authorization = signedBy(USER_KEY, "lambda");

        requestContext.setServedScopes(Set.of("lambda"));
        assertThrows(AwsException.class,
                () -> filter.authorizeAdditionalResource(authorization, "s3:GetObject", OBJECT));
        assertThrows(AwsException.class,
                () -> filter.authorizeAdditionalResource(authorization, "dynamodb:TagResource", TABLE));

        requestContext.setServedScopes(Set.of("s3"));
        assertDoesNotThrow(() -> filter.authorizeAdditionalResource(authorization, "s3:GetObject", OBJECT));
        requestContext.setServedScopes(Set.of("dynamodb"));
        assertDoesNotThrow(() -> filter.authorizeAdditionalResource(authorization, "dynamodb:TagResource", TABLE));
    }

    /** Nor does the endpoint's policy cap a check of another service's action; it caps the service's own requests. */
    @Test
    void theEndpointsPolicyCapsOnlyRequestsToItsOwnService() {
        callerPolicy(ALLOWS_EVERYTHING);
        routedThroughTheEndpoint(DENIES_ALL_OF_S3_AND_DYNAMODB);
        IamEnforcementFilter filter = filter(null);
        String authorization = signedBy(USER_KEY, "lambda");

        requestContext.setServedScopes(Set.of("lambda"));
        assertDoesNotThrow(() -> filter.authorizeAdditionalResource(authorization, "s3:GetObject", OBJECT));

        requestContext.setServedScopes(Set.of("s3"));
        AwsException refused = assertThrows(AwsException.class,
                () -> filter.authorizeAdditionalResource(authorization, "s3:GetObject", OBJECT));
        assertTrue(refused.getMessage().contains("VPC endpoint policy"), refused.getMessage());
    }

    /**
     * A check made where no served service was recorded, as one made off a request this filter served, is decided on
     * its connection as made, a live one from a guest behind the endpoint included: no endpoint routes it, so it
     * carries no {@code aws:SourceVpce}, which the guard refuses, and no endpoint's policy caps it. Recorded as made
     * to S3, the same check from the same guest is routed and passes.
     */
    @Test
    void aCheckWhereNoServedServiceWasRecordedIsNotRouted() {
        callerPolicy(DENIES_UNLESS_THROUGH_THE_ENDPOINT);
        routedThroughTheEndpoint(null);
        IamEnforcementFilter filter = filter(null, fromAGuest());
        String authorization = signedBy(USER_KEY, "s3");

        assertThrows(AwsException.class,
                () -> filter.authorizeAdditionalResource(authorization, "s3:GetObject", OBJECT));
        assertThrows(AwsException.class,
                () -> filter.authorizeAdditionalResource(authorization, "dynamodb:TagResource", TABLE));
        verify(requestEndpoints, never()).route(any(), anyString(), anyString());

        requestContext.setServedScopes(Set.of("s3"));
        assertDoesNotThrow(() -> filter.authorizeAdditionalResource(authorization, "s3:GetObject", OBJECT));
    }

    /**
     * A presigned S3 request from a guest behind the endpoint is routed, carries vpce-X and passes the guard: a
     * presigned URL, whose query credential is S3's, and a browser POST upload, which {@code filter()} passes unsigned
     * to its S3 route, recorded before it returns, so that the check of the form's credential S3 makes is routed too.
     * The endpoint's policy caps both.
     */
    @Test
    void aPresignedS3RequestFromBehindTheEndpointIsRouted() {
        callerPolicy(DENIES_UNLESS_THROUGH_THE_ENDPOINT);
        routedThroughTheEndpoint(null);
        when(arnBuilder.buildResources(any(), any(), any(), any(), any(), any())).thenReturn(List.of(OBJECT));
        IamEnforcementFilter filter = filter(s3Route(), fromAGuest());
        String credential = USER_KEY + "/20261221/us-east-1/s3/aws4_request";
        String authorization = AccountResolver.SIGV4_SCHEME + " Credential=" + credential;
        when(accountResolver.extractAccessKeyId(authorization)).thenReturn(USER_KEY);
        when(accountResolver.resolve(authorization)).thenReturn(ACCOUNT);

        ContainerRequestContext presigned = presignedGet(credential);
        filter.filter(presigned);
        verify(presigned, never()).abortWith(any());
        assertEquals(Set.of("s3"), requestContext.getServedScopes());

        ContainerRequestContext upload = request(null);
        filter.filter(upload);
        verify(upload, never()).abortWith(any());
        assertEquals(Set.of("s3", "s3express"), requestContext.getServedScopes());
        assertDoesNotThrow(() -> filter.authorizePostObject(authorization, OBJECT, "us-east-1"));

        callerPolicy(ALLOWS_EVERYTHING);
        routedThroughTheEndpoint(DENIES_ALL_OF_S3_AND_DYNAMODB);
        ContainerRequestContext capped = presignedGet(credential);
        filter.filter(capped);
        verify(capped).abortWith(any());
        filter.filter(request(null));
        AwsException refused = assertThrows(AwsException.class,
                () -> filter.authorizePostObject(authorization, OBJECT, "us-east-1"));
        assertTrue(refused.getMessage().contains("VPC endpoint policy"), refused.getMessage());
    }

    private ContainerRequestContext presignedGet(String credential) {
        ContainerRequestContext presigned = request(null);
        when(presigned.getMethod()).thenReturn("GET");
        presigned.getUriInfo().getQueryParameters().add("X-Amz-Credential", credential);
        when(actionRegistry.resolve("s3", presigned)).thenReturn("s3:GetObject");
        return presigned;
    }

    /**
     * The services a request is made to are recorded before {@code filter()} returns early: for the legacy key, for
     * a request naming no credential, both from its route's service, and once its credential is read, as the service
     * the credential resolves to.
     */
    @Test
    void aRequestThatReturnsEarlyKeepsTheServicesItIsMadeTo() {
        ResourceInfo route = mock(ResourceInfo.class);
        doReturn(IamEnforcementFilterServedScopeTest.class).when(route).getResourceClass();
        when(catalog.byResourceClass(IamEnforcementFilterServedScopeTest.class)).thenReturn(Optional.of(
                new ServiceDescriptor("apigateway", "apigateway", true, true, null, "memory", 0L, null,
                        ServiceProtocol.REST_JSON, Set.of(ServiceProtocol.REST_JSON), Set.of(), Set.of("execute-api"),
                        Set.of(), Set.of(IamEnforcementFilterServedScopeTest.class), Set.of())));
        IamEnforcementFilter filter = filter(route);

        filter.filter(request(signedBy("test", "execute-api")));
        assertEquals(Set.of("execute-api"), requestContext.getServedScopes());

        requestContext.setServedScopes(null);
        filter.filter(request(null));
        assertEquals(Set.of("execute-api"), requestContext.getServedScopes());

        requestContext.setServedScopes(null);
        callerPolicy(ALLOWS_EVERYTHING);
        ContainerRequestContext signed = request(signedBy(USER_KEY, "dynamodb"));
        when(actionRegistry.resolve("dynamodb", signed)).thenReturn("dynamodb:PutItem");
        routedThroughTheEndpoint(null);
        filter(null).filter(signed);
        assertEquals(Set.of("dynamodb"), requestContext.getServedScopes());
    }

    private static ContainerRequestContext request(String authorization) {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        UriInfo uriInfo = mock(UriInfo.class);
        when(uriInfo.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(uriInfo.getPathParameters()).thenReturn(new MultivaluedHashMap<>());
        when(request.getUriInfo()).thenReturn(uriInfo);
        when(request.getMethod()).thenReturn("POST");
        when(request.getHeaderString("Authorization")).thenReturn(authorization);
        return request;
    }
}
