package io.floci.aws.services.appconfig;

import io.floci.aws.testing.AwsSdkErrors;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.services.appconfig.model.CreateHostedConfigurationVersionResponse;
import software.amazon.awssdk.services.appconfig.model.GetHostedConfigurationVersionResponse;
import software.amazon.awssdk.services.appconfig.model.HostedConfigurationVersionSummary;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@Timeout(60)
class AppConfigHostedVersionLabelsIntegrationTest extends AppConfigOwnedApplicationFixture {
    private static final Outcome CONFLICT = new Outcome(409, "ConflictException");

    @BeforeEach
    void createApplication() {
        createApplication(false);
    }

    @ParameterizedTest
    @ValueSource(strings = {"a", "release-a", "123x"})
    void labelsRoundTripWithExactContentAndIndependentProfileScope(String label) {
        CreateHostedConfigurationVersionResponse first = create(profile, label, 0, "first");
        CreateHostedConfigurationVersionResponse other = create(independent, label, 0, "other");
        GetHostedConfigurationVersionResponse fetched = get(1);
        assertEquals(label, first.versionLabel());
        assertEquals(label, other.versionLabel());
        assertEquals(label, fetched.versionLabel());
        assertEquals(label, client.listHostedConfigurationVersions(request -> request.applicationId(application)
                .configurationProfileId(profile)).items().getFirst().versionLabel());
        assertEquals(content("first"), first.content());
        assertEquals(content("first"), fetched.content());
        assertEquals(application, fetched.applicationId());
        assertEquals(profile, fetched.configurationProfileId());
        assertEquals(1, first.versionNumber());
        assertEquals(1, other.versionNumber());
    }

    @Test
    void maximumLengthLabelIsRetained() {
        String label = "v".repeat(64);
        assertEquals(label, create(profile, label, null, "maximum").versionLabel());
        assertEquals(label, get(1).versionLabel());
    }

    @ParameterizedTest
    @ValueSource(strings = {"123456", "too-long", "duplicate"})
    void invalidAndDuplicateLabelsRefuseWithoutChangingAnyStoredConfiguration(String kind) {
        create(profile, "release-a", null, "original");
        create(independent, "unrelated", null, "unrelated");
        String label = switch (kind) {
            case "too-long" -> "v".repeat(65);
            case "duplicate" -> "release-a";
            default -> kind;
        };
        assertRefused(new Outcome(400, "BadRequestException"), label, null);
    }

    @Test
    void currentVersionTokenAcceptsAndStaleOrFutureTokensRefuseWithoutConsumingNumbers() {
        assertEquals(1, create(profile, null, 0, "first").versionNumber());
        assertEquals(2, create(profile, null, 1, "second").versionNumber());
        for (int token : List.of(1, 102)) {
            assertRefused(CONFLICT, "refused-" + token, token);
        }
        assertEquals(3, create(profile, null, null, "third").versionNumber());
    }

    @Test
    void versionTokenUsesTheHighestRemainingVersionWhileAllocationRetainsItsHighWaterMark() {
        create(profile, null, null, "first");
        create(profile, null, null, "second");
        delete(2);
        assertRefused(CONFLICT, null, 2);
        CreateHostedConfigurationVersionResponse next = create(profile, null, 1, "remaining-token");
        assertEquals(201, next.sdkHttpResponse().statusCode());
        assertEquals(3, next.versionNumber());
    }

    @Test
    void ordinaryCreationNeverReusesADeletedVersionNumber() {
        create(profile, null, null, "first");
        create(profile, null, null, "second");
        delete(2);
        assertEquals(3, create(profile, null, null, "third").versionNumber());
        assertEquals(List.of(1, 3), versions(null, 50));
    }

    @Test
    void labelsAreCaseSensitiveAndMayBeReusedAfterTheirVersionIsDeleted() {
        create(profile, "release-a", null, "first");
        assertEquals("Release-A", create(profile, "Release-A", null, "distinct").versionLabel());
        delete(1);
        assertEquals("release-a", create(profile, "release-a", null, "reused").versionLabel());
        assertEquals(List.of(3), versions("release-a", 1));
        assertEquals(List.of(2), versions("Release-A", 1));
    }

    @Test
    void exactAndPrefixFiltersPaginateWithoutUnlabeledOrCaseMismatchedEntries() {
        create(profile, "release-a", null, "lower-one");
        create(profile, "release-b", null, "lower-two");
        create(profile, "Release-A", null, "upper");
        create(profile, null, null, "unlabeled");
        Map<String, AwsResponse> before = snapshot();
        assertEquals(List.of(1), versions("release-a", 1));
        assertEquals(List.of(1, 2), versions("release-*", 1));
        assertEquals(List.of(3), versions("Release-*", 1));
        assertEquals(List.of(), versions("release", 1));
        assertEquals(List.of(), versions("missing", 1));
        assertEquals(List.of(1, 2, 3), versions("*", 1));
        assertEquals(before, snapshot());
    }

    private CreateHostedConfigurationVersionResponse create(String selected, String label, Integer latest,
                                                            String content) {
        return client.createHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(selected).description(content).contentType("application/octet-stream")
                .versionLabel(label).latestVersionNumber(latest).content(content(content)));
    }

    private static SdkBytes content(String content) {
        return SdkBytes.fromUtf8String("\u0000" + content + "\u00ff");
    }

    private void assertRefused(Outcome expected, String label, Integer latest) {
        Map<String, AwsResponse> before = snapshot();
        assertEquals(expected, attempt(() -> create(profile, label, latest, "refused")));
        assertEquals(before, snapshot());
    }

    private GetHostedConfigurationVersionResponse get(int number) {
        return client.getHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(profile).versionNumber(number));
    }

    private void delete(int number) {
        assertEquals(204, client.deleteHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(profile).versionNumber(number)).sdkHttpResponse().statusCode());
        AwsSdkErrors.assertAwsError("ResourceNotFoundException", 404, () -> get(number));
    }

    /** The version numbers a list by {@code label} gives, page by page. */
    private List<Integer> versions(String label, int size) {
        List<Integer> numbers = new ArrayList<>();
        client.listHostedConfigurationVersionsPaginator(request -> request.applicationId(application)
                .configurationProfileId(profile).versionLabel(label).maxResults(size)).forEach(page -> {
                    assertTrue(page.items().size() <= size, "Page must respect MaxResults");
                    page.items().stream().map(HostedConfigurationVersionSummary::versionNumber).forEach(numbers::add);
                });
        return numbers.stream().sorted().toList();
    }
}
