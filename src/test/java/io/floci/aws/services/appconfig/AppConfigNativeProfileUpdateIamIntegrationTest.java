package io.floci.aws.services.appconfig;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.SignedIamUsers;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.http.apache.ApacheHttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.GetConfigurationProfileResponse;
import software.amazon.awssdk.services.appconfig.model.Validator;

import java.net.URI;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
@Timeout(90)
class AppConfigNativeProfileUpdateIamIntegrationTest extends AppConfigOwnedApplicationFixture {
    private static final String APPLICATIONS = "arn:aws:appconfig:us-east-1:000000000000:application/";

    @TestHTTPResource("/")
    URI endpoint;

    @Override
    String accessKey() {
        return "test";
    }

    @BeforeEach
    void createVersionedApplication() {
        createVersionedApplication(true);
    }

    @AfterEach
    @Override
    void deleteApplication() {
        super.deleteApplication();
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "application", "profile", "sibling", "denyApplication", "denyProfile"})
    void missingOrDeniedCanonicalGrantRefusesBeforeDeclarationValidation(String grantCase) throws Exception {
        String applicationArn = APPLICATIONS + application;
        String profileArn = applicationArn + "/configurationprofile/" + profile;
        String siblingArn = applicationArn + "/configurationprofile/" + independent;
        List<Map<String, Object>> statements = switch (grantCase) {
            case "none" -> List.of(Map.of("Effect", "Allow", "Action", "appconfig:GetApplication", "Resource", "*"));
            case "application" -> List.of(statement("Allow", List.of(applicationArn)));
            case "profile" -> List.of(statement("Allow", List.of(profileArn)));
            case "sibling" -> List.of(statement("Allow", List.of(applicationArn, siblingArn)));
            case "denyApplication" -> List.of(statement("Allow", List.of("*")),
                    statement("Deny", List.of(applicationArn)));
            case "denyProfile" -> List.of(statement("Allow", List.of("*")), statement("Deny", List.of(profileArn)));
            default -> throw new AssertionError(grantCase);
        };
        Map<String, AwsResponse> before = snapshot();
        Validator declaration = schemaValidator(SCHEMA);
        try (SignedIamUsers.User user = user(statements);
             AppConfigClient caller = clientOf(user)) {
            for (boolean names : List.of(false, true)) {
                Outcome result = attempt(() -> caller.updateConfigurationProfile(request -> request
                        .applicationId(names ? marker : application)
                        .configurationProfileId(names ? marker + "-primary" : profile)
                        .name(marker + "-must-not-persist").validators(declaration, declaration, declaration)));
                assertAll(() -> assertEquals(new Outcome(403, "AccessDeniedException"), result),
                        () -> assertEquals(before, snapshot()));
            }
        }
    }

    @Test
    void exactApplicationAndProfileGrantsAllowUpdatesByIdsAndNames() throws Exception {
        String applicationArn = APPLICATIONS + application;
        String profileArn = applicationArn + "/configurationprofile/" + profile;
        try (SignedIamUsers.User user = user(List.of(statement("Allow", List.of(applicationArn, profileArn))));
             AppConfigClient caller = clientOf(user)) {
            Map<String, AwsResponse> beforeInvalid = snapshot();
            Validator invalid = schemaValidator(SCHEMA);
            Outcome rejected = attempt(() -> caller.updateConfigurationProfile(request -> request
                    .applicationId(application).configurationProfileId(profile)
                    .name(marker + "-must-not-persist").validators(invalid, invalid, invalid)));
            assertAll(() -> assertEquals(new Outcome(400, "BadRequestException"), rejected),
                    () -> assertEquals(beforeInvalid, snapshot()));
            for (boolean names : List.of(false, true)) {
                GetConfigurationProfileResponse before = getProfile();
                Map<String, AwsResponse> unrelated = snapshotWithout("profile/" + profile, "profiles");
                String description = marker + (names ? "-by-name" : "-by-id");
                assertEquals(200, caller.updateConfigurationProfile(request -> request
                        .applicationId(names ? marker : application)
                        .configurationProfileId(names ? marker + "-primary" : profile)
                        .description(description)).sdkHttpResponse().statusCode());
                assertEquals(modeled(before.toBuilder().description(description).build()), modeled(getProfile()));
                assertEquals(unrelated, snapshotWithout("profile/" + profile, "profiles"));
            }
        }
    }

    private static Map<String, Object> statement(String effect, List<String> resources) {
        return Map.of("Effect", effect, "Action", "appconfig:UpdateConfigurationProfile", "Resource", resources);
    }

    private SignedIamUsers.User user(List<Map<String, Object>> statements) throws Exception {
        return SignedIamUsers.createUser(endpoint, "profile-update-iam-", "update",
                JSON.writeValueAsString(Map.of("Version", "2012-10-17", "Statement", statements)));
    }

    private AppConfigClient clientOf(SignedIamUsers.User user) {
        return AwsTestClients.create(AppConfigClient.builder(), user.accessKeyId(), user.secretAccessKey(),
                Region.US_EAST_1, ApacheHttpClient.builder(), endpoint);
    }
}
