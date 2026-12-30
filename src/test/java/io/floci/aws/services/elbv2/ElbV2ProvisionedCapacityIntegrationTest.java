package io.floci.aws.services.elbv2;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.PartitionCleanup;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import io.restassured.response.ValidatableResponse;
import io.restassured.specification.RequestSpecification;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.URI;
import java.util.List;
import java.util.UUID;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.Matchers.emptyOrNullString;
import static org.hamcrest.Matchers.equalTo;
import static org.hamcrest.Matchers.not;

@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ElbV2ProvisionedCapacityIntegrationTest {

    private static final String ACCOUNT = "111111111111";
    private static final String REGION = "us-east-1";
    private static final String ACTION = "DescribeProvisionedCapacity";
    private static final String RESULT =
            "DescribeProvisionedCapacityResponse.DescribeProvisionedCapacityResult";

    @TestHTTPResource
    URI endpoint;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    @Test
    void extensionReportsCompleteDisabledCapacityAndLeavesPublicReservationReadUnchanged() {
        String arn = loadBalancer();
        query(ACCOUNT, ACTION).formParam("LoadBalancerArn", arn).post("/").then()
                .statusCode(200).contentType("application/xml")
                .body(RESULT + ".ProvisionedCapacity.MinimumLBCapacityUnits", equalTo("0"))
                .body(RESULT + ".ProvisionedCapacity.Status", equalTo("disabled"))
                .body(RESULT + ".ProvisionedCapacity.DecreasesRemaining", equalTo("4"))
                .body(RESULT + ".ProvisionedCapacity.LastModifiedTime.size()", equalTo(0))
                .body("DescribeProvisionedCapacityResponse.ResponseMetadata.RequestId", not(emptyOrNullString()));
        query(ACCOUNT, "DescribeCapacityReservation").formParam("LoadBalancerArn", arn).post("/").then()
                .statusCode(200)
                .body("DescribeCapacityReservationResponse.DescribeCapacityReservationResult"
                        + ".MinimumLoadBalancerCapacity.size()", equalTo(0))
                .body("DescribeCapacityReservationResponse.DescribeCapacityReservationResult"
                        + ".CapacityReservationState.size()", equalTo(1));
    }

    @Test
    void modifySetsTheReservationThatBothDescribesThenReport() {
        String arn = loadBalancer();
        String modified = "ModifyProvisionedCapacityResponse.ModifyProvisionedCapacityResult";
        // 1 is below ModifyCapacityReservation's 100 LCU minimum: the legacy action takes it.
        query(ACCOUNT, "ModifyProvisionedCapacity").formParam("LoadBalancerArn", arn)
                .formParam("MinimumLBCapacityUnits", "1").post("/").then()
                .statusCode(200).contentType("application/xml")
                .body(modified + ".ProvisionedCapacity.MinimumLBCapacityUnits", equalTo("1"))
                .body(modified + ".ProvisionedCapacity.Status", equalTo("provisioned"))
                .body(modified + ".ProvisionedCapacity.DecreasesRemaining", equalTo("4"))
                .body("ModifyProvisionedCapacityResponse.ResponseMetadata.RequestId", not(emptyOrNullString()));
        query(ACCOUNT, ACTION).formParam("LoadBalancerArn", arn).post("/").then().statusCode(200)
                .body(RESULT + ".ProvisionedCapacity.MinimumLBCapacityUnits", equalTo("1"))
                .body(RESULT + ".ProvisionedCapacity.Status", equalTo("provisioned"));
        query(ACCOUNT, "DescribeCapacityReservation").formParam("LoadBalancerArn", arn).post("/").then()
                .statusCode(200)
                .body("DescribeCapacityReservationResponse.DescribeCapacityReservationResult"
                        + ".MinimumLoadBalancerCapacity.CapacityUnits", equalTo("1"));
        // The public action keeps its own minimum.
        query(ACCOUNT, "ModifyCapacityReservation").formParam("LoadBalancerArn", arn)
                .formParam("MinimumLoadBalancerCapacity.CapacityUnits", "1").post("/").then().statusCode(400);

        query(ACCOUNT, "ModifyProvisionedCapacity").formParam("LoadBalancerArn", arn)
                .formParam("MinimumLBCapacityUnits", "0").post("/").then().statusCode(200)
                .body(modified + ".ProvisionedCapacity.Status", equalTo("disabled"));
        query(ACCOUNT, ACTION).formParam("LoadBalancerArn", arn).post("/").then().statusCode(200)
                .body(RESULT + ".ProvisionedCapacity.MinimumLBCapacityUnits", equalTo("0"))
                .body(RESULT + ".ProvisionedCapacity.Status", equalTo("disabled"));
    }

    @Test
    void modifyAllowsFourDecreasesADay() {
        String arn = loadBalancer();
        modify(arn, "50").statusCode(200);
        for (int units = 40; units > 0; units -= 10) {
            modify(arn, String.valueOf(units)).statusCode(200);
        }
        query(ACCOUNT, ACTION).formParam("LoadBalancerArn", arn).post("/").then().statusCode(200)
                .body(RESULT + ".ProvisionedCapacity.DecreasesRemaining", equalTo("0"));
        modify(arn, "5").statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("MinimumLBCapacityUnitsDecreaseThrottling"));
        modify(arn, "20").statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "-1", "many", "two", "1.5", "99999999999", ""})
    void modifyRejectsAMissingOrInvalidMinimum(String unitsCase) {
        String arn = loadBalancer();
        RequestSpecification request = query(ACCOUNT, "ModifyProvisionedCapacity").formParam("LoadBalancerArn", arn);
        if ("two".equals(unitsCase)) {
            request.formParam("MinimumLBCapacityUnits", List.of("1", "2"));
        } else if (!"missing".equals(unitsCase)) {
            request.formParam("MinimumLBCapacityUnits", unitsCase);
        }
        request.post("/").then().statusCode(400).body("ErrorResponse.Error.Code", equalTo("ValidationError"));
        query(ACCOUNT, ACTION).formParam("LoadBalancerArn", arn).post("/").then().statusCode(200)
                .body(RESULT + ".ProvisionedCapacity.Status", equalTo("disabled"));
    }

    @Test
    void anotherAccountOrADeletedLoadBalancerCannotBeModified() {
        String arn = loadBalancer();
        // A write to another account's resource is refused by IAM before the service looks for it.
        query("222222222222", "ModifyProvisionedCapacity").formParam("LoadBalancerArn", arn)
                .formParam("MinimumLBCapacityUnits", "5").post("/").then()
                .statusCode(403).body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
        query(ACCOUNT, ACTION).formParam("LoadBalancerArn", arn).post("/").then().statusCode(200)
                .body(RESULT + ".ProvisionedCapacity.Status", equalTo("disabled"));
        query(ACCOUNT, "DeleteLoadBalancer").formParam("LoadBalancerArn", arn).post("/").then().statusCode(200);
        modify(arn, "5").statusCode(400).body("ErrorResponse.Error.Code", equalTo("LoadBalancerNotFound"));
    }

    @Test
    void iamChecksTheNamedLoadBalancerForModify() {
        String arn = loadBalancer();
        String other = loadBalancer();
        String userName = "capacity-" + UUID.randomUUID();
        String iamAdmin = auth(ACCOUNT, "iam");
        String key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iamAdmin, userName).accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iamAdmin, userName, "write", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"elasticloadbalancing:ModifyProvisionedCapacity","Resource":"%s"}
                ]}
                """.formatted(arn));
        query(key, "ModifyProvisionedCapacity").formParam("LoadBalancerArn", arn)
                .formParam("MinimumLBCapacityUnits", "3").post("/").then().statusCode(200);
        query(key, "ModifyProvisionedCapacity").formParam("LoadBalancerArn", other)
                .formParam("MinimumLBCapacityUnits", "3").post("/").then().statusCode(403)
                .body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
    }

    private ValidatableResponse modify(String arn, String units) {
        return query(ACCOUNT, "ModifyProvisionedCapacity").formParam("LoadBalancerArn", arn)
                .formParam("MinimumLBCapacityUnits", units).post("/").then();
    }

    @ParameterizedTest
    @ValueSource(strings = {"Action", "Operation"})
    void iamChecksTheNamedLoadBalancerForBothQuerySelectors(String selector) {
        String arn = loadBalancer();
        String other = loadBalancer();
        String userName = "capacity-" + UUID.randomUUID();
        String iamAdmin = auth(ACCOUNT, "iam");
        String key = EnforcementFixtures.createUser(cleanup, endpoint.getPort(), iamAdmin, userName).accessKeyId();
        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iamAdmin, userName, "read", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"elasticloadbalancing:DescribeProvisionedCapacity","Resource":"%s"}
                ]}
                """.formatted(arn));
        selectedQuery(key, selector, arn).statusCode(200).body(RESULT + ".ProvisionedCapacity.Status",
                equalTo("disabled"));
        selectedQuery(key, selector, other).statusCode(403).body("ErrorResponse.Error.Code", equalTo("AccessDenied"));

        EnforcementFixtures.putUserPolicy(endpoint.getPort(), iamAdmin, userName, "read", """
                {"Version":"2012-10-17","Statement":[
                  {"Effect":"Allow","Action":"elasticloadbalancing:DescribeProvisionedCapacity","Resource":"*"},
                  {"Effect":"Deny","Action":"elasticloadbalancing:DescribeProvisionedCapacity","Resource":"%s"}
                ]}
                """.formatted(arn));
        selectedQuery(key, selector, arn).statusCode(403).body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
        selectedQuery(key, selector, other).statusCode(200);
    }

    @Test
    void anotherAccountCannotReadAnExistingOwnersLoadBalancer() {
        String arn = loadBalancer();
        query("222222222222", ACTION).formParam("LoadBalancerArn", arn).post("/").then()
                .statusCode(403).body("ErrorResponse.Error.Code", equalTo("AccessDenied"));
        query(ACCOUNT, ACTION).formParam("LoadBalancerArn", arn).post("/").then().statusCode(200);
    }

    @Test
    void deletedLoadBalancerIsNotReportedAsDisabled() {
        String arn = loadBalancer();
        query(ACCOUNT, "DeleteLoadBalancer").formParam("LoadBalancerArn", arn).post("/").then().statusCode(200);
        query(ACCOUNT, ACTION).formParam("LoadBalancerArn", arn).post("/").then()
                .statusCode(400).body("ErrorResponse.Error.Code", equalTo("LoadBalancerNotFound"));
    }

    @Test
    void missingOrDuplicateLoadBalancerArnIsRejected() {
        String arn = loadBalancer();
        query(ACCOUNT, ACTION).post("/").then().statusCode(400)
                .body("ErrorResponse.Error.Code", equalTo("ValidationError"));
        query(ACCOUNT, ACTION).formParam("LoadBalancerArn", List.of(arn, arn)).post("/").then()
                .statusCode(400).body("ErrorResponse.Error.Code", equalTo("ValidationError"));
        query(ACCOUNT, ACTION).formParam("LoadBalancerArn", "").post("/").then()
                .statusCode(400).body("ErrorResponse.Error.Code", equalTo("ValidationError"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "wrong", "duplicate"})
    void extensionRequiresExactlyOneModernVersion(String versionCase) {
        RequestSpecification request = given().port(endpoint.getPort())
                .header("Authorization", auth(ACCOUNT, "elasticloadbalancing"))
                .formParam("Action", ACTION)
                .formParam("LoadBalancerArn",
                        "arn:aws:elasticloadbalancing:us-east-1:111111111111:"
                                + "loadbalancer/app/missing/0123456789abcdef");
        if ("wrong".equals(versionCase)) {
            request.formParam("Version", "2016-01-01");
        } else if ("duplicate".equals(versionCase)) {
            request.formParam("Version", List.of("2015-12-01", "2015-12-01"));
        }
        request.post("/").then().statusCode(400).body("ErrorResponse.Error.Code", equalTo("ValidationError"));
    }

    private ValidatableResponse selectedQuery(String key, String selector, String arn) {
        return given().port(endpoint.getPort())
                .header("Authorization", auth(key, "elasticloadbalancing"))
                .formParam(selector, ACTION).formParam("Version", "2015-12-01")
                .formParam("LoadBalancerArn", arn).post("/").then();
    }

    private RequestSpecification query(String key, String action) {
        return given().port(endpoint.getPort()).header("Authorization", auth(key, "elasticloadbalancing"))
                .formParam("Action", action).formParam("Version", "2015-12-01");
    }

    private String loadBalancer() {
        String name = "capacity-" + UUID.randomUUID().toString().substring(0, 8);
        cleanup.register(() -> {
            Response described = query(ACCOUNT, "DescribeLoadBalancers").formParam("Names.member.1", name).post("/");
            if (described.statusCode() == 200) {
                for (String arn : described.xmlPath().getList(
                        "DescribeLoadBalancersResponse.DescribeLoadBalancersResult.LoadBalancers.member"
                                + ".LoadBalancerArn", String.class)) {
                    query(ACCOUNT, "DeleteLoadBalancer").formParam("LoadBalancerArn", arn).post("/").then()
                            .statusCode(200);
                }
            } else {
                described.then().statusCode(400).body("ErrorResponse.Error.Code", equalTo("LoadBalancerNotFound"));
            }
        });
        return query(ACCOUNT, "CreateLoadBalancer").formParam("Name", name)
                .formParam("Type", "application")
                .formParam("Subnets.member.1", Ec2Service.defaultSubnetId(REGION, "a", ACCOUNT))
                .formParam("Subnets.member.2", Ec2Service.defaultSubnetId(REGION, "b", ACCOUNT))
                .post("/").then().statusCode(200).extract()
                .path("CreateLoadBalancerResponse.CreateLoadBalancerResult.LoadBalancers.member.LoadBalancerArn");
    }
}
