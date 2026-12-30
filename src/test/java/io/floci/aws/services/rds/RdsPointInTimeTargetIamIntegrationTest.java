package io.floci.aws.services.rds;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.RdsException;

import java.util.Locale;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * A RestoreDBInstanceToPointInTime that names its source by resource ID or by automated backup is checked on the DB
 * instance it makes: the Service Authorization Reference requires a {@code db} of every such restore. One naming it by
 * resource ID is checked on the instance of that ID too, as it is where it names that by its identifier.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class RdsPointInTimeTargetIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String RESTORE = "rds:RestoreDBInstanceToPointInTime";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String source = "pitr-source-" + UUID.randomUUID().toString().substring(0, 8);
    private final String target = source + "-target";
    private RdsClient root;
    private RdsClient limited;
    private String user;
    private String resourceId;
    private String backups;

    @BeforeEach
    void makeTheSource() {
        user = "pitr-user-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(cleanup, RestAssured.port,
                auth(ACCOUNT, "iam"), user);
        root = AwsTestClients.create(RdsClient.builder(), ACCOUNT, Region.US_EAST_1);
        limited = AwsTestClients.create(RdsClient.builder(), credentials.accessKeyId(), credentials.secretAccessKey(),
                Region.US_EAST_1);
        DBInstance made = root.createDBInstance(request -> request.dbInstanceIdentifier(source).engine("postgres")
                .dbInstanceClass("db.t3.micro").allocatedStorage(20).masterUsername("dbadmin")
                .masterUserPassword("Password12345").backupRetentionPeriod(1)).dbInstance();
        resourceId = made.dbiResourceId();
        backups = root.describeDBInstanceAutomatedBackups(request -> request.dbiResourceId(resourceId))
                .dbInstanceAutomatedBackups().getFirst().dbInstanceAutomatedBackupsArn();
    }

    @AfterEach
    void removeTheSource() {
        root.deleteDBInstance(request -> request.dbInstanceIdentifier(source).skipFinalSnapshot(true));
        root.close();
        limited.close();
    }

    @Test
    void aRestoreByResourceIdIsCheckedOnItsSourceAndOnTheInstanceItMakes() {
        String both = statement("Allow", RESTORE, db(source)) + "," + statement("Allow", RESTORE, db(target));
        allow(statement("Allow", RESTORE, db(source)));
        denied(resourceId, null);
        allow(statement("Allow", RESTORE, db(target)));
        denied(resourceId, null);
        allow(both);
        restored(resourceId, null);
        restored(resourceId.toLowerCase(Locale.ROOT), null);
        allow(statement("Allow", RESTORE, "*") + "," + statement("Deny", RESTORE, db(target)));
        denied(resourceId, null);
        allow(statement("Allow", RESTORE, "*") + "," + statement("Deny", RESTORE, db(source)));
        denied(resourceId, null);
    }

    @Test
    void aRestoreOfAnAutomatedBackupIsCheckedOnBoth() {
        allow(statement("Allow", RESTORE, backups));
        denied(null, backups);
        allow(statement("Allow", RESTORE, db(target)));
        denied(null, backups);
        allow(statement("Allow", RESTORE, backups) + "," + statement("Allow", RESTORE, db(target)));
        restored(null, backups);
    }

    /** An identifier of spaces names no source and hides none: beside a resource ID the restore is refused. */
    @Test
    void aSourceIdentifierOfSpacesBesideAResourceIdIsRefused() {
        assertEquals("InvalidParameterCombination", refusal(root));
        allow(statement("Allow", RESTORE, "*") + "," + statement("Deny", RESTORE, db(target)));
        assertEquals("AccessDenied", refusal(limited));
    }

    private String refusal(RdsClient client) {
        return assertThrows(RdsException.class, () -> client.restoreDBInstanceToPointInTime(request -> request
                .targetDBInstanceIdentifier(target).sourceDBInstanceIdentifier(" ").sourceDbiResourceId(resourceId)
                .useLatestRestorableTime(true))).awsErrorDetails().errorCode();
    }

    private void restored(String byResourceId, String byBackups) {
        restore(byResourceId, byBackups);
        root.deleteDBInstance(request -> request.dbInstanceIdentifier(target).skipFinalSnapshot(true));
    }

    private void denied(String byResourceId, String byBackups) {
        assertEquals("AccessDenied", assertThrows(RdsException.class, () -> restore(byResourceId, byBackups))
                .awsErrorDetails().errorCode());
    }

    private void restore(String byResourceId, String byBackups) {
        limited.restoreDBInstanceToPointInTime(request -> request.targetDBInstanceIdentifier(target)
                .sourceDbiResourceId(byResourceId).sourceDBInstanceAutomatedBackupsArn(byBackups)
                .useLatestRestorableTime(true));
    }

    private void allow(String statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "restores",
                policyOf(statements));
    }

    private static String db(String name) {
        return "arn:aws:rds:us-east-1:" + ACCOUNT + ":db:" + name;
    }
}
