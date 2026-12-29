package io.floci.aws.services.account;

import io.floci.aws.testing.MutableClock;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.account.AccountClient;
import software.amazon.awssdk.services.account.model.AlternateContact;
import software.amazon.awssdk.services.account.model.ListRegionsResponse;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static io.floci.aws.services.account.AccountRegionViews.TARGET;
import static io.floci.aws.services.account.AccountRegionViews.settled;
import static io.floci.aws.services.account.AccountRegionViews.status;
import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class AccountRegionLifecycleIntegrationTest {

    private static final Map<String, String> COMMERCIAL = commercial();

    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount other = new TestAccount();

    @Inject
    MutableClock clock;

    private final AccountClient client = account.client(AccountClient.builder());

    @Test
    void listsTheCompleteCommercialCatalogIncludingTaipeiAndNewZealand() {
        for (int size : new int[]{50, 17, 1}) {
            assertEquals(COMMERCIAL, list(client, size));
        }
    }

    @Test
    void namedReadsReturnTypedDefaultAndOptInStatesWithExactNames() {
        assertEquals("ENABLED_BY_DEFAULT", status(client, "us-east-1"));
        for (String region : List.of("ap-east-2", "ap-southeast-6", TARGET)) {
            assertEquals("DISABLED", status(client, region));
            assertEquals(region, client.getRegionOptStatus(request -> request.regionName(region)).regionName());
        }
    }

    @Test
    void enablesOneRegionAndRestoresItsWholeAccountProjection() {
        client.enableRegion(request -> request.regionName(TARGET));
        assertEquals("ENABLED", settled(client, clock));
        assertEquals(withTheTargetEnabled(), list(client, 50));
        assertEquals(Map.of(TARGET, "ENABLED"), list(client, 50, "ENABLED"));

        client.disableRegion(request -> request.regionName(TARGET));
        assertEquals("DISABLED", settled(client, clock));
        assertEquals(COMMERCIAL, list(client, 50));
        assertEquals(COMMERCIAL, list(client, 17));
    }

    @Test
    void filtersBeforePagingAndRejectsInvalidPaginationWithoutChangingState() {
        for (String status : List.of("DISABLED", "DISABLING", "ENABLED", "ENABLING", "ENABLED_BY_DEFAULT")) {
            assertEquals(COMMERCIAL.entrySet().stream().filter(region -> region.getValue().equals(status))
                    .collect(Collectors.toMap(Map.Entry::getKey, Map.Entry::getValue)), list(client, 7, status));
        }
        assertInvalid(() -> client.listRegions(request -> request.maxResults(0)));
        assertInvalid(() -> client.listRegions(request -> request.maxResults(51)));
        assertInvalid(() -> client.listRegions(request -> request.nextToken("not-a-token")));
        assertInvalid(() -> client.listRegions(request -> request.regionOptStatusContainsWithStrings("NOT_A_STATUS")));
        assertEquals(COMMERCIAL, list(client, 50));
    }

    @Test
    void enableRefusesADefaultEnabledRegionWithoutChangingItsStatus() {
        assertInvalid(() -> client.enableRegion(request -> request.regionName("us-east-1")));
        assertEquals(COMMERCIAL, list(client, 50));
    }

    @Test
    void disableRefusesADefaultEnabledRegionWithoutChangingItsStatus() {
        assertInvalid(() -> client.disableRegion(request -> request.regionName("us-east-1")));
        assertEquals(COMMERCIAL, list(client, 50));
    }

    @Test
    void invalidNamesAndExplicitStandaloneAccountIdsUseModeledErrors() {
        assertInvalid(() -> client.getRegionOptStatus(request -> request.regionName("not-a-region")));
        assertInvalid(() -> client.enableRegion(request -> request.regionName("")));
        assertInvalid(() -> client.disableRegion(request -> request.regionName("x".repeat(51))));
        assertInvalid(() -> client.listRegions(request -> request.accountId("123")));
        assertAwsError("AccessDeniedException", 403,
                () -> client.listRegions(request -> request.accountId(account.id())));
        assertAwsError("AccessDeniedException", 403,
                () -> client.getRegionOptStatus(request -> request.accountId(account.id()).regionName(TARGET)));
        assertEquals(COMMERCIAL, list(client, 50));
    }

    @Test
    void oneAccountSharesStateAcrossSigningRegionsWhileAnotherAccountStaysSeparate() {
        AccountClient west = account.client(AccountClient.builder(), Region.US_WEST_2);
        assertEquals(COMMERCIAL, list(west, 50));
        client.enableRegion(request -> request.regionName(TARGET));
        assertEquals("ENABLED", settled(west, clock));
        assertEquals(withTheTargetEnabled(), list(west, 50));
        assertEquals(COMMERCIAL, list(other.client(AccountClient.builder()), 50));
    }

    @Test
    void partitionCatalogsRemainSeparateAndRejectTargetsFromAnotherPartition() {
        AccountClient china = account.client(AccountClient.builder(), Region.CN_NORTH_1);
        AccountClient gov = account.client(AccountClient.builder(), Region.US_GOV_WEST_1);
        assertEquals(Map.of("cn-north-1", "ENABLED_BY_DEFAULT", "cn-northwest-1", "ENABLED_BY_DEFAULT"),
                list(china, 50));
        assertEquals(Map.of("us-gov-east-1", "ENABLED_BY_DEFAULT", "us-gov-west-1", "ENABLED_BY_DEFAULT"),
                list(gov, 50));
        assertInvalid(() -> status(china, TARGET));
        assertInvalid(() -> status(gov, TARGET));
        assertEquals(COMMERCIAL, list(client, 50));
    }

    @Test
    void existingAlternateContactSdkLifecycleRemainsAvailable() {
        assertNoSecurityContact();
        client.putAlternateContact(request -> request.alternateContactType("SECURITY").name("Regions").title("Owner")
                .emailAddress("account-audit@example.com").phoneNumber("+12025550123"));
        assertEquals(AlternateContact.builder().alternateContactType("SECURITY").name("Regions").title("Owner")
                        .emailAddress("account-audit@example.com").phoneNumber("+12025550123").build(),
                client.getAlternateContact(request -> request.alternateContactType("SECURITY")).alternateContact());
        client.deleteAlternateContact(request -> request.alternateContactType("SECURITY"));
        assertNoSecurityContact();
    }

    private void assertNoSecurityContact() {
        assertAwsError("ResourceNotFoundException", 404,
                () -> client.getAlternateContact(request -> request.alternateContactType("SECURITY")));
    }

    private static void assertInvalid(Runnable call) {
        assertAwsError("ValidationException", 400, call::run);
    }

    /** The Regions with one of {@code statuses}, all where none is given, read in pages of {@code size}. */
    private static Map<String, String> list(AccountClient client, int size, String... statuses) {
        Map<String, String> regions = new HashMap<>();
        Set<String> tokens = new HashSet<>();
        String token = null;
        do {
            String next = token;
            ListRegionsResponse page = client.listRegions(request -> request.maxResults(size).nextToken(next)
                    .regionOptStatusContainsWithStrings(statuses));
            assertTrue(page.regions().size() <= size);
            page.regions().forEach(region -> assertNull(
                    regions.put(region.regionName(), region.regionOptStatusAsString()), "A Region is listed once"));
            token = page.nextToken();
            if (token != null) {
                assertFalse(page.regions().isEmpty());
                assertTrue(tokens.add(token), "Each page has its own token");
            }
        } while (token != null);
        return regions;
    }

    private static Map<String, String> withTheTargetEnabled() {
        Map<String, String> regions = new HashMap<>(COMMERCIAL);
        regions.put(TARGET, "ENABLED");
        return regions;
    }

    private static Map<String, String> commercial() {
        Map<String, String> regions = new HashMap<>();
        List.of("ap-northeast-1", "ap-northeast-2", "ap-northeast-3", "ap-south-1",
                "ap-southeast-1", "ap-southeast-2", "ca-central-1", "eu-central-1", "eu-north-1",
                "eu-west-1", "eu-west-2", "eu-west-3", "sa-east-1", "us-east-1", "us-east-2",
                "us-west-1", "us-west-2").forEach(name -> regions.put(name, "ENABLED_BY_DEFAULT"));
        List.of("af-south-1", "ap-east-1", "ap-east-2", "ap-south-2", "ap-southeast-3",
                "ap-southeast-4", "ap-southeast-5", "ap-southeast-6", "ap-southeast-7", "ca-west-1",
                "eu-central-2", "eu-south-1", "eu-south-2", "il-central-1", "me-central-1",
                "me-south-1", "me-west-1", "mx-central-1", "sa-west-1").forEach(name -> regions.put(name, "DISABLED"));
        return regions;
    }
}
