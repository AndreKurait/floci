package io.floci.aws.core.common;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.amplify.AmplifyWebhookController;
import io.floci.aws.services.amplifygen3.Gen3GitConnectController;
import io.floci.aws.services.amplifygen3.Gen3GitWebhookController;
import io.floci.aws.services.amplifygen3.Gen3SignInController;
import io.floci.aws.services.amplifygen3.Gen3SiteController;
import io.floci.aws.services.apigateway.ApiGatewayAwsExecuteController;
import io.floci.aws.services.apigateway.ApiGatewayExecuteController;
import io.floci.aws.services.apigateway.ApiGatewayUserRequestController;
import io.floci.aws.services.codebuild.CodeBuildWebhookController;
import io.floci.aws.services.cognito.CognitoConfirmUserController;
import io.floci.aws.services.cognito.CognitoUserInfoController;
import io.floci.aws.services.identitystore.ScimController;
import io.floci.aws.services.lambda.ApiGatewayController;
import io.floci.aws.services.lambda.LambdaUrlInvocationController;
import io.floci.aws.services.s3.S3Controller;
import io.floci.aws.services.ses.SesUnsubscribeController;
import io.floci.aws.testing.RestControllers;
import io.restassured.path.xml.XmlPath;
import jakarta.ws.rs.container.ContainerRequestContext;
import jakarta.ws.rs.container.ResourceInfo;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;

import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.matchesPattern;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A request to S3 switched off is refused before S3 sees it, and still names a request ID in S3's shape, 16 uppercase
 * letters and digits.
 */
class ServiceEnabledFilterTest {

    private static final String S3_REQUEST_ID = "[0-9ABCDEFGHJKMNPQRSTVWXYZ]{16}";

