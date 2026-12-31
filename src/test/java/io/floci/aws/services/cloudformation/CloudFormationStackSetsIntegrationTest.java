package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnStackWaits;
import io.floci.aws.testing.SqsQueueAssertions;
import io.quarkus.test.junit.QuarkusTest;
import io.restassured.path.xml.XmlPath;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;

import java.util.UUID;

import static io.floci.aws.testing.StackSetErrors.assertNotFound;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.hamcrest.Matchers.hasXPath;
import static org.hamcrest.Matchers.not;

/**
 * Integration tests for cross-account CloudFormation provisioning:
 * <ul>
 *   <li>single-stack resources land in the caller's account namespace; and</li>
 *   <li>StackSet instances materialize resources in each target account's namespace.</li>
 * </ul>
 */
@QuarkusTest
class CloudFormationStackSetsIntegrationTest {

    private static final String ADMIN = "111111111111";
    private static final String ACCOUNT_B = "222222222222";
    private static final String ACCOUNT_C = "333333333333";
    private static final String REGION = "us-east-1";

    private static String auth(String account, String service) {
        return "AWS4-HMAC-SHA256 Credential=" + account + "/20260215/" + REGION + "/" + service
                + "/aws4_request, SignedHeaders=host, Signature=abc";
    }

    private static String queueTemplate(String queueName) {
        return """
            {"Resources":{"Q":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":"%s"}}}}
            """.formatted(queueName);
    }

    /**
     * A template whose {@code ConditionalQueue} is created only in {@code conditionAccount} (via an
     * {@code AWS::AccountId} condition) and whose {@code DependentQueue} depends on it. Deploying it
     * into {@code conditionAccount} must succeed; deploying it elsewhere must fail preflight because
     * the dependent then references a condition-excluded resource.
     */
    private static String conditionalDependentTemplate(String conditionAccount, String conditionalQueue,
                                                       String dependentQueue) {
        return """
            {"Conditions":{"IsTarget":{"Fn::Equals":[{"Ref":"AWS::AccountId"},"%s"]}},
             "Resources":{
               "ConditionalQueue":{"Type":"AWS::SQS::Queue","Condition":"IsTarget",
                 "Properties":{"QueueName":"%s"}},
               "DependentQueue":{"Type":"AWS::SQS::Queue","DependsOn":"ConditionalQueue",
                 "Properties":{"QueueName":"%s"}}}}
            """.formatted(conditionAccount, conditionalQueue, dependentQueue);
    }

    private void assertQueueVisible(String account, String queueName) {
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "GetQueueUrl")
            .formParam("QueueName", queueName)
            .header("Authorization", auth(account, "sqs"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("/" + account + "/" + queueName));
    }

    private void assertQueueAbsent(String account, String queueName) {
        SqsQueueAssertions.assertQueueAbsent(queueName, auth(account, "sqs"));
    }

