package io.floci.aws.services.codedeploy;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.elbv2.ElbV2Service;
import io.floci.aws.services.lambda.LambdaService;
import io.floci.aws.services.ssm.SsmCommandService;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static io.floci.aws.testing.AllowingAuthorizers.allowServiceRoles;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CodeDeployTimerTest {

    private static final String REGION = "us-east-1";
    private static final String ACCOUNT_ID = "000000000000";
    private static final String ROLE_ARN = "arn:aws:iam::000000000000:role/CodeDeployRole";

    @Test
    void deploymentHistoryAndStopRequestsAreScopedToTheirAccountAndRegion() {
        AtomicReference<String> account = new AtomicReference<>(ACCOUNT_ID);
        RegionResolver resolver = mock(RegionResolver.class);
        when(resolver.getAccountId()).thenAnswer(ignored -> account.get());
        CodeDeployService scoped = new CodeDeployService(mock(LambdaService.class), mock(EcsService.class),
                mock(ElbV2Service.class), mock(SsmCommandService.class), mock(Ec2Service.class),
                JacksonConfig.jsonMapper(), resolver, null, mock(CodeDeployAgentDeployment.class),
                CodeDeployTestRoles.allowAll(), allowServiceRoles());
        scoped.createApplication(REGION, "account-app", "Server", null);
        scoped.createDeploymentGroup(REGION, "account-app", "group", null, ROLE_ARN, Map.of(), null);
        String id = scoped.createDeployment(REGION, "account-app", "group", null,
                Map.of("appSpecContent", Map.of("content", "{\"version\":0.0,\"os\":\"linux\"}")), null);
        assertEquals(id, scoped.getDeployment(REGION, id).getDeploymentId());
        assertThrows(AwsException.class, () -> scoped.getDeployment("us-west-2", id));
        account.set("999999999999");
        assertTrue(scoped.listDeployments(REGION, null, null, null).isEmpty());
        assertThrows(AwsException.class, () -> scoped.getDeployment(REGION, id));
        assertThrows(AwsException.class, () -> scoped.listDeploymentTargets(REGION, id, Map.of()));
        assertThrows(AwsException.class, () -> scoped.getDeploymentTarget(REGION, id, "instance-1"));
        assertThrows(AwsException.class, () -> scoped.stopDeployment(REGION, id));
        account.set(ACCOUNT_ID);
        assertEquals(id, scoped.getDeployment(REGION, id).getDeploymentId());
    }
}
