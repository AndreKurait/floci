package io.floci.aws.services.ec2;

import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.SignedIamEnforcementProfile;
import io.floci.aws.testing.TestAccount;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ec2.model.Image;
import software.amazon.awssdk.services.iam.model.Role;
import software.amazon.awssdk.services.sts.StsClient;
import software.amazon.awssdk.services.sts.model.Credentials;

import static io.floci.aws.testing.AwsSdkErrors.assertAwsError;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
@TestProfile(SignedIamEnforcementProfile.class)
class Ec2ImageIamIntegrationTest {

    private static final String IMAGE_POLICY = """
            {"Version":"2012-10-17","Statement":[{"Effect":"Allow",
              "Action":["ec2:CopyImage","ec2:CreateTags","ec2:ModifySnapshotAttribute"],
              "Resource":["arn:aws:ec2:*::image/*","arn:aws:ec2:*::snapshot/*"]}%s]}""";

    @RegisterExtension
    final TestAccount sourceAccount = new TestAccount();
    @RegisterExtension
    final TestAccount destinationAccount = new TestAccount();

    private final Ec2Client source = sourceAccount.client(Ec2Client.builder());
    private final Ec2Client destination = destinationAccount.client(Ec2Client.builder(), Region.EU_WEST_1);

    @Test
    void signedImageRoleCopiesTagsAndSharesSnapshotsButHonorsSourceAndTagDenies() {
        String snapshot = Ec2IamFixture.snapshotOf(source, "us-east-1a");
        String image = source.registerImage(request -> request.name("iam-source").rootDeviceName("/dev/xvda")
                .blockDeviceMappings(mapping -> mapping.deviceName("/dev/xvda")
                        .ebs(ebs -> ebs.snapshotId(snapshot)))).imageId();
        source.modifyImageAttribute(request -> request.imageId(image).launchPermission(permission ->
                permission.add(grant -> grant.userId(destinationAccount.id()))));
        source.modifySnapshotAttribute(request -> request.snapshotId(snapshot).createVolumePermission(permission ->
                permission.add(grant -> grant.userId(destinationAccount.id()))));
        Role role = destinationAccount.role(IamTestPolicies.trust("arn:aws:iam::" + destinationAccount.id() + ":root",
                "\"sts:AssumeRole\""), IMAGE_POLICY.formatted(""));
        Credentials session = destinationAccount.client(StsClient.builder()).assumeRole(request -> request
                .roleArn(role.arn()).roleSessionName("image-copy")).credentials();
        Ec2Client actor = destinationAccount.client(Ec2Client.builder(), Region.EU_WEST_1, AwsSessionCredentials.create(
                session.accessKeyId(), session.secretAccessKey(), session.sessionToken()));

        String copy = actor.copyImage(request -> request.sourceRegion("us-east-1").sourceImageId(image)
                .name("iam-copy")).imageId();
        Image copied = destination.describeImages(request -> request.imageIds(copy)).images().getFirst();
        String copiedSnapshot = copied.blockDeviceMappings().getFirst().ebs().snapshotId();
        assertEquals(destinationAccount.id(), copied.ownerId());
        actor.createTags(request -> request.resources(copy, copiedSnapshot)
                .tags(tag -> tag.key("Published").value("yes")));
        assertTrue(destination.describeImages(request -> request.imageIds(copy)).images().getFirst().tags()
                .stream().anyMatch(tag -> tag.key().equals("Published") && tag.value().equals("yes")));
        actor.modifySnapshotAttribute(request -> request.snapshotId(copiedSnapshot).createVolumePermission(permission ->
                permission.add(grant -> grant.userId(sourceAccount.id()))));
        assertTrue(destination.describeSnapshotAttribute(request -> request.snapshotId(copiedSnapshot)
                        .attribute("createVolumePermission")).createVolumePermissions().stream()
                .anyMatch(permission -> sourceAccount.id().equals(permission.userId())));

        destinationAccount.setPolicy(role, IMAGE_POLICY.formatted("," + Ec2IamFixture.deny("ec2:CopyImage",
                "arn:aws:ec2:us-east-1::image/" + image)));
        int before = ownImages();
        assertAwsError("UnauthorizedOperation", 403, () -> actor.copyImage(request -> request
                .sourceRegion("us-east-1").sourceImageId(image).name("must-not-exist")));
        assertEquals(before, ownImages());

        destinationAccount.setPolicy(role, IMAGE_POLICY.formatted("," + Ec2IamFixture.deny("ec2:CreateTags",
                "arn:aws:ec2:eu-west-1::snapshot/" + copiedSnapshot)));
        assertAwsError("UnauthorizedOperation", 403, () -> actor.createTags(request -> request
                .resources(copy, copiedSnapshot).tags(tag -> tag.key("Denied").value("yes"))));
        assertTrue(destination.describeImages(request -> request.imageIds(copy)).images().getFirst().tags()
                .stream().noneMatch(tag -> tag.key().equals("Denied")));
    }

    private int ownImages() {
        return destination.describeImages(request -> request.owners(destinationAccount.id())).images().size();
    }
}
