package io.floci.aws.services.ec2;

import io.quarkus.test.junit.QuarkusTest;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.equalTo;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * DescribeInstanceCreditSpecifications on the Query wire. Terraform's aws_instance resource
 * reads credit_specification from this action and from nowhere else, since CreditSpecification
 * is not a member of the Instance shape DescribeInstances returns. Without it the read came back
 * empty and every plan after an apply showed a credit_specification diff for an instance nobody
 * had touched.
 */
@QuarkusTest
class Ec2InstanceCreditSpecificationsIntegrationTest {

    private static final String AUTH_HEADER =
            "AWS4-HMAC-SHA256 Credential=test/20260205/us-east-1/ec2/aws4_request";
    private static final String ITEM =
            "DescribeInstanceCreditSpecificationsResponse.instanceCreditSpecificationSet.item.";

    @Test
    void t2DefaultsToStandardAndTheOtherBurstableFamiliesDefaultToUnlimited() {
        assertCpuCredits(launch("t2.micro", null), "standard");
        assertCpuCredits(launch("t3.micro", null), "unlimited");
        assertCpuCredits(launch("t3a.micro", null), "unlimited");
        assertCpuCredits(launch("t4g.micro", null), "unlimited");
    }

    @Test
    void anExplicitLaunchTimeCreditOptionWinsOverTheFamilyDefault() {
        assertCpuCredits(launch("t2.micro", "unlimited"), "unlimited");
        assertCpuCredits(launch("t3.micro", "standard"), "standard");
    }

    /**
     * The EC2 model, verbatim: "If you specify an instance ID that is not a burstable performance
     * instance, Amazon EC2 returns the standard credit option." A named m5 is a report, not an
     * error.
     */
    @Test
    void aNonBurstableInstanceIdReportsStandard() {
        assertCpuCredits(launch("m5.large", null), "standard");
    }

    /**
     * The EC2 model, verbatim: the unfiltered form returns "instances that were previously
     * configured as T2, T3, and T3a with the unlimited credit option. For example, if you resize a
     * T2 instance, while it is configured as unlimited, to an M4 instance, Amazon EC2 returns the
     * M4 instance."
     */
    @Test
    void theUnlimitedOptionSurvivesAResizeOntoANonBurstableType() {
        String instanceId = launch("t3.micro", null);
        resize(instanceId, "m5.large");

        assertCpuCredits(instanceId, "unlimited");
        assertTrue(unfilteredInstanceIds().contains(instanceId));
    }

    @Test
    void aResizeOntoABurstableTypeAcquiresTheFamilyDefault() {
        String instanceId = launch("m5.large", null);
        assertCpuCredits(instanceId, "standard");

        resize(instanceId, "t3.micro");

        assertCpuCredits(instanceId, "unlimited");
        assertTrue(unfilteredInstanceIds().contains(instanceId));
    }

    @Test
    void aStandardOptionSurvivesAResizeOntoAnotherBurstableFamily() {
        String instanceId = launch("t2.micro", null);
        resize(instanceId, "t3.micro");

        assertCpuCredits(instanceId, "standard");
        assertFalse(unfilteredInstanceIds().contains(instanceId));
    }

    @Test
    void anUnknownInstanceIdIsAnError() {
        given()
                .formParam("Action", "DescribeInstanceCreditSpecifications")
                .formParam("InstanceId.1", "i-00000000000000000")
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidInstanceID.NotFound"));
    }

    @Test
    void anInvalidLaunchTimeCreditOptionIsRejected() {
        given()
                .formParam("Action", "RunInstances")
                .formParam("ImageId", "ami-0abcdef1234567890")
                .formParam("InstanceType", "t3.micro")
                .formParam("MinCount", "1")
                .formParam("MaxCount", "1")
                .formParam("CreditSpecification.CpuCredits", "boundless")
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"));
    }

    /**
     * The unfiltered form reports only the instances running on the unlimited option, so a t2 on
     * its standard default is absent from it while the t3 beside it is present. Naming that same
     * t2's id still reports it, which is the difference the two request shapes carry.
     */
    @Test
    void theUnfilteredFormReportsOnlyUnlimitedInstances() {
        String standardInstance = launch("t2.micro", null);
        String unlimitedInstance = launch("t3.micro", null);
        String nonBurstableInstance = launch("m5.large", null);

        List<String> reported = unfilteredInstanceIds();

        assertTrue(reported.contains(unlimitedInstance));
        assertFalse(reported.contains(standardInstance));
        assertFalse(reported.contains(nonBurstableInstance));
    }

