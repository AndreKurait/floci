package io.floci.aws.services.servicecatalog;

import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static io.floci.aws.testing.ServiceCatalogRequests.call;
import static io.floci.aws.testing.ServiceCatalogRequests.createProduct;
import static org.hamcrest.Matchers.equalTo;

/** A constraint, a service action, a plan and a copy are each found only by the calls on their kind. */
@QuarkusTest
class ServiceCatalogRecordKindIntegrationTest {

    private static final String TOKEN = "\"IdempotencyToken\":\"t\"";

    @BeforeAll
    static void readAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @ParameterizedTest
    @ValueSource(strings = {"UpdateServiceAction Id", "DeleteServiceAction Id",
            "DescribeProvisionedProductPlan PlanId", "ExecuteProvisionedProductPlan PlanId",
            "DeleteProvisionedProductPlan PlanId", "DescribeCopyProductStatus CopyProductToken"})
    void aConstraintIsNoneOfTheOthers(String request) {
        String portfolio = call("CreatePortfolio", "{\"DisplayName\":\"p\",\"ProviderName\":\"p\"}")
                .then().statusCode(200).extract().path("PortfolioDetail.Id");
        String constraint = call("CreateConstraint", "{\"PortfolioId\":\"" + portfolio + "\",\"ProductId\":\""
                + createProduct("kinds") + "\",\"Parameters\":\"{}\",\"Type\":\"TEMPLATE\"," + TOKEN + "}")
                .then().statusCode(200).extract().path("ConstraintDetail.ConstraintId");
        assertNotFound(request, constraint);
        call("DescribeConstraint", "{\"Id\":\"" + constraint + "\"}").then().statusCode(200);
    }

    @ParameterizedTest
    @ValueSource(strings = {"DescribeConstraint Id", "UpdateConstraint Id", "DeleteConstraint Id"})
    void aServiceActionIsNoConstraint(String request) {
        String action = call("CreateServiceAction", "{\"Name\":\"a\",\"DefinitionType\":\"SSM_AUTOMATION\","
                + "\"Definition\":{\"Name\":\"AWS-StopEC2Instance\"}," + TOKEN + "}")
                .then().statusCode(200).extract().path("ServiceActionDetail.ServiceActionSummary.Id");
        assertNotFound(request, action);
        call("UpdateServiceAction", "{\"Id\":\"" + action + "\"}").then().statusCode(200);
    }

    private static void assertNotFound(String request, String id) {
        String[] parts = request.split(" ");
        call(parts[0], "{\"" + parts[1] + "\":\"" + id + "\"," + TOKEN + "}").then().statusCode(400)
                .body("__type", equalTo("ResourceNotFoundException"));
    }
}