    @Test
    void stackSetFromTemplateUrlProvisionsAndReportsDetailedStatus() {
        String setName = "url-set-" + UUID.randomUUID().toString().substring(0, 8);
        String queue = "url-q-" + UUID.randomUUID().toString().substring(0, 8);
        String bucket = "tpl-bucket-" + UUID.randomUUID().toString().substring(0, 8);
        String tkey = "template.json";

        // Stage the template in S3, the way DPS does, then reference it by TemplateURL.
        given().header("Authorization", auth(ADMIN, "s3")).when().put("/" + bucket)
            .then().statusCode(200);
        given().header("Authorization", auth(ADMIN, "s3")).body(queueTemplate(queue))
            .when().put("/" + bucket + "/" + tkey).then().statusCode(200);
        String templateUrl = "http://localhost:4566/" + bucket + "/" + tkey;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateURL", templateUrl)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200).body(containsString("<StackSetId>"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        // The template fetched from S3 was provisioned into account B.
        assertQueueVisible(ACCOUNT_B, queue);

        // DescribeStackInstance reports the nested StackInstanceStatus.DetailedStatus DPS polls.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackInstance")
            .formParam("StackSetName", setName)
            .formParam("StackInstanceAccount", ACCOUNT_B)
            .formParam("StackInstanceRegion", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<DetailedStatus>SUCCEEDED</DetailedStatus>"));
    }

    @Test
    void singleStackProvisioningLandsInCallerAccount() {
        String queue = "single-" + UUID.randomUUID().toString().substring(0, 8);
        String stackName = "stack-" + queue;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStack")
            .formParam("StackName", stackName)
            .formParam("TemplateBody", queueTemplate(queue))
            .header("Authorization", auth(ACCOUNT_B, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        CfnStackWaits.awaitStatus(stackName, "CREATE_COMPLETE", auth(ACCOUNT_B, "cloudformation"));

        // Resource lands in the caller's account, not the default account.
        assertQueueVisible(ACCOUNT_B, queue);
        assertQueueAbsent("000000000000", queue);
    }

    @Test
    void createStackSetWithoutTemplateIsRejected() {
        // AWS rejects CreateStackSet when neither TemplateBody nor TemplateURL is supplied; otherwise
        // a later CreateStackInstances would deploy empty stacks into every target account.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", "set-" + UUID.randomUUID().toString().substring(0, 8))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(400)
            .body(containsString("ValidationError"));
    }

    @Test
    void stackSetProvisionsInstancesIntoTargetAccounts() {
        String setName = "set-" + UUID.randomUUID().toString().substring(0, 8);
        String queue = "ss-" + UUID.randomUUID().toString().substring(0, 8);

        // 1. Admin creates the StackSet.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(queue))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<StackSetId>"));

        // 2. Create instances into accounts B and C.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Accounts.member.2", ACCOUNT_C)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<OperationId>"));

        // 3. The queue materializes in B and C, but not in the admin or default account.
        assertQueueVisible(ACCOUNT_B, queue);
        assertQueueVisible(ACCOUNT_C, queue);
        assertQueueAbsent(ADMIN, queue);
        assertQueueAbsent("000000000000", queue);

        // 4. DescribeStackSet returns the definition.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackSet")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<StackSetName>" + setName + "</StackSetName>"))
            .body(containsString("<Status>ACTIVE</Status>"));

        // 5. ListStackInstances shows both target accounts.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ListStackInstances")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<Account>" + ACCOUNT_B + "</Account>"))
            .body(containsString("<Account>" + ACCOUNT_C + "</Account>"));

        // 5b. DescribeStackInstance (singular) returns one target's instance.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackInstance")
            .formParam("StackSetName", setName)
            .formParam("StackInstanceAccount", ACCOUNT_B)
            .formParam("StackInstanceRegion", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<Account>" + ACCOUNT_B + "</Account>"))
            .body(containsString("<Region>" + REGION + "</Region>"));

        // 6. ListStackSetOperations records the CREATE operation.
        String operationId = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ListStackSetOperations")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<Action>CREATE</Action>"))
            .extract().path("ListStackSetOperationsResponse.ListStackSetOperationsResult.Summaries.member.OperationId");

        // 6b. DescribeStackSetOperation returns that operation.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackSetOperation")
            .formParam("StackSetName", setName)
            .formParam("OperationId", operationId)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<OperationId>" + operationId + "</OperationId>"))
            .body(containsString("<Status>SUCCEEDED</Status>"));

        // 7. Delete the instances; resources and instance records go away.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Accounts.member.2", ACCOUNT_C)
            .formParam("Regions.member.1", REGION)
            .formParam("RetainStacks", "false")
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<OperationId>"));

        assertQueueAbsent(ACCOUNT_B, queue);
        assertQueueAbsent(ACCOUNT_C, queue);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ListStackInstances")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(not(containsString("<Account>" + ACCOUNT_B + "</Account>")));

        // 8. With no instances left, the StackSet can be deleted.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteStackSet")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(hasXPath("/*[local-name()='DeleteStackSetResponse']/*[local-name()='DeleteStackSetResult' and not(*)]"));
    }

    /**
     * An UpdateStackSet that changes nothing for an instance leaves its stack as it is: the
     * instance succeeds and its stack is not updated.
     */
    @Test
    void anUpdateStackSetWithNothingToChangeLeavesTheInstanceStackAsItIs() {
        String setName = "same-" + UUID.randomUUID().toString().substring(0, 8);
        String queue = "same-" + UUID.randomUUID().toString().substring(0, 8);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(queue))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        assertQueueVisible(ACCOUNT_B, queue);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(queue))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", "StackSet-" + setName + "-" + ACCOUNT_B)
            .header("Authorization", auth(ACCOUNT_B, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<StackStatus>CREATE_COMPLETE</StackStatus>"));
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ListStackSetOperations")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<Action>UPDATE</Action>"))
            .body(not(containsString("<Status>FAILED</Status>")));
        // The change set that found nothing to change is not left on the instance's stack.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ListChangeSets")
            .formParam("StackName", "StackSet-" + setName + "-" + ACCOUNT_B)
            .header("Authorization", auth(ACCOUNT_B, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(not(containsString("<Status>FAILED</Status>")));
    }

    /**
     * An update that failed rolls the instance's stack back to its template. Updating the stack set
     * back to that template has nothing to change, and the instance succeeds.
     */
    @Test
    void anUpdateStackSetBackToARolledBackInstancesTemplateSucceeds() {
        String setName = "back-" + UUID.randomUUID().toString().substring(0, 8);
        String queue = "back-" + UUID.randomUUID().toString().substring(0, 8);
        String failing = """
            {"Resources":{"Q":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":"%s"}},
              "Nested":{"Type":"AWS::CloudFormation::Stack","Properties":{}}}}
            """.formatted(queue);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(queue))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", failing)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", "StackSet-" + setName + "-" + ACCOUNT_B)
            .header("Authorization", auth(ACCOUNT_B, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<StackStatus>UPDATE_ROLLBACK_COMPLETE</StackStatus>"));

        String operationId = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(queue))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .extract().path("UpdateStackSetResponse.UpdateStackSetResult.OperationId");

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackSetOperation")
            .formParam("StackSetName", setName)
            .formParam("OperationId", operationId)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<Status>SUCCEEDED</Status>"));
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackInstance")
            .formParam("StackSetName", setName)
            .formParam("StackInstanceAccount", ACCOUNT_B)
            .formParam("StackInstanceRegion", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<DetailedStatus>SUCCEEDED</DetailedStatus>"));
    }

    @Test
    void updateStackSetReappliesToExistingInstances() {
        String setName = "upd-" + UUID.randomUUID().toString().substring(0, 8);
        String q1 = "u1-" + UUID.randomUUID().toString().substring(0, 8);
        String q2 = "u2-" + UUID.randomUUID().toString().substring(0, 8);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(q1))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        assertQueueVisible(ACCOUNT_B, q1);
        assertQueueAbsent(ACCOUNT_B, q2);

        // Update the template to add a second queue; existing instances are re-applied.
        String twoQueues = """
            {"Resources":{
              "Q":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":"%s"}},
              "Q2":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":"%s"}}}}
            """.formatted(q1, q2);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", twoQueues)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<OperationId>"));

