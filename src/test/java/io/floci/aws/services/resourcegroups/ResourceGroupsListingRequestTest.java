package io.floci.aws.services.resourcegroups;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.ec2.Ec2Service;
import jakarta.ws.rs.core.HttpHeaders;
import jakarta.ws.rs.core.MultivaluedHashMap;
import jakarta.ws.rs.core.Response;
import jakarta.ws.rs.core.UriInfo;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.time.Clock;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * What the two listings are held to beside what {@link ResourceGroupsServiceTest} asks of them. A ListGroups page
 * token is bound to the account and the Region it was issued in, and its {@code MaxResults} and {@code NextToken}
 * are read from the query string alone, where the AWS model puts them. A ListGroupResources of a tag-query group
 * reads tagged resources with the caller's own permission to, {@code tag:GetResources}, which the API reference
 * lists among its minimum permissions; a capacity pool's stored members need none.
 */
class ResourceGroupsListingRequestTest {

    private static final String ACCOUNT = "111122223333";
    private static final String OTHER_ACCOUNT = "444455556666";
    private static final String REGION = "eu-west-1";
    private static final String OTHER_REGION = "us-east-1";

    private static final String CALLER = "AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20261220/" + REGION
            + "/resource-groups/aws4_request, SignedHeaders=host, Signature=0";
    private static final String TAGGED = "arn:aws:ec2:" + REGION + ":" + ACCOUNT + ":instance/i-0123456789abcdef0";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AtomicInteger tagReads = new AtomicInteger();
    private ResourceGroupsService service;
    private RequestContext context;
    private RegionResolver regions;
    private IamEnforcementFilter enforcement;
    private HttpHeaders headers;
    private UriInfo uri;
    private ResourceGroupsController controller;

    @BeforeEach
    void setUp() {
        service = new ResourceGroupsService(AccountAwareStorageBackend.inMemory(ACCOUNT), mock(Ec2Service.class),
                Clock.systemUTC(), (region, filters) -> {
                    tagReads.incrementAndGet();
                    return List.of(TAGGED);
                }, (region, stack) -> Optional.empty());
        context = mock(RequestContext.class);
        regions = mock(RegionResolver.class);
        enforcement = mock(IamEnforcementFilter.class);
        headers = mock(HttpHeaders.class);
        uri = mock(UriInfo.class);
        when(context.getAccountId()).thenReturn(ACCOUNT);
        when(regions.resolveRegion(any(HttpHeaders.class))).thenReturn(REGION);
        when(headers.getHeaderString(HttpHeaders.AUTHORIZATION)).thenReturn(CALLER);
        when(uri.getQueryParameters()).thenReturn(new MultivaluedHashMap<>());
        controller = new ResourceGroupsController(service, regions, context, mapper, enforcement);
        service.create(REGION, ACCOUNT, mapper.readTree("""
                {"Name":"dev","ResourceQuery":{"Type":"TAG_FILTERS_1_0",
                 "Query":"{\\"TagFilters\\":[{\\"Key\\":\\"env\\"}]}"}}
                """));
        for (String name : List.of("pool-a", "pool-b")) {
            for (String account : List.of(ACCOUNT, OTHER_ACCOUNT)) {
                for (String region : List.of(REGION, OTHER_REGION)) {
                    service.create(region, account, mapper.readTree("{\"Name\":\"" + name + "\",\"Configuration\":"
                            + ResourceGroupsServiceTest.CONFIGURATION + "}"));
                }
            }
        }
    }

    private JsonNode list(String maxResults, String nextToken, String body) {
        Response response = controller.listGroups(mock(HttpHeaders.class), maxResults, nextToken, body);
        assertEquals(200, response.getStatus());
        return mapper.valueToTree(response.getEntity());
    }

    private static List<String> names(JsonNode listing) {
        return listing.path("GroupIdentifiers").valueStream().map(group -> group.path("GroupName").asString())
                .toList();
    }

    @Test
    void aTokenIsRefusedFromAnotherAccountOrRegion() {
        String token = list("2", null, "{}").path("NextToken").asString();
        assertEquals(List.of("pool-b"), names(list("2", token, "{}")));

        when(context.getAccountId()).thenReturn(OTHER_ACCOUNT);
        assertEquals(List.of("pool-a"), names(list("1", null, "{}")));
        AwsException fromAnotherAccount = assertThrows(AwsException.class, () -> list("2", token, "{}"));
        assertEquals("BadRequestException", fromAnotherAccount.getErrorCode());
        assertEquals(400, fromAnotherAccount.getHttpStatus());

        when(context.getAccountId()).thenReturn(ACCOUNT);
        when(regions.resolveRegion(any(HttpHeaders.class))).thenReturn(OTHER_REGION);
        AwsException fromAnotherRegion = assertThrows(AwsException.class, () -> list("2", token, "{}"));
        assertEquals("BadRequestException", fromAnotherRegion.getErrorCode());
    }

