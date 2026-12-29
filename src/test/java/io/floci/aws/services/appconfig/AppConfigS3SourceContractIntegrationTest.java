package io.floci.aws.services.appconfig;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.ManualClock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import software.amazon.awssdk.awscore.AwsResponse;
import software.amazon.awssdk.core.ResponseBytes;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.appconfig.model.GetConfigurationProfileResponse;
import software.amazon.awssdk.services.appconfig.model.GetConfigurationResponse;
import software.amazon.awssdk.services.appconfig.model.GetDeploymentResponse;
import software.amazon.awssdk.services.appconfig.model.StartDeploymentResponse;
import software.amazon.awssdk.services.appconfigdata.model.GetLatestConfigurationResponse;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.iam.IamClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.GetObjectResponse;
import software.amazon.awssdk.services.s3.model.ListObjectVersionsResponse;
import software.amazon.awssdk.services.s3.model.ObjectVersion;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@Timeout(120)
class AppConfigS3SourceContractIntegrationTest extends AppConfigOwnedApplicationFixture {
    private static final Outcome REFUSED = new Outcome(400, "BadRequestException");
    private static final String FIRST = "{\"revision\":1}";
    private static final String SECOND = "{\"revision\":2}";
    private static final String INVALID = "{\"revision\":\"invalid\"}";
    private static final String BUCKET = "appconfig-source";
    private static final String KEY = "owned/config.json";
    private static final String LOCATION = "s3://" + BUCKET + "/" + KEY;
    private static final String STACK = "appconfig-s3-source";

    private final S3Client s3 = account.client(S3Client.builder().forcePathStyle(true));
    private final IamClient iam = account.client(IamClient.builder());
    private final CloudFormationClient cfn = account.client(CloudFormationClient.builder());
    private final List<String> versions = new ArrayList<>();
    private String role;
    private String otherRole;

    @BeforeEach
    void createSourceAndProfile() {
        s3.createBucket(request -> request.bucket(BUCKET));
        s3.putBucketVersioning(request -> request.bucket(BUCKET)
                .versioningConfiguration(config -> config.status("Enabled")));
        for (String content : List.of(FIRST, SECOND, INVALID)) {
            versions.add(s3.putObject(request -> request.bucket(BUCKET).key(KEY).contentType("application/json"),
                    RequestBody.fromString(content)).versionId());
        }
        role = createRole("source-a");
        otherRole = createRole("source-b");
        createApplication(false);
        profile = client.createConfigurationProfile(request -> request.applicationId(application)
                .name(marker + "-s3").description(marker).locationUri(LOCATION).retrievalRoleArn(role)
                .validators(schemaValidator("""
                        {"type":"object","required":["revision"],"properties":{"revision":{"type":"integer",
                         "enum":[1,2]}},"additionalProperties":false}
                        """))).id();
    }

    @Test
    void s3ProfileDefaultsToFreeformAndUpdatesItsRetrievalRole() {
        GetConfigurationProfileResponse before = getProfile();
        Map<String, AwsResponse> others = snapshotWithout("profile/" + profile, "profiles");
        assertEquals(200, client.updateConfigurationProfile(request -> request.applicationId(application)
                .configurationProfileId(profile).name(marker + "-renamed").retrievalRoleArn(otherRole))
                .sdkHttpResponse().statusCode());
        assertEquals("AWS.Freeform", before.type());
        assertEquals(role, before.retrievalRoleArn());
        assertEquals(modeled(before.toBuilder().name(marker + "-renamed").retrievalRoleArn(otherRole).build()),
                modeled(getProfile()));
        assertEquals(others, snapshotWithout("profile/" + profile, "profiles"));
    }

    @Test
    void explicitOlderSourceVersionIsServedWithoutAHostedVersionLabel() {
        StartDeploymentResponse deployment = start(versions.getFirst());
        assertEquals(versions.getFirst(), deployment.configurationVersion());
        assertEquals(LOCATION, deployment.configurationLocationUri());
        assertServed(profile, FIRST, versions.getFirst());
    }

