package io.floci.aws.core.common;

import io.floci.aws.services.apigateway.ApiGatewayAwsExecuteController;
import io.floci.aws.services.apigateway.ApiGatewayExecuteController;
import io.floci.aws.services.apigateway.ApiGatewayUserRequestController;
import io.floci.aws.services.lambda.ApiGatewayController;
import io.floci.aws.services.lambda.LambdaUrlInvocationController;
import io.floci.aws.services.ses.SesUnsubscribeController;

import java.util.Map;
import java.util.Set;

/** The controllers whose routes are no operation of their service, so no descriptor lists them. */
final class UnlistedRoutes {

    /**
     * The routes of deployed APIs. Only the API tells which service has to be on, API Gateway for a REST API and
     * API Gateway V2 for the others, so {@link ApiGatewayExecuteController} asks once it has found it.
     */
    private static final Set<Class<?>> API_STAGES = Set.of(ApiGatewayAwsExecuteController.class,
            ApiGatewayExecuteController.class, ApiGatewayUserRequestController.class);

    private static final Map<Class<?>, String> SERVICES = Map.of(
            ApiGatewayController.class, "lambda",
            LambdaUrlInvocationController.class, "lambda",
            SesUnsubscribeController.class, "email");

    private UnlistedRoutes() {
    }

    /** Whether a controller finds out itself which service serves a request, and whether that one is on. */
    static boolean askForTheirService(Class<?> controller) {
        return controller != null && API_STAGES.contains(controller);
    }

    /** The key of the service that serves a controller's routes, or null when a descriptor tells. */
    static String serviceOf(Class<?> controller) {
        return controller == null ? null : SERVICES.get(controller);
    }
}
