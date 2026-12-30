package io.floci.aws.services.redshift;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

import static org.junit.jupiter.api.Assertions.assertEquals;

class SnapshotDumpCopierTest {

    @TempDir
    private Path root;

    /** A dump has the password hashes of the users, in the copy of another Region too. */
    @Test
    void theCopyIsReadableToTheSameAsTheDump() throws IOException {
        Path source = Files.createDirectories(root.resolve("us-east-1"));
        Path dump = Files.createFile(source.resolve("backup.sql"),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(dump, "-- PostgreSQL dump\n");

        Path copy = SnapshotDumpCopier.copy(dump, source, root.resolve("eu-west-1"));

        assertEquals("-- PostgreSQL dump\n", Files.readString(copy));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(copy)));
    }
}
