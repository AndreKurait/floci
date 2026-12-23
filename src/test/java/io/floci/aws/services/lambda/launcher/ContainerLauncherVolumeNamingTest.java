package io.floci.aws.services.lambda.launcher;

import io.floci.aws.core.common.docker.ContainerStorageHelper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The names of EFS volumes, and which code is large enough for a code volume ({@link LambdaCodeVolumesTest} has
 * their names).
 *
 * <p>Kept separate from {@link ContainerLauncherTest} because these are pure static-method tests
 * that need none of that test's Mockito mocks; mixing them in would trip strict-stubbing.
 */
class ContainerLauncherVolumeNamingTest {

    /** The pattern Docker requires a volume name to match. */
    private static final Pattern DOCKER_VOLUME_NAME = Pattern.compile("^[a-zA-Z0-9][a-zA-Z0-9_.-]*$");

    @Test
    void efsVolumeNameIncludesStableHashOfCompleteArn() {
        String arn = "arn:aws:elasticfilesystem:us-east-1:000000000000:"
                + "access-point/fsap-0123456789abcdef0";

        String token = ContainerLauncher.efsVolumeToken(arn);

        assertEquals("efs-fsap-0123456789abcdef0-"
                        + "9d6eafd2aec94d4518a004f005725b4b3c673c1506436bb7368cfd5450fc0810",
                token);
        assertEquals(token, ContainerLauncher.efsVolumeToken(arn));
        String volumeName = ContainerStorageHelper.dockerName(null, token);
        assertTrue(volumeName.startsWith("floci-aws-efs-"),
                "a new EFS volume takes this emulator's prefix, was: " + volumeName);
        assertTrue(DOCKER_VOLUME_NAME.matcher(volumeName).matches(),
                "EFS volume name must be Docker-safe, was: " + volumeName);
    }

    @Test
    void efsVolumeNameDistinguishesSameResourceIdAcrossArns() {
        String eastArn = "arn:aws:elasticfilesystem:us-east-1:000000000000:"
                + "access-point/fsap-0123456789abcdef0";
        String westArn = "arn:aws:elasticfilesystem:us-west-2:111111111111:"
                + "access-point/fsap-0123456789abcdef0";

        assertNotEquals(ContainerLauncher.efsVolumeToken(eastArn),
                ContainerLauncher.efsVolumeToken(westArn),
                "the complete ARN must participate in volume identity");
    }

    @TempDir
    Path tempDir;

    @Test
    void shouldUseCodeVolume_falseForSmallDir_trueWhenOverThreshold() throws Exception {
        Path smallDir = Files.createDirectory(tempDir.resolve("small"));
        Files.write(smallDir.resolve("a.txt"), new byte[1024]);   // 1 KiB

        Path bigDir = Files.createDirectory(tempDir.resolve("big"));
        Files.write(bigDir.resolve("a.bin"), new byte[8 * 1024]); // 8 KiB

        long original = ContainerLauncher.CODE_VOLUME_MIN_BYTES;
        try {
            // Override the threshold small so we don't have to write huge files.
            ContainerLauncher.CODE_VOLUME_MIN_BYTES = 4 * 1024; // 4 KiB
            assertFalse(ContainerLauncher.shouldUseCodeVolume(smallDir),
                    "1 KiB dir is below the 4 KiB threshold");
            assertTrue(ContainerLauncher.shouldUseCodeVolume(bigDir),
                    "8 KiB dir exceeds the 4 KiB threshold");
        } finally {
            ContainerLauncher.CODE_VOLUME_MIN_BYTES = original;
        }
    }

    @Test
    void shouldUseCodeVolume_falseWhenDirMissing() {
        // IO errors (e.g. a non-existent dir) fall back to the direct copy.
        assertFalse(ContainerLauncher.shouldUseCodeVolume(tempDir.resolve("does-not-exist")),
                "a missing code dir should fall back to direct copy (false)");
    }
}
