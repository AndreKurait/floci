package io.floci.aws.services.lambda.zip;

import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.model.S3Object;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.FileSystem;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** {@code LambdaSharedPackagesTest} tests the sharing itself, with functions and S3. */
class SharedPackagesTest {

    /** A ZIP as a filesystem stands in for one that has no symbolic links. */
    @Test
    void functionsDoNotWaitForFilesTheyCannotLeadTo(@TempDir Path dir) throws IOException {
        S3Service s3 = mock(S3Service.class);
        byte[] zip = ZipExtractorTest.zipWith("index.js", "v1");
        S3Object object = new S3Object("code", "package.zip", zip, "application/zip");
        when(s3.putObject(anyString(), anyString(), any(byte[].class), anyString(), any())).thenReturn(object);
        SharedPackages.Source source = SharedPackages.Source.of("000000000000", object);
        try (FileSystem other = FileSystems.newFileSystem(dir.resolve("other.zip"), Map.of("create", "true"))) {
            Path region = Files.createDirectory(other.getPath("/region"));
            SharedPackages packages = new SharedPackages(s3, new CodeStore(region));
            SharedPackages.Destination first = new SharedPackages.Destination(region.resolve("first"), "tasks", "first");
            try (DeploymentPackage unpacked = packages.open(source, first, null, () -> DeploymentPackage.of(zip))) {
                unpacked.putObject(s3, "tasks", "first", "application/zip");
                Files.createDirectory(first.codePath());
                packages.installed(unpacked, first);
            }

            SharedPackages.Destination second = new SharedPackages.Destination(region.resolve("second"), "tasks", "second");
            try (DeploymentPackage unpacked = packages.open(source, second, null, () -> DeploymentPackage.of(zip))) {
                SharedPackages.Destination third = new SharedPackages.Destination(region.resolve("third"), "tasks", "third");
                // On another thread, which would wait here for the second function's files.
                assertEquals(unpacked.sha256(), assertTimeoutPreemptively(Duration.ofSeconds(10),
                        () -> packages.open(source, third, null, () -> DeploymentPackage.of(zip)).sha256()));
            }
        }
    }
}
