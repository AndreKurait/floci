package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.stepfunctions.LambdaTaskAuthorizer.Permission;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Locale;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class TaskPermissionsRegisteredSpellingTest {

    @Test
    void taskChecksUseTheRegisteredSpellingThroughTheirAuthorizer() throws Exception {
        String cluster = "arn:aws:ecs:eu-west-1:111122223333:cluster/UPPER";
        RequestConditionSpelling spelling = new RequestConditionSpelling() {
            @Override
            public String namespace() {
                return "ecs";
            }

            @Override
            public String spell(String shape, String value) {
                return value.toLowerCase(Locale.ROOT);
            }
        };
        RoleResourceAccessAuthorizer access = mock(RoleResourceAccessAuthorizer.class);
        when(access.requestConditionSpellingFor("ecs:RunTask")).thenReturn(spelling);
        LambdaTaskAuthorizer authorizer = new LambdaTaskAuthorizer(null, null, null, null, access);
        TaskPermissions.RequestLookups lookups = new TaskPermissions.RequestLookups(null, null,
                authorizer::requestConditionSpellingFor);

        Permission permission = TaskPermissionsMemberConditionsTest.permissions(cluster, lookups).getFirst();

        assertEquals("ecs:RunTask", permission.action());
        assertEquals("arn:aws:ecs:eu-west-1:111122223333:task-definition/orders:7", permission.resourceArn());
        assertEquals(List.of("arn:aws:ecs:eu-west-1:111122223333:cluster/upper"),
                permission.conditionKeys().get("ecs:cluster"));
        verify(access).requestConditionSpellingFor("ecs:RunTask");
    }
}
