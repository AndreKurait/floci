package io.floci.aws.services.elasticbeanstalk;

import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.IamTestPolicies;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.RestAssured;
import io.restassured.response.ValidatableResponse;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;

import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * ListAvailableSolutionStacks answers the solution stacks the caller's policies allow, as the Elastic Beanstalk
 * Developer Guide says of a policy naming one: it "allows the ListAvailableSolutionStacks action to return only the
 * solution stack".
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ElasticBeanstalkSolutionStacksIamIntegrationTest {

    private static final String ACCOUNT = "731000000225";
    private static final String STACK_ARN = "arn:aws:elasticbeanstalk:us-east-1::solutionstack/";
    private static final String LIST = "elasticbeanstalk:ListAvailableSolutionStacks";

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void aDenyOnASolutionStackLeavesItOutOfTheList() {
        List<String> all = stacks(ACCOUNT);
        assertTrue(all.size() > 1, all.toString());
        String denied = all.getFirst();
        assertEquals(all.subList(1, all.size()),
                stacks(userWith(IamTestPolicies.allowAllBut(LIST, STACK_ARN + denied))));
    }

    @Test
    void aGrantOnASolutionStackListsItAlone() {
        String granted = stacks(ACCOUNT).getLast();
        assertEquals(List.of(granted),
                stacks(userWith(IamTestPolicies.allow("\"" + LIST + "\"", STACK_ARN + granted))));
    }

    @Test
    void aGrantOnEverySolutionStackListsAllAndOneOnNoneIsRefused() {
        List<String> all = stacks(ACCOUNT);
        for (String every : List.of("*", STACK_ARN + "*")) {
            assertEquals(all, stacks(userWith(IamTestPolicies.allow("\"" + LIST + "\"", every))));
        }
        for (String policy : List.of(IamTestPolicies.allow("\"" + LIST + "\"", STACK_ARN + "32bit Amazon Linux"),
                IamTestPolicies.allowAllBut(LIST, STACK_ARN + "*"))) {
            list(userWith(policy)).statusCode(403).body(containsString("AccessDenied"))
                    .body(containsString("is not authorized to perform: " + LIST + " on resource: " + STACK_ARN));
        }
    }

    private String userWith(String policy) {
        String userName = "eb-stacks-iam-" + UUID.randomUUID();
        EnforcementFixtures.UserCredentials credentials = EnforcementFixtures.createUser(
                cleanup, RestAssured.port, auth(ACCOUNT, "iam"), userName);
        EnforcementFixtures.putUserPolicy(RestAssured.port, auth(ACCOUNT, "iam"), userName, "p", policy);
        return credentials.accessKeyId();
    }

    private static List<String> stacks(String accessKey) {
        return list(accessKey).statusCode(200).extract().xmlPath().getList(
                "ListAvailableSolutionStacksResponse.ListAvailableSolutionStacksResult.SolutionStacks.member",
                String.class);
    }

    private static ValidatableResponse list(String accessKey) {
        return given().header("Authorization", auth(accessKey, "elasticbeanstalk"))
                .formParam("Action", "ListAvailableSolutionStacks").when().post("/").then();
    }
}
