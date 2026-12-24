package io.floci.aws.services.backup;

import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.net.URI;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.createQueue;
import static io.floci.aws.testing.EnforcementFixtures.createTopic;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.query;
import static io.floci.aws.testing.EnforcementFixtures.queueArn;
import static io.floci.aws.testing.EnforcementFixtures.receiveMessageBody;
import static io.floci.aws.testing.EnforcementFixtures.setQueuePolicy;
import static io.floci.aws.testing.EnforcementFixtures.setTopicPolicy;
import static io.floci.aws.testing.EnforcementFixtures.snsDeliveryPolicy;
import static io.floci.aws.testing.EnforcementFixtures.uniqueName;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.equalTo;

/** Under IAM enforcement a vault's events reach only a topic whose access policy lets AWS Backup publish to it. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class BackupTopicPolicyIntegrationTest {

    private static final String ACCOUNT = "353535353535";
    private static final String REGION = "us-east-1";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @TestHTTPResource
    URI baseUri;

    private final String vault = uniqueName("notified");
    private final String quiet = vault + "-quiet";

    @Test
    void aVaultNotifiesOnlyATopicWhosePolicyNamesBackup() {
        Topic other = topic("events.amazonaws.com");
        Topic allowed = topic("backup.amazonaws.com");
        notifyTopic(quiet, other);
        notifyTopic(vault, allowed);

        // Jobs complete in the order they started, so the first one's message would be there before the second's.
        String refusedJob = startJob(quiet);
        String job = startJob(vault);
        assertThat(message(allowed, 20), containsString(job));
        assertThat(message(other, 0), emptyOrNullString());

        allow(other, "backup.amazonaws.com");
        String laterJob = startJob(quiet);
        assertThat(message(other, 20), containsString(laterJob));
        backup().get("/backup-jobs/" + refusedJob).then().statusCode(200)
                .body("State", equalTo("COMPLETED"));
    }

    private record Topic(String arn, String queueUrl) {
    }

    /** A topic with a queue subscribed to it, whose policy lets {@code service} alone publish. */
    private Topic topic(String service) {
        String name = uniqueName("backup-topic");
        String arn = createTopic(cleanup, port(), auth(ACCOUNT, "sns"), name);
        String queueUrl = createQueue(cleanup, port(), auth(ACCOUNT, "sqs"), name);
        setQueuePolicy(port(), auth(ACCOUNT, "sqs"), queueUrl, snsDeliveryPolicy(arn));
        query(port(), auth(ACCOUNT, "sns"), "Subscribe", "TopicArn", arn, "Protocol", "sqs",
                "Endpoint", queueArn(REGION, queueUrl)).statusCode(200);
        Topic topic = new Topic(arn, queueUrl);
        allow(topic, service);
        return topic;
    }

    private void allow(Topic topic, String service) {
        setTopicPolicy(port(), auth(ACCOUNT, "sns"), topic.arn(), policyOf("""
                {"Effect":"Allow","Principal":{"Service":"%s"},"Action":"SNS:Publish","Resource":"%s"}"""
                .formatted(service, topic.arn())));
    }

    private void notifyTopic(String vaultName, Topic topic) {
        backup().body("{}").put("/backup-vaults/" + vaultName).then().statusCode(200);
        backup().body("""
                {"SNSTopicArn":"%s","BackupVaultEvents":["BACKUP_JOB_COMPLETED"]}""".formatted(topic.arn()))
                .put("/backup-vaults/" + vaultName + "/notification-configuration").then().statusCode(204);
    }

    private String startJob(String vaultName) {
        return backup().body("""
                {"BackupVaultName":"%s","ResourceArn":"arn:aws:dynamodb:us-east-1:%s:table/orders",
                "IamRoleArn":"arn:aws:iam::%s:role/backup"}""".formatted(vaultName, ACCOUNT, ACCOUNT))
                .put("/backup-jobs").then().statusCode(200).extract().path("BackupJobId");
    }

    private String message(Topic topic, int waitSeconds) {
        return receiveMessageBody(port(), auth(ACCOUNT, "sqs"), topic.queueUrl(), waitSeconds);
    }

    private RequestSpecification backup() {
        return given().port(port()).header("Authorization", auth(ACCOUNT, "backup")).contentType("application/json");
    }

    private int port() {
        return baseUri.getPort();
    }
}
