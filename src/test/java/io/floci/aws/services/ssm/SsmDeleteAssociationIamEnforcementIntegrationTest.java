package io.floci.aws.services.ssm;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ssm.SsmClient;
import software.amazon.awssdk.services.ssm.model.AssociationDoesNotExistException;
import software.amazon.awssdk.services.ssm.model.DocumentType;
import software.amazon.awssdk.services.ssm.model.SsmException;

import java.util.UUID;
import java.util.function.UnaryOperator;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Deleting an association is checked on the association it deletes, whether the request names it by its
 * {@code AssociationId} or by the {@code Name} and {@code InstanceId} it was made for.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class SsmDeleteAssociationIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String CONTENT = "{\"schemaVersion\":\"2.2\",\"description\":\"d\",\"mainSteps\":[{"
            + "\"action\":\"aws:runShellScript\",\"name\":\"s\",\"inputs\":{\"runCommand\":[\"echo hi\"]}}]}";
    private static final String INSTANCE = "i-0123456789abcdef0";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** Two associations, of one document each, on the same instance. */
    private record Held(String documentA, String idA, String documentB, String idB) {
    }

    private interface Scenario {
        void run(SsmClient root, SsmClient user, Held held);
    }

    @Test
    void aDenyOnAnAssociationRefusesARequestNamingItByItsNameAndInstance() {
        scenario(idA -> """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ssm:DeleteAssociation","Resource":"*"},
                  {"Effect":"Deny","Action":"ssm:DeleteAssociation","Resource":"arn:aws:ssm:*:*:association/%s"}]}"""
                .formatted(idA), (root, user, held) -> {
                    SsmException denied = assertThrows(SsmException.class,
                            () -> user.deleteAssociation(r -> r.name(held.documentA()).instanceId(INSTANCE)));
                    assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
                    assertTrue(denied.awsErrorDetails().errorMessage().contains("association/" + held.idA()),
                            denied.awsErrorDetails().errorMessage());
                    assertDoesNotThrow(() -> root.describeAssociation(r -> r.associationId(held.idA())));

                    assertDoesNotThrow(
                            () -> user.deleteAssociation(r -> r.name(held.documentB()).instanceId(INSTANCE)));
                    assertThrows(AssociationDoesNotExistException.class,
                            () -> root.describeAssociation(r -> r.associationId(held.idB())));
                });
    }

    @Test
    void aDenyOnAnAssociationStillRefusesARequestNamingItByItsId() {
        scenario(idA -> """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ssm:DeleteAssociation","Resource":"*"},
                  {"Effect":"Deny","Action":"ssm:DeleteAssociation","Resource":"arn:aws:ssm:*:*:association/%s"}]}"""
                .formatted(idA), (root, user, held) -> {
                    SsmException denied = assertThrows(SsmException.class,
                            () -> user.deleteAssociation(r -> r.associationId(held.idA())));
                    assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
                    assertDoesNotThrow(() -> user.deleteAssociation(r -> r.associationId(held.idB())));
                });
    }

    @Test
    void aGrantOnAnAssociationCoversARequestNamingItByItsNameAndInstanceAndNoOther() {
        scenario(idA -> """
                {"Version":"2012-10-17","Statement":[{"Effect":"Allow","Action":"ssm:DeleteAssociation",
                  "Resource":"arn:aws:ssm:*:*:association/%s"}]}"""
                .formatted(idA), (root, user, held) -> {
                    SsmException denied = assertThrows(SsmException.class,
                            () -> user.deleteAssociation(r -> r.name(held.documentB()).instanceId(INSTANCE)));
                    assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
                    assertTrue(denied.awsErrorDetails().errorMessage().contains("association/" + held.idB()),
                            denied.awsErrorDetails().errorMessage());
                    assertDoesNotThrow(() -> root.describeAssociation(r -> r.associationId(held.idB())));

                    assertDoesNotThrow(
                            () -> user.deleteAssociation(r -> r.name(held.documentA()).instanceId(INSTANCE)));
                    assertThrows(AssociationDoesNotExistException.class,
                            () -> root.describeAssociation(r -> r.associationId(held.idA())));
                });
    }

    /** A pair no association is held for names none, so it is refused as missing, not read as another one. */
    @Test
    void aNameAndInstanceNoAssociationIsHeldForFindsNoAssociation() {
        scenario(idA -> """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ssm:DeleteAssociation","Resource":"*"},
                  {"Effect":"Deny","Action":"ssm:DeleteAssociation","Resource":"arn:aws:ssm:*:*:association/%s"}]}"""
                .formatted(idA), (root, user, held) -> {
                    assertThrows(AssociationDoesNotExistException.class, () -> user.deleteAssociation(
                            r -> r.name(held.documentA()).instanceId("i-0fffffffffffffff0")));
                    assertDoesNotThrow(() -> root.describeAssociation(r -> r.associationId(held.idA())));
                    assertDoesNotThrow(() -> root.describeAssociation(r -> r.associationId(held.idB())));
                });
    }

    /**
     * An {@code AssociationId} of blanks is left out, as the handler reads it, so the request is checked on the
     * association the name and instance beside it find, which is the one it deletes: a Deny on that association
     * refuses it.
     */
    @Test
    void anAssociationIdOfBlanksIsLeftOutAndTheNameAndInstanceBesideItAreCheckedOnTheAssociationTheyFind() {
        scenario(idA -> """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"ssm:DeleteAssociation","Resource":"*"},
                  {"Effect":"Deny","Action":"ssm:DeleteAssociation","Resource":"arn:aws:ssm:*:*:association/%s"}]}"""
                .formatted(idA), (root, user, held) -> {
                    SsmException denied = assertThrows(SsmException.class, () -> user.deleteAssociation(
                            r -> r.associationId(" ").name(held.documentA()).instanceId(INSTANCE)));
                    assertEquals("AccessDeniedException", denied.awsErrorDetails().errorCode());
                    assertTrue(denied.awsErrorDetails().errorMessage().contains("association/" + held.idA()),
                            denied.awsErrorDetails().errorMessage());
                    assertNotNull(root.describeAssociation(r -> r.associationId(held.idA())).associationDescription());
                });
    }

    private void scenario(UnaryOperator<String> policyOf, Scenario body) {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String documentA = "iam-delassoc-a-" + suffix;
        String documentB = "iam-delassoc-b-" + suffix;
        try (SsmClient root = AwsTestClients.create(SsmClient.builder(), ACCOUNT, Region.US_EAST_1)) {
            Held held = null;
            try {
                createDocument(root, documentA);
                createDocument(root, documentB);
                held = new Held(documentA, associate(root, documentA), documentB, associate(root, documentB));
                String userName = "ssm-delassoc-" + suffix;
                EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                        cleanup, RestAssured.port, auth(ACCOUNT, "iam"), userName);
                EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), userName, "p",
                        policyOf.apply(held.idA()));
                try (SsmClient user = AwsTestClients.create(SsmClient.builder(), credentials.accessKeyId(),
                        Region.US_EAST_1)) {
                    body.run(root, user, held);
                }
            } finally {
                if (held != null) {
                    deleteIfHeld(root, held.idA());
                    deleteIfHeld(root, held.idB());
                }
                root.deleteDocument(r -> r.name(documentA).force(true));
                root.deleteDocument(r -> r.name(documentB).force(true));
            }
        }
    }

    private static void createDocument(SsmClient root, String name) {
        root.createDocument(r -> r.name(name).documentType(DocumentType.COMMAND).content(CONTENT));
    }

    private static String associate(SsmClient root, String document) {
        return root.createAssociation(r -> r.name(document).instanceId(INSTANCE))
                .associationDescription().associationId();
    }

    private static void deleteIfHeld(SsmClient root, String associationId) {
        try {
            root.deleteAssociation(r -> r.associationId(associationId));
        } catch (AssociationDoesNotExistException expected) {
            // the test deleted it itself
        }
    }
}
