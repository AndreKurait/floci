package io.floci.aws.services.cloudfront;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudfront.CloudFrontClient;
import software.amazon.awssdk.services.cloudfront.model.EndPoint;
import software.amazon.awssdk.services.cloudfront.model.NoSuchRealtimeLogConfigException;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.restassured.RestAssured.given;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** A real-time log configuration is named in the request's body, by its name or its ARN. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFrontRealtimeLogConfigIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final EndPoint STREAM = EndPoint.builder().streamType("Kinesis").kinesisStreamConfig(stream -> stream
            .roleARN("arn:aws:iam::" + ACCOUNT + ":role/realtime-logs")
            .streamARN("arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/realtime-logs")).build();

    @TestHTTPResource("/")
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aGrantOnOneConfigurationReadsChangesAndDeletesThatOneAlone() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String own = "own-" + suffix;
        String other = "other-" + suffix;
        String user = "log-config-" + suffix;
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"), user);
        try (CloudFrontClient admin = client(ACCOUNT, "test");
             CloudFrontClient restricted = client(credentials.accessKeyId(), credentials.secretAccessKey())) {
            String ownArn = create(admin, own);
            String otherArn = create(admin, other);
            EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), user, "own",
                    IamTestPolicies.allow("\"cloudfront:*RealtimeLogConfig\"", ownArn));

            assertEquals(ownArn, restricted.getRealtimeLogConfig(r -> r.name(own)).realtimeLogConfig().arn());
            assertEquals(own, restricted.getRealtimeLogConfig(r -> r.arn(ownArn)).realtimeLogConfig().name());
            restricted.updateRealtimeLogConfig(r -> r.name(own).samplingRate(7L));
            assertDenied(() -> restricted.getRealtimeLogConfig(r -> r.name(other)));
            assertDenied(() -> restricted.updateRealtimeLogConfig(r -> r.arn(otherArn).samplingRate(7L)));
            assertDenied(() -> restricted.deleteRealtimeLogConfig(r -> r.name(other)));
            assertDenied(() -> restricted.deleteRealtimeLogConfig(r -> r.arn(otherArn)));
            assertEquals(50L, admin.getRealtimeLogConfig(r -> r.name(other)).realtimeLogConfig().samplingRate());

            restricted.deleteRealtimeLogConfig(r -> r.name(own));
            assertThrows(NoSuchRealtimeLogConfigException.class, () -> admin.getRealtimeLogConfig(r -> r.name(own)));
        }
    }

    /** The configuration a request is checked on is the one it acts on, whatever charset its content type names. */
    @ParameterizedTest
    @ValueSource(strings = {"UTF-8", "ISO-8859-1", "UTF-16BE", "IBM1047"})
    void aConfigurationIsCheckedAsItsHandlerReadsItWhateverCharsetTheRequestNames(String charset) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String own = "own-" + suffix;
        String other = "other-" + suffix;
        String user = "log-config-charset-" + suffix;
        String caller = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), auth(ACCOUNT, "iam"), user)
                .accessKeyId();
        try (CloudFrontClient admin = client(ACCOUNT, "test")) {
            create(admin, own);
            String otherArn = create(admin, other);
            EnforcementFixtures.putUserPolicy(endpoint.getPort(), auth(ACCOUNT, "iam"), user, "all-but-one",
                    policyOf(statement("Allow", "cloudfront:DeleteRealtimeLogConfig", "*") + ","
                            + statement("Deny", "cloudfront:DeleteRealtimeLogConfig", otherArn)));

            assertEquals(403, delete(caller, other, charset));
            assertEquals(50L, admin.getRealtimeLogConfig(r -> r.name(other)).realtimeLogConfig().samplingRate());
            assertEquals(204, delete(caller, own, charset));
        }
    }

    /** The status of a delete whose body is UTF-8, as its handler reads it, and whose content type names a charset. */
    private int delete(String caller, String name, String charset) {
        return given().port(endpoint.getPort()).header("Authorization", auth(caller, "cloudfront"))
                .contentType("application/xml; charset=" + charset)
                .body(("<DeleteRealtimeLogConfigRequest><Name>" + name + "</Name></DeleteRealtimeLogConfigRequest>")
                        .getBytes(StandardCharsets.UTF_8))
                .post("/2020-05-31/delete-realtime-log-config").statusCode();
    }

    private String create(CloudFrontClient admin, String name) {
        String arn = admin.createRealtimeLogConfig(r -> r.name(name).samplingRate(50L).endPoints(STREAM)
                .fields("timestamp")).realtimeLogConfig().arn();
        cleanup.register(() -> {
            try (CloudFrontClient again = client(ACCOUNT, "test")) {
                again.deleteRealtimeLogConfig(r -> r.arn(arn));
            } catch (NoSuchRealtimeLogConfigException e) {
                // The test deleted it.
            }
        });
        return arn;
    }

    private CloudFrontClient client(String accessKey, String secretKey) {
        return AwsTestClients.create(CloudFrontClient.builder(), accessKey, secretKey, Region.US_EAST_1, endpoint);
    }

    private static void assertDenied(Runnable call) {
        assertAwsError("AccessDenied", 403, call::run);
    }
}
