package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.firehose.FirehoseClient;
import software.amazon.awssdk.services.firehose.model.DeliveryStreamEncryptionConfiguration;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The customer managed key of a stack's delivery stream is used as who the stack acts as: its service role, or the
 * caller of the operation without one.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class CloudFormationFirehoseKeyIamIntegrationTest extends CloudFormationEnforcementFixture {

    private static final String STREAMS = statement("Allow", List.of("firehose:*", "iam:PassRole", "iam:GetRole"), "*");
    private static final String REFUSED = "AccessDenied by KMS while using the CMK.";

    private FirehoseClient firehose;
    private KmsClient kms;

    @BeforeEach
    void open() {
        firehose = AwsTestClients.create(FirehoseClient.builder(), account, Region.US_EAST_1);
        kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1);
    }

    @AfterEach
    void close() {
        firehose.close();
        kms.close();
    }

    // Catches: a stack that makes a stream under a key neither its role nor its caller may have a grant made on.
    @Test
    void aStacksStreamUnderAKeyNeedsTheRightToCreateAGrant() {
        String key = kms.createKey().keyMetadata().arn();
        String using = statement("Allow", List.of("kms:DescribeKey", "kms:GenerateDataKey", "kms:Decrypt"), key);
        createAs(caller(STACKS_ONLY, STREAMS, using), template(key), null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(REFUSED));
        assertEquals(List.of(), firehose.listDeliveryStreams(request -> { }).deliveryStreamNames());
        deleteStack(root);

        createAs(root, template(key), serviceRole(EnforcementFixtures.uniqueName("streams"),
                String.join(",", STREAMS, statement("Allow", List.of("kms:DescribeKey", "kms:CreateGrant"), key))));
        assertEquals("CREATE_COMPLETE", terminal());
        assertEquals("ENABLED " + key, stored());
        deleteStack(root);
    }

    // Catches: an update that moves a stream under a key its caller may not, or one that asks for the key again while
    // it leaves the encryption as it is.
    @Test
    void anUpdateAsksForTheKeyItMovesTheStreamTo() {
        String key = kms.createKey().keyMetadata().arn();
        createAs(root, template(null), null);
        assertEquals("CREATE_COMPLETE", terminal());
        Map<String, String> without = caller(STACKS_ONLY, STREAMS, statement("Allow", "kms:DescribeKey", key));
        deploy("UpdateStack", without, template(key), "UPDATE_ROLLBACK_COMPLETE");
        assertThat(stackEvents(), containsString(REFUSED));
        assertEquals("DISABLED null", stored());

        deploy("UpdateStack", root, template(key), "UPDATE_COMPLETE");
        assertEquals("ENABLED " + key, stored());
        deploy("UpdateStack", without, template(key).replace("\"a/\"", "\"b/\""), "UPDATE_COMPLETE");
        assertEquals("ENABLED " + key, stored());
        deleteStack(root);
    }

    private String template(String key) {
        String encryption = key == null ? "" : """
                , "DeliveryStreamEncryptionConfigurationInput": {"KeyType": "CUSTOMER_MANAGED_CMK", "KeyARN": "%s"}"""
                .formatted(key);
        return """
                {"Resources": {"Stream": {"Type": "AWS::KinesisFirehose::DeliveryStream", "Properties": {
                 "DeliveryStreamName": "stream-%s", "ExtendedS3DestinationConfiguration": {
                  "BucketARN": "arn:aws:s3:::delivery", "RoleARN": "arn:aws:iam::%s:role/delivery",
                  "Prefix": "a/"}%s}}}}""".formatted(suffix, account, encryption);
    }

    private String stored() {
        DeliveryStreamEncryptionConfiguration encryption = firehose.describeDeliveryStream(request ->
                request.deliveryStreamName("stream-" + suffix)).deliveryStreamDescription()
                .deliveryStreamEncryptionConfiguration();
        return encryption.statusAsString() + " " + encryption.keyARN();
    }
}
