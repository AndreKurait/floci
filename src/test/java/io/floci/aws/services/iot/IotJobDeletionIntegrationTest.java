package io.floci.aws.services.iot;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.iam.model.AccessKey;
import software.amazon.awssdk.services.iot.IotClient;
import software.amazon.awssdk.services.iot.model.IotException;
import software.amazon.awssdk.services.iot.model.ResourceNotFoundException;
import software.amazon.awssdk.services.iotjobsdataplane.IotJobsDataPlaneClient;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyString;
import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class IotJobDeletionIntegrationTest {
    @RegisterExtension
    final TestAccount account = new TestAccount();
    @RegisterExtension
    final TestAccount stranger = new TestAccount();

    private final IotClient client = account.client(IotClient.builder());

    @Test
    void sdkForcedDeletionRemovesItsExecutionsAndPreservesOtherJobs() {
        String thing = name();
        String arn = client.createThing(request -> request.thingName(thing)).thingArn();
        String job = name();
        String other = name();
        createJob(job, arn);
        createJob(other, arn);
        IotException refusal = assertThrows(IotException.class,
                () -> client.deleteJob(request -> request.jobId(job)));
        assertEquals(409, refusal.statusCode());
        assertEquals("InvalidStateTransitionException", refusal.awsErrorDetails().errorCode());
        assertEquals(job, client.describeJob(request -> request.jobId(job)).job().jobId());
        assertEquals(200, client.deleteJob(request -> request.jobId(job).force(true)).sdkHttpResponse().statusCode());
        assertThrows(ResourceNotFoundException.class, () -> client.describeJob(request -> request.jobId(job)));
        assertThrows(ResourceNotFoundException.class,
                () -> client.deleteJob(request -> request.jobId(job).force(true)));
        assertEquals(List.of(other), client.listJobExecutionsForThing(request -> request.thingName(thing))
                .executionSummaries().stream().map(item -> item.jobId()).toList());
        assertEquals(other, client.describeJob(request -> request.jobId(other)).job().jobId());
    }

    @Test
    void sdkSnapshotCompletesAfterItsFinalExecutionAndDeletesWithoutForce() {
        IotJobsDataPlaneClient data = account.client(IotJobsDataPlaneClient.builder());
        String first = name();
        String second = name();
        String firstArn = client.createThing(request -> request.thingName(first)).thingArn();
        String secondArn = client.createThing(request -> request.thingName(second)).thingArn();
        String job = name();
        client.createJob(request -> request.jobId(job).targets(firstArn, secondArn).document("{}"));
        data.startNextPendingJobExecution(request -> request.thingName(first));
        data.updateJobExecution(request -> request.thingName(first).jobId(job).status("SUCCEEDED"));
        assertEquals("IN_PROGRESS", client.describeJob(request -> request.jobId(job)).job().statusAsString());
        assertEquals(409, assertThrows(IotException.class,
                () -> client.deleteJob(request -> request.jobId(job))).statusCode());
        data.startNextPendingJobExecution(request -> request.thingName(second));
        data.updateJobExecution(request -> request.thingName(second).jobId(job).status("FAILED"));
        assertEquals("COMPLETED", client.describeJob(request -> request.jobId(job)).job().statusAsString());
        assertEquals(200, client.deleteJob(request -> request.jobId(job)).sdkHttpResponse().statusCode());
        assertThrows(ResourceNotFoundException.class, () -> client.describeJob(request -> request.jobId(job)));
        assertTrue(client.listJobExecutionsForThing(request -> request.thingName(first)).executionSummaries()
                .isEmpty());
        assertTrue(client.listJobExecutionsForThing(request -> request.thingName(second)).executionSummaries()
                .isEmpty());
    }

    @Test
    void sdkDeletionIsIsolatedByAccountAndRegion() {
        IotClient region = account.client(IotClient.builder(), Region.US_WEST_2);
        String thing = name();
        String job = name();
        String arn = client.createThing(request -> request.thingName(thing)).thingArn();
        createJob(job, arn);
        for (IotClient foreign : List.of(stranger.client(IotClient.builder()), region)) {
            assertThrows(ResourceNotFoundException.class,
                    () -> foreign.deleteJob(request -> request.jobId(job).force(true)));
        }
        assertEquals(job, client.describeJob(request -> request.jobId(job)).job().jobId());
        client.deleteJob(request -> request.jobId(job).force(true));
    }

    @Test
    void sdkIamGrantAndExplicitDenyUseTheActualJobArn() {
        String thing = name();
        String arn = client.createThing(request -> request.thingName(thing)).thingArn();
        String allowed = name();
        String denied = name() + "_encoded";
        String other = name();
        for (String job : List.of(allowed, denied, other)) {
            createJob(job, arn);
        }
        String allowedArn = client.describeJob(request -> request.jobId(allowed)).job().jobArn();
        String deniedArn = client.describeJob(request -> request.jobId(denied)).job().jobArn();
        AccessKey key = account.user("""
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"iot:DeleteJob","Resource":["%s","%s"]},
                  {"Effect":"Allow","Action":"iot:DeleteThing","Resource":"*"},
                  {"Effect":"Deny","Action":"iot:DeleteJob","Resource":"%s"}]}
                """.formatted(allowedArn, deniedArn, deniedArn));
        IotClient scoped = account.client(IotClient.builder(), key);
        assertEquals(403, assertThrows(IotException.class,
                () -> scoped.deleteJob(request -> request.jobId(other).force(true))).statusCode());
        assertEquals(403, assertThrows(IotException.class,
                () -> scoped.deleteJob(request -> request.jobId(denied).force(true))).statusCode());
        given().header("Authorization", auth(key.accessKeyId(), "iot"))
                .header("X-Amz-Target", "AWSIotService.DeleteThing")
                .queryParam("Action", "DeleteThing").queryParam("force", true)
                .urlEncodingEnabled(false).delete("/jobs/" + denied.replace("_", "%5F"))
                .then().statusCode(403);
        assertEquals(200, scoped.deleteJob(request -> request.jobId(allowed).force(true))
                .sdkHttpResponse().statusCode());
        assertEquals(denied, client.describeJob(request -> request.jobId(denied)).job().jobId());
        assertEquals(other, client.describeJob(request -> request.jobId(other)).job().jobId());
    }

    @Test
    void malformedOptionsPreserveTheJobAndDecodedValidIdsReturnAnEmptyBody() {
        String thing = name();
        String arn = client.createThing(request -> request.thingName(thing)).thingArn();
        String job = name() + "_encoded";
        String authorization = auth(account.id(), "iot");
        createJob(job, arn);
        given().header("Authorization", authorization).queryParam("force", "wrong")
                .delete("/jobs/" + job).then().statusCode(400);
        given().header("Authorization", authorization).queryParam("force", true).queryParam("namespaceId", "namespace")
                .delete("/jobs/" + job).then().statusCode(400);
        assertEquals(job, client.describeJob(request -> request.jobId(job)).job().jobId());
        given().header("Authorization", authorization).queryParam("force", true).urlEncodingEnabled(false)
                .delete("/jobs/" + job.replace("_", "%5F")).then().statusCode(200).body(emptyString());
        assertThrows(ResourceNotFoundException.class, () -> client.describeJob(request -> request.jobId(job)));
    }

    private static String name() {
        return "delete-job-" + UUID.randomUUID().toString().substring(0, 8);
    }

    private void createJob(String job, String target) {
        client.createJob(request -> request.jobId(job).targets(target).document("{}"));
    }
}
