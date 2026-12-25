package io.floci.aws.services.rds;

import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.RdsMockProfile;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;

import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;

import static io.floci.aws.testing.RdsRequests.rds;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** A restored instance and a read replica have the storage their request asks for, and their source's for the rest. */
@QuarkusTest
@TestProfile(RdsMockProfile.class)
class RdsRestoreStorageIntegrationTest {

    private static final String SNAPSHOT = "RestoreDBInstanceFromDBSnapshot";
    private static final String POINT_IN_TIME = "RestoreDBInstanceToPointInTime";
    private static final String REPLICA = "CreateDBInstanceReadReplica";
    private static final String ACCOUNT = "000000000000";

    private final String source = "restore-storage-" + UUID.randomUUID().toString().substring(0, 8);
    private final String target = source + "-target";
    private final String snapshot = source + "-snap";

    @AfterEach
    void remove() {
        for (String id : List.of(target, source)) {
            rds("DeleteDBInstance").formParam("DBInstanceIdentifier", id).formParam("SkipFinalSnapshot", true).post("/");
        }
        rds("DeleteDBSnapshot").formParam("DBSnapshotIdentifier", snapshot).post("/");
    }

    /** Each as the AllocatedStorage, StorageType, Iops and StorageThroughput, "-" for one left out or not described. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            // What the request asks for, a smaller size than the source's too.
            "100 gp3 6000 250 | 200 gp3 12000 500 | 200 gp3 12000 500",
            "100 gp3 6000 250 | 50 gp2 - -        | 50 gp2 - 0",
            "100 gp2 - -      | - io2 3000 -      | 100 io2 3000 0",
            // The source's for the rest, its IOPS and throughput where the type carries them alike.
            "100 gp3 6000 250 | - - - -           | 100 gp3 6000 250",
            "100 io1 2000 -   | 200 io2 - -       | 200 io2 2000 0",
            "100 io1 2000 -   | - gp3 - -         | 100 gp3 3000 125",
            "100 gp3 6000 250 | - - - 300         | 100 gp3 6000 300",
            // Iops without a type is io1's, and an Iops of 0 storage without provisioned IOPS.
            "100 gp2 - -      | - - 2000 -        | 100 io1 2000 0",
            "100 io1 2000 -   | - - 0 -           | 100 gp3 3000 125",
            "100 gp3 6000 250 | - - 0 -           | 100 gp3 3000 250"})
    void aCopyHasTheStorageItsRequestAsksForAndItsSourcesForTheRest(String has, String asked, String made) {
        create(has);
        for (String action : List.of(SNAPSHOT, POINT_IN_TIME, REPLICA)) {
            storage(copy(action), asked).post("/").then().statusCode(200);
            assertEquals(made, described(target), action);
            rds("DeleteDBInstance").formParam("DBInstanceIdentifier", target).formParam("SkipFinalSnapshot", true)
                    .post("/").then().statusCode(200);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {SNAPSHOT, POINT_IN_TIME, REPLICA})
    void storageOfATypeThatHasNoneMakesNoInstance(String action) {
        create("100 gp2 - -");
        storage(copy(action), "- gp2 3000 -").post("/").then().statusCode(400)
                .body(containsString("<Code>InvalidParameterCombination</Code>"));
        storage(copy(action), "- - - 500").post("/").then().statusCode(400)
                .body(containsString("<Code>InvalidParameterCombination</Code>"));
        rds("DescribeDBInstances").formParam("DBInstanceIdentifier", target).post("/").then().statusCode(404);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSnapshotIsRestoredAsPubliclyAccessibleAsAsked(boolean asked) {
        create("100 gp2 - -");
        copy(SNAPSHOT).formParam("PubliclyAccessible", asked).post("/").then().statusCode(200)
                .body(containsString("<PubliclyAccessible>" + asked + "</PubliclyAccessible>"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"100 gp3 6000 250 | 100 gp3 6000 250", "100 gp3 - - | 100 gp3 3000 125",
            "100 io1 2000 - | 100 io1 2000 -", "100 gp2 - - | 100 gp2 - -"})
    void aSnapshotDescribesTheStorageOfItsInstance(String has, String described) {
        create(has);
        assertEquals(described, storageOf("DescribeDBSnapshots", "DBSnapshot", snapshot));
    }

    @Test
    void theSnapshotOfAClusterIsRestoredWithTheStorageAskedFor() {
        rds("CreateDBCluster").formParam("DBClusterIdentifier", source).formParam("Engine", "mysql")
                .formParam("AllocatedStorage", 100).formParam("MasterUsername", "dbadmin")
                .formParam("MasterUserPassword", "Password123!").post("/").then().statusCode(200);
        rds("CreateDBClusterSnapshot").formParam("DBClusterIdentifier", source)
                .formParam("DBClusterSnapshotIdentifier", snapshot).post("/").then().statusCode(200);
        try {
            storage(rds(SNAPSHOT).formParam("DBInstanceIdentifier", target)
                    .formParam("DBClusterSnapshotIdentifier", snapshot), "200 - 2000 -").post("/").then().statusCode(200);
            assertEquals("200 io1 2000 0", described(target));
        } finally {
            rds("DeleteDBClusterSnapshot").formParam("DBClusterSnapshotIdentifier", snapshot).post("/");
            rds("DeleteDBCluster").formParam("DBClusterIdentifier", source).formParam("SkipFinalSnapshot", true)
                    .post("/");
        }
    }

    /** What a change of the instance would refuse, a smaller size and Iops for gp2, its restore is asked for. */
    @ParameterizedTest
    @CsvSource({"DBSnapshotIdentifier,", "SourceDBInstanceIdentifier,",
            "SourceDBInstanceIdentifier, UseLatestRestorableTime"})
    void aStacksCopyHasTheStorageOfItsTemplate(String member, String latest) {
        create("100 gp2 - -");
        String stack = target + "-stack";
        try (CloudFormationClient stacks = AwsTestClients.create(CloudFormationClient.builder(), ACCOUNT,
                Region.US_EAST_1)) {
            stacks.createStack(request -> request.stackName(stack).templateBody("""
                    {"Resources": {"Db": {"Type": "AWS::RDS::DBInstance", "Properties": {
                      "DBInstanceIdentifier": "%s", "%s": "%s"%s, "AllocatedStorage": "50", "Iops": 2000}}}}""".formatted(
                    target, member, "DBSnapshotIdentifier".equals(member) ? snapshot : source,
                    latest == null ? "" : ", \"" + latest + "\": true")));
            try {
                CfnStackWaits.awaitStatus(stacks, stack, "CREATE_COMPLETE");
                assertEquals("50 io1 2000 0", described(target));
            } finally {
                CfnStackWaits.deleteStack(stacks, stack);
            }
        }
    }

