package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.StackTags;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.backup.BackupClient;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.Repository;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.kinesis.model.StreamDescription;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.secretsmanager.model.Tag;
import software.amazon.awssdk.services.sqs.SqsClient;
import software.amazon.awssdk.services.sqs.model.QueueAttributeName;

import java.util.List;
import java.util.Map;
import java.util.stream.Stream;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * As {@link CloudFormationUnchangedSettingsIamIntegrationTest}, for the types that hold messages, images, secrets,
 * backups and rows: an update asks for what it changes, and leaves the rest as it finds it.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationUnchangedStoreSettingsIamIntegrationTest extends CloudFormationEnforcementFixture {

    @Test
    void aRepositoryKeepsTheSettingsThatAnUpdateLeaves() {
        String name = "kept-" + suffix;
        String template = resource("AWS::ECR::Repository", """
                "RepositoryName":"%s","ImageTagMutability":"IMMUTABLE","ImageScanningConfiguration":{"ScanOnPush":true},
                "RepositoryPolicyText":%s,"LifecyclePolicy":{"LifecyclePolicyText":%s},
                "Tags":[{"Key":"team","Value":"red"}]""".formatted(name, accountPolicy("ecr:BatchGetImage", null),
                quoted(expiry(7))));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        EcrClient ecr = AwsTestClients.create(EcrClient.builder(), account, Region.US_EAST_1, baseUri);
        ecr.putImageTagMutability(request -> request.repositoryName(name).imageTagMutability("MUTABLE"));
        ecr.putImageScanningConfiguration(request -> request.repositoryName(name)
                .imageScanningConfiguration(scanning -> scanning.scanOnPush(false)));
        ecr.setRepositoryPolicy(request -> request.repositoryName(name)
                .policyText(accountPolicy("ecr:DescribeImages", null)));
        List<String> outside = settings(ecr, name);

        String retagged = template.replace("\"red\"", "\"blue\"");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("ecr:TagResource")), retagged, "UPDATE_COMPLETE");
        assertEquals(outside, settings(ecr, name));

        deploy("UpdateStack", caller(STACKS_ONLY, allow("ecr:PutLifecyclePolicy")),
                retagged.replace(quoted(expiry(7)), quoted(expiry(9))), "UPDATE_COMPLETE");
        assertEquals(outside, settings(ecr, name));
        assertEquals(expiry(9), ecr.getLifecyclePolicy(request -> request.repositoryName(name)).lifecyclePolicyText());
        ecr.close();
    }

    @Test
    void aStreamKeepsTheSettingsThatAnUpdateLeaves() {
        String name = "kept-" + suffix;
        String template = resource("AWS::Kinesis::Stream", """
                "Name":"%s","ShardCount":1,"RetentionPeriodHours":48,"MaxRecordSizeInKiB":2048,
                "StreamEncryption":{"EncryptionType":"KMS","KeyId":"alias/aws/kinesis"},
                "DesiredShardLevelMetrics":["IncomingBytes"],"Tags":[{"Key":"team","Value":"red"}]""".formatted(name));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        KinesisClient kinesis = AwsTestClients.create(KinesisClient.builder(), account, Region.US_EAST_1, baseUri);
        kinesis.increaseStreamRetentionPeriod(request -> request.streamName(name).retentionPeriodHours(72));
        kinesis.stopStreamEncryption(request -> request.streamName(name).encryptionType("KMS")
                .keyId("alias/aws/kinesis"));
        kinesis.disableEnhancedMonitoring(request -> request.streamName(name)
                .shardLevelMetricsWithStrings("IncomingBytes"));
        kinesis.addTagsToStream(request -> request.streamName(name).tags(Map.of("team", "blue")));
        List<String> outside = settings(kinesis, name);

        deploy("UpdateStack", caller(STACKS_ONLY, allow("kinesis:UpdateMaxRecordSize")),
                template.replace("2048", "4096"), "UPDATE_COMPLETE");

        assertEquals(4096, kinesis.describeStreamSummary(request -> request.streamName(name)).streamDescriptionSummary()
                .maxRecordSizeInKiB());
        assertEquals(outside, settings(kinesis, name));
        kinesis.close();
    }

    @Test
    void aQueueKeepsTheSettingsThatAnUpdateLeaves() {
        String template = resource("AWS::SQS::Queue", """
                "VisibilityTimeout":30,"MessageRetentionPeriod":86400,"Tags":[{"Key":"team","Value":"red"}]""");
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        SqsClient sqs = AwsTestClients.create(SqsClient.builder(), account, Region.US_EAST_1, baseUri);
        String url = sqs.listQueues().queueUrls().getFirst();
        sqs.setQueueAttributes(request -> request.queueUrl(url).attributes(Map.of(
                QueueAttributeName.MESSAGE_RETENTION_PERIOD, "1209600", QueueAttributeName.DELAY_SECONDS, "5")));

        String retagged = template.replace("\"red\"", "\"blue\"");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("sqs:TagQueue")), retagged, "UPDATE_COMPLETE");
        assertEquals(List.of("30", "1209600", "5"), settings(sqs, url));

        sqs.tagQueue(request -> request.queueUrl(url).tags(Map.of("team", "green")));
        deploy("UpdateStack", caller(STACKS_ONLY, allow("sqs:SetQueueAttributes")),
                retagged.replace("\"VisibilityTimeout\":30", "\"VisibilityTimeout\":60"), "UPDATE_COMPLETE");
        assertEquals(List.of("60", "1209600", "5"), settings(sqs, url));
        assertEquals(Map.of("team", "green"), sqs.listQueueTags(request -> request.queueUrl(url)).tags());
        sqs.close();
    }

    @Test
    void aSecretKeepsTheValueThatAnUpdateLeaves() {
        String name = "kept-" + suffix;
        String template = resource("AWS::SecretsManager::Secret", """
                "Name":"%s","Description":"old","SecretString":"first","Tags":[{"Key":"team","Value":"red"}]"""
                .formatted(name));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        SecretsManagerClient secrets = AwsTestClients.create(SecretsManagerClient.builder(), account,
                Region.US_EAST_1, baseUri);
        secrets.putSecretValue(request -> request.secretId(name).secretString("rotated"));
        secrets.tagResource(request -> request.secretId(name).tags(tag -> tag.key("team").value("blue")));

        String described = template.replace("\"old\"", "\"new\"");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("secretsmanager:UpdateSecret")), described, "UPDATE_COMPLETE");
        assertEquals("new", secrets.describeSecret(request -> request.secretId(name)).description());
        assertEquals(List.of(Tag.builder().key("team").value("blue").build()), StackTags.others(
                secrets.describeSecret(request -> request.secretId(name)).tags(), Tag::key));
        assertEquals("rotated", secrets.getSecretValue(request -> request.secretId(name)).secretString());

        secrets.updateSecret(request -> request.secretId(name).description("outside"));
        deploy("UpdateStack", caller(STACKS_ONLY, allow("secretsmanager:TagResource")),
                described.replace("\"red\"", "\"green\""), "UPDATE_COMPLETE");
        assertEquals("outside", secrets.describeSecret(request -> request.secretId(name)).description());
        assertEquals("rotated", secrets.getSecretValue(request -> request.secretId(name)).secretString());
        secrets.close();
    }

    @Test
    void aBackupVaultKeepsTheSettingsThatAnUpdateLeaves() {
        String name = "kept-" + suffix;
        String topic = "arn:aws:sns:us-east-1:" + account + ":backups";
        String template = resource("AWS::Backup::BackupVault", """
                "BackupVaultName":"%s","AccessPolicy":%s,"BackupVaultTags":{"team":"red"},
                "Notifications":{"SNSTopicArn":"%s","BackupVaultEvents":["BACKUP_JOB_COMPLETED"]}"""
                .formatted(name, accountPolicy("backup:StartRestoreJob", "*"), topic));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        BackupClient backup = AwsTestClients.create(BackupClient.builder(), account, Region.US_EAST_1, baseUri);
        backup.putBackupVaultAccessPolicy(request -> request.backupVaultName(name)
                .policy(accountPolicy("backup:StartCopyJob", "*")));
        backup.putBackupVaultNotifications(request -> request.backupVaultName(name).snsTopicArn(topic)
                .backupVaultEventsWithStrings("COPY_JOB_FAILED"));
        List<String> outside = settings(backup, name);

        deploy("UpdateStack", caller(STACKS_ONLY, allow("backup:TagResource")),
                template.replace("\"red\"", "\"blue\""), "UPDATE_COMPLETE");

        assertEquals(outside, settings(backup, name));
        backup.close();
    }

    @Test
    void aDsqlClusterKeepsTheSettingsThatAnUpdateLeaves() {
        String template = resource("AWS::DSQL::Cluster", """
                "DeletionProtectionEnabled":true,"PolicyDocument":%s,"Tags":[{"Key":"team","Value":"red"}]"""
                .formatted(quoted(accountPolicy("dsql:DbConnect", "*"))));
        deploy("CreateStack", root, template, "CREATE_COMPLETE");
        String path = "/cluster/" + dsql().get("/cluster").then().statusCode(200).extract()
                .path("clusters[0].identifier");
        dsql().body(Map.of("deletionProtectionEnabled", false)).post(path).then().statusCode(200);
        dsql().body(Map.of("policy", accountPolicy("dsql:DbConnectAdmin", "*"))).post(path + "/policy").then()
                .statusCode(200);

        String retagged = template.replace("\"red\"", "\"blue\"");
        deploy("UpdateStack", caller(STACKS_ONLY, allow("dsql:TagResource")), retagged, "UPDATE_COMPLETE");
        dsql().get(path).then().statusCode(200).body("deletionProtectionEnabled", equalTo(false))
                .body("tags.findAll { !it.key.startsWith('aws:') }", equalTo(Map.of("team", "blue")));
        keepsItsPolicy(path);

        deploy("UpdateStack", caller(STACKS_ONLY, allow("dsql:UpdateCluster"),
                        allow("dsql:UpdateClusterRecoveryConfiguration")),
                retagged.replace("\"PolicyDocument\"", "\"RecoveryPeriodInDays\":7,\"PolicyDocument\""),
                "UPDATE_COMPLETE");
        dsql().get(path).then().statusCode(200).body("deletionProtectionEnabled", equalTo(false));
        keepsItsPolicy(path);
    }

    private void keepsItsPolicy(String path) {
        dsql().get(path + "/policy").then().statusCode(200)
                .body("policy", containsString("dsql:DbConnectAdmin"));
    }

    private RequestSpecification dsql() {
        return given().header("Authorization", EnforcementFixtures.auth(account, "dsql"))
                .contentType("application/json");
    }

    /** A policy that lets the account do {@code action}, on {@code resource} where the service has it name one. */
    private String accountPolicy(String action, String resource) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\",\"Principal\":{\"AWS\":\"arn:aws:iam::"
                + account + ":root\"},\"Action\":\"" + action + "\""
                + (resource == null ? "" : ",\"Resource\":\"" + resource + "\"") + "}]}";
    }

    private static String expiry(int days) {
        return "{\"rules\":[{\"rulePriority\":1,\"selection\":{\"tagStatus\":\"untagged\",\"countType\":"
                + "\"sinceImagePushed\",\"countUnit\":\"days\",\"countNumber\":" + days
                + "},\"action\":{\"type\":\"expire\"}}]}";
    }

    private static String quoted(String json) {
        return "\"" + json.replace("\"", "\\\"") + "\"";
    }

    private static List<String> settings(EcrClient ecr, String name) {
        Repository repository = ecr.describeRepositories(request -> request.repositoryNames(name)).repositories()
                .getFirst();
        return Stream.of(repository.imageTagMutability(), repository.imageScanningConfiguration(),
                ecr.getRepositoryPolicy(request -> request.repositoryName(name)).policyText())
                .map(Object::toString).toList();
    }

    private static List<String> settings(KinesisClient kinesis, String name) {
        StreamDescription stream = kinesis.describeStream(request -> request.streamName(name)).streamDescription();
        return Stream.of(stream.retentionPeriodHours(), stream.encryptionType(), stream.enhancedMonitoring(),
                kinesis.listTagsForStream(request -> request.streamName(name)).tags()).map(Object::toString).toList();
    }

    private static List<String> settings(SqsClient sqs, String url) {
        Map<QueueAttributeName, String> attributes = sqs.getQueueAttributes(request -> request.queueUrl(url)
                .attributeNames(QueueAttributeName.ALL)).attributes();
        return List.of(attributes.get(QueueAttributeName.VISIBILITY_TIMEOUT),
                attributes.get(QueueAttributeName.MESSAGE_RETENTION_PERIOD),
                attributes.get(QueueAttributeName.DELAY_SECONDS));
    }

    private static List<String> settings(BackupClient backup, String name) {
        return Stream.of(backup.getBackupVaultAccessPolicy(request -> request.backupVaultName(name)).policy(),
                backup.getBackupVaultNotifications(request -> request.backupVaultName(name)).backupVaultEvents())
                .map(Object::toString).toList();
    }
}