    @Test
    void maxResultsCapsThePageAndCannotBeCombinedWithInstanceIds() {
        launch("t3.micro", null);
        launch("t3.small", null);

        List<String> page = given()
                .formParam("Action", "DescribeInstanceCreditSpecifications")
                .formParam("MaxResults", "5")
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().xmlPath().getList(ITEM + "instanceId", String.class);

        assertTrue(page.size() <= 5);

        given()
                .formParam("Action", "DescribeInstanceCreditSpecifications")
                .formParam("InstanceId.1", launch("t3.micro", null))
                .formParam("MaxResults", "5")
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidParameterCombination"));
    }

    /**
     * DescribeInstanceCreditSpecificationsMaxResults carries a min of 5 and a max of 1000 in the
     * EC2 model, so both ends are valid and one step outside either end is InvalidMaxResults.
     */
    @Test
    void maxResultsHonorsItsModeledRange() {
        launch("t3.micro", null);

        assertMaxResultsAccepted("5");
        assertMaxResultsAccepted("1000");
        assertMaxResultsRejected("4");
        assertMaxResultsRejected("1001");
    }

    @Test
    void dryRunReturnsDryRunOperation() {
        given()
                .formParam("Action", "DescribeInstanceCreditSpecifications")
                .formParam("DryRun", "true")
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(412)
                .body("Response.Errors.Error.Code", equalTo("DryRunOperation"));
    }

    /**
     * An invalid MaxResults is reported ahead of DryRunOperation, which AWS returns only once the
     * request could otherwise have succeeded. Sibling EC2 actions order the two probes the same
     * way.
     */
    @Test
    void anInvalidMaxResultsIsReportedAheadOfDryRun() {
        given()
                .formParam("Action", "DescribeInstanceCreditSpecifications")
                .formParam("MaxResults", "1001")
                .formParam("DryRun", "true")
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidMaxResults"));
    }

    /**
     * The EC2 model declares one filter name for this operation, instance-id. On the unfiltered
     * form it narrows the set of instances on the unlimited option.
     */
    @Test
    void anInstanceIdFilterNarrowsTheUnfilteredForm() {
        String wanted = launch("t3.micro", null);
        String other = launch("t3.small", null);

        List<String> reported = filteredInstanceIds("instance-id", wanted);

        assertTrue(reported.contains(wanted));
        assertFalse(reported.contains(other));
    }

    /**
     * Named ids decide the base set and are still validated for existence, and the filters narrow
     * that set with an AND. A named id the filter excludes drops out of the response.
     */
    @Test
    void anInstanceIdFilterAlsoNarrowsNamedIds() {
        String wanted = launch("t3.micro", null);
        String excluded = launch("t3.small", null);

        List<String> reported = given()
                .formParam("Action", "DescribeInstanceCreditSpecifications")
                .formParam("InstanceId.1", wanted)
                .formParam("InstanceId.2", excluded)
                .formParam("Filter.1.Name", "instance-id")
                .formParam("Filter.1.Value.1", wanted)
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().xmlPath().getList(ITEM + "instanceId", String.class);

        assertTrue(reported.contains(wanted));
        assertFalse(reported.contains(excluded));
    }

    @Test
    void anUnknownNamedIdStillFailsWhenAFilterIsPresent() {
        given()
                .formParam("Action", "DescribeInstanceCreditSpecifications")
                .formParam("InstanceId.1", "i-00000000000000000")
                .formParam("Filter.1.Name", "instance-id")
                .formParam("Filter.1.Value.1", "i-00000000000000000")
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidInstanceID.NotFound"));
    }

    /**
     * The model declares instance-id alone, so another name is refused, one DescribeInstances takes included, rather
     * than matching every instance.
     */
    @ParameterizedTest
    @ValueSource(strings = {"no-such-filter", "instance-type", "vpc-id", "tag:Name", "tag-key"})
    void anyOtherFilterNameIsRefused(String name) {
        String instanceId = launch("t3.micro", null);

        for (String named : new String[] {null, instanceId}) {
            RequestSpecification request = given()
                    .formParam("Action", "DescribeInstanceCreditSpecifications")
                    .formParam("Filter.1.Name", "instance-id")
                    .formParam("Filter.1.Value.1", instanceId)
                    .formParam("Filter.2.Name", name)
                    .formParam("Filter.2.Value.1", "anything")
                    .header("Authorization", AUTH_HEADER);
            if (named != null) {
                request.formParam("InstanceId.1", named);
            }
            request.when()
                    .post("/")
                .then()
                    .statusCode(400)
                    .body("Response.Errors.Error.Code", equalTo("InvalidParameterValue"))
                    .body("Response.Errors.Error.Message", equalTo("The filter '" + name + "' is invalid"));
        }
    }

