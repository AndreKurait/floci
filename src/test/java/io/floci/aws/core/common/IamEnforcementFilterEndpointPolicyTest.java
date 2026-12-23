package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.cloudtrail.CloudTrailService;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.IamPolicyEvaluator;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iam.model.CallerContext;
import io.quarkus.vertx.http.runtime.CurrentVertxRequest;
import jakarta.ws.rs.container.ContainerRequestContext;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * The policy of the VPC endpoint a request was made through decides every resource the request needs: the one its own
 * action names, a second resource a handler checks (the object a copy reads), an entry of a batch (a key DeleteObjects
 * removes), and a request by an account's root key. The decisions are the real evaluator's, on the caller's own
 * policies and the endpoint's. Which endpoint routes a request is {@link RequestEndpoints}' to say and is given here.
 */
class IamEnforcementFilterEndpointPolicyTest {

    private static final String ACCOUNT = "000000000000";
    private static final String USER_KEY = "AKIAUSER";
    private static final String BUCKET_A_OBJECT = "arn:aws:s3:::bucket-a/key";
    private static final String BUCKET_B_OBJECT = "arn:aws:s3:::bucket-b/key";
    private static final String ALLOWS_EVERYTHING = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"*","Resource":"*"}]}""";
    private static final String ONLY_BUCKET_A = """
            {"Statement":[{"Effect":"Allow","Principal":"*","Action":"s3:*",
              "Resource":["arn:aws:s3:::bucket-a","arn:aws:s3:::bucket-a/*"]}]}""";
    private static final String DENIES_DELETES_IN_BUCKET_B = """
            {"Statement":[{"Effect":"Allow","Principal":"*","Action":"*","Resource":"*"},
              {"Effect":"Deny","Principal":"*","Action":"s3:DeleteObject","Resource":"arn:aws:s3:::bucket-b/*"}]}""";
    private static final String TABLE = "arn:aws:dynamodb:us-east-1:000000000000:table/orders";
    private static final String DENIES_WRITES_TO_THE_TABLE = """
            {"Statement":[{"Effect":"Allow","Principal":"*","Action":"*","Resource":"*"},
              {"Effect":"Deny","Principal":"*","Action":"dynamodb:PutItem","Resource":"*"}]}""";
    private static final RequestConnection FROM_THE_HOST = new RequestConnection("127.0.0.1", false, Map.of());
    private static final RequestConnection FROM_A_GUEST = new RequestConnection("10.0.1.25", false, Map.of());

    private AccountResolver accountResolver;
    private IamActionRegistry actionRegistry;
    private IamService iamService;
    private RequestContext requestContext;
    private RequestEndpoints requestEndpoints;
    private IamEnforcementFilter filter;

    @BeforeEach
    void setUp() {
        EmulatorConfig config = mock(EmulatorConfig.class);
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
        when(iamService.resolveCallerContext(eq(USER_KEY), any()))
                .thenReturn(CallerContext.of(List.of(ALLOWS_EVERYTHING)));
        requestContext = new RequestContext();
        requestContext.setAccountId(ACCOUNT);
        requestContext.setRegion("us-east-1");
        requestContext.setPartition("aws");
        requestContext.setServedScopes(Set.of("s3", "dynamodb"));
        ResolvedServiceCatalog catalog = mock(ResolvedServiceCatalog.class);
        when(catalog.canonicalCredentialScope(anyString())).thenAnswer(call -> call.getArgument(0));
        requestEndpoints = mock(RequestEndpoints.class);
        actionRegistry = mock(IamActionRegistry.class);
        when(actionRegistry.operationForRoute(any(), any(), any())).thenAnswer(call -> call.getArgument(1));
        when(actionRegistry.routedScope(any())).thenAnswer(call -> call.getArgument(0));
        ResourceArnBuilder arnBuilder = mock(ResourceArnBuilder.class);
        when(arnBuilder.buildResources(any(), any(), any(), any(), any(), any())).thenReturn(List.of(TABLE));
        when(arnBuilder.build(any(), any(), any(), any())).thenReturn(TABLE);
        // No service says more of these requests: each resource keeps the conditions it has.
        IamConditionContextResolver conditions = mock(IamConditionContextResolver.class);
        when(conditions.withMadeResources(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> call.getArgument(6));
        when(conditions.withResourceContext(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        filter = new IamEnforcementFilter(config, accountResolver, iamService,
                new IamPolicyEvaluator(new ObjectMapper()), actionRegistry,
                new AwsQueryServiceResolver(catalog), arnBuilder, requestContext,
                conditions, mock(CloudTrailService.class),
                mock(CurrentVertxRequest.class), catalog, mock(SessionAccountLookup.class), null, null,
                Clock.systemUTC(), null, null, requestEndpoints);
    }

    /**
     * The request's S3 and DynamoDB actions are routed on {@code connection}; null routes them through no connection
     * at all.
     */
    private void routed(RequestConnection connection) {
        when(requestEndpoints.route(any(), anyString(), anyString())).thenAnswer(call ->
                call.<String>getArgument(1).startsWith("s3:") || call.<String>getArgument(1).startsWith("dynamodb:")
                        ? connection : call.getArgument(0));
    }

    private static RequestConnection through(String policy) {
        return FROM_A_GUEST.through(new RequestEndpoint("vpce-0123456789abcdef0", "vpc-0a1b2c3d",
                "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/vpc-0a1b2c3d", "10.0.1.25", ACCOUNT, null, null, policy));
    }

    private String signedBy(String accessKey) {
        return signedBy(accessKey, "s3");
    }

    private String signedBy(String accessKey, String service) {
        String authorization = "AWS4-HMAC-SHA256 Credential=" + accessKey
                + "/20261220/us-east-1/" + service + "/aws4_request, SignedHeaders=host, Signature=abc";
        when(accountResolver.extractAccessKeyId(authorization)).thenReturn(accessKey);
        when(accountResolver.resolve(authorization)).thenReturn(ACCOUNT);
        return authorization;
    }

    /** A PutItem on {@link #TABLE} signed by {@code accessKey}, as the filter is given it. */
    private ContainerRequestContext putItemSignedBy(String accessKey) {
        String authorization = signedBy(accessKey, "dynamodb");
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getHeaderString("Authorization")).thenReturn(authorization);
        when(actionRegistry.resolve("dynamodb", request)).thenReturn("dynamodb:PutItem");
        return request;
    }

    /**
     * The request's own action is decided beside the endpoint's policy: an explicit deny there refuses a request
     * the caller's policies allow, for an IAM user and for the account's root key, which is otherwise not checked.
     */
    @Test
    void theRequestsOwnActionIsHeldToTheEndpointsPolicy() {
        for (String accessKey : List.of(USER_KEY, ACCOUNT)) {
            routed(through(DENIES_WRITES_TO_THE_TABLE));
            ContainerRequestContext refused = putItemSignedBy(accessKey);
            filter.filter(refused);
            verify(refused).abortWith(any());

            routed(through(null));
            ContainerRequestContext throughTheDefaultPolicy = putItemSignedBy(accessKey);
            filter.filter(throughTheDefaultPolicy);
            verify(throughTheDefaultPolicy, never()).abortWith(any());

            routed(FROM_THE_HOST);
            ContainerRequestContext fromTheHost = putItemSignedBy(accessKey);
            filter.filter(fromTheHost);
            verify(fromTheHost, never()).abortWith(any());
        }
    }

    private static void assertRefusedByTheEndpoint(AwsException refused) {
        assertEquals(403, refused.getHttpStatus());
        assertTrue(refused.getMessage().contains("VPC endpoint policy"), refused.getMessage());
    }

    /**
     * A copy into a bucket the endpoint's policy allows reads its source as {@code s3:GetObject} on the source
     * object: through an endpoint that allows only the destination's bucket, the read is refused, the caller's own
     * policies allowing it.
     */
    @Test
    void theObjectACopyReadsIsHeldToTheEndpointsPolicy() {
        String authorization = signedBy(USER_KEY);
        routed(through(ONLY_BUCKET_A));

        assertDoesNotThrow(() -> filter.authorizeObjectResource(authorization, "s3:GetObject", BUCKET_A_OBJECT, null,
                null, ACCOUNT, Map.of()));
        assertRefusedByTheEndpoint(assertThrows(AwsException.class, () -> filter.authorizeObjectResource(
                authorization, "s3:GetObject", BUCKET_B_OBJECT, null, null, ACCOUNT, Map.of())));
        assertRefusedByTheEndpoint(assertThrows(AwsException.class, () -> filter.authorizeAdditionalResource(
                authorization, "s3:GetObject", BUCKET_B_OBJECT)));

        routed(FROM_THE_HOST);
        assertDoesNotThrow(() -> filter.authorizeObjectResource(authorization, "s3:GetObject", BUCKET_B_OBJECT, null,
                null, ACCOUNT, Map.of()), "through no endpoint the caller's policies decide alone");
    }

    /**
     * An entry of a batch is refused in its entry by the endpoint's explicit deny, and its neighbour is not: as
     * DeleteObjects checks each key it removes, with the conditions of the request's signature, and as an entry a
     * handler reads is checked.
     */
    @Test
    void anEntryOfABatchIsHeldToTheEndpointsPolicy() {
        String authorization = signedBy(USER_KEY);
        Map<String, List<String>> signature = Map.of("s3:signatureversion", List.of("AWS4-HMAC-SHA256"));
        routed(through(DENIES_DELETES_IN_BUCKET_B));

        assertDoesNotThrow(() -> filter.authorizeAdditionalResource(authorization, "s3:DeleteObject",
                BUCKET_A_OBJECT, null, null, signature));
        assertRefusedByTheEndpoint(assertThrows(AwsException.class, () -> filter.authorizeAdditionalResource(
                authorization, "s3:DeleteObject", BUCKET_B_OBJECT, null, null, signature)));
        assertDoesNotThrow(() -> filter.authorizeEntryResource(authorization, "s3:DeleteObject", BUCKET_A_OBJECT));
        assertRefusedByTheEndpoint(assertThrows(AwsException.class,
                () -> filter.authorizeEntryResource(authorization, "s3:DeleteObject", BUCKET_B_OBJECT)));
    }

    /**
     * An account's root key, which nothing else limits here, is held to the endpoint's policy; through no endpoint
     * it is not checked at all.
     */
    @Test
    void anAccountsRootKeyIsHeldToTheEndpointsPolicy() {
        String authorization = signedBy(ACCOUNT);
        routed(through(ONLY_BUCKET_A));

        assertDoesNotThrow(() -> filter.authorizeAdditionalResource(authorization, "s3:GetObject", BUCKET_A_OBJECT));
        assertRefusedByTheEndpoint(assertThrows(AwsException.class,
                () -> filter.authorizeAdditionalResource(authorization, "s3:GetObject", BUCKET_B_OBJECT)));

        routed(FROM_THE_HOST);
        assertDoesNotThrow(() -> filter.authorizeAdditionalResource(authorization, "s3:GetObject", BUCKET_B_OBJECT));
    }

    /** An endpoint created with no policy has the default one, which allows what the caller's policies allow. */
    @Test
    void anEndpointGivenNoPolicyAllows() {
        String authorization = signedBy(USER_KEY);
        routed(through(null));

        assertDoesNotThrow(() -> filter.authorizeAdditionalResource(authorization, "s3:GetObject", BUCKET_B_OBJECT));
        assertDoesNotThrow(() -> filter.authorizeEntryResource(authorization, "s3:DeleteObject", BUCKET_B_OBJECT));
    }

    /**
     * A policy that allows a read only through one endpoint allows it through that endpoint, and refuses a request
     * from the host and one that arrives on no connection, which carry no {@code aws:SourceVpce}.
     */
    @Test
    void onlyARequestThroughTheEndpointHoldsItsKey() {
        when(iamService.resolveCallerContext(eq(USER_KEY), any())).thenReturn(CallerContext.of(List.of("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"s3:GetObject","Resource":"*",
                  "Condition":{"StringEquals":{"aws:SourceVpce":"vpce-0123456789abcdef0"}}}]}""")));
        String authorization = signedBy(USER_KEY);

        routed(through(null));
        assertDoesNotThrow(() -> filter.authorizeAdditionalResource(authorization, "s3:GetObject", BUCKET_B_OBJECT));

        routed(FROM_THE_HOST);
        AwsException fromTheHost = assertThrows(AwsException.class,
                () -> filter.authorizeAdditionalResource(authorization, "s3:GetObject", BUCKET_B_OBJECT));
        assertEquals(403, fromTheHost.getHttpStatus());

        routed(null);
        assertThrows(AwsException.class,
                () -> filter.authorizeAdditionalResource(authorization, "s3:GetObject", BUCKET_B_OBJECT));
    }
}
