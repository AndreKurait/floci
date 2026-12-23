package io.floci.aws.services.cloudformation;

import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.Basis;
import io.floci.aws.services.cloudformation.GetStackOutputRoleAuthorizer.ExecutionIdentity;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.iam.IamService.CallerArns;
import io.floci.aws.services.iam.model.CallerContext;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Who a stack delete is made for. A StackSet instance in another account is deleted as that account's execution role,
 * as it was created, not as the administrator who asked; a delete made inside an operation keeps that operation's
 * identity; any other delete is made for its request's caller.
 */
class CloudFormationInstanceDeleteIdentityTest {

    private static final String ADMIN_ACCOUNT = "000000000000";
    private static final String TARGET = "210987654321";
    private static final String REGION = "us-east-1";
    private static final String NAME = "instance-stack";
    private static final String TEMPLATE = """
            {
              "Conditions": {
                "Skip": {
                  "Fn::Equals": ["a", "b"]
                }
              },
              "Resources": {
                "Queue": {
                  "Type": "AWS::SQS::Queue",
                  "Condition": "Skip"
                }
              }
            }
            """;
    private static final String ALLOW = "{\"Statement\":{\"Effect\":\"Allow\",\"Action\":\"*\",\"Resource\":\"*\"}}";

    private final GetStackOutputRoleAuthorizer authorizer = mock(GetStackOutputRoleAuthorizer.class);
    private final ExecutionIdentity administrator = identity("user/administrator", ADMIN_ACCOUNT);
    private final ExecutionIdentity instance = identity("role/AWSCloudFormationStackSetExecutionRole", TARGET);
    private CloudFormationService service;

    @BeforeEach
    void serviceWhoseAdministratorAndInstanceAreTwoIdentities() {
        when(authorizer.captureCaller(anyString(), anyString())).thenReturn(administrator);
        when(authorizer.stackSetInstanceIdentity(eq(TARGET), anyString(), anyString(), any(ExecutionIdentity.class),
                eq(false))).thenReturn(instance);
        when(authorizer.executionIdentity(any(), anyString(), anyString(), anyString(), any(ExecutionIdentity.class)))
                .thenAnswer(call -> call.getArgument(4));
        service = CloudFormationServiceFixture.create(mock(CfnResourceDispatcher.class), mock(S3Service.class),
                Clock.systemUTC(), new InMemoryStorageFactory(ADMIN_ACCOUNT), null, authorizer);
    }

    @AfterEach
    void stopService() {
        service.stop();
    }

    @Test
    void deleteOfAnInstanceInAnotherAccountRunsAsItsExecutionRoleNotTheAdministrator() throws Exception {
        service.createChangeSet(NAME, "create", "CREATE", TEMPLATE, null, Map.of(), List.of(), Map.of(), REGION,
                TARGET);
        service.executeChangeSet(NAME, "create", REGION, TARGET).get(10, TimeUnit.SECONDS);
        clearInvocations(authorizer);

        service.deleteStack(NAME, REGION, TARGET).get(10, TimeUnit.SECONDS);

        verify(authorizer, atLeastOnce()).executionIdentity(isNull(), eq(TARGET), anyString(), eq("aws"),
                eq(instance));
        verify(authorizer, never()).executionIdentity(any(), anyString(), anyString(), anyString(),
                eq(administrator));
        verify(authorizer, never()).captureCaller(eq(TARGET), anyString());
    }

    @Test
    void deleteMadeInsideAnOperationKeepsTheIdentityTheOperationRunsAs() throws Exception {
        service.createChangeSet(NAME, "create", "CREATE", TEMPLATE, null, Map.of(), List.of(), Map.of(), REGION);
        service.executeChangeSet(NAME, "create", REGION).get(10, TimeUnit.SECONDS);
        clearInvocations(authorizer);

        CloudFormationExecutionScope.run(instance, () -> {
            try {
                service.deleteStackForRequest(NAME, List.of(), REGION, null).get(10, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        verify(authorizer, atLeastOnce()).executionIdentity(isNull(), eq(ADMIN_ACCOUNT), anyString(), eq("aws"),
                eq(instance));
        verify(authorizer, never()).captureCaller(anyString(), anyString());
    }

    @Test
    void deleteOutsideAnyOperationIsMadeForTheCallerOfItsRequest() throws Exception {
        service.createChangeSet(NAME, "create", "CREATE", TEMPLATE, null, Map.of(), List.of(), Map.of(), REGION);
        service.executeChangeSet(NAME, "create", REGION).get(10, TimeUnit.SECONDS);
        clearInvocations(authorizer);

        service.deleteStackForRequest(NAME, List.of(), REGION, null).get(10, TimeUnit.SECONDS);

        verify(authorizer, atLeastOnce()).executionIdentity(isNull(), eq(ADMIN_ACCOUNT), anyString(), eq("aws"),
                eq(administrator));
        verify(authorizer, never()).executionIdentity(any(), anyString(), anyString(), anyString(), eq(instance));
    }

    private static ExecutionIdentity identity(String principal, String account) {
        CallerArns caller = CallerArns.accountRoot("arn:aws:iam::" + account + ":" + principal, account);
        return new ExecutionIdentity(caller, CallerContext.of(List.of(ALLOW)), true, Basis.RESOLVED);
    }
}
