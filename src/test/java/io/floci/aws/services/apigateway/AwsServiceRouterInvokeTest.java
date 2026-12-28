package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.dynamodb.DynamoDbJsonHandler;
import io.floci.aws.services.iam.ForwardedRequestAuthorizer.Caller;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;

/**
 * An AWS integration calls its service as who it says it calls as: the role its credentials name, or the caller of
 * the API it passes through, or API Gateway itself.
 */
class AwsServiceRouterInvokeTest {

    private static final String ACCOUNT = "000000000000";
    private static final String ROLE = "arn:aws:iam::" + ACCOUNT + ":role/api";
    private static final String SOURCE = "arn:aws:execute-api:us-east-1:" + ACCOUNT + ":api/prod/POST/orders";

    private final DynamoDbJsonHandler dynamoDb = mock(DynamoDbJsonHandler.class);
    private final AwsServiceRouter router = new AwsServiceRouter(
            null, dynamoDb, null, null, null, null, null, null, null, null, null, null, null, null, null);
    private final JsonNode request = JacksonConfig.jsonMapper().createObjectNode().put("TableName", "orders");

    /**
     * A DynamoDB integration with a role calls DynamoDB as that role, so what an import or export it starts reads and
     * writes in Amazon S3 is decided for the role.
     */
    @Test
    void aDynamoDbIntegrationWithARoleCallsDynamoDbAsTheRole() throws Exception {
        router.invoke("dynamodb", "ImportTable", request, "us-east-1",
                IntegrationCaller.of(ROLE, null, SOURCE, ACCOUNT));

        verify(dynamoDb).handle("ImportTable", request, "us-east-1", Caller.role(ROLE));
        verifyNoMoreInteractions(dynamoDb);
    }

    /** One without a role calls DynamoDB as API Gateway, for the API's request. */
    @Test
    void aDynamoDbIntegrationWithoutARoleCallsDynamoDbAsApiGateway() throws Exception {
        router.invoke("dynamodb", "ImportTable", request, "us-east-1",
                IntegrationCaller.of(null, null, SOURCE, ACCOUNT));

        verify(dynamoDb).handle("ImportTable", request, "us-east-1",
                Caller.service(ApiGatewayIntegrationAuthorizer.SERVICE, SOURCE, ACCOUNT));
        verifyNoMoreInteractions(dynamoDb);
    }

    /** One passing the caller through calls DynamoDB as the signer of the API's request. */
    @Test
    void aDynamoDbIntegrationPassingItsCallerThroughCallsDynamoDbAsTheSigner() throws Exception {
        IntegrationCaller signer = IntegrationCaller.of("arn:aws:iam::*:user/*",
                "AKIDEXAMPLE/20261228/us-east-1/execute-api/aws4_request", SOURCE, ACCOUNT);

        router.invoke("dynamodb", "ImportTable", request, "us-east-1", signer);

        verify(dynamoDb).handle("ImportTable", request, "us-east-1", Caller.signer(signer.authorization()));
        verifyNoMoreInteractions(dynamoDb);
    }
}
