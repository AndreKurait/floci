package io.floci.aws.services.appconfig;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import software.amazon.awssdk.awscore.exception.AwsServiceException;
import software.amazon.awssdk.core.SdkBytes;
import software.amazon.awssdk.http.apache5.Apache5HttpClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.appconfig.AppConfigClient;
import software.amazon.awssdk.services.appconfig.model.CreateHostedConfigurationVersionResponse;
import software.amazon.awssdk.services.appconfig.model.HostedConfigurationVersionSummary;
import software.amazon.awssdk.services.appconfig.model.StartDeploymentResponse;
import software.amazon.awssdk.services.appconfigdata.AppConfigDataClient;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.concurrent.ThreadLocalRandom;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** An application with a hosted profile and an environment in an account of its own, for customer managed keys. */
final class AppConfigKeyFixture implements AutoCloseable {

    static final Region REGION = Region.US_EAST_1;

    final String account = Long.toString(ThreadLocalRandom.current().nextLong(760000000000L, 769999999999L));
    final AppConfigClient control = AwsTestClients.create(AppConfigClient.builder(), account, REGION,
            Apache5HttpClient.builder());
    final AppConfigDataClient data = AwsTestClients.create(AppConfigDataClient.builder(), account, REGION);
    final KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, REGION);
    final String application = control.createApplication(request -> request.name("keyed")).id();
    final String environment = control.createEnvironment(request -> request.applicationId(application).name("prod"))
            .id();
    final String profile = control.createConfigurationProfile(request -> request.applicationId(application)
            .name("settings").locationUri("hosted")).id();
    private final String strategy = control.createDeploymentStrategy(request -> request
            .name(EnforcementFixtures.uniqueName("at-once")).deploymentDurationInMinutes(0).finalBakeTimeInMinutes(0)
            .growthFactor(100.0F).growthType("LINEAR").replicateTo("NONE")).id();

    @Override
    public void close() {
        control.close();
        data.close();
        kms.close();
    }

    String key() {
        return kms.createKey().keyMetadata().arn();
    }

    /** Names {@code key}, by its ID, its ARN or an alias, as the profile's; an empty one takes the profile's away. */
    void setProfileKey(String key) {
        control.updateConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(profile).kmsKeyIdentifier(key));
    }

    CreateHostedConfigurationVersionResponse write(AppConfigClient caller, String content) {
        return caller.createHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(profile).contentType("text/plain").content(SdkBytes.fromUtf8String(content)));
    }

    String read(AppConfigClient caller, int version) {
        return caller.getHostedConfigurationVersion(request -> request.applicationId(application)
                .configurationProfileId(profile).versionNumber(version)).content().asUtf8String();
    }

    List<HostedConfigurationVersionSummary> versions() {
        return control.listHostedConfigurationVersions(request -> request.applicationId(application)
                .configurationProfileId(profile)).items();
    }

    /** Deploys the version under {@code key}, or under none where it is null. */
    StartDeploymentResponse deploy(AppConfigClient caller, int version, String key) {
        return caller.startDeployment(request -> request.applicationId(application).environmentId(environment)
                .configurationProfileId(profile).configurationVersion(Integer.toString(version))
                .deploymentStrategyId(strategy).kmsKeyIdentifier(key));
    }

    int deployments() {
        return control.listDeployments(request -> request.applicationId(application).environmentId(environment))
                .items().size();
    }

    String session(AppConfigDataClient caller) {
        return caller.startConfigurationSession(request -> request.applicationIdentifier(application)
                .environmentIdentifier(environment).configurationProfileIdentifier(profile))
                .initialConfigurationToken();
    }

    static String poll(AppConfigDataClient caller, String token) {
        return caller.getLatestConfiguration(request -> request.configurationToken(token)).configuration()
                .asUtf8String();
    }

    /** The deployed configuration as the deprecated GetConfiguration answers it. */
    @SuppressWarnings("deprecation")
    String deployed(AppConfigClient caller) {
        return caller.getConfiguration(request -> request.application(application).environment(environment)
                .configuration(profile).clientId("reader")).content().asUtf8String();
    }

    String arn(String resource) {
        return "arn:aws:appconfig:" + REGION.id() + ":" + account + ":application/" + application + resource;
    }

    String versionArn(int number) {
        return arn("/configurationprofile/" + profile + "/hostedconfigurationversion/" + number);
    }

    String deploymentArn(int number) {
        return arn("/environment/" + environment + "/deployment/" + number);
    }

    /** AppConfig refuses {@code call} with what AWS KMS answers it, in the form the SDK it calls AWS KMS with gives. */
    static void assertRelayed(String message, String code, Runnable call) {
        AwsServiceException refused = assertThrows(AwsServiceException.class, call::run);
        assertEquals("BadRequestException 400", refused.awsErrorDetails().errorCode() + " " + refused.statusCode());
        String given = refused.awsErrorDetails().errorMessage();
        assertTrue(Pattern.matches(Pattern.quote(message) + " \\(Service: AWSKMS; Status Code: 400; Error Code: " + code
                + "; Request ID: [0-9a-f-]{36}; Proxy: null\\)", given), given);
    }
}
