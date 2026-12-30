package io.floci.aws.services.ssm;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ssm.model.SsmDocument;
import io.floci.core.storage.InMemoryStorage;
import io.floci.core.storage.PersistentStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.core.type.TypeReference;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static io.floci.aws.testing.AwsRefusals.assertRefused;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class SsmDocumentVersionDeletionTest {

    private static final String REGION = "us-east-1";
    private static final String DEFAULT_STAYS = "Default version of the document can't be deleted.";

    @TempDir
    Path directory;

    // Catches: a request for one version that takes the whole document, with its other versions and tags, away.
    @Test
    void theOtherVersionsStayAndTheNumberIsNotGivenAgain() {
        SsmService service = service();
        service.createDocument("Doc", "first", "Command", Map.of("owner", "kept"), REGION);
        service.updateDocument("Doc", "second", REGION);
        service.updateDocument("Doc", "third", REGION);

        service.deleteDocumentVersion("Doc", "2", REGION);

        SsmService reloaded = service();
        SsmDocument document = reloaded.getDocument("Doc", REGION);
        assertEquals(Map.of("1", "first", "3", "third"), document.getVersions());
        assertVersions(1, 3, document);
        assertEquals(Map.of("owner", "kept"), document.getTags());
        String gone = "Document with name Doc with version 2 does not exist.";
        assertRefused("InvalidDocument", gone, () -> reloaded.updateDocumentDefaultVersion("Doc", "2", REGION));
        assertRefused("InvalidDocument", gone, () -> reloaded.deleteDocumentVersion("Doc", "2", REGION));

        // The latest goes: the newest one left is the latest then, and the next update takes a number of its own.
        reloaded.deleteDocumentVersion("Doc", "$LATEST", REGION);
        SsmDocument first = service().getDocument("Doc", REGION);
        assertVersions(1, 1, first);
        assertEquals("first", first.getContent());
        assertRefused("InvalidDocument", "Document with name Doc with version 3 does not exist.",
                () -> service().updateDocumentDefaultVersion("Doc", "3", REGION));
        service().updateDocument("Doc", "fourth", REGION);
        assertEquals(Map.of("1", "first", "4", "fourth"), service().getDocument("Doc", REGION).getVersions());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1", "$DEFAULT"})
    void theDefaultVersionStaysUntilTheDefaultMoves(String version) {
        SsmService service = service();
        service.createDocument("Doc", "first", "Command", REGION);
        service.updateDocument("Doc", "second", REGION);
        assertRefused("InvalidDocumentOperation", DEFAULT_STAYS,
                () -> service.deleteDocumentVersion("Doc", version, REGION));
        assertEquals(Map.of("1", "first", "2", "second"), service.getDocument("Doc", REGION).getVersions());

        service.updateDocumentDefaultVersion("Doc", "2", REGION);
        service.deleteDocumentVersion("Doc", "1", REGION);

        assertEquals(Map.of("2", "second"), service.getDocument("Doc", REGION).getVersions());
    }

    @ParameterizedTest
    @ValueSource(strings = {"9", "99999999999999999999", "$APPROVED"})
    void aVersionTheDocumentDoesNotHaveDeletesNothing(String version) {
        SsmService service = service();
        service.createDocument("Doc", "first", "Command", REGION);
        assertRefused("InvalidDocument", "Document with name Doc with version " + version + " does not exist.",
                () -> service.deleteDocumentVersion("Doc", version, REGION));
        assertEquals("first", service.getDocument("Doc", REGION).getContent());
    }

    // A record stored without a default has its latest version as the default, and without the texts of older ones.
    @Test
    void aVersionOfAnOlderRecordIsDeletedAlone() throws IOException {
        Files.writeString(documents(), """
                {"us-east-1::LegacyDoc":{"Name":"LegacyDoc","DocumentType":"Command",
                  "Content":"third","DocumentVersion":3}}
                """);
        SsmService service = service();
        assertRefused("InvalidDocumentOperation", DEFAULT_STAYS,
                () -> service.deleteDocumentVersion("LegacyDoc", "3", REGION));

        service.deleteDocumentVersion("LegacyDoc", "1", REGION);

        SsmDocument document = service().getDocument("LegacyDoc", REGION);
        assertVersions(3, 3, document);
        assertEquals(Map.of("3", "third"), document.getVersions());
        assertFalse(document.hasVersion("1"));
        assertTrue(document.hasVersion("2"));
    }

    private static void assertVersions(long defaultVersion, long latestVersion, SsmDocument document) {
        assertEquals(List.of(defaultVersion, latestVersion),
                List.of(document.getDefaultVersion(), document.getDocumentVersion()));
    }

    private Path documents() {
        return directory.resolve("ssm-documents.json");
    }

    /** The service as a start of Floci finds it: the documents are read from their file. */
    private SsmService service() {
        PersistentStorage<String, SsmDocument> documents = new PersistentStorage<>(documents(),
                new TypeReference<>() {});
        documents.load();
        return new SsmService(new InMemoryStorage<>(), new InMemoryStorage<>(), new InMemoryStorage<>(), documents,
                new InMemoryStorage<>(), 5, new RegionResolver(REGION, "000000000000"));
    }
}
