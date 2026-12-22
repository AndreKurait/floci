package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RequestOperationResolver.ResolvedOperation;
import io.floci.aws.services.aps.ApsDataPlaneController;
import io.floci.aws.services.cloudfront.CloudFrontServingController;
import io.floci.aws.services.iam.IamActionRegistry;
import io.floci.aws.services.iam.ResourceArnBuilder;
import io.floci.aws.services.iot.IotController;
import io.floci.aws.services.s3.S3Controller;
import io.floci.aws.services.securityadmin.SecurityAdminController;
import io.floci.aws.testing.ParallelLocks;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MediaType;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.MultivaluedMap;
import jakarta.ws.rs.core.UriInfo;
import org.jboss.resteasy.reactive.server.core.ResteasyReactiveRequestContext;
import org.jboss.resteasy.reactive.server.mapping.RuntimeResource;
import org.jboss.resteasy.reactive.server.spi.ResteasyReactiveContainerRequestContext;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.parallel.ResourceAccessMode;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * {@link RequestOperationResolver} on its own, outside {@link IamEnforcementFilter}, with the real service catalog
 * and action rules: each protocol resolves to the service that serves the request and the operation it calls there.
 */
@ResourceLock(value = ParallelLocks.PORTS, mode = ResourceAccessMode.READ)
class RequestOperationResolverTest {

    private static final String SIGNED_FOR = "AWS4-HMAC-SHA256 "
            + "Credential=AKIAEXAMPLE/20261117/us-east-1/%s/aws4_request, "
            + "SignedHeaders=host;x-amz-date, Signature=deadbeef";

