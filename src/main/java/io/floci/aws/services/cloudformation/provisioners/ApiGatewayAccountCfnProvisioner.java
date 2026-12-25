package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.apigateway.ApiGatewayService;
import io.floci.aws.services.apigateway.model.Account;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * CloudFormation provisioning for {@code AWS::ApiGateway::Account}. The resource carries a single
 * account-level setting, CloudWatchRoleArn, which lands in {@link ApiGatewayService}'s account
 * store — the same state {@code GET /account} reads — so a template that sets the logging role is
 * observable afterwards instead of being recorded as a bare physical id.
 */
@ApplicationScoped
public class ApiGatewayAccountCfnProvisioner extends UntaggedCfnLifecycle {

    private static final String ROLE_PATH = "/cloudwatchRoleArn";

    private final ApiGatewayService apiGatewayService;

    @Inject
    public ApiGatewayAccountCfnProvisioner(ApiGatewayService apiGatewayService) {
        this.apiGatewayService = apiGatewayService;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of("AWS::ApiGateway::Account");
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        begin(r, ctx);
        String roleArn = ctx.resolveOptional(props, "CloudWatchRoleArn");
        if (roleArn != null && !roleArn.isBlank()) {
            if (ctx.isUpdate()) {
                change(r, ctx, () -> setRole(roleArn, ctx.region()));
            } else {
                setRole(roleArn, ctx.region());
            }
        }
        // The account is a singleton per region, so there is no generated id to hand back.
        r.setPhysicalId(r.getLogicalId());
        r.getAttributes().put("Id", r.getLogicalId());
    }

    private void setRole(String roleArn, String region) {
        apiGatewayService.updateAccount(region, List.of(roleArn == null
                ? Map.of("op", "remove", "path", ROLE_PATH)
                : Map.of("op", "replace", "path", ROLE_PATH, "value", roleArn)));
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return apiGatewayService.getAccount(region);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        setRole(MAPPER.convertValue(held, Account.class).getCloudwatchRoleArn(), region);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }

    // No delete: API Gateway has no DeleteAccount operation, and the account-level settings are
    // regional rather than stack-owned, so they survive DeleteStack exactly as in AWS.
}
