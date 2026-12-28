package io.floci.aws.services.rds;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcedServiceSettingsProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.hamcrest.Matcher;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.services.rds.RdsClient;
import software.amazon.awssdk.services.rds.model.BlueGreenDeployment;
import software.amazon.awssdk.services.rds.model.DBInstance;
import software.amazon.awssdk.services.rds.model.Tag;

import java.util.List;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.floci.aws.testing.EnforcementFixtures.policyOf;
import static io.floci.aws.testing.EnforcementFixtures.statement;
import static io.floci.aws.testing.RdsRequests.deleteDatabases;
import static io.floci.aws.testing.RdsRequests.rds;
import static io.floci.aws.testing.RdsRequests.rdsClient;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;

/**
 * The RDS user guide lists what the user who creates, switches over or deletes a blue/green deployment needs beside
 * that operation's own permission: what it does to the DB instances of the deployment. The green instance has a name
 * of the service's own, so "Only wildcards (*) are supported" for one that is still to be made.
 */
@QuarkusTest
@TestProfile(IamEnforcedServiceSettingsProfile.class)
class RdsBlueGreenPermissionsIamIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String INSTANCES = "arn:aws:rds:us-east-1:" + ACCOUNT + ":db:";
    private static final String CREATE = statement("Allow", "rds:CreateBlueGreenDeployment", "*");
    private static final String REPLICATE = statement("Allow", "rds:CreateDBInstanceReadReplica", INSTANCES + "*");
    private static final String TAG = statement("Allow", "rds:AddTagsToResource", INSTANCES + "*");

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    private final String blue = EnforcementFixtures.uniqueName("blue");
    private final String user = EnforcementFixtures.uniqueName("switching");
    private String key;

    @BeforeEach
    void createTheProductionInstanceAndAUser() {
        try (RdsClient root = rdsClient("us-east-1", ACCOUNT)) {
            root.createDBInstance(request -> request.dbInstanceIdentifier(blue).engine("postgres")
                    .masterUsername("admin").masterUserPassword("password123").dbInstanceClass("db.t3.micro")
                    .allocatedStorage(20).backupRetentionPeriod(1)
                    .tags(Tag.builder().key("team").value("a").build()));
        }
        cleanup.register(() -> deleteDatabases(ACCOUNT, instances(), List.of()));
        key = EnforcementFixtures.createUser(cleanup, RestAssured.port, auth(ACCOUNT, "iam"), user).accessKeyId();
    }

    @Test
    void aCreateNeedsToMakeAReadReplicaOfTheInstanceAndToTagIt() {
        allow(CREATE, REPLICATE);
        create().statusCode(403).body(refused("rds:AddTagsToResource", "*"));
        // The name of the green instance is not the caller's to choose, so no part of one is enough.
        allow(CREATE, REPLICATE, statement("Allow", "rds:AddTagsToResource", INSTANCES + blue + "*"));
        create().statusCode(403).body(refused("rds:AddTagsToResource", "*"));

        allow(CREATE, TAG);
        create().statusCode(403).body(refused("rds:CreateDBInstanceReadReplica", blue));
        allow(CREATE, TAG, statement("Allow", "rds:CreateDBInstanceReadReplica", INSTANCES + blue));
        create().statusCode(403).body(refused("rds:CreateDBInstanceReadReplica", "*"));
        allow(CREATE, TAG, REPLICATE, statement("Deny", "rds:CreateDBInstanceReadReplica", INSTANCES + blue));
        create().statusCode(403).body(containsString("rds:CreateDBInstanceReadReplica on resource: " + INSTANCES + blue
                + " with an explicit deny in an identity-based policy"));
        // An instance that is still to be made has no tags to compare.
        allow(CREATE, TAG, tagged("rds:CreateDBInstanceReadReplica", "a"));
        create().statusCode(403).body(refused("rds:CreateDBInstanceReadReplica", "*"));
        assertEquals(List.of(blue), instances());

        allow(CREATE, TAG, REPLICATE);
        create().statusCode(200);
        assertEquals(2, instances().size());
    }

    @Test
    void aSwitchoverNeedsToModifyBothInstancesAndToPromoteTheGreenOne() {
        BlueGreenDeployment deployment = deployment();
        String own = statement("Allow", "rds:SwitchoverBlueGreenDeployment", arn(deployment));
        String green = name(deployment.target());
        String modifyBlue = statement("Allow", "rds:ModifyDBInstance", deployment.source());
        String modifyGreen = statement("Allow", "rds:ModifyDBInstance", deployment.target());
        String promote = statement("Allow", "rds:PromoteReadReplica", deployment.target());

        allow(own, promote, modifyBlue);
        send("SwitchoverBlueGreenDeployment", deployment, null).statusCode(403)
                .body(refused("rds:ModifyDBInstance", green));
        allow(own, promote, modifyGreen);
        send("SwitchoverBlueGreenDeployment", deployment, null).statusCode(403)
                .body(refused("rds:ModifyDBInstance", blue));
        allow(own, modifyBlue, modifyGreen, statement("Allow", "rds:PromoteReadReplica", deployment.source()));
        send("SwitchoverBlueGreenDeployment", deployment, null).statusCode(403)
                .body(refused("rds:PromoteReadReplica", green));
        assertEquals(List.of(blue, green), instances());

        allow(own, modifyBlue, modifyGreen, promote);
        send("SwitchoverBlueGreenDeployment", deployment, null).statusCode(200);
        assertEquals(List.of(blue, blue + "-old1"), instances());
    }

    /** The guide's list for a delete makes no exception for a request that keeps the green instance. */
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"true", "false"})
    void aDeleteNeedsToDeleteTheGreenInstance(String deleteTarget) {
        BlueGreenDeployment deployment = deployment();
        String own = statement("Allow", "rds:DeleteBlueGreenDeployment", arn(deployment));
        String green = name(deployment.target());

        allow(own, statement("Allow", "rds:DeleteDBInstance", deployment.source()));
        send("DeleteBlueGreenDeployment", deployment, deleteTarget).statusCode(403)
                .body(refused("rds:DeleteDBInstance", green));
        assertEquals(List.of(blue, green), instances());

        // "we recommend using resource tags and other supported attributes to control access to these resources"
        allow(own, tagged("rds:DeleteDBInstance", "b"));
        send("DeleteBlueGreenDeployment", deployment, deleteTarget).statusCode(403)
                .body(refused("rds:DeleteDBInstance", green));
        allow(own, tagged("rds:DeleteDBInstance", "a"), statement("Deny", "rds:DeleteDBInstance", deployment.source()));
        send("DeleteBlueGreenDeployment", deployment, deleteTarget).statusCode(200);
        assertEquals("true".equals(deleteTarget) ? List.of(blue) : List.of(blue, green), instances());
    }

    private static String tagged(String action, String team) {
        return """
                {"Effect":"Allow","Action":"%s","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/team":"%s"}}}""".formatted(action, team);
    }

    private static Matcher<String> refused(String action, String instance) {
        return containsString("is not authorized to perform: " + action + " on resource: " + INSTANCES + instance
                + " because");
    }

    private void allow(String... statements) {
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), user, "deployments",
                policyOf(String.join(",", statements)));
    }

    private ValidatableResponse create() {
        return rds("CreateBlueGreenDeployment", key).formParam("BlueGreenDeploymentName", blue)
                .formParam("Source", INSTANCES + blue).when().post("/").then();
    }

    private ValidatableResponse send(String action, BlueGreenDeployment deployment, String deleteTarget) {
        RequestSpecification request = rds(action, key)
                .formParam("BlueGreenDeploymentIdentifier", deployment.blueGreenDeploymentIdentifier());
        if (deleteTarget != null) {
            request.formParam("DeleteTarget", deleteTarget);
        }
        return request.when().post("/").then();
    }

    private BlueGreenDeployment deployment() {
        try (RdsClient root = rdsClient("us-east-1", ACCOUNT)) {
            return root.createBlueGreenDeployment(request -> request.blueGreenDeploymentName(blue)
                    .source(INSTANCES + blue)).blueGreenDeployment();
        }
    }

    private static String arn(BlueGreenDeployment deployment) {
        return "arn:aws:rds:us-east-1:" + ACCOUNT + ":deployment:" + deployment.blueGreenDeploymentIdentifier();
    }

    private static String name(String arn) {
        return arn.substring(INSTANCES.length());
    }

    /** The instances made here, by name: the blue one and what a deployment made of it. */
    private List<String> instances() {
        try (RdsClient root = rdsClient("us-east-1", ACCOUNT)) {
            return root.describeDBInstances().dbInstances().stream().map(DBInstance::dbInstanceIdentifier)
                    .filter(name -> name.startsWith(blue)).sorted().toList();
        }
    }
}