    @Test
    void schemaValidationChecksTheSelectedVersionWithoutPublishingState() {
        Map<String, AwsResponse> before = snapshot();
        List<Object> sourceBefore = source();
        assertEquals(new Outcome(204, null), validate(versions.getFirst()));
        assertUnchanged(before, sourceBefore);
        assertEquals(REFUSED, validate(versions.get(2)));
        assertUnchanged(before, sourceBefore);
    }

    @Test
    void refusedSourcesLeaveThePublishedSelectionAndWholeManagementStateUntouched() {
        start(versions.getFirst());
        Map<String, AwsResponse> before = snapshot();
        List<Object> sourceBefore = source();
        for (String refused : List.of("missing-version", versions.get(2))) {
            assertEquals(REFUSED, attempt(() -> start(refused)));
            assertUnchanged(before, sourceBefore);
        }
        assertServed(profile, FIRST, versions.getFirst());
    }

    @Test
    void unchangedS3DataOmitsTheLabelAndRotatesTheTokenAtTheReturnedInterval() {
        ManualClock clock = dataClock();
        start(versions.getFirst());
        GetLatestConfigurationResponse first = poll(newSession());
        int interval = first.nextPollIntervalInSeconds();
        assertTrue(interval >= 15 && interval <= 60);
        clock.advance(Duration.ofSeconds(interval).plusMillis(100));
        GetLatestConfigurationResponse unchanged = poll(first.nextPollConfigurationToken());
        assertData(first, FIRST);
        assertData(unchanged, "");
        assertNotEquals(first.nextPollConfigurationToken(), unchanged.nextPollConfigurationToken());
        assertLegacy(legacy(profile, versions.getFirst()), "", versions.getFirst());
    }

    @Test
    void admittedBytesSurviveSourceDeletionAndCompletedRevert() {
        start(versions.getFirst());
        int second = start(versions.get(1)).deploymentNumber();
        GetDeploymentResponse completed = getDeployment(second);
        assertEquals("COMPLETE", completed.stateAsString());
        Map<String, AwsResponse> beforeDeletion = snapshot();
        for (String version : versions.subList(0, 2)) {
            assertEquals(204, s3.deleteObject(request -> request.bucket(BUCKET).key(KEY).versionId(version))
                    .sdkHttpResponse().statusCode());
        }
        assertEquals(List.of(versions.get(2)), s3.listObjectVersions(request -> request.bucket(BUCKET)).versions()
                .stream().map(ObjectVersion::versionId).toList());
        assertEquals(beforeDeletion, snapshot());
        assertServed(profile, SECOND, versions.get(1));

        assertEquals(202, client.stopDeployment(request -> request.applicationId(application)
                .environmentId(environment).deploymentNumber(second).allowRevert(true)).sdkHttpResponse().statusCode());
        GetDeploymentResponse reverted = getDeployment(second);
        assertEquals("REVERTED", reverted.stateAsString());
        assertEquals(completed.startedAt(), reverted.startedAt());
        assertEquals(completed.completedAt(), reverted.completedAt());
        assertServed(profile, FIRST, versions.getFirst());
    }

    @Test
    void cloudFormationCreatesAnS3ProfileThatCanSelectAnExistingVersion() {
        CfnStackWaits.createStack(cfn, STACK, template(role, "created"), "CREATE_COMPLETE");
        GetConfigurationProfileResponse created = getProfile(stackProfile());
        assertEquals(role, created.retrievalRoleArn());
        assertEquals(LOCATION, created.locationUri());
        assertEquals(created.id(), start(created.id(), versions.getFirst()).configurationProfileId());
        assertServed(created.id(), FIRST, versions.getFirst());
    }

