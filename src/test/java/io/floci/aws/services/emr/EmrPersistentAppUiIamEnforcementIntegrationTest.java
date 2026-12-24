package io.floci.aws.services.emr;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.equalTo;

/**
 * A request naming a persistent application UI alone is checked on the cluster the UI was made for, as the Service
 * Authorization Reference requires a {@code cluster} for DescribePersistentAppUI and GetPersistentAppUIPresignedURL.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class EmrPersistentAppUiIamEnforcementIntegrationTest {

    private static final String ACCOUNT = "731000000223";
    private static final String CLUSTER_ARN = "arn:aws:elasticmapreduce:us-east-1:" + ACCOUNT + ":cluster/";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @BeforeAll
    static void configure() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribePersistentAppUI", "GetPersistentAppUIPresignedURL"})
    void aStatementOnAClusterHoldsForItsPersistentUi(String operation) {
        String action = "elasticmapreduce:" + operation;
        String named = cluster();
        String other = cluster();
        String ofNamed = appUi(named);
        String ofOther = appUi(other);

        String denied = userWith(IamTestPolicies.allowAllBut(action, CLUSTER_ARN + named));
        assertRefusedOn(CLUSTER_ARN + named, action, emr(denied, operation, ofNamed));
        emr(denied, operation, ofOther).then().statusCode(200);

        String granted = userWith(IamTestPolicies.allow("\"" + action + "\"", CLUSTER_ARN + named));
        emr(granted, operation, ofNamed).then().statusCode(200);
        assertRefusedOn(CLUSTER_ARN + other, action, emr(granted, operation, ofOther));

        for (String cluster : new String[] {named, other}) {
            emr(ACCOUNT, "TerminateJobFlows", "JobFlowIds", "[\"" + cluster + "\"]").then().statusCode(200);
        }
    }

    @Test
    void aUiThereIsNotIsCheckedOnEveryResource() {
        String action = "elasticmapreduce:DescribePersistentAppUI";
        String allowed = userWith(IamTestPolicies.allow("\"" + action + "\"", "*"));
        emr(allowed, "DescribePersistentAppUI", "p-0000000000000").then().statusCode(400)
                .body("__type", containsString("InvalidRequestException"));
        String scoped = userWith(IamTestPolicies.allow("\"" + action + "\"", CLUSTER_ARN + "*"));
        assertRefusedOn("*", action, emr(scoped, "DescribePersistentAppUI", "p-0000000000000"));
    }

    private String userWith(String policy) {
        String userName = "emr-ui-iam-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), userName);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), userName, "p", policy);
        return credentials.accessKeyId();
    }

    private static String cluster() {
        return send(ACCOUNT, "RunJobFlow", """
                {"Name": "app-ui-iam", "ReleaseLabel": "emr-6.15.0", "Applications": [{"Name": "Spark"}],
                 "Instances": {"KeepJobFlowAliveWhenNoSteps": true,
                   "InstanceGroups": [{"Name": "primary", "InstanceRole": "MASTER", "InstanceType": "m5.xlarge",
                     "InstanceCount": 1}]}}
                """).then().statusCode(200).extract().path("JobFlowId");
    }

    private static String appUi(String cluster) {
        return emr(ACCOUNT, "CreatePersistentAppUI", "TargetResourceArn", "\"" + CLUSTER_ARN + cluster + "\"")
                .then().statusCode(200).extract().path("PersistentAppUIId");
    }

    private static Response emr(String accessKey, String operation, String appUi) {
        return emr(accessKey, operation, "PersistentAppUIId", "\"" + appUi + "\"");
    }

    private static Response emr(String accessKey, String operation, String member, String value) {
        return send(accessKey, operation, "{\"" + member + "\":" + value + "}");
    }

    private static Response send(String accessKey, String operation, String body) {
        return given().contentType("application/x-amz-json-1.1")
                .header("Authorization", auth(accessKey, "elasticmapreduce"))
                .header("X-Amz-Target", "ElasticMapReduce." + operation)
                .body(body).when().post("/");
    }

    private static void assertRefusedOn(String resource, String action, Response response) {
        response.then().statusCode(400).body("__type", equalTo("AccessDeniedException"))
                .body(containsString("is not authorized to perform: " + action + " on resource: " + resource + " "));
    }
}