    private void create(String storage) {
        storage(rds("CreateDBInstance").formParam("DBInstanceIdentifier", source).formParam("Engine", "postgres")
                .formParam("DBInstanceClass", "db.t3.micro").formParam("MasterUsername", "dbadmin")
                .formParam("MasterUserPassword", "Password123!").formParam("BackupRetentionPeriod", 1), storage)
                .post("/").then().statusCode(200);
        rds("CreateDBSnapshot").formParam("DBInstanceIdentifier", source)
                .formParam("DBSnapshotIdentifier", snapshot).post("/").then().statusCode(200);
    }

    private RequestSpecification copy(String action) {
        return switch (action) {
            case SNAPSHOT -> rds(action).formParam("DBInstanceIdentifier", target)
                    .formParam("DBSnapshotIdentifier", snapshot);
            case POINT_IN_TIME -> rds(action).formParam("TargetDBInstanceIdentifier", target)
                    .formParam("SourceDBInstanceIdentifier", source).formParam("UseLatestRestorableTime", true);
            default -> rds(action).formParam("DBInstanceIdentifier", target)
                    .formParam("SourceDBInstanceIdentifier", source);
        };
    }

    private static final List<String> STORAGE = List.of("AllocatedStorage", "StorageType", "Iops", "StorageThroughput");

    private static RequestSpecification storage(RequestSpecification request, String asked) {
        String[] values = asked.trim().split(" +");
        for (int i = 0; i < values.length; i++) {
            if (!"-".equals(values[i])) {
                request.formParam(STORAGE.get(i), values[i]);
            }
        }
        return request;
    }

    private static String described(String id) {
        return storageOf("DescribeDBInstances", "DBInstance", id);
    }

    private static String storageOf(String describe, String kind, String id) {
        XmlPath answer = rds(describe).formParam(kind + "Identifier", id).post("/").xmlPath();
        return STORAGE.stream().map(name -> answer.getString(
                describe + "Response." + describe + "Result." + kind + "s." + kind + "." + name))
                .map(value -> value == null || value.isEmpty() ? "-" : value).collect(Collectors.joining(" "));
    }
}
