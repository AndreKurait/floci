package io.floci.aws.services.account;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.RequestContext;
import io.floci.aws.services.account.model.AccountRegion;
import jakarta.ws.rs.WebApplicationException;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class AccountControllerMergeTest {
    private static final String ACCOUNT = "111122223333";
    private static final String REGION = "us-west-2";
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AccountService accounts = mock(AccountService.class);
    private final AccountRegionService regions = mock(AccountRegionService.class);
    private final RequestContext context = mock(RequestContext.class);
    private final AccountController controller = new AccountController(accounts, regions,
            mock(MpaConfigurationService.class), mapper, context);

    @Test
    void regionListingRetainsPaginationAndOmitsTheTokenOnTheLastPage() throws Exception {
        when(context.getAccountId()).thenReturn(ACCOUNT);
        AccountRegion region = new AccountRegion(REGION, "ENABLED");
        when(regions.listRegions(eq(ACCOUNT), any(JsonNode.class)))
                .thenReturn(new PaginatedResult<>(List.of(region), "next-page"))
                .thenReturn(new PaginatedResult<>(List.of(region), null));
        try (Response first = controller.listRegions("{\"MaxResults\":1}")) {
            JsonNode body = (JsonNode) first.getEntity();
            assertEquals(200, first.getStatus());
            assertEquals(REGION, body.path("Regions").path(0).path("RegionName").asString());
            assertEquals("ENABLED", body.path("Regions").path(0).path("RegionOptStatus").asString());
            assertEquals("next-page", body.path("NextToken").asString());
        }
        try (Response last = controller.listRegions("{\"NextToken\":\"next-page\"}")) {
            assertFalse(((JsonNode) last.getEntity()).has("NextToken"));
        }
        verify(regions).listRegions(ACCOUNT, mapper.readTree("{\"MaxResults\":1}"));
        verify(regions).listRegions(ACCOUNT, mapper.readTree("{\"NextToken\":\"next-page\"}"));
        verifyNoInteractions(accounts);
    }

    @Test
    void phoneVerificationRetainsTheAccountRegionAndSeparateStatusResponses() throws Exception {
        when(context.getAccountId()).thenReturn(ACCOUNT);
        when(context.getRegion()).thenReturn(REGION);
        when(accounts.sendPhoneNumberVerification(eq(ACCOUNT), any(JsonNode.class), eq(REGION)))
                .thenReturn("PENDING");
        when(accounts.verifyPhoneNumber(eq(ACCOUNT), any(JsonNode.class))).thenReturn("VERIFIED");
        try (Response sent = controller.sendPhoneNumberVerification("{}")) {
            assertEquals(200, sent.getStatus());
            assertEquals("PENDING", ((JsonNode) sent.getEntity()).path("Status").asString());
        }
        try (Response verified = controller.verifyPhoneNumber("{\"VerificationCode\":\"123456\"}")) {
            assertEquals(200, verified.getStatus());
            assertEquals("VERIFIED", ((JsonNode) verified.getEntity()).path("Status").asString());
        }
        verify(accounts).sendPhoneNumberVerification(ACCOUNT, mapper.readTree("{}"), REGION);
        verify(accounts).verifyPhoneNumber(ACCOUNT, mapper.readTree("{\"VerificationCode\":\"123456\"}"));
        verifyNoInteractions(regions);
    }

    @Test
    void allThreeRoutesRejectTrailingJsonBeforeInvokingAService() {
        assertThrows(WebApplicationException.class, () -> controller.listRegions("{} {}"));
        assertThrows(WebApplicationException.class, () -> controller.sendPhoneNumberVerification("{} {}"));
        assertThrows(WebApplicationException.class, () -> controller.verifyPhoneNumber("{} {}"));
        verifyNoInteractions(accounts, regions);
    }
}
