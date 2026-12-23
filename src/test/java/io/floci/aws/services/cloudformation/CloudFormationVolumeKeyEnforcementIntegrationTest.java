package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.IamEnforcementProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Volume;
import software.amazon.awssdk.services.kms.KmsClient;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.awaitility.Awaitility.await;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** Who deploys a stack has a volume made, attached and launched with a KMS key only as far as they may use the key. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class CloudFormationVolumeKeyEnforcementIntegrationTest extends CloudFormationEnforcementFixture {

    private Ec2Client ec2;
    private String key;

    @BeforeEach
    void clients() {
        ec2 = AwsTestClients.create(Ec2Client.builder(), account, Region.US_EAST_1, baseUri);
        try (KmsClient kms = AwsTestClients.create(KmsClient.builder(), account, Region.US_EAST_1, baseUri)) {
            key = kms.createKey().keyMetadata().arn();
        }
    }

    @AfterEach
    void close() {
        ec2.close();
    }

    @Test
    void aCallerWhoMayNotUseTheKeyMakesNoVolumeWithIt() {
        String volume = resource("AWS::EC2::Volume", "\"AvailabilityZone\":\"us-east-1a\",\"Size\":8,"
                + "\"Encrypted\":true,\"KmsKeyId\":\"" + key + "\"");

        assertRefused(caller(STACKS_ONLY, allow("ec2:*")), volume, "KMS key cannot be used");
        assertEquals(List.of(), ec2.describeVolumes().volumes());

        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("ec2:*"),
                statement("Allow", "kms:GenerateDataKeyWithoutPlaintext", key)), volume, "CREATE_COMPLETE");
        assertEquals(key, ec2.describeVolumes().volumes().getFirst().kmsKeyId());
    }

    @Test
    void aCallerWhoMayNotGrantTheKeyAttachesNoVolumeEncryptedWithIt() {
        String volume = ec2.createVolume(request -> request.availabilityZone("us-east-1a").size(8).encrypted(true)
                .kmsKeyId(key)).volumeId();
        String instance = ec2.runInstances(request -> request.imageId("ami-12345678").minCount(1).maxCount(1)
                .placement(placement -> placement.availabilityZone("us-east-1a"))).instances().getFirst().instanceId();
        await().atMost(Duration.ofSeconds(10)).until(() -> "running".equals(ec2.describeInstances(request ->
                request.instanceIds(instance)).reservations().getFirst().instances().getFirst().state().nameAsString()));
        String attachment = resource("AWS::EC2::VolumeAttachment", "\"Device\":\"/dev/sdh\",\"VolumeId\":\"" + volume
                + "\",\"InstanceId\":\"" + instance + "\"");

        assertRefused(caller(STACKS_ONLY, allow("ec2:*")), attachment, "KMS key cannot be accessed");
        assertEquals("available", volume(volume).stateAsString());

        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("ec2:*"), statement("Allow", "kms:CreateGrant", key)),
                attachment, "CREATE_COMPLETE");
        assertEquals(instance, volume(volume).attachments().getFirst().instanceId());
    }

    @Test
    void aCallerWhoMayNotUseTheKeyLaunchesNoInstanceWithIt() {
        String server = resource("AWS::EC2::Instance", "\"ImageId\":\"ami-12345678\",\"BlockDeviceMappings\":[{"
                + "\"DeviceName\":\"/dev/sdh\",\"Ebs\":{\"VolumeSize\":8,\"Encrypted\":true,\"KmsKeyId\":\"" + key
                + "\"}}]");

        assertRefused(caller(STACKS_ONLY, allow("ec2:*")), server, "Client error on launch");
        assertEquals(List.of(), ec2.describeVolumes().volumes());

        deleteStack(root);
        deploy("CreateStack", caller(STACKS_ONLY, allow("ec2:*"),
                statement("Allow", "kms:GenerateDataKeyWithoutPlaintext", key),
                statement("Allow", "kms:CreateGrant", key)), server, "CREATE_COMPLETE");
        assertEquals(List.of(key), ec2.describeVolumes().volumes().stream().map(Volume::kmsKeyId)
                .filter(Objects::nonNull).toList());
    }

    private void assertRefused(Map<String, String> caller, String template, String reason) {
        createAs(caller, template, null);
        assertEquals("ROLLBACK_COMPLETE", terminal());
        assertThat(CfnStackWaits.failedResourceReason(stack, root.get("Authorization")), containsString(reason));
    }

    private Volume volume(String volumeId) {
        return ec2.describeVolumes(request -> request.volumeIds(volumeId)).volumes().getFirst();
    }
}
