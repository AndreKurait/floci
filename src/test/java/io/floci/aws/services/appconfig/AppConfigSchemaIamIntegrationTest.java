package io.floci.aws.services.appconfig;

import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.floci.aws.testutil.AwsRequestSigner;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.GetConfigurationProfileResponse;
import software.amazon.awssdk.services.appconfig.model.GetHostedConfigurationVersionResponse;
import software.amazon.awssdk.services.appconfig.model.ValidateConfigurationResponse;
import software.amazon.awssdk.services.appconfig.model.Validator;
import software.amazon.awssdk.services.iam.model.AccessKey;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** ValidateConfiguration is checked on the application and on the profile, before anything is validated. */
@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class AppConfigSchemaIamIntegrationTest {
    private static final String ACTION = "\"appconfig:ValidateConfiguration\"";
    private static final String SCHEMA = "{\"type\":\"integer\",\"minimum\":1}";
    private static final int VALID = 1;
    private static final int INVALID = 2;

    @RegisterExtension
    final TestAccount account = new TestAccount();

    @TestHTTPResource("/")
    URI endpoint;

    @ParameterizedTest
    @CsvSource({"us-east-1,aws", "cn-north-1,aws-cn", "us-gov-west-1,aws-us-gov"})
    void bothCanonicalResourceGrantsAreRequiredForIdsAndNames(String region, String partition) {
        Fixture fixture = new Fixture(region, partition);
        List<String> before = fixture.stored();
        fixture.refused(fixture.caller(IamTestPolicies.allow(ACTION, fixture.applicationArn)), false, VALID);
        fixture.refused(fixture.caller(IamTestPolicies.allow(ACTION, fixture.arn(fixture.profile))), false, VALID);
        fixture.refused(fixture.caller(IamTestPolicies.allow(ACTION, fixture.applicationArn,
                fixture.arn(fixture.sibling))), false, VALID);
        AppConfigClient caller = fixture.caller(IamTestPolicies.allow(ACTION, fixture.applicationArn,
                fixture.arn(fixture.profile)));
        for (boolean names : List.of(false, true)) {
            assertEquals(204, fixture.validate(caller, names, VALID).sdkHttpResponse().statusCode());
        }
        assertAwsError("BadRequestException", 400, () -> fixture.validate(caller, false, INVALID));
        assertEquals(before, fixture.stored());
    }

    @ParameterizedTest
    @CsvSource({"us-east-1,aws", "cn-north-1,aws-cn", "us-gov-west-1,aws-us-gov"})
    void explicitDenyOnEitherResourcePrecedesValidationAndKeepsEveryStoredField(String region, String partition) {
        Fixture fixture = new Fixture(region, partition);
        List<String> before = fixture.stored();
        for (String denied : List.of(fixture.applicationArn, fixture.arn(fixture.profile))) {
            AppConfigClient caller = fixture.caller(IamTestPolicies.both(IamTestPolicies.allow(ACTION, "*"),
                    IamTestPolicies.deny(IamTestPolicies.allow(ACTION, denied))));
            fixture.refused(caller, false, INVALID);
            fixture.refused(caller, true, INVALID);
        }
        assertEquals(before, fixture.stored());
    }

    @Test
    void aValidationPathVariantCannotSkipTheRequiredGrant() throws Exception {
        Fixture fixture = new Fixture("us-east-1", "aws");
        AccessKey user = account.user(IamTestPolicies.allow("\"appconfig:GetApplication\"", "*"));
        AwsRequestSigner signer = AwsRequestSigner.signedAs(user.accessKeyId(), user.secretAccessKey(), "appconfig");
        List<String> before = fixture.stored();
        String path = "/applications/" + fixture.application + "/configurationprofiles/" + fixture.profile
                + "/validators";
        for (String suffix : List.of("", "/", ";variant=1")) {
            URI target = endpoint.resolve(path + suffix + "?configuration_version=" + VALID);
            given().urlEncodingEnabled(false).headers(signer.headersFor("POST", target, Map.of(), new byte[0]))
                    .contentType("application/json").body(new byte[0]).post(target)
                    .then().statusCode(403).body(containsString("appconfig:ValidateConfiguration"));
        }
        assertEquals(before, fixture.stored());
    }

    /** An application with two profiles, the first with a schema and a valid and an invalid version. */
    private final class Fixture {
        private final Region region;
        private final AppConfigClient admin;
        private final String application;
        private final String applicationArn;
        private final String environment;
        private final String profile;
        private final String sibling;

        private Fixture(String region, String partition) {
            this.region = Region.of(region);
            admin = account.client(AppConfigClient.builder(), this.region);
            application = admin.createApplication(request -> request.name("schema")).id();
            applicationArn = "arn:%s:appconfig:%s:%s:application/%s".formatted(partition, region, account.id(),
                    application);
            environment = admin.createEnvironment(request -> request.applicationId(application).name("test")).id();
            profile = admin.createConfigurationProfile(request -> request.applicationId(application)
                    .name("schema-profile").locationUri("hosted").type("AWS.Freeform")
                    .validators(Validator.builder().type("JSON_SCHEMA").content(SCHEMA).build())).id();
            sibling = admin.createConfigurationProfile(request -> request.applicationId(application)
                    .name("schema-sibling").locationUri("hosted").type("AWS.Freeform")).id();
            for (String content : List.of("1", "0")) {
                admin.createHostedConfigurationVersion(request -> request.applicationId(application)
                        .configurationProfileId(profile).contentType("application/json")
                        .content(SdkBytes.fromUtf8String(content)));
            }
        }

        private String arn(String selected) {
            return applicationArn + "/configurationprofile/" + selected;
        }

        private AppConfigClient caller(String policy) {
            return account.userClient(AppConfigClient.builder(), region, policy);
        }

        private void refused(AppConfigClient caller, boolean names, int version) {
            assertAwsError("AccessDeniedException", 403, () -> validate(caller, names, version));
        }

        private ValidateConfigurationResponse validate(AppConfigClient caller, boolean names, int version) {
            return caller.validateConfiguration(request -> request.applicationId(names ? "schema" : application)
                    .configurationProfileId(names ? "schema-profile" : profile)
                    .configurationVersion(Integer.toString(version)));
        }

        /** Every field the application, its environment, profiles and versions have. */
        private List<String> stored() {
            List<String> stored = new ArrayList<>(List.of(
                    admin.getApplication(request -> request.applicationId(application)).toString(),
                    admin.getEnvironment(request -> request.applicationId(application).environmentId(environment))
                            .toString(),
                    admin.listDeployments(request -> request.applicationId(application).environmentId(environment))
                            .toString(),
                    admin.listConfigurationProfiles(request -> request.applicationId(application)).toString(),
                    admin.listHostedConfigurationVersions(request -> request.applicationId(application)
                            .configurationProfileId(profile)).toString()));
            for (String each : List.of(profile, sibling)) {
                GetConfigurationProfileResponse read = admin.getConfigurationProfile(request ->
                        request.applicationId(application).configurationProfileId(each));
                stored.add(read.toString() + read.validators().stream().map(Validator::content).toList());
            }
            for (int version : List.of(VALID, INVALID)) {
                GetHostedConfigurationVersionResponse read = admin.getHostedConfigurationVersion(request ->
                        request.applicationId(application).configurationProfileId(profile).versionNumber(version));
                stored.add(read + read.content().asUtf8String());
            }
            return stored;
        }
    }
}
