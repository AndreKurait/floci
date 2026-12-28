package io.floci.aws.testing;

import io.floci.aws.services.lambda.launcher.ContainerHandle;
import io.floci.aws.services.lambda.launcher.LambdaRuntimeLauncher;
import io.floci.aws.services.lambda.model.ContainerState;
import io.floci.aws.services.lambda.model.InvokeResult;
import io.floci.aws.services.lambda.model.LambdaFunction;
import io.floci.aws.services.lambda.model.PendingInvocation;
import io.floci.aws.services.lambda.runtime.RuntimeApiServer;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Execution environments without a container, which answer with their own ID and the tenant they are invoked for. */
public final class EchoedTenants {

    private EchoedTenants() {
    }

    /**
     * Has {@code launcher}, a mock, start such an environment for every function. The list returned grows by the
     * tenant of each invocation, an empty string for one that names none.
     */
    public static List<String> startWith(LambdaRuntimeLauncher launcher) {
        List<String> served = new CopyOnWriteArrayList<>();
        when(launcher.isAlive(any())).thenReturn(true);
        when(launcher.launch(any())).thenAnswer(call -> {
            LambdaFunction launched = call.getArgument(0);
            String environment = UUID.randomUUID().toString();
            RuntimeApiServer runtime = mock(RuntimeApiServer.class);
            when(runtime.enqueue(any())).thenAnswer(sent -> {
                PendingInvocation invocation = sent.getArgument(0);
                String tenant = invocation.getTenantId();
                served.add(tenant == null ? "" : tenant);
                byte[] answer = "{\"environment\":\"%s\",\"tenant\":%s,\"statusCode\":200,\"body\":\"%s\"}"
                        .formatted(environment, tenant == null ? null : "\"" + tenant + "\"", tenant)
                        .getBytes(StandardCharsets.UTF_8);
                invocation.getResultFuture().complete(
                        new InvokeResult(200, null, answer, null, invocation.getRequestId()));
                return invocation.getResultFuture();
            });
            return new ContainerHandle(environment, launched.getFunctionName(), runtime, ContainerState.WARM);
        });
        return served;
    }
}
