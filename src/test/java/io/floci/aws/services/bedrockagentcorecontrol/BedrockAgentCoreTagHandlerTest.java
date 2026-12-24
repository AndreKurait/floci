package io.floci.aws.services.bedrockagentcorecontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.TagDispatcher;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.FieldSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreTagFixtures.invalidTagMaps;
import static io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreTagFixtures.malformedTagBodies;
import static io.floci.aws.services.bedrockagentcorecontrol.BedrockAgentCoreTagFixtures.numberedTags;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class BedrockAgentCoreTagHandlerTest {

    private static final String CUSTOM_REGION = "xx-custom-1";
    private static final String ACCOUNT = "000000000000";
    /** A runtime endpoint's resource, before the id {@link #resourceArn} appends as its name. */
    private static final String ENDPOINT = "runtime/abc123/runtime-endpoint/";
    private static final String API_KEY = "token-vault/default/apikeycredentialprovider/";
    private static final String OAUTH2 = "token-vault/default/oauth2credentialprovider/";
    private static final List<String> RESOURCE_PREFIXES = List.of("runtime/", ENDPOINT, "gateway/", "memory/",
            "harness/", "browser-custom/", "browser-profile/", "code-interpreter-custom/", API_KEY, OAUTH2);

    private final BedrockAgentCoreControlService runtimeService = mock(BedrockAgentCoreControlService.class);
    private final BedrockAgentCoreGatewayService gatewayService = mock(BedrockAgentCoreGatewayService.class);
    private final BedrockAgentCoreMemoryService memoryService = mock(BedrockAgentCoreMemoryService.class);
    private final BedrockAgentCoreHarnessRegistry harnessRegistry = mock(BedrockAgentCoreHarnessRegistry.class);
    private final BedrockAgentCoreToolsService toolsService = mock(BedrockAgentCoreToolsService.class);
    private final BedrockAgentCoreCredentialProviderService credentialProviders =
            mock(BedrockAgentCoreCredentialProviderService.class);
    private final RegionResolver resolver = new RegionResolver(CUSTOM_REGION, ACCOUNT, "aws-cn");
    private final BedrockAgentCoreTagHandler handler = new BedrockAgentCoreTagHandler(runtimeService,
            gatewayService, memoryService, harnessRegistry, toolsService, credentialProviders, resolver);

    private static String endpointArn(String partition) {
        return "arn:" + partition + ":bedrock-agentcore:" + CUSTOM_REGION + ":" + ACCOUNT
                + ":runtime/test-AbCdEfGhIj/runtime-endpoint/prod";
    }

    @Test
    void customRegionOnChinaDeploymentResolvesItsOwnArn() {
        String arn = endpointArn("aws-cn");
        when(runtimeService.getEndpointTagsByArn(CUSTOM_REGION, arn)).thenReturn(Map.of("env", "prod"));

        assertEquals(Map.of("env", "prod"), handler.listTags(CUSTOM_REGION, arn));
    }

    @Test
    void customRegionRejectsAnArnOfAnotherPartition() {
        AwsException e = assertThrows(AwsException.class,
                () -> handler.listTags(CUSTOM_REGION, endpointArn("aws")));

        assertEquals("ResourceNotFoundException", e.getErrorCode());
    }

    private static String resourceArn(String prefix) {
        return "arn:aws-cn:bedrock-agentcore:" + CUSTOM_REGION + ":" + ACCOUNT + ":" + prefix + "abc123";
    }

    static Stream<Arguments> invalidTagRequests() {
        List<Map<String, String>> invalid = new ArrayList<>(invalidTagMaps());
        Map<String, String> nullValue = new HashMap<>();
        nullValue.put("key", null);
        invalid.add(nullValue);
        return RESOURCE_PREFIXES.stream().flatMap(prefix -> invalid.stream().map(tags -> Arguments.of(prefix, tags)));
    }

    @ParameterizedTest
    @MethodSource("invalidTagRequests")
    void rejectsInvalidTagsBeforeAnyBackingServiceMutation(String prefix, Map<String, String> tags) {
        AwsException failure = assertThrows(AwsException.class,
                () -> handler.tagResource(CUSTOM_REGION, resourceArn(prefix), tags));

        assertEquals("ValidationException", failure.getErrorCode());
        verifyNoInteractions(runtimeService, gatewayService, memoryService, harnessRegistry, toolsService,
                credentialProviders);
    }

    static Stream<Arguments> malformedTagRequests() {
        List<String> bodies = malformedTagBodies();
        return RESOURCE_PREFIXES.stream().flatMap(prefix -> bodies.stream().map(body -> Arguments.of(prefix, body)));
    }

    @ParameterizedTest
    @MethodSource("malformedTagRequests")
    void rejectsMalformedTagPayloadsBeforeAnyBackingServiceMutation(String prefix, String body) {
        TagDispatcher dispatcher = new TagDispatcher(List.of(handler), resolver, JacksonConfig.jsonMapper());
        AwsException failure = assertThrows(AwsException.class,
                () -> dispatcher.tagResourcePost(mock(HttpHeaders.class), resourceArn(prefix), body,
                        Response.noContent().build()));

        assertEquals("ValidationException", failure.getErrorCode());
        verifyNoInteractions(runtimeService, gatewayService, memoryService, harnessRegistry, toolsService,
                credentialProviders);
    }

    @ParameterizedTest
    @FieldSource("RESOURCE_PREFIXES")
    void acceptsTheRequestMapBoundariesAndAnEmptyMap(String prefix) {
        Map<String, String> tags = numberedTags(48);
        tags.put("k".repeat(128), "v".repeat(256));
        tags.put("empty", "");
        String arn = resourceArn(prefix);

        handler.tagResource(CUSTOM_REGION, arn, tags);
        handler.tagResource(CUSTOM_REGION, arn, Map.of());

        for (Map<String, String> request : List.of(tags, Map.<String, String>of())) {
            switch (prefix) {
                case "runtime/" -> verify(runtimeService).tagByArn(CUSTOM_REGION, arn, request);
                case ENDPOINT -> verify(runtimeService).tagEndpointByArn(CUSTOM_REGION, arn, request);
                case "gateway/" -> verify(gatewayService).tagByArn(CUSTOM_REGION, arn, request);
                case "memory/" -> verify(memoryService).tagByArn(CUSTOM_REGION, arn, request);
                case "harness/" -> verify(harnessRegistry).tagByArn(CUSTOM_REGION, arn, request);
                case API_KEY, OAUTH2 -> verify(credentialProviders).tagByArn(CUSTOM_REGION, arn, request);
                default -> verify(toolsService).tagByArn(CUSTOM_REGION, arn, request);
            }
        }
    }

    @ParameterizedTest
    @FieldSource("RESOURCE_PREFIXES")
    void keepsEmptyUntagRequestsUnchanged(String prefix) {
        TagDispatcher dispatcher = new TagDispatcher(List.of(handler), resolver, JacksonConfig.jsonMapper());
        UriInfo uri = mock(UriInfo.class);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        String arn = resourceArn(prefix);

        dispatcher.untagResourceForArn(mock(HttpHeaders.class), uri, arn, Response.noContent().build());

        switch (prefix) {
            case "runtime/" -> verify(runtimeService).untagByArn(CUSTOM_REGION, arn, List.of());
            case ENDPOINT -> verify(runtimeService).untagEndpointByArn(CUSTOM_REGION, arn, List.of());
            case "gateway/" -> verify(gatewayService).untagByArn(CUSTOM_REGION, arn, List.of());
            case "memory/" -> verify(memoryService).untagByArn(CUSTOM_REGION, arn, List.of());
            case "harness/" -> verify(harnessRegistry).untagByArn(CUSTOM_REGION, arn, List.of());
            case API_KEY, OAUTH2 -> verify(credentialProviders).untagByArn(CUSTOM_REGION, arn, List.of());
            default -> verify(toolsService).untagByArn(CUSTOM_REGION, arn, List.of());
        }
    }

    /**
     * The {@code agent/<uuid>} and {@code agentEndpoint/<uuid>} ARNs Floci minted before it wrote AgentCore's own forms
     * name no AWS resource, and AWS's own browser and code interpreter take no tags, so the tag routes refuse them
     * before any service is reached.
     */
    @ParameterizedTest
    @ValueSource(strings = {"agent/", "agentEndpoint/", "browser/", "code-interpreter/"})
    void refusesWhatTakesNoTags(String prefix) {
        String arn = resourceArn(prefix);

        for (Executable call : List.<Executable>of(() -> handler.listTags(CUSTOM_REGION, arn),
                () -> handler.tagResource(CUSTOM_REGION, arn, Map.of("env", "prod")),
                () -> handler.untagResource(CUSTOM_REGION, arn, List.of("env")))) {
            assertEquals("ValidationException", assertThrows(AwsException.class, call).getErrorCode());
        }
        verifyNoInteractions(runtimeService, gatewayService, memoryService, harnessRegistry, toolsService,
                credentialProviders);
    }
}
