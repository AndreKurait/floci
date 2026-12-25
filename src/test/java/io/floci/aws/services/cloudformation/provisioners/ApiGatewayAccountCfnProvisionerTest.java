package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.Account;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.InOrder;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** The API Gateway account CFN provisioner in isolation. */
class ApiGatewayAccountCfnProvisionerTest {

    private final ApiGatewayService apiGateway = mock(ApiGatewayService.class);
    private final ApiGatewayAccountCfnProvisioner provisioner =
            new ApiGatewayAccountCfnProvisioner(apiGateway);
    private final ObjectMapper mapper = JacksonConfig.jsonMapper();

    private ProvisionContext ctx() {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolve(any())).thenAnswer(inv -> {
            JsonNode node = inv.getArgument(0);
            return node == null ? null : JsonNodes.asText(node);
        });
        return new ProvisionContext(engine, "us-east-1", "000000000000", "my-stack");
    }

    private StackResource resource() {
        StackResource r = new StackResource();
        r.setLogicalId("ApiAccount");
        r.setResourceType("AWS::ApiGateway::Account");
        r.setAttributes(new HashMap<>());
        return r;
    }

    @Test
    void cloudWatchRoleArnIsPatchedIntoTheAccount() {
        StackResource r = resource();
        String arn = "arn:aws:iam::000000000000:role/apigw-cw";

        provisioner.provision(r, mapper.createObjectNode().put("CloudWatchRoleArn", arn), ctx());

        verify(apiGateway).updateAccount("us-east-1", List.of(Map.of(
                "op", "replace", "path", "/cloudwatchRoleArn", "value", arn)));
        assertEquals("ApiAccount", r.getPhysicalId());
        assertEquals("ApiAccount", r.getAttributes().get("Id"));
    }

    @Test
    void accountWithoutRoleArnTouchesNothing() {
        StackResource r = resource();

        provisioner.provision(r, mapper.createObjectNode(), ctx());

        assertEquals("ApiAccount", r.getPhysicalId());
        verifyNoInteractions(apiGateway);
    }

    // The account is not made by the stack, so a role somebody else gave it before is what it goes back to.
    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "arn:aws:iam::000000000000:role/before")
    void aRolledBackUpdateGivesTheAccountItsFormerRole(String before) throws Exception {
        String arn = "arn:aws:iam::000000000000:role/apigw-cw";
        Account account = new Account();
        account.setCloudwatchRoleArn(before);
        when(apiGateway.getAccount("us-east-1")).thenReturn(account);
        StackResource r = resource();
        r.setPhysicalId("ApiAccount");
        provisioner.provision(r, mapper.createObjectNode().put("CloudWatchRoleArn", arn),
                ProvisionContexts.update("us-east-1", "000000000000", "my-stack", "ApiAccount", "{}"));

        assertTrue(provisioner.rollbackUpdate(r));

        InOrder order = inOrder(apiGateway);
        order.verify(apiGateway).updateAccount("us-east-1", List.of(Map.of(
                "op", "replace", "path", "/cloudwatchRoleArn", "value", arn)));
        order.verify(apiGateway).updateAccount("us-east-1", List.of(before == null
                ? Map.of("op", "remove", "path", "/cloudwatchRoleArn")
                : Map.of("op", "replace", "path", "/cloudwatchRoleArn", "value", before)));
    }

    @Test
    void deleteLeavesAccountSettingsAlone() {
        provisioner.delete("AWS::ApiGateway::Account", "ApiAccount", "us-east-1");
        verifyNoInteractions(apiGateway);
    }
}