    @Test
    void cloudFormationUpdatesTheRoleWithoutReplacingItsProfile() {
        CfnStackWaits.createStack(cfn, STACK, template(role, "created"), "CREATE_COMPLETE");
        String original = stackProfile();
        CfnStackWaits.updateStack(cfn, STACK, template(otherRole, "updated"), "UPDATE_COMPLETE");
        assertEquals(original, stackProfile());
        GetConfigurationProfileResponse updated = getProfile(original);
        assertEquals(otherRole, updated.retrievalRoleArn());
        assertEquals("updated", updated.name());
        assertEquals("from a stack", updated.description());
        assertEquals(LOCATION, updated.locationUri());
    }

    private String createRole(String name) {
        String arn = iam.createRole(request -> request.roleName(name).assumeRolePolicyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Principal":{"Service":"appconfig.amazonaws.com"},
                 "Action":"sts:AssumeRole"}]}
                """)).role().arn();
        iam.putRolePolicy(request -> request.roleName(name).policyName("source").policyDocument("""
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
                 "Action":["s3:GetBucketVersioning","s3:GetObjectVersion"],
                 "Resource":["arn:aws:s3:::%1$s","arn:aws:s3:::%1$s/%2$s"]}]}
                """.formatted(BUCKET, KEY)));
        return arn;
    }

    private String template(String retrievalRole, String name) {
        return """
                {"Resources":{"Profile":{"Type":"AWS::AppConfig::ConfigurationProfile","Properties":{
                 "ApplicationId":"%s","Name":"%s","Description":"from a stack","LocationUri":"%s",
                 "RetrievalRoleArn":"%s"}}}}
                """.formatted(application, name, LOCATION, retrievalRole);
    }

    private String stackProfile() {
        return cfn.describeStackResource(request -> request.stackName(STACK).logicalResourceId("Profile"))
                .stackResourceDetail().physicalResourceId();
    }

    private void assertUnchanged(Map<String, AwsResponse> before, List<Object> sourceBefore) {
        assertEquals(before, snapshot());
        assertEquals(sourceBefore, source());
    }

    /** The source's versions with what each holds. */
    private List<Object> source() {
        ListObjectVersionsResponse page = s3.listObjectVersions(request -> request.bucket(BUCKET));
        List<Object> state = new ArrayList<>(List.of(modeled(page)));
        for (ObjectVersion version : page.versions()) {
            ResponseBytes<GetObjectResponse> object = s3.getObjectAsBytes(request -> request.bucket(BUCKET)
                    .key(version.key()).versionId(version.versionId()));
            state.add(modeled(object.response()));
            state.add(object.asUtf8String());
        }
        return state;
    }

    private GetConfigurationResponse legacy(String selected, String version) {
        return client.getConfiguration(request -> request.application(application).environment(environment)
                .configuration(selected).clientId(marker).clientConfigurationVersion(version));
    }

    /** Both the session API and GetConfiguration give {@code expected}. */
    private void assertServed(String selected, String expected, String version) {
        assertData(poll(newSession(selected)), expected);
        assertLegacy(legacy(selected, null), expected, version);
    }

    private static void assertData(GetLatestConfigurationResponse response, String expected) {
        assertEquals(200, response.sdkHttpResponse().statusCode());
        assertEquals(expected, response.configuration().asUtf8String());
        assertEquals("application/json", response.contentType());
        assertNull(response.versionLabel());
        assertTrue(response.sdkHttpResponse().firstMatchingHeader("version-label").isEmpty());
        assertNotNull(response.nextPollConfigurationToken());
    }

    private static void assertLegacy(GetConfigurationResponse response, String expected, String version) {
        assertEquals(200, response.sdkHttpResponse().statusCode());
        assertEquals(expected, response.content().asUtf8String());
        assertEquals("application/json", response.contentType());
        assertEquals(version, response.configurationVersion());
        assertEquals(version, response.sdkHttpResponse().firstMatchingHeader("configuration-version").orElseThrow());
    }
}
