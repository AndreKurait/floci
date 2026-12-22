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
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.List;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * A Step Functions {@code TestState} that asks for its secrets to be revealed also needs
 * {@code states:RevealSecrets}: a caller allowed {@code states:TestState} alone is refused when the request asks
 * for them and is not when it does not. Decided by the real evaluator.
 */
class IamEnforcementFilterRevealSecretsTest {

    private static final String ACCOUNT = "000000000000";
    private static final String RESOURCE = "*";
    private static final String AUTHORIZATION = "AWS4-HMAC-SHA256 Credential=AKIAUSER/20261220/us-east-1/states/"
            + "aws4_request, SignedHeaders=host, Signature=abc";
    private static final String ALLOWS_TEST_STATE_ALONE = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"states:TestState","Resource":"*"}]}""";
    private static final String ALLOWS_REVEALING_TOO = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Action":["states:TestState","states:RevealSecrets"],"Resource":"*"}]}""";

    @Test
    void revealingSecretsNeedsItsOwnAction() {
        ContainerRequestContext refused = request();
        filter(ALLOWS_TEST_STATE_ALONE, "{\"revealSecrets\":true}").filter(refused);
        verify(refused).abortWith(any());

        ContainerRequestContext notAsked = request();
        filter(ALLOWS_TEST_STATE_ALONE, "{\"revealSecrets\":false}").filter(notAsked);
        verify(notAsked, never()).abortWith(any());

        ContainerRequestContext allowed = request();
        filter(ALLOWS_REVEALING_TOO, "{\"revealSecrets\":true}").filter(allowed);
        verify(allowed, never()).abortWith(any());
    }

    private static ContainerRequestContext request() {
        ContainerRequestContext request = mock(ContainerRequestContext.class);
        when(request.getHeaderString("Authorization")).thenReturn(AUTHORIZATION);
        return request;
    }

    /** A filter for a caller holding {@code policy}, whose request's JSON body is {@code body}. */
    private static IamEnforcementFilter filter(String policy, String body) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        EmulatorConfig.ServicesConfig services = mock(EmulatorConfig.ServicesConfig.class);
        EmulatorConfig.IamServiceConfig iamConfig = mock(EmulatorConfig.IamServiceConfig.class);
        when(config.partitions()).thenReturn(mock(EmulatorConfig.PartitionsConfig.class));
        when(config.services()).thenReturn(services);
        when(config.defaultRegion()).thenReturn("us-east-1");
        when(services.iam()).thenReturn(iamConfig);
        when(iamConfig.enforcementEnabled()).thenReturn(true);
        AccountResolver accountResolver = mock(AccountResolver.class);
        when(accountResolver.extractAccessKeyId(AUTHORIZATION)).thenReturn("AKIAUSER");
        when(accountResolver.resolve(AUTHORIZATION)).thenReturn(ACCOUNT);
        IamService iamService = mock(IamService.class);
        when(iamService.effectiveScpLevels(anyString())).thenReturn(null);
        when(iamService.resolveCallerContext(eq("AKIAUSER"), any()))
                .thenReturn(CallerContext.of(List.of(policy)));
        RequestContext requestContext = new RequestContext();
        requestContext.setAccountId(ACCOUNT);
        requestContext.setRegion("us-east-1");
        requestContext.setPartition("aws");
        ResolvedServiceCatalog catalog = mock(ResolvedServiceCatalog.class);
        when(catalog.canonicalCredentialScope(anyString())).thenAnswer(call -> call.getArgument(0));
        IamActionRegistry actionRegistry = mock(IamActionRegistry.class);
        when(actionRegistry.operationForRoute(any(), any(), any())).thenAnswer(call -> call.getArgument(1));
        when(actionRegistry.routedScope(any())).thenAnswer(call -> call.getArgument(0));
        when(actionRegistry.resolve(eq("states"), any())).thenReturn("states:TestState");
        ResourceArnBuilder arnBuilder = mock(ResourceArnBuilder.class);
        when(arnBuilder.buildResources(any(), any(), any(), any(), any(), any())).thenReturn(List.of(RESOURCE));
        when(arnBuilder.build(any(), any(), any(), any())).thenReturn(RESOURCE);
        JsonNode json = new ObjectMapper().readTree(body);
        when(arnBuilder.readJsonBody(any())).thenReturn(json);
        IamConditionContextResolver conditions = mock(IamConditionContextResolver.class);
        when(conditions.withMadeResources(any(), any(), any(), any(), any(), any(), any()))
                .thenAnswer(call -> call.getArgument(6));
        when(conditions.withResourceContext(any(), anyString(), anyString())).thenAnswer(call -> call.getArgument(0));
        return new IamEnforcementFilter(config, accountResolver, iamService,
                new IamPolicyEvaluator(new ObjectMapper()), actionRegistry,
                new AwsQueryServiceResolver(catalog), arnBuilder, requestContext, conditions,
                mock(CloudTrailService.class), mock(CurrentVertxRequest.class), catalog,
                mock(SessionAccountLookup.class), null, null, Clock.systemUTC(), null, null, null);
    }
}