    private final ResolvedServiceCatalog catalog =
            new ResolvedServiceCatalog(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));
    private final RequestOperationResolver resolver = new RequestOperationResolver(new IamActionRegistry(),
            new AwsQueryServiceResolver(catalog), new ResourceArnBuilder(JacksonConfig.jsonMapper()), catalog);

    @Test
    void aQueryCallResolvesToTheOperationItsActionNames() {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("Action", "DescribeInstances");
        query.add("Version", "2016-11-15");
        ContainerRequestContext ctx = request("GET", "/", query, Map.of(),
                new ProtocolClaim(WireProtocol.AWS_QUERY, catalog.byExternalKey("ec2").orElseThrow(), null, null));

        ResolvedOperation resolved = resolver.resolve(SIGNED_FOR.formatted("ec2"), "ec2", ctx, null);

        assertEquals(new ResolvedOperation("ec2", "ec2:DescribeInstances", "ec2:DescribeInstances"), resolved);
    }

    @Test
    void aJsonCallResolvesToTheOperationItsTargetNames() {
        ContainerRequestContext ctx = request("POST", "/", new MultivaluedHashMap<>(),
                Map.of("X-Amz-Target", "Kinesis_20131202.PutRecord"), jsonClaim("kinesis", "PutRecord"));

        ResolvedOperation resolved = resolver.resolve(SIGNED_FOR.formatted("kinesis"), "kinesis", ctx, null);

        assertEquals(new ResolvedOperation("kinesis", "kinesis:PutRecord", "kinesis:PutRecord"), resolved);
    }

    @Test
    void aCallIsResolvedAsTheServiceThatServesItRatherThanTheScopeItIsSignedFor() {
        ContainerRequestContext ctx = request("POST", "/", new MultivaluedHashMap<>(),
                Map.of("X-Amz-Target", "DynamoDB_20120810.PutItem"), jsonClaim("dynamodb", "PutItem"));

        ResolvedOperation resolved = resolver.resolve(SIGNED_FOR.formatted("sqs"), "sqs", ctx, null);

        assertEquals("dynamodb", resolved.credentialScope());
        assertEquals("dynamodb:PutItem", resolved.action());
    }

    @Test
    void aRestRequestIsResolvedByItsRouteAndNotByAnXAmzTargetItCarries() {
        ContainerRequestContext ctx = request("GET", "/bucket/key", new MultivaluedHashMap<>(),
                Map.of("X-Amz-Target", "Kinesis_20131202.DeleteStream"), ProtocolClaim.rest());
        ResourceInfo route = mock(ResourceInfo.class);
        doReturn(S3Controller.class).when(route).getResourceClass();

        ResolvedOperation resolved = resolver.resolve(SIGNED_FOR.formatted("s3"), "s3", ctx, route);

        assertEquals(new ResolvedOperation("s3", "s3:GetObject", "s3:GetObject"), resolved);
    }

    @Test
    void aViewerRequestADistributionServesMapsNoActionWhateverItIsSignedFor() {
        // Signed for S3, the serving path would otherwise read as GetObject on a bucket named _cloudfront.
        ContainerRequestContext ctx = request("GET", "/_cloudfront/E2EXAMPLE/index.html", new MultivaluedHashMap<>(),
                Map.of(), ProtocolClaim.rest());
        ResourceInfo route = mock(ResourceInfo.class);
        doReturn(CloudFrontServingController.class).when(route).getResourceClass();

        ResolvedOperation resolved = resolver.resolve(SIGNED_FOR.formatted("s3"), "s3", ctx, route);

        assertEquals(new ResolvedOperation("s3", null), resolved);
    }

    @Test
    void aRequestNoRuleMapsKeepsTheScopeItIsSignedFor() {
        MultivaluedMap<String, String> query = new MultivaluedHashMap<>();
        query.add("Version", "2016-11-15");
        ContainerRequestContext ctx = request("GET", "/", query, Map.of(),
                new ProtocolClaim(WireProtocol.AWS_QUERY, catalog.byExternalKey("ec2").orElseThrow(), null, null));

        ResolvedOperation resolved = resolver.resolve(SIGNED_FOR.formatted("ec2"), "ec2", ctx, null);

        assertEquals(new ResolvedOperation("ec2", null, null), resolved);
    }

    /** The three routes Floci serves under a method AWS IoT does not give them. */
    @ParameterizedTest
    @CsvSource({
            "PUT, /rules/ruleA",
            "GET, /attached-policies/arn:aws:iot:us-east-1:000000000000:cert%2Fabc",
            "GET, /policy-targets/policyA"})
    void aMethodTheModelDoesNotGiveOnItsPathIsNoOperationOfTheService(String method, String path) {
        ContainerRequestContext ctx = restRequest(method, path);
        ResourceInfo route = servedBy(IotController.class);

        assertEquals(new ResolvedOperation("iot", null), resolver.unmodeledRoute(ctx, route));
        // S3's object routes take each path too, so a request signed for S3 is not one of its operations either.
        for (String signedFor : List.of("iot", "s3")) {
            assertEquals(new ResolvedOperation("iot", null),
                    resolver.resolve(SIGNED_FOR.formatted(signedFor), signedFor, ctx, route));
        }
    }

    @Test
    void aRequestAnyRouteTakesOrNoModelGivesThePathOfIsNotOnAnUnmodeledRoute() {
        ResourceInfo iot = servedBy(IotController.class);

        assertNull(resolver.unmodeledRoute(restRequest("POST", "/rules/ruleA"), iot));
        // The Jobs data plane's route, which the same controller serves beside the control plane's.
        assertNull(resolver.unmodeledRoute(restRequest("PUT", "/things/thingA/jobs/$next"), iot));
        assertNull(resolver.unmodeledRoute(restRequest("OPTIONS", "/rules/ruleA"), iot));
        assertNull(resolver.unmodeledRoute(restRequest("PUT", "/no/such/path"), iot));
        assertNull(resolver.unmodeledRoute(restRequest("POST", "/_cloudfront/E2EXAMPLE/index.html"),
                servedBy(CloudFrontServingController.class)));
        // S3's model gives POST on a bucket's path, with a query a browser's form POST does not carry: S3 authorizes
        // that one itself, from the credential in the form.
        assertNull(resolver.unmodeledRoute(restRequest("POST", "/bucket"), servedBy(S3Controller.class)));
        assertNull(resolver.unmodeledRoute(restRequest("POST", "/bucket/"), servedBy(S3Controller.class)));
        assertNull(resolver.unmodeledRoute(restRequest("PUT", "/rules/ruleA"), null));
    }

    /**
     * Each route of the Prometheus-compatible APIs' table, the one their controller serves, is its API's action,
     * {@code aps:QueryMetrics}, on the routes of the {@code aps-prometheus} model the route table holds them as.
     */
    @Test
    void eachPrometheusRouteTheControllerServesIsItsApisAction() throws IOException {
        JsonNode table;
        try (InputStream in = getClass().getClassLoader().getResourceAsStream("aws/aps-prometheus-apis.json")) {
            table = JacksonConfig.jsonMapper().readTree(in);
        }
        int routes = 0;
        for (JsonNode api : table.path("apis")) {
            for (JsonNode route : api.path("routes")) {
                String method = route.path("method").asText();
                String path = route.path("path").asText().replaceAll("\\{[^}]+}", "x-1");
                ContainerRequestContext ctx = dispatched(ApsDataPlaneController.class, "/_aps", method, path);
                assertEquals("aps:" + api.path("name").asText(),
                        resolver.resolve(SIGNED_FOR.formatted("aps"), "aps", ctx, servedBy(ApsDataPlaneController.class))
                                .action(), method + " " + path);
                // No route of the control plane's model ties it: the router's workspaceId is one segment.
                assertFalse(IamActionRegistry.ambiguousRoute("aps", ctx), method + " " + path);
                routes++;
            }
        }
        assertEquals(22, routes);
    }

    /**
     * A request the Prometheus-compatible APIs' controller serves is matched on their routes alone ({@link
     * IamRouteModel}): the method picks the API where two share a path, a longer path is not taken by a shorter one, and
     * a path beneath a workspace that no API is served on, or one sent with a method its API does not take, is matched
     * to no operation. It is never the control plane's DescribeWorkspace or DeleteWorkspace, whose
     * {@code /workspaces/{workspaceId}} takes every such path once a label may span the slashes of a moved request.
     */
    @ParameterizedTest
    @CsvSource({
            "GET, /alertmanager/api/v2/alerts, aps:ListAlertManagerAlerts",
            "POST, /alertmanager/api/v2/alerts, aps:CreateAlertManagerAlerts",
            "GET, /alertmanager/api/v2/alerts/groups, aps:ListAlertManagerAlertGroups",
            "GET, /alertmanager/api/v2/silence/abc, aps:GetAlertManagerSilence",
            "DELETE, /alertmanager/api/v2/silence/abc, aps:DeleteAlertManagerSilence",
            "GET, /api/v1/label/job/values, aps:GetLabels",
            "GET, /api/v1/no_such_api, ",
            "DELETE, /api/v1/no_such_api, ",
            "POST, /api/v1/no_such_api, ",
            "GET, /api/v1/label/job, ",
            "DELETE, /alertmanager/api/v2/alerts/groups, ",
            "PUT, /api/v1/query, ",
            "POST, /alertmanager/api/v2/silence/abc, ",
            "POST, /alias, ",
            "GET, /rulegroupsnamespaces/ns, "})
    void aPrometheusRequestIsMatchedOnItsApisRoutesAlone(String method, String api, String action) {
        String path = "/workspaces/ws-00000000-0000-4000-8000-000000000000" + api;
        ContainerRequestContext ctx = dispatched(ApsDataPlaneController.class, "/_aps", method, path);

        ResolvedOperation resolved = resolver.resolve(SIGNED_FOR.formatted("aps"), "aps", ctx,
                servedBy(ApsDataPlaneController.class));

        assertEquals(action, resolved.action());
        assertEquals("aps", resolved.credentialScope());
    }

    @ParameterizedTest
    @CsvSource({
            "GET, /admin, , guardduty, guardduty:ListOrganizationAdminAccounts",
            "GET, /admin, macie2, macie2, macie2:ListOrganizationAdminAccounts",
            "GET, /members, , macie2, macie2:ListMembers",
            "GET, /members, securityhub, securityhub, securityhub:ListMembers",
            "POST, /members, securityhub, securityhub, securityhub:CreateMembers"})
    void aRouteSeveralServicesShareIsTheSignedServicesAndElseOneOfThem(String method, String path, String signedFor,
                                                                       String scope, String action) {
        ResolvedOperation resolved = resolver.restRoute(restRequest(method, path),
                servedBy(SecurityAdminController.class), signedFor);

        assertEquals(scope, resolved.credentialScope());
        assertEquals(action, resolved.action());
    }

    /**
     * A REST request for {@code path} that a route filter moved under {@code prefix} and the router dispatched to
     * {@code controller}, with the values the router gives its {@code /workspaces/{workspaceId}/{route}} parameters.
     */
    private static ContainerRequestContext dispatched(Class<?> controller, String prefix, String method, String path) {
        ResteasyReactiveContainerRequestContext ctx = mock(ResteasyReactiveContainerRequestContext.class);
        stubbed(ctx, method, prefix + path, new MultivaluedHashMap<>(), Map.of(), ProtocolClaim.rest());
        String[] segments = path.split("/", 4);
        MultivaluedMap<String, String> parameters = new MultivaluedHashMap<>();
        parameters.add("workspaceId", segments[2]);
        parameters.add("route", segments[3]);
        UriInfo uri = ctx.getUriInfo();
        when(uri.getPathParameters()).thenReturn(parameters);
        when(ctx.getProperty(SignedServiceRoute.INTERNAL_PREFIX_PROPERTY)).thenReturn(prefix);
        RuntimeResource target = mock(RuntimeResource.class);
        doReturn(controller).when(target).getResourceClass();
        ResteasyReactiveRequestContext routed = mock(ResteasyReactiveRequestContext.class);
        when(routed.getTarget()).thenReturn(target);
        when(routed.getPathWithoutPrefix()).thenReturn(prefix + path);
        when(ctx.getServerRequestContext()).thenReturn(routed);
        return ctx;
    }

    private static ContainerRequestContext restRequest(String method, String path) {
        return request(method, path, new MultivaluedHashMap<>(), Map.of(), ProtocolClaim.rest());
    }

    private static ResourceInfo servedBy(Class<?> controller) {
        ResourceInfo route = mock(ResourceInfo.class);
        doReturn(controller).when(route).getResourceClass();
        return route;
    }

    private ProtocolClaim jsonClaim(String service, String operation) {
        ServiceDescriptor descriptor = catalog.byExternalKey(service).orElseThrow();
        return new ProtocolClaim(WireProtocol.AWS_JSON_1_1, descriptor, operation, null);
    }

    private static ContainerRequestContext request(String method, String path, MultivaluedMap<String, String> query,
                                                   Map<String, String> headers, ProtocolClaim claim) {
        return stubbed(mock(ContainerRequestContext.class), method, path, query, headers, claim);
    }

    private static ContainerRequestContext stubbed(ContainerRequestContext ctx, String method, String path,
                                                   MultivaluedMap<String, String> query, Map<String, String> headers,
                                                   ProtocolClaim claim) {
        when(ctx.getMethod()).thenReturn(method);
        when(ctx.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY)).thenReturn(claim);
        when(ctx.getHeaderString(anyString())).thenAnswer(invocation -> headers.get(invocation.<String>getArgument(0)));
        when(ctx.getMediaType()).thenReturn("POST".equals(method)
                ? MediaType.valueOf("application/x-amz-json-1.1") : null);
        UriInfo uri = mock(UriInfo.class);
        when(uri.getPath()).thenReturn(path);
        when(uri.getRequestUri()).thenReturn(URI.create("http://localhost:4566" + path));
        when(uri.getBaseUri()).thenReturn(URI.create("http://localhost:4566/"));
        when(uri.getQueryParameters()).thenReturn(query);
        when(uri.getPathParameters()).thenReturn(new MultivaluedHashMap<>());
        when(ctx.getUriInfo()).thenReturn(uri);
        return ctx;
    }
}