    /** A filter sent without a value matches no instance, as for DescribeInstances. */
    @Test
    void aFilterWithoutValuesMatchesNoInstance() {
        launch("t3.micro", null);

        List<String> reported = given()
                .formParam("Action", "DescribeInstanceCreditSpecifications")
                .formParam("Filter.1.Name", "instance-id")
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().xmlPath().getList(ITEM + "instanceId", String.class);

        assertEquals(List.of(), reported);
    }

    @Test
    void anInstanceIdFilterTakesWildcards() {
        String wanted = launch("t3.micro", null);
        String other = launch("t3.small", null);

        List<String> reported = filteredInstanceIds("instance-id", wanted.substring(0, wanted.length() - 1) + "?");

        assertTrue(reported.contains(wanted));
        assertEquals(other.startsWith(wanted.substring(0, wanted.length() - 1)), reported.contains(other));
    }

    private List<String> filteredInstanceIds(String name, String value) {
        return given()
                .formParam("Action", "DescribeInstanceCreditSpecifications")
                .formParam("Filter.1.Name", name)
                .formParam("Filter.1.Value.1", value)
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().xmlPath().getList(ITEM + "instanceId", String.class);
    }

    private void assertMaxResultsAccepted(String maxResults) {
        given()
                .formParam("Action", "DescribeInstanceCreditSpecifications")
                .formParam("MaxResults", maxResults)
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }

    private void assertMaxResultsRejected(String maxResults) {
        given()
                .formParam("Action", "DescribeInstanceCreditSpecifications")
                .formParam("MaxResults", maxResults)
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(400)
                .body("Response.Errors.Error.Code", equalTo("InvalidMaxResults"));
    }

    /**
     * Terraform checks BurstablePerformanceSupported on DescribeInstanceTypes before it reads a
     * credit specification at all, so the flag has to be right or the action is never called.
     */
    @Test
    void describeInstanceTypesReportsBurstablePerformanceSupport() {
        assertBurstablePerformanceSupported("t3.micro", "true");
        assertBurstablePerformanceSupported("t2.micro", "true");
        assertBurstablePerformanceSupported("t4g.medium", "true");
        assertBurstablePerformanceSupported("m5.large", "false");
    }

    private void assertBurstablePerformanceSupported(String instanceType, String expected) {
        given()
                .formParam("Action", "DescribeInstanceTypes")
                .formParam("InstanceType.1", instanceType)
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body("DescribeInstanceTypesResponse.instanceTypeSet.item.burstablePerformanceSupported",
                        equalTo(expected));
    }

    private List<String> unfilteredInstanceIds() {
        return given()
                .formParam("Action", "DescribeInstanceCreditSpecifications")
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().xmlPath().getList(ITEM + "instanceId", String.class);
    }

    private void resize(String instanceId, String instanceType) {
        given()
                .formParam("Action", "ModifyInstanceAttribute")
                .formParam("InstanceId", instanceId)
                .formParam("InstanceType.Value", instanceType)
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(200);
    }

    private void assertCpuCredits(String instanceId, String expected) {
        given()
                .formParam("Action", "DescribeInstanceCreditSpecifications")
                .formParam("InstanceId.1", instanceId)
                .header("Authorization", AUTH_HEADER)
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .body(ITEM + "instanceId", equalTo(instanceId))
                .body(ITEM + "cpuCredits", equalTo(expected));
    }

    private String launch(String instanceType, String cpuCredits) {
        // t4g is Graviton, so it needs an arm64 image or the launch fails the architecture check.
        String imageId = instanceType.startsWith("t4g.") ? "ami-ubuntu2404-arm64" : "ami-0abcdef1234567890";
        RequestSpecification request = given()
                .formParam("Action", "RunInstances")
                .formParam("ImageId", imageId)
                .formParam("InstanceType", instanceType)
                .formParam("MinCount", "1")
                .formParam("MaxCount", "1")
                .header("Authorization", AUTH_HEADER);
        if (cpuCredits != null) {
            request = request.formParam("CreditSpecification.CpuCredits", cpuCredits);
        }
        String instanceId = request
            .when()
                .post("/")
            .then()
                .statusCode(200)
                .extract().path("RunInstancesResponse.instancesSet.item.instanceId");
        assertTrue(instanceId.startsWith("i-"));
        return instanceId;
    }
}
