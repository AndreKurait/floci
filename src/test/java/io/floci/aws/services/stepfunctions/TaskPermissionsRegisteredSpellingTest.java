package io.floci.aws.services.stepfunctions;

import io.floci.aws.core.common.PassedRoleLookups;
import io.floci.aws.core.common.RequestChecks;
import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.stepfunctions.LambdaTaskAuthorizer.Permission;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
        TaskPermissions.RequestLookups lookups = new TaskPermissions.RequestLookups(new PassedRoleLookups(null,
        List.of()), null,
                authorizer::requestConditionSpellingFor, null);

        Permission permission = TaskPermissionsMemberConditionsTest.permissions(cluster, lookups).getFirst();

        assertEquals("ecs:RunTask", permission.action());
        assertEquals("arn:aws:ecs:eu-west-1:111122223333:task-definition/orders:7", permission.resourceArn());
        assertEquals(List.of("arn:aws:ecs:eu-west-1:111122223333:cluster/upper"),
                permission.conditionKeys().get("ecs:cluster"));
        verify(access).requestConditionSpellingFor("ecs:RunTask");
    }

    // A task's checks are made with the registered spelling, and each then takes every set of keys the authorizer
    // reads for the same request: the reader is given the check as it was made, its spelled keys with it, and each
    // set it gives is a permission of the task.
    @Test
    void taskChecksTakeTheKeysTheirAuthorizerReadsForTheSpelledCheck() throws Exception {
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
        List<RequestChecks.Check> read = new ArrayList<>();
        when(access.checkContexts(eq("ecs:RunTask"), any(SentRequest.class), eq("eu-west-1"), eq("111122223333"),
                any())).thenAnswer(invocation -> {
                    RequestChecks.Check check = invocation.getArgument(4);
                    read.add(check);
                    return List.of(launchedAs(check.context(), "EC2"), launchedAs(check.context(), "FARGATE"));
                });
        LambdaTaskAuthorizer authorizer = new LambdaTaskAuthorizer(null, null, null, null, access);
        TaskPermissions.RequestLookups lookups = new TaskPermissions.RequestLookups(new PassedRoleLookups(null,
        List.of()), null,
                authorizer::requestConditionSpellingFor, authorizer::checkContexts);

        List<Permission> permissions = TaskPermissionsMemberConditionsTest.permissions(cluster, lookups);

        assertEquals(List.of("arn:aws:ecs:eu-west-1:111122223333:cluster/upper"),
                read.getFirst().context().get("ecs:cluster"));
        assertEquals(2 * read.size(), permissions.size());
        assertEquals(List.of(List.of("EC2"), List.of("FARGATE")), permissions.stream()
                .filter(permission -> "ecs:RunTask".equals(permission.action()))
                .map(permission -> permission.conditionKeys().get("ecs:launch-type")).toList());
        permissions.stream().filter(permission -> "ecs:RunTask".equals(permission.action()))
                .forEach(permission -> assertEquals(List.of("arn:aws:ecs:eu-west-1:111122223333:cluster/upper"),
                        permission.conditionKeys().get("ecs:cluster")));
    }

    private static Map<String, List<String>> launchedAs(Map<String, List<String>> context, String launchType) {
        Map<String, List<String>> keys = new LinkedHashMap<>(context);
        keys.put("ecs:launch-type", List.of(launchType));
        return keys;
    }
}
