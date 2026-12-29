package io.floci.aws.services.ssm;

import io.floci.aws.testing.AwsSdkErrors;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.DocumentDescription;
import software.amazon.awssdk.services.ssm.model.DocumentType;
import software.amazon.awssdk.services.ssm.model.GetDocumentResponse;
import software.amazon.awssdk.services.ssm.model.SsmException;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** An account associates a document another account shared with it by giving the document's ARN. */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmSharedDocumentAssociationIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String OWNER = "100000008364";
    private static final String CONTENT = "{\"schemaVersion\":\"2.2\",\"description\":\"d\",\"mainSteps\":[{"
            + "\"action\":\"aws:runShellScript\",\"name\":\"s\",\"inputs\":{\"runCommand\":[\"echo hi\"]}}]}";
    /**
     * The nodes the association's InstanceIds target may name, which CreateAssociation is also checked on, granted so
     * each case turns on the document alone.
     */
    private static final String NODES = "\"arn:aws:ec2:*:*:instance/*\",\"arn:aws:ssm:*:*:managed-instance/*\"";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aSharedDocumentIsAssociatedByItsArnAndAnUnsharedOneIsNot() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String shared = "shared-" + suffix;
        String unshared = "unshared-" + suffix;
        try (SsmClient owner = AwsTestClients.create(SsmClient.builder(), OWNER, Region.US_EAST_1)) {
            try {
                createDocument(owner, shared);
                createDocument(owner, unshared);
                owner.modifyDocumentPermission(r -> r.name(shared).permissionType("Share").accountIdsToAdd(ACCOUNT));
                String userName = "ssm-shared-" + suffix;
                EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                        cleanup, RestAssured.port, auth(ACCOUNT, "iam"), userName);
                EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), userName, "p", """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ssm:CreateAssociation",
                          "Resource":["arn:aws:ssm:*:*:association/*","%s","%s",%s]}]}"""
                        .formatted(arn(shared), arn(unshared), NODES));
                try (SsmClient user = AwsTestClients.create(SsmClient.builder(), credentials.accessKeyId(),
                        Region.US_EAST_1)) {
                    assertDoesNotThrow(() -> associate(user, arn(shared)));
                    SsmException missing = assertThrows(SsmException.class, () -> associate(user, arn(unshared)));
                    assertEquals("InvalidDocument", missing.awsErrorDetails().errorCode());
                }
            } finally {
                owner.modifyDocumentPermission(
                        r -> r.name(shared).permissionType("Share").accountIdsToRemove(ACCOUNT));
                owner.deleteDocument(r -> r.name(shared).force(true));
                owner.deleteDocument(r -> r.name(unshared).force(true));
            }
        }
    }

    @Test
    void aSharedDocumentIsNotAssociatedWithoutAnIdentityPolicyNamingIt() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String shared = "shared-ungranted-" + suffix;
        try (SsmClient owner = AwsTestClients.create(SsmClient.builder(), OWNER, Region.US_EAST_1)) {
            try {
                createDocument(owner, shared);
                owner.modifyDocumentPermission(r -> r.name(shared).permissionType("Share").accountIdsToAdd(ACCOUNT));
                String userName = "ssm-ungranted-" + suffix;
                EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                        cleanup, RestAssured.port, auth(ACCOUNT, "iam"), userName);
                EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), userName, "p", """
                        {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ssm:CreateAssociation",
                          "Resource":["arn:aws:ssm:*:*:association/*",%s]}]}""".formatted(NODES));
                try (SsmClient user = AwsTestClients.create(SsmClient.builder(), credentials.accessKeyId(),
                        Region.US_EAST_1)) {
                    SsmException denied = assertThrows(SsmException.class, () -> associate(user, arn(shared)));
                    assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
                }
            } finally {
                owner.modifyDocumentPermission(
                        r -> r.name(shared).permissionType("Share").accountIdsToRemove(ACCOUNT));
                owner.deleteDocument(r -> r.name(shared).force(true));
            }
        }
    }

    /** The guide: "If you don't specify a version, the system shares the Default version of the document." */
    @Test
    void theVersionTheOwnerSharesIsKeptAndReturned() {
        String name = "shared-version-" + UUID.randomUUID().toString().substring(0, 8);
        try (SsmClient owner = AwsTestClients.create(SsmClient.builder(), OWNER, Region.US_EAST_1)) {
            createDocument(owner, name);
            try {
                share(owner, name, null);
                assertEquals("$DEFAULT", sharedVersion(owner, name));
                share(owner, name, "$LATEST");
                assertEquals("$LATEST", sharedVersion(owner, name));
                share(owner, name, "$ALL");
                assertEquals("$ALL", sharedVersion(owner, name));

                AwsSdkErrors.assertAwsError("ValidationException", 400, "1 validation error detected: Value at "
                                + "'sharedDocumentVersion' failed to satisfy constraint: Member must satisfy regular "
                                + "expression pattern: ([$]LATEST|[$]DEFAULT|[$]ALL)",
                        () -> share(owner, name, "2"));
                assertEquals("$ALL", sharedVersion(owner, name));

                owner.modifyDocumentPermission(
                        r -> r.name(name).permissionType("Share").accountIdsToRemove(ACCOUNT));
                share(owner, name, null);
                assertEquals("$DEFAULT", sharedVersion(owner, name));
            } finally {
                owner.modifyDocumentPermission(
                        r -> r.name(name).permissionType("Share").accountIdsToRemove(ACCOUNT));
                owner.deleteDocument(r -> r.name(name).force(true));
            }
        }
    }

    /** The owner's default version is 2 of 3; what is not shared reads as a version that is not there. */
    @ParameterizedTest
    @CsvSource(nullValues = "none", value = {
            "none, none $DEFAULT 2, $LATEST 3 1 4",
            "$LATEST, $LATEST 3, none $DEFAULT 2 1 4",
            "$ALL, none $DEFAULT $LATEST 1 2 3, 4"})
    void onlyTheVersionTheOwnerSharesIsRead(String shared, String read, String refused) {
        String name = "shared-one-" + UUID.randomUUID().toString().substring(0, 8);
        try (SsmClient owner = AwsTestClients.create(SsmClient.builder(), OWNER, Region.US_EAST_1);
             SsmClient other = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            createDocument(owner, name);
            try {
                for (String word : List.of("second", "third")) {
                    owner.updateDocument(r -> r.name(name).content(CONTENT.replace("hi", word))
                            .documentVersion("$LATEST"));
                }
                owner.updateDocumentDefaultVersion(r -> r.name(name).documentVersion("2"));
                share(owner, name, shared);

                for (String version : read.split(" ")) {
                    assertRead(other, name, version, refused.contains("$LATEST") ? null : "3");
                }
                for (String version : refused.split(" ")) {
                    assertNotShared(() -> other.getDocument(r -> r.name(arn(name)).documentVersion(asked(version))));
                    assertNotShared(() -> other.describeDocument(
                            r -> r.name(arn(name)).documentVersion(asked(version))));
                }
            } finally {
                owner.modifyDocumentPermission(
                        r -> r.name(name).permissionType("Share").accountIdsToRemove(ACCOUNT));
                owner.deleteDocument(r -> r.name(name).force(true));
            }
        }
    }

    private static void assertRead(SsmClient ssm, String document, String version, String latest) {
        String number = switch (version) {
            case "none", "$DEFAULT" -> "2";
            case "$LATEST" -> "3";
            default -> version;
        };
        GetDocumentResponse read = ssm.getDocument(r -> r.name(arn(document)).documentVersion(asked(version)));
        assertEquals(number, read.documentVersion());
        assertEquals(CONTENT.replace("hi", List.of("hi", "second", "third").get(Integer.parseInt(number) - 1)),
                read.content());
        DocumentDescription described = ssm.describeDocument(
                r -> r.name(arn(document)).documentVersion(asked(version))).document();
        assertEquals(number, described.documentVersion());
        assertEquals(latest, described.latestVersion());
    }

    private static void assertNotShared(Executable call) {
        AwsSdkErrors.assertAwsError("InvalidDocumentVersion", 400,
                "The document version is not valid or does not exist.", call);
    }

    private static String asked(String version) {
        return "none".equals(version) ? null : version;
    }

    private static void share(SsmClient owner, String document, String version) {
        owner.modifyDocumentPermission(r -> r.name(document).permissionType("Share").accountIdsToAdd(ACCOUNT)
                .sharedDocumentVersion(version));
    }

    private static String sharedVersion(SsmClient owner, String document) {
        return owner.describeDocumentPermission(r -> r.name(document).permissionType("Share"))
                .accountSharingInfoList().getFirst().sharedDocumentVersion();
    }

    private static String arn(String document) {
        return "arn:aws:ssm:us-east-1:" + OWNER + ":document/" + document;
    }

    private static void createDocument(SsmClient owner, String name) {
        owner.createDocument(r -> r.name(name).documentType(DocumentType.COMMAND).content(CONTENT));
    }

    private static void associate(SsmClient ssm, String document) {
        ssm.createAssociation(r -> r.name(document).targets(t -> t.key("InstanceIds").values("i-0123456789abcdef0")));
    }
}