    @Test
    void aRefusalOfDisabledS3NamesAnS3ShapedRequestId() {
        ServiceConfigAccess services = mock(ServiceConfigAccess.class);
        when(services.isEnabled("s3")).thenReturn(false);
        ServiceEnabledFilter filter = new ServiceEnabledFilter(services,
                new ResolvedServiceCatalog(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS)));
        filter.resourceInfo = mock(ResourceInfo.class);
        doReturn(S3Controller.class).when(filter.resourceInfo).getResourceClass();
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);

        filter.filter(ctx);

        ArgumentCaptor<Response> refused = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(refused.capture());
        assertThat(refused.getValue().getStatus(), equalTo(400));
        XmlPath body = XmlPath.from((String) refused.getValue().getEntity());
        assertThat(body.getString("ErrorResponse.Error.Code"), equalTo("ServiceNotAvailableException"));
        assertThat(body.getString("ErrorResponse.RequestId"), matchesPattern(S3_REQUEST_ID));
    }

    /** The controllers an unsigned request reaches with every service disabled, and why. */
    private static final Set<String> NOT_REFUSED_HERE = Set.of(
            // The protocol of the request names the service.
            "core.common.AwsJson11Controller", "core.common.AwsJsonCborController", "core.common.AwsJsonController",
            "core.common.AwsQueryController",
            // The ARN or the signature tells which of several services is meant.
            "core.common.SharedTagsController", "core.common.V1TagsController",
            "services.securityadmin.SecurityAdminController",
            // The API tells which of two services has to be on, so the route asks.
            "services.apigateway.ApiGatewayAwsExecuteController", "services.apigateway.ApiGatewayExecuteController",
            "services.apigateway.ApiGatewayUserRequestController",
            // Floci itself.
            "lifecycle.EmulatorInfoController", "lifecycle.HealthController", "lifecycle.UiController",
            "services.iam.DerivedSigningKeyController", "services.iam.IssuedSessionController",
            "services.iam.LambdaIssuedIdentityController",
            // Called only by what the service itself started or handed out.
            "services.appsync.graphql.resolver.ResolverCallbackResource",
            "services.cloudformation.CfnResponseController", "services.cloudformation.CfnWaitConditionController",
            "services.ecs.EcsTaskMetadataController", "services.ecs.EcsTaskMetadataV3Controller",
            "services.eks.EksAuthorizationWebhookController", "services.eks.EksOidcTokenController",
            "services.eks.EksOidcWellKnownController", "services.eks.EksPodIdentityCredentialsController",
            "services.eks.EksPodIdentityWebhookController", "services.eks.EksTokenWebhookController",
            "services.emr.EmrAppUiController", "services.emrserverless.EmrServerlessDashboardController",
            "services.iam.StsWebIdentityWellKnownController", "services.mwaa.MwaaAuthorizationController",
            // For a test to look into a store or to set one up. Other services write into these stores too.
            "services.ec2.Ec2InstanceAgeController", "services.ecr.registry.EcrGcController",
            "services.kinesis.KinesisInspectionController", "services.ses.SesInspectionController",
            "services.sns.SnsInspectionController", "services.sns.SnsPushInspectionController",
            "services.sqs.SqsInspectionController");

    /** A new controller either is off with its service or is named above with the reason why not. */
    @Test
    void anUnsignedRequestReachesNoOtherControllerWithEveryServiceDisabled() throws Exception {
        ServiceEnabledFilter filter = new ServiceEnabledFilter(mock(ServiceConfigAccess.class),
                new ResolvedServiceCatalog(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS)));
        Set<String> reached = new TreeSet<>();
        for (Class<?> controller : RestControllers.all()) {
            filter.resourceInfo = mock(ResourceInfo.class);
            doReturn(controller).when(filter.resourceInfo).getResourceClass();
            ContainerRequestContext ctx = mock(ContainerRequestContext.class);
            UriInfo uri = mock(UriInfo.class);
            when(uri.getPath()).thenReturn("/");
            when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
            when(ctx.getUriInfo()).thenReturn(uri);
            AtomicBoolean refused = new AtomicBoolean();
            doAnswer(call -> {
                refused.set(true);
                return null;
            }).when(ctx).abortWith(any());

            filter.filter(ctx);

            if (!refused.get()) {
                reached.add(controller.getName().substring("io.floci.aws.".length()));
            }
        }

        assertEquals(new TreeSet<>(NOT_REFUSED_HERE), reached);
    }

    private static Stream<Arguments> unsignedRoutes() {
        return Stream.of(arguments("amplify", AmplifyWebhookController.class),
                arguments("amplifygen3", Gen3GitConnectController.class),
                arguments("amplifygen3", Gen3GitWebhookController.class),
                arguments("amplifygen3", Gen3SignInController.class),
                arguments("amplifygen3", Gen3SiteController.class),
                arguments("codebuild", CodeBuildWebhookController.class),
                arguments("cognito-idp", CognitoConfirmUserController.class),
                arguments("cognito-idp", CognitoUserInfoController.class),
                arguments("email", SesUnsubscribeController.class),
                arguments("identitystore", ScimController.class),
                arguments("lambda", LambdaUrlInvocationController.class),
                arguments("lambda", ApiGatewayController.class));
    }

    /** No signature names the service of these, so their class does. */
    @ParameterizedTest
    @MethodSource("unsignedRoutes")
    void anUnsignedRouteIsOffWithItsService(String service, Class<?> controller) {
        ServiceEnabledFilter filter = new ServiceEnabledFilter(mock(ServiceConfigAccess.class),
                new ResolvedServiceCatalog(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS)));
        filter.resourceInfo = mock(ResourceInfo.class);
        doReturn(controller).when(filter.resourceInfo).getResourceClass();
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        UriInfo uri = mock(UriInfo.class);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        when(ctx.getUriInfo()).thenReturn(uri);

        filter.filter(ctx);

        ArgumentCaptor<Response> refused = ArgumentCaptor.forClass(Response.class);
        verify(ctx).abortWith(refused.capture());
        assertEquals(new AwsErrorResponse("ServiceNotAvailableException", "Service " + service + " is not enabled."),
                refused.getValue().getEntity());
    }

    @Test
    void performanceInsightsCanBeDisabledWithoutDisablingRds() {
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().rds().enabled()).thenReturn(true);
        ResolvedServiceCatalog catalog = new ResolvedServiceCatalog(config);
        ServiceEnabledFilter filter = new ServiceEnabledFilter(new ServiceConfigAccess(catalog, config), catalog);
        ContainerRequestContext piRequest = mock(ContainerRequestContext.class);
        ServiceDescriptor pi = catalog.matchTarget("PerformanceInsightsv20180227.GetResourceMetadata")
                .orElseThrow().descriptor();
        when(piRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_JSON_1_1, pi, "GetResourceMetadata",
                        "PerformanceInsightsv20180227.GetResourceMetadata"));
        ContainerRequestContext rdsRequest = mock(ContainerRequestContext.class);
        ServiceDescriptor rds = catalog.byExternalKey("rds").orElseThrow();
        when(rdsRequest.getProperty(AwsProtocolClaimFilter.CLAIM_PROPERTY))
                .thenReturn(new ProtocolClaim(WireProtocol.AWS_QUERY, rds, "DescribeDBInstances", null));

        filter.filter(piRequest);
        filter.filter(rdsRequest);

        ArgumentCaptor<Response> response = ArgumentCaptor.forClass(Response.class);
        verify(piRequest).abortWith(response.capture());
        assertEquals("ServiceNotAvailableException", response.getValue().getHeaderString("X-Amzn-Errortype"));
        verify(rdsRequest, never()).abortWith(any());
    }

    /** Only the API tells whether API Gateway or API Gateway V2 has to be on, also for a signed request. */
    @ParameterizedTest
    @ValueSource(classes = {ApiGatewayAwsExecuteController.class, ApiGatewayExecuteController.class,
            ApiGatewayUserRequestController.class})
    void anApisStageIsLeftToItsRoute(Class<?> controller) {
        ServiceEnabledFilter filter = new ServiceEnabledFilter(mock(ServiceConfigAccess.class),
                new ResolvedServiceCatalog(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS)));
        filter.resourceInfo = mock(ResourceInfo.class);
        doReturn(controller).when(filter.resourceInfo).getResourceClass();
        ContainerRequestContext ctx = mock(ContainerRequestContext.class);
        when(ctx.getHeaderString("Authorization")).thenReturn("AWS4-HMAC-SHA256 "
                + "Credential=key/20261221/us-east-1/execute-api/aws4_request, SignedHeaders=host, Signature=00");

        filter.filter(ctx);

        verify(ctx, never()).abortWith(any());
    }
}