    @Test
    void theBodysMaxResultsAndNextTokenAreNotRead() {
        JsonNode listing = list(null, null, "{\"MaxResults\":0,\"NextToken\":\"ignored\"}");
        assertEquals(List.of("dev", "pool-a", "pool-b"), names(listing));
        assertNull(listing.get("NextToken"));

        JsonNode paged = list("1", null, "{\"MaxResults\":3}");
        assertEquals(List.of("dev"), names(paged));
        assertNotNull(paged.get("NextToken"));
    }

    @Test
    void aBodyThatIsNoObjectIsRefused() {
        for (String body : List.of("[]", "\"groups\"", "7", "{")) {
            AwsException refused = assertThrows(AwsException.class,
                    () -> controller.listGroups(mock(HttpHeaders.class), null, null, body), body);
            assertEquals("BadRequestException", refused.getErrorCode(), body);
            assertEquals(400, refused.getHttpStatus(), body);
        }
        assertEquals(List.of("dev", "pool-a", "pool-b"), names(list(null, null, "")));
        assertEquals(List.of("dev", "pool-a", "pool-b"), names(list(null, null, null)));
    }

    private JsonNode resources(String group) {
        Response response = controller.listGroupResources(headers, uri, "{\"Group\":\"" + group + "\"}");
        assertEquals(200, response.getStatus());
        return mapper.valueToTree(response.getEntity());
    }

    @Test
    void aTagQueryIsAnsweredOnceTheCallerMayReadTaggedResources() {
        JsonNode listing = resources("dev");

        assertEquals(TAGGED, listing.path("ResourceIdentifiers").path(0).path("ResourceArn").asString());
        verify(enforcement).authorizeAdditionalResource(CALLER, "tag:GetResources", "*");
        assertEquals(1, tagReads.get());
    }

    @Test
    void aCallerRefusedTheTagReadIsRefusedAsTheServiceRefusesAndNoTagIsRead() {
        String message = "User: arn:aws:iam::111122223333:user/reader is not authorized to perform: tag:GetResources";
        doThrow(new AwsException("AccessDenied", message, 403)).when(enforcement)
                .authorizeAdditionalResource(CALLER, "tag:GetResources", "*");

        AwsException refused = assertThrows(AwsException.class, () -> resources("dev"));

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals(message, refused.getMessage());
        assertEquals(0, tagReads.get());
    }

    @Test
    void aSearchAsksForTheReadOfTheStackItsQueryNames() {
        String stack = "arn:aws:cloudformation:" + REGION + ":" + ACCOUNT
                + ":stack/app/0a0a0a0a-1111-2222-3333-444444444444";
        String search = "{\"ResourceQuery\":{\"Type\":\"CLOUDFORMATION_STACK_1_0\","
                + "\"Query\":\"{\\\"StackIdentifier\\\":\\\"" + stack + "\\\"}\"}}";
        assertEquals("CLOUDFORMATION_STACK_NOT_EXISTING", mapper.valueToTree(
                        controller.searchResources(headers, uri, search).getEntity())
                .path("QueryErrors").path(0).path("ErrorCode").asString());
        verify(enforcement).authorizeAdditionalResource(CALLER, "cloudformation:DescribeStacks", stack);
        doThrow(new AwsException("AccessDenied", "refused", 403)).when(enforcement)
                .authorizeAdditionalResource(CALLER, "cloudformation:ListStackResources", stack);
        assertEquals("AccessDeniedException", assertThrows(AwsException.class,
                () -> controller.searchResources(headers, uri, search)).getErrorCode());
    }

    /** A key that can no longer be used is answered as it is, not as a refusal of the action. */
    @Test
    void anAnswerOtherThanARefusalIsLeftAsItIs() {
        doThrow(new AwsException("ExpiredTokenException", "The security token included in the request is expired",
                403)).when(enforcement).authorizeAdditionalResource(CALLER, "tag:GetResources", "*");

        assertEquals("ExpiredTokenException",
                assertThrows(AwsException.class, () -> resources("dev")).getErrorCode());
        assertEquals(0, tagReads.get());
    }

    @Test
    void aPoolsStoredMembersNeedNoTagRead() {
        doThrow(new AwsException("AccessDenied", "refused", 403)).when(enforcement)
                .authorizeAdditionalResource(CALLER, "tag:GetResources", "*");

        JsonNode listing = resources("pool-a");

        assertEquals(0, listing.path("ResourceIdentifiers").size());
        verifyNoInteractions(enforcement);
        assertEquals(0, tagReads.get());
    }
}
