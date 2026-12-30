package io.floci.aws.services.ssm;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.DocumentDescription;
import software.amazon.awssdk.services.ssm.model.DocumentIdentifier;
import software.amazon.awssdk.services.ssm.model.DocumentType;
import software.amazon.awssdk.services.ssm.model.GetDocumentResponse;

import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;

@QuarkusTest
class SsmDocumentDefaultVersionIntegrationTest {

    private static final String FIRST = """
            {"schemaVersion":"2.2","description":"first","mainSteps":[]}""";
    private static final String SECOND = FIRST.replace("first", "second");
    private static final String THIRD = FIRST.replace("first", "third");

    private final String name = "default-version-" + UUID.randomUUID();
    private SsmClient ssm;

    @BeforeEach
    void createDocumentOfTwoVersions() {
        ssm = AwsTestClients.create(SsmClient.builder(), "100000012865", Region.US_EAST_1);
        ssm.createDocument(r -> r.name(name).documentType(DocumentType.COMMAND).content(FIRST));
        DocumentDescription updated = ssm.updateDocument(r -> r.name(name).documentVersion("$LATEST").content(SECOND))
                .documentDescription();
        assertEquals("2", updated.documentVersion());
        assertEquals("1", updated.defaultVersion());
    }

    @AfterEach
    void deleteDocument() {
        ssm.deleteDocument(r -> r.name(name));
        ssm.close();
    }

    @Test
    void aNewVersionIsReadByDefaultOnlyOnceItIsTheDefault() {
        assertDefault("1", FIRST);
        assertRead("$LATEST", "2", SECOND);

        assertEquals("2", ssm.updateDocumentDefaultVersion(r -> r.name(name).documentVersion("2"))
                .description().defaultVersion());

        assertDefault("2", SECOND);
        assertRead("1", "1", FIRST);
    }

    @Test
    void aVersionTheDocumentDoesNotHaveIsRefused() {
        AwsSdkErrors.assertAwsError("InvalidDocumentVersion", 400,
                "Document with name " + name + " with version 7 does not exist.",
                () -> ssm.updateDocumentDefaultVersion(r -> r.name(name).documentVersion("7")));
        AwsSdkErrors.assertAwsError("InvalidDocument", 400,
                () -> ssm.updateDocumentDefaultVersion(r -> r.name(name + "-missing").documentVersion("1")));
        assertDefault("1", FIRST);
    }

    @ParameterizedTest
    @ValueSource(strings = {"01", "$LATEST"})
    void aVersionThatIsNoNumberIsRefused(String version) {
        assertVersionRefused("(^[1-9][0-9]*$)",
                () -> ssm.updateDocumentDefaultVersion(r -> r.name(name).documentVersion(version)));
    }

    /** The one version goes, for good, and the default version only once another one is the default. */
    @Test
    void oneVersionIsDeletedAlone() {
        AwsSdkErrors.assertAwsError("InvalidDocumentOperation", 400,
                "Default version of the document can't be deleted.",
                () -> ssm.deleteDocument(r -> r.name(name).documentVersion("1")));
        assertDefault("1", FIRST);
        ssm.updateDocumentDefaultVersion(r -> r.name(name).documentVersion("2"));

        ssm.deleteDocument(r -> r.name(name).documentVersion("1"));

        assertDefault("2", SECOND);
        String gone = "Document with name " + name + " with version 1 does not exist.";
        AwsSdkErrors.assertAwsError("InvalidDocument", 400, gone,
                () -> ssm.getDocument(r -> r.name(name).documentVersion("1")));
        AwsSdkErrors.assertAwsError("InvalidDocument", 400, gone,
                () -> ssm.describeDocument(r -> r.name(name).documentVersion("1")));
        AwsSdkErrors.assertAwsError("InvalidDocument", 400, gone,
                () -> ssm.updateDocumentDefaultVersion(r -> r.name(name).documentVersion("1")));
        assertEquals("3", ssm.updateDocument(r -> r.name(name).documentVersion("$LATEST").content(THIRD))
                .documentDescription().documentVersion());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", ""})
    void aMalformedVersionToDeleteIsRefused(String version) {
        assertVersionRefused("([$]LATEST|[$]DEFAULT|[$]APPROVED|[$]PENDING_REVIEW|^[1-9][0-9]*$)",
                () -> ssm.deleteDocument(r -> r.name(name).documentVersion(version)));
    }

    @Test
    void aVersionNameNoVersionHasDeletesNothing() {
        AwsSdkErrors.assertAwsError("InvalidDocument", 400,
                "Document with name " + name + " with version first does not exist.",
                () -> ssm.deleteDocument(r -> r.name(name).versionName("first")));
        assertDefault("1", FIRST);
    }

    /** The version does not match {@code pattern}, and the document stays as it is. */
    private void assertVersionRefused(String pattern, Executable call) {
        AwsSdkErrors.assertAwsError("ValidationException", 400, "1 validation error detected: Value at "
                + "'documentVersion' failed to satisfy constraint: Member must satisfy regular expression "
                + "pattern: " + pattern, call);
        assertDefault("1", FIRST);
    }

    private void assertDefault(String version, String content) {
        assertRead(null, version, content);
        assertRead("$DEFAULT", version, content);
        DocumentDescription described = ssm.describeDocument(r -> r.name(name)).document();
        assertEquals(version, described.documentVersion());
        assertEquals(version, described.defaultVersion());
        assertEquals("2", described.latestVersion());
        DocumentIdentifier listed = ssm.listDocuments(r -> r.filters(f -> f.key("Name").values(name)))
                .documentIdentifiers().getFirst();
        assertEquals(version, listed.documentVersion());
    }

    private void assertRead(String requested, String version, String content) {
        GetDocumentResponse read = ssm.getDocument(r -> r.name(name).documentVersion(requested));
        assertEquals(version, read.documentVersion());
        assertEquals(content, read.content());
    }
}