        // The newly added resource now exists in the target account.
        assertQueueVisible(ACCOUNT_B, q2);

        // The operation history records the update.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ListStackSetOperations")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<Action>UPDATE</Action>"));
    }

    @Test
    void updateStackSetWithUsePreviousValuePreservesTheDeployedParameter() {
        // UpdateStackSet, unlike UpdateStack, resolves its Parameters through the single-arg
        // extractParameters() overload that has no previous-value map to consult. A member
        // with UsePreviousValue=true and no ParameterValue must still resolve to the StackSet's
        // currently deployed value, not an empty string that clobbers it.
        String setName = "upv-" + UUID.randomUUID().toString().substring(0, 8);
        String q1 = "upv-q1-" + UUID.randomUUID().toString().substring(0, 8);
        String original = "orig-" + UUID.randomUUID().toString().substring(0, 8);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(q1))
            .formParam("Parameters.member.1.ParameterKey", "Suffix")
            .formParam("Parameters.member.1.ParameterValue", original)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(q1))
            .formParam("Parameters.member.1.ParameterKey", "Suffix")
            .formParam("Parameters.member.1.UsePreviousValue", "true")
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<OperationId>"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackSet")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<ParameterValue>" + original + "</ParameterValue>"))
            .body(not(containsString("<ParameterValue></ParameterValue>")));
    }

    @Test
    void stackSetErrorPaths() {
        String setName = "errset-" + UUID.randomUUID().toString().substring(0, 8);
        String queue = "errq-" + UUID.randomUUID().toString().substring(0, 8);

        // Describe a non-existent stack set → StackSetNotFoundException.
        assertNotFound(given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackSet")
            .formParam("StackSetName", "does-not-exist-" + setName)
            .header("Authorization", auth(ADMIN, "cloudformation")), "does-not-exist-" + setName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(queue))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        // Duplicate create → NameAlreadyExistsException.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(queue))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(409)
            .body(containsString("NameAlreadyExistsException"));

        // Add an instance, then attempt to delete the non-empty set → StackSetNotEmptyException.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteStackSet")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(409)
            .body(containsString("StackSetNotEmptyException"));
    }

    @Test
    void deleteStackInstancesWithRetainStacksKeepsUnderlyingResources() {
        String setName = "retain-" + UUID.randomUUID().toString().substring(0, 8);
        String queue = "retain-q-" + UUID.randomUUID().toString().substring(0, 8);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(queue))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        assertQueueVisible(ACCOUNT_B, queue);

        // RetainStacks=true (the SDK always sends it) detaches the instance but keeps the stack.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .formParam("RetainStacks", "true")
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<OperationId>"));

        // The instance is no longer part of the StackSet...
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ListStackInstances")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(not(containsString("<Account>" + ACCOUNT_B + "</Account>")));

        // ...but its underlying resources were retained in the target account.
        assertQueueVisible(ACCOUNT_B, queue);
    }

    @Test
    void operationReportsFailedAndDeletesTheStackWhenAnInstanceFailsToCreate() {
        String setName = "failset-" + UUID.randomUUID().toString().substring(0, 8);
        // A nested stack with no TemplateURL fails to provision, so the instance's stack is deleted.
        String badTemplate =
            "{\"Resources\":{\"Nested\":{\"Type\":\"AWS::CloudFormation::Stack\",\"Properties\":{}}}}";

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", badTemplate)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        String operationId = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .extract().path("CreateStackInstancesResponse.CreateStackInstancesResult.OperationId");

        // The instance is OUTDATED / FAILED and names the stack, which is gone but for its history...
        String stackId = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackInstance")
            .formParam("StackSetName", setName)
            .formParam("StackInstanceAccount", ACCOUNT_B)
            .formParam("StackInstanceRegion", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<Status>OUTDATED</Status>"))
            .body(containsString("<DetailedStatus>FAILED</DetailedStatus>"))
            .body(containsString("<StatusReason>Missing TemplateURL</StatusReason>"))
            .extract().path("DescribeStackInstanceResponse.DescribeStackInstanceResult.StackInstance.StackId");
        CfnStackWaits.awaitStatus(stackId, "DELETE_COMPLETE", auth(ACCOUNT_B, "cloudformation"));
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStacks")
            .formParam("StackName", "StackSet-" + setName + "-" + ACCOUNT_B)
            .header("Authorization", auth(ACCOUNT_B, "cloudformation"))
        .when().post("/")
        .then().statusCode(400)
            .body(containsString("does not exist"));

        // ...so the operation reports FAILED rather than a false SUCCEEDED.
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackSetOperation")
            .formParam("StackSetName", setName)
            .formParam("OperationId", operationId)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<Status>FAILED</Status>"));
    }

    @Test
    void updateStackSetCreatesTheStackOfAnInstanceThatFailedToCreate() {
        String setName = "failset-update-" + UUID.randomUUID().toString().substring(0, 8);
        String queueName = "failset-update-q-" + UUID.randomUUID().toString().substring(0, 8);
        stackSetRequest("CreateStackSet", setName, "TemplateBody",
                "{\"Resources\":{\"Nested\":{\"Type\":\"AWS::CloudFormation::Stack\",\"Properties\":{}}}}");
        assertThat(describeOperation(setName, operationId(stackSetRequest("CreateStackInstances", setName,
                "Accounts.member.1", ACCOUNT_B, "Regions.member.1", REGION))), containsString("<Status>FAILED</Status>"));

        String update = stackSetRequest("UpdateStackSet", setName, "TemplateBody", queueTemplate(queueName));

        assertThat(describeOperation(setName, operationId(update)), containsString("<Status>SUCCEEDED</Status>"));
        assertThat(describeInstance(setName), containsString("<DetailedStatus>SUCCEEDED</DetailedStatus>"));
        assertQueueVisible(ACCOUNT_B, queueName);
        stackSetRequest("DeleteStackInstances", setName, "Accounts.member.1", ACCOUNT_B, "Regions.member.1", REGION,
                "RetainStacks", "false");
        assertQueueAbsent(ACCOUNT_B, queueName);
    }

    /**
     * An instance whose stack could not be deleted is terminal, and the single-stack engine refuses to
     * update it. That is one instance failing, not a malformed request: UpdateStackSet still
     * answers, leaves the instance INOPERABLE, and reports the operation FAILED. Letting the
     * refusal out would fail the whole call with a 400 and update no instance at all.
     */
    @Test
    void updateStackSetReportsFailedRatherThanRefusingOverAnInstanceItCannotUpdate() {
        String setName = "failset-refused-" + UUID.randomUUID().toString().substring(0, 8);
        String bucket = "failset-refused-" + UUID.randomUUID().toString().substring(0, 8);
        String[] instance = {"Accounts.member.1", ACCOUNT_B, "Regions.member.1", REGION};
        String[] deletedInstance = {"Accounts.member.1", ACCOUNT_B, "Regions.member.1", REGION, "RetainStacks", "false"};
        stackSetRequest("CreateStackSet", setName, "TemplateBody", """
                {"Resources":{"Bucket":{"Type":"AWS::S3::Bucket","Properties":{"BucketName":"%s"}}}}
                """.formatted(bucket));
        stackSetRequest("CreateStackInstances", setName, instance);
        given().header("Authorization", auth(ACCOUNT_B, "s3")).body("kept").when().put("/" + bucket + "/object")
            .then().statusCode(200);
        stackSetRequest("DeleteStackInstances", setName, deletedInstance);

        String update = stackSetRequest("UpdateStackSet", setName, "TemplateBody", queueTemplate(bucket));

        assertThat(describeOperation(setName, operationId(update)), containsString("<Status>FAILED</Status>"));
        // The instance is kept and still INOPERABLE, carrying the refusal as its reason.
        String refused = describeInstance(setName);
        assertThat(refused, containsString("<Status>INOPERABLE</Status>"));
        assertThat(refused, containsString("<DetailedStatus>FAILED</DetailedStatus>"));
        assertThat(refused, containsString("Stack instance is in DELETE_FAILED state and can not be updated"));
        assertQueueAbsent(ACCOUNT_B, bucket);

        given().header("Authorization", auth(ACCOUNT_B, "s3")).when().delete("/" + bucket + "/object")
            .then().statusCode(204);
        stackSetRequest("DeleteStackInstances", setName, deletedInstance);
    }

    private static String stackSetRequest(String action, String setName, String... parameters) {
        RequestSpecification request = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", action)
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"));
        for (int i = 0; i < parameters.length; i += 2) {
            request.formParam(parameters[i], parameters[i + 1]);
        }
        return request.when().post("/").then().statusCode(200).extract().asString();
    }

    private static String describeInstance(String setName) {
        return stackSetRequest("DescribeStackInstance", setName, "StackInstanceAccount", ACCOUNT_B,
                "StackInstanceRegion", REGION);
    }

    private static String operationId(String response) {
        return XmlPath.from(response).getString("**.find { it.name() == 'OperationId' }");
    }

    @Test
    void stackSetCreateResolvesSsmBackedIncludeLocationInTargetAccount() {
        String suffix = UUID.randomUUID().toString().substring(0, 8);
        String setName = "include-set-" + suffix;
        String adminQueue = "admin-q-" + suffix;
        String targetQueue = "target-q-" + suffix;
        String adminBucket = "admin-include-" + suffix;
        String targetBucket = "target-include-" + suffix;
        String key = "queue.yaml";
        String parameter = "/stackset/include-location-" + suffix;

        // The same parameter name exists in both accounts, pointing at a snippet that creates a
        // differently named queue. Resolving the include Location in the administrator account
        // would deploy the administrator's snippet into the target account.
        putIncludeFixture(ADMIN, adminBucket, key, adminQueue, parameter);
        putIncludeFixture(ACCOUNT_B, targetBucket, key, targetQueue, parameter);

        String template = """
                Parameters:
                  IncludeLocation:
                    Type: AWS::SSM::Parameter::Value<String>
                    Default: %s
                Resources:
                  Fn::Transform:
                    Name: AWS::Include
                    Parameters:
                      Location: !Ref IncludeLocation
                """.formatted(parameter);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", template)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200).body(containsString("<StackSetId>"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200).body(containsString("<OperationId>"));

        assertQueueVisible(ACCOUNT_B, targetQueue);
        assertQueueAbsent(ACCOUNT_B, adminQueue);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackInstance")
            .formParam("StackSetName", setName)
            .formParam("StackInstanceAccount", ACCOUNT_B)
            .formParam("StackInstanceRegion", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<DetailedStatus>SUCCEEDED</DetailedStatus>"));
    }

    private void putIncludeFixture(String account, String bucket, String key, String queue, String parameter) {
        given().header("Authorization", auth(account, "s3"))
            .when().put("/" + bucket)
            .then().statusCode(200);
        given().header("Authorization", auth(account, "s3"))
            .body("""
                    IncludedQueue:
                      Type: AWS::SQS::Queue
                      Properties:
                        QueueName: %s
                    """.formatted(queue))
            .when().put("/" + bucket + "/" + key)
            .then().statusCode(200);
        SsmParameterTestSupport.putParameter(account, parameter, "s3://" + bucket + "/" + key);
    }

    @Test
    void stackSetConditionPreflightUsesTargetAccountOnCreateInstances() {
        // Regression: condition-dependency preflight for a StackSet instance must run in the target
        // account, not the administrator account. Here ConditionalQueue is active only in ACCOUNT_B
        // (via AWS::AccountId) and DependentQueue depends on it. createChangeSet runs in the admin
        // request scope, so evaluating the condition against the admin account would wrongly treat
        // ConditionalQueue as excluded and fail the dependent with "Unresolved resource dependencies".
        String setName = "cond-create-" + UUID.randomUUID().toString().substring(0, 8);
        String conditional = "cond-q-" + UUID.randomUUID().toString().substring(0, 8);
        String dependent = "dep-q-" + UUID.randomUUID().toString().substring(0, 8);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", conditionalDependentTemplate(ACCOUNT_B, conditional, dependent))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200).body(containsString("<StackSetId>"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200).body(containsString("<OperationId>"));

        // Both resources materialize in the target account because the condition is true there.
        assertQueueVisible(ACCOUNT_B, conditional);
        assertQueueVisible(ACCOUNT_B, dependent);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackInstance")
            .formParam("StackSetName", setName)
            .formParam("StackInstanceAccount", ACCOUNT_B)
            .formParam("StackInstanceRegion", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<DetailedStatus>SUCCEEDED</DetailedStatus>"));
    }

    @Test
    void stackSetConditionPreflightUsesTargetAccountOnUpdateStackSet() {
        // UpdateStackSet re-applies through the same deployInstance path, so the target-account
        // preflight must hold there too.
        String setName = "cond-update-" + UUID.randomUUID().toString().substring(0, 8);
        String initialQueue = "init-q-" + UUID.randomUUID().toString().substring(0, 8);
        String conditional = "cond-u-" + UUID.randomUUID().toString().substring(0, 8);
        String dependent = "dep-u-" + UUID.randomUUID().toString().substring(0, 8);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(initialQueue))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        assertQueueVisible(ACCOUNT_B, initialQueue);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", conditionalDependentTemplate(ACCOUNT_B, conditional, dependent))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200).body(containsString("<OperationId>"));

        // The updated template's condition is true in the target account, so both resources exist.
        assertQueueVisible(ACCOUNT_B, conditional);
        assertQueueVisible(ACCOUNT_B, dependent);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ListStackSetOperations")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<Action>UPDATE</Action>"))
            .body(containsString("<Status>SUCCEEDED</Status>"));
    }

    @Test
    void stackSetConditionPreflightFailsWhenTargetAccountExcludesDependency() {
        // The mirror image: when the condition is false in the target account, the dependent
        // references a condition-excluded resource, so preflight must reject the instance in the
        // target account's context (HTTP 400 ValidationError), not silently succeed.
        String setName = "cond-neg-" + UUID.randomUUID().toString().substring(0, 8);
        String conditional = "cond-n-" + UUID.randomUUID().toString().substring(0, 8);
        String dependent = "dep-n-" + UUID.randomUUID().toString().substring(0, 8);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            // Condition is true only in ACCOUNT_B, but we deploy into ACCOUNT_C.
            .formParam("TemplateBody", conditionalDependentTemplate(ACCOUNT_B, conditional, dependent))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_C)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(400)
            .body(containsString("ValidationError"))
            .body(containsString("Unresolved resource dependencies"))
            .body(containsString("ConditionalQueue"));

        // Nothing was provisioned in the excluded target account.
        assertQueueAbsent(ACCOUNT_C, conditional);
        assertQueueAbsent(ACCOUNT_C, dependent);
    }

    @Test
    void createStackSetWithoutAParameterValueIsRefused() {
        // Every instance is deployed with the stack set's parameters, so a declared one the stack
        // set has no value for is refused up front, as a stack's CreateStack refuses it.
        String setName = "noval-" + UUID.randomUUID().toString().substring(0, 8);
        String queue = "noval-q-" + UUID.randomUUID().toString().substring(0, 8);
        String template = """
            {"Parameters":{"Suffix":{"Type":"String"}},
             "Resources":{"Q":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":{"Fn::Sub":"%s-${Suffix}"}}}}}
            """.formatted(queue);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", template)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(400)
            .body(containsString("<Code>ValidationError</Code>"))
            .body(containsString("<Message>Parameters: [Suffix] must have values</Message>"));

        assertNotFound(given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackSet")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation")), setName);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", template)
            .formParam("Parameters.member.1.ParameterKey", "Suffix")
            .formParam("Parameters.member.1.ParameterValue", "b")
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        assertQueueVisible(ACCOUNT_B, queue + "-b");
    }

    @Test
    void updateStackSetWithoutAParameterValueChangesNothing() {
        // Checked against the template and parameters the update would leave the stack set with,
        // before either changes or an operation is recorded.
        String setName = "noval-update-" + UUID.randomUUID().toString().substring(0, 8);
        String queue = "noval-update-q-" + UUID.randomUUID().toString().substring(0, 8);
        String template = """
            {"Parameters":{"Suffix":{"Type":"String"}},
             "Resources":{"Q":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":{"Fn::Sub":"%s-${Suffix}"}}}}}
            """.formatted(queue);
        String withExtra = """
            {"Parameters":{"Suffix":{"Type":"String"},"Extra":{"Type":"String"}},
             "Resources":{"Q":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":{"Fn::Sub":"%s-${Suffix}"},
               "Tags":[{"Key":"extra","Value":{"Ref":"Extra"}}]}}}}
            """.formatted(queue);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", template)
            .formParam("Parameters.member.1.ParameterKey", "Suffix")
            .formParam("Parameters.member.1.ParameterValue", "a")
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        assertQueueVisible(ACCOUNT_B, queue + "-a");

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", withExtra)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(400)
            .body(containsString("<Message>Parameters: [Extra] must have values</Message>"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackSet")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(not(containsString("Extra")));
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ListStackSetOperations")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(not(containsString("<Action>UPDATE</Action>")));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", withExtra)
            .formParam("Parameters.member.1.ParameterKey", "Suffix")
            .formParam("Parameters.member.1.UsePreviousValue", "true")
            .formParam("Parameters.member.2.ParameterKey", "Extra")
            .formParam("Parameters.member.2.ParameterValue", "x")
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ListStackSetOperations")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<Action>UPDATE</Action>"))
            .body(not(containsString("<Status>FAILED</Status>")));
    }

    @Test
    void updateStackSetUsePreviousValueKeepsAValueTheStackSetTookFromItsDefault() {
        // A stack set keeps only the values it was given, so UsePreviousValue also reads the
        // previous template's Default: the instances deployed with it, and an update that drops
        // that Default keeps them on it.
        String setName = "upv-default-" + UUID.randomUUID().toString().substring(0, 8);
        String queue = "upv-default-q-" + UUID.randomUUID().toString().substring(0, 8);
        String template = """
            {"Parameters":{"Suffix":{"Type":"String"%s}},
             "Resources":{"Q":{"Type":"AWS::SQS::Queue","Properties":{"QueueName":{"Fn::Sub":"%s-${Suffix}"}}}}}
            """;

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", template.formatted(",\"Default\":\"d1\"", queue))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        assertQueueVisible(ACCOUNT_B, queue + "-d1");

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", template.formatted("", queue))
            .formParam("Parameters.member.1.ParameterKey", "Suffix")
            .formParam("Parameters.member.1.UsePreviousValue", "true")
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackSet")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<ParameterValue>d1</ParameterValue>"));
        assertQueueVisible(ACCOUNT_B, queue + "-d1");
    }

    @Test
    void createStackInstancesThatIsRefusedFailsItsOperation() {
        // An instance whose change set is refused fails the operation instead of leaving it
        // RUNNING, which would refuse every later operation on the stack set.
        String setName = "refused-op-" + UUID.randomUUID().toString().substring(0, 8);
        String conditional = "refused-c-" + UUID.randomUUID().toString().substring(0, 8);
        String dependent = "refused-d-" + UUID.randomUUID().toString().substring(0, 8);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", conditionalDependentTemplate(ACCOUNT_B, conditional, dependent))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_C)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(400)
            .body(containsString("Unresolved resource dependencies"));
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ListStackSetOperations")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(containsString("<Status>FAILED</Status>"))
            .body(not(containsString("<Status>RUNNING</Status>")));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);
        assertQueueVisible(ACCOUNT_B, conditional);
        assertQueueVisible(ACCOUNT_B, dependent);
    }

    @Test
    void createStackInstancesRejectsInvalidAccountBeforeDeployment() {
        String setName = "invalid-account-" + UUID.randomUUID().toString().substring(0, 8);
        String queue = "invalid-account-q-" + UUID.randomUUID().toString().substring(0, 8);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(queue))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Accounts.member.2", "")
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(400)
            .body(containsString("ValidationError"))
            .body(containsString("Value &apos;[" + ACCOUNT_B + ", ]&apos; at &apos;accounts&apos;"))
            .body(containsString("^[0-9]{12}$"));

        // AWS validates every account before deploying any instance in the request.
        assertQueueAbsent(ACCOUNT_B, queue);
    }

    private String describeOperation(String setName, String operationId) {
        return given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DescribeStackSetOperation")
            .formParam("StackSetName", setName)
            .formParam("OperationId", operationId)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .extract().asString();
    }

    @Test
    void operationPreferencesAreKeptOnEachOperationAndReturnedByDescribeStackSetOperation() {
        String setName = "prefs-op-" + UUID.randomUUID().toString().substring(0, 8);
        String queue = "prefs-q-" + UUID.randomUUID().toString().substring(0, 8);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(queue))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        String plain = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .extract().path("CreateStackInstancesResponse.CreateStackInstancesResult.OperationId");
        String plainBody = describeOperation(setName, plain);
        assertThat(plainBody, containsString("<Status>SUCCEEDED</Status>"));
        assertThat(plainBody, not(containsString("OperationPreferences")));

        String update = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate(queue))
            .formParam("Description", "tuned")
            .formParam("OperationPreferences.RegionConcurrencyType", "PARALLEL")
            .formParam("OperationPreferences.FailureTolerancePercentage", "25")
            .formParam("OperationPreferences.MaxConcurrentCount", "2")
            .formParam("OperationPreferences.ConcurrencyMode", "SOFT_FAILURE_TOLERANCE")
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .extract().path("UpdateStackSetResponse.UpdateStackSetResult.OperationId");
        String updateBody = describeOperation(setName, update);
        assertThat(updateBody, containsString("<RegionConcurrencyType>PARALLEL</RegionConcurrencyType>"));
        assertThat(updateBody, containsString("<FailureTolerancePercentage>25</FailureTolerancePercentage>"));
        assertThat(updateBody, containsString("<MaxConcurrentCount>2</MaxConcurrentCount>"));
        assertThat(updateBody, containsString("<ConcurrencyMode>SOFT_FAILURE_TOLERANCE</ConcurrencyMode>"));
        assertThat(updateBody, not(containsString("FailureToleranceCount")));
        assertThat(updateBody, not(containsString("<RegionOrder>")));

        String delete = given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .formParam("RetainStacks", "false")
            .formParam("OperationPreferences.RegionOrder.member.1", REGION)
            .formParam("OperationPreferences.FailureToleranceCount", "0")
            .formParam("OperationPreferences.MaxConcurrentPercentage", "100")
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .extract().path("DeleteStackInstancesResponse.DeleteStackInstancesResult.OperationId");
        String deleteBody = describeOperation(setName, delete);
        assertThat(deleteBody, containsString("<RegionOrder><member>" + REGION + "</member></RegionOrder>"));
        assertThat(deleteBody, containsString("<FailureToleranceCount>0</FailureToleranceCount>"));
        assertThat(deleteBody, containsString("<MaxConcurrentPercentage>100</MaxConcurrentPercentage>"));
        assertThat(deleteBody, not(containsString("<ConcurrencyMode>")));
    }

    @Test
    void operationPreferencesOutsideTheApiAreRefusedWithoutStartingAnOperation() {
        String setName = "prefs-bad-" + UUID.randomUUID().toString().substring(0, 8);
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackSet")
            .formParam("StackSetName", setName)
            .formParam("TemplateBody", queueTemplate("prefs-bad-q-" + UUID.randomUUID().toString().substring(0, 8)))
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200);

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "CreateStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .formParam("OperationPreferences.FailureToleranceCount", "1")
            .formParam("OperationPreferences.FailureTolerancePercentage", "10")
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(400)
            .body(containsString("ValidationError"))
            .body(containsString("FailureToleranceCount"));
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "UpdateStackSet")
            .formParam("StackSetName", setName)
            .formParam("Description", "refused")
            .formParam("OperationPreferences.MaxConcurrentPercentage", "101")
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(400)
            .body(containsString("ValidationError"));
        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "DeleteStackInstances")
            .formParam("StackSetName", setName)
            .formParam("Accounts.member.1", ACCOUNT_B)
            .formParam("Regions.member.1", REGION)
            .formParam("RetainStacks", "false")
            .formParam("OperationPreferences.FailureToleranceCount", "many")
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(400)
            .body(containsString("ValidationError"));

        given()
            .contentType("application/x-www-form-urlencoded")
            .formParam("Action", "ListStackSetOperations")
            .formParam("StackSetName", setName)
            .header("Authorization", auth(ADMIN, "cloudformation"))
        .when().post("/")
        .then().statusCode(200)
            .body(not(containsString("<OperationId>")));
    }
}
