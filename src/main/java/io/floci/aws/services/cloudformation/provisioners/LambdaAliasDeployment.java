package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackEvent;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.codedeploy.CodeDeployService;
import io.floci.aws.services.codedeploy.model.Deployment;
import io.floci.aws.services.lambda.model.LambdaAlias;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** Runs the CodeDeploy deployment declared by a CloudFormation alias update policy. */
@ApplicationScoped
public class LambdaAliasDeployment {
    private static final Logger LOG = Logger.getLogger(LambdaAliasDeployment.class);
    static final String DEPLOYMENT_ATTR = "__FlociLambdaAliasDeployment";
    private static final String CREATE_DEPLOYMENT = "codedeploy:CreateDeployment";
    private static final String STOP_DEPLOYMENT = "codedeploy:StopDeployment";
    /**
     * What the request needs of what AWS lists for the update handler of {@code AWS::Lambda::Alias}, which has neither
     * of the actions on application revisions that CodeDeploy documents for a caller of its own.
     */
    private static final List<String> NEEDED = List.of(CREATE_DEPLOYMENT, "codedeploy:GetDeploymentConfig");
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();
    private static final TypeReference<Map<String, Object>> REVISION = new TypeReference<>() { };
    private static final Duration POLL_INTERVAL = Duration.ofMillis(200);
    private static final Duration TIMEOUT = Duration.ofHours(24);

    private final CodeDeployService service;
    private final CfnResourceAccess access;
    private final LongSupplier nanoTime;
    private final Sleeper sleeper;

    @Inject
    public LambdaAliasDeployment(CodeDeployService service, CfnResourceAccess access) {
        this(service, access, System::nanoTime, Thread::sleep);
    }

    LambdaAliasDeployment(CodeDeployService service, CfnResourceAccess access, LongSupplier nanoTime,
                          Sleeper sleeper) {
        this.service = service;
        this.access = access;
        this.nanoTime = nanoTime;
        this.sleeper = sleeper;
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(Duration delay) throws InterruptedException;
    }

    static JsonNode policy(ProvisionContext ctx) {
        if (ctx.updatePolicy() == null) {
            return null;
        }
        return resolvedPolicy(ctx.engine().resolveNodeOmittingNoValue(ctx.updatePolicy()));
    }

    static JsonNode resolvedPolicy(JsonNode update) {
        if (update == null || update.isNull() || update.isMissingNode()) {
            return null;
        }
        if (!update.isObject()) {
            throw invalid("UpdatePolicy must be an object.");
        }
        if (!update.hasNonNull("CodeDeployLambdaAliasUpdate")) {
            return null;
        }
        JsonNode policy = update.get("CodeDeployLambdaAliasUpdate");
        if (!policy.isObject()) {
            throw invalid("CodeDeployLambdaAliasUpdate must be an object.");
        }
        for (String name : Set.of("ApplicationName", "DeploymentGroupName",
                "BeforeAllowTrafficHook", "AfterAllowTrafficHook")) {
            JsonNode value = policy.get(name);
            boolean required = name.equals("ApplicationName") || name.equals("DeploymentGroupName");
            if (value == null && !required) {
                continue;
            }
            if (value == null || !value.isString() || JsonNodes.asText(value).isBlank()) {
                throw invalid("CodeDeployLambdaAliasUpdate requires a nonempty string " + name + ".");
            }
        }
        return policy;
    }

    /**
     * The {@link #CREATE_DEPLOYMENT} request that {@link #shift} makes to bring the alias from {@code current} to the
     * version {@code target}, or null where it makes none.
     */
    private static ObjectNode request(StackResource resource, LambdaAlias current, String target, JsonNode policy) {
        if (policy == null) {
            return null;
        }
        if (target == null || target.isBlank()) {
            throw invalid("CodeDeployLambdaAliasUpdate requires an alias FunctionVersion.");
        }
        if (target.equals(current.getFunctionVersion())) {
            return null;
        }
        ObjectNode content = MAPPER.createObjectNode().put("version", "0.0");
        ObjectNode function = content.putArray("Resources").addObject().putObject("Function");
        function.put("Type", "AWS::Lambda::Function");
        function.putObject("Properties").put("Name", current.getFunctionName()).put("Alias", current.getName())
                .put("CurrentVersion", current.getFunctionVersion()).put("TargetVersion", target);
        ArrayNode hooks = MAPPER.createArrayNode();
        if (policy.has("BeforeAllowTrafficHook")) {
            hooks.addObject().set("BeforeAllowTraffic", policy.get("BeforeAllowTrafficHook"));
        }
        if (policy.has("AfterAllowTrafficHook")) {
            hooks.addObject().set("AfterAllowTraffic", policy.get("AfterAllowTrafficHook"));
        }
        if (!hooks.isEmpty()) {
            content.set("Hooks", hooks);
        }
        ObjectNode request = MAPPER.createObjectNode()
                .put("applicationName", JsonNodes.asText(policy.path("ApplicationName")))
                .put("deploymentGroupName", JsonNodes.asText(policy.path("DeploymentGroupName")))
                .put("description", "CloudFormation alias update " + resource.getLogicalId());
        request.putObject("revision").put("revisionType", "AppSpecContent")
                .putObject("appSpecContent").put("content", content.toString());
        return request;
    }

    /**
     * Requires what {@link #shift} needs, which asks for it too: for an update that asks before its first change.
     *
     * @throws AwsException {@code AccessDenied} when the stack's role or caller may not make the deployment
     */
    void requireShift(StackResource resource, String region, LambdaAlias current, String target, JsonNode policy) {
        require(request(resource, current, target, policy), region);
    }

    private void require(ObjectNode request, String region) {
        if (request != null) {
            NEEDED.forEach(action -> access.requireAction(action, CREATE_DEPLOYMENT, request, region));
        }
    }

    void shift(StackResource resource, String region, LambdaAlias current, String target,
               JsonNode policy, Consumer<StackEvent> progress) {
        ObjectNode request = request(resource, current, target, policy);
        if (request == null) {
            return;
        }
        require(request, region);
        String deployment = service.createDeployment(region, JsonNodes.asText(request.path("applicationName")),
                JsonNodes.asText(request.path("deploymentGroupName")), null,
                MAPPER.convertValue(request.get("revision"), REVISION), JsonNodes.asText(request.path("description")));
        resource.getAttributes().put(DEPLOYMENT_ATTR, deployment);
        ProvisionContext.report(progress, resource.getPhysicalId(), "UPDATE_IN_PROGRESS",
                "CodeDeploy deployment " + deployment + " started");
        awaitTerminal(resource, region, deployment, progress, true);
    }

    void stopBeforeRestore(StackResource resource, String region, Consumer<StackEvent> progress) {
        String deployment = resource.getAttributes().get(DEPLOYMENT_ATTR);
        if (deployment != null) {
            Deployment current = service.getDeployment(region, deployment);
            if (!terminal(current.getStatus())) {
                stop(region, deployment);
                awaitTerminal(resource, region, deployment, progress, false);
            }
        }
    }

    private void stop(String region, String deployment) {
        access.require(STOP_DEPLOYMENT, MAPPER.createObjectNode().put("deploymentId", deployment), region);
        service.stopDeployment(region, deployment);
    }

    /**
     * Stops the deployment that {@code failure} gives up on. One that cannot be stopped goes on: the rollback, which
     * stops it before it restores the alias, reports why.
     */
    private <T extends RuntimeException> T stopping(String region, String deployment, T failure) {
        try {
            stop(region, deployment);
        } catch (RuntimeException e) {
            LOG.warnv("CodeDeploy deployment {0} is not stopped: {1}", deployment, e.getMessage());
            failure.addSuppressed(e);
        }
        return failure;
    }

    private void awaitTerminal(StackResource resource, String region, String identifier,
                               Consumer<StackEvent> progress, boolean requireSuccess) {
        long started = nanoTime.getAsLong();
        String lastState = null;
        while (true) {
            Deployment deployment = service.getDeployment(region, identifier);
            String state = deployment.getStatus();
            if (terminal(state)) {
                if (requireSuccess && !"Succeeded".equals(state)) {
                    throw invalid("CodeDeploy deployment " + identifier + " ended in " + state
                            + ": " + deployment.getErrorInformation());
                }
                return;
            }
            if (state != null && !state.equals(lastState)) {
                ProvisionContext.report(progress, resource.getPhysicalId(), "UPDATE_IN_PROGRESS",
                        "CodeDeploy deployment " + identifier + " is " + state);
                lastState = state;
            }
            long remaining = TIMEOUT.toNanos() - (nanoTime.getAsLong() - started);
            if (remaining <= 0) {
                throw stopping(region, identifier, invalid("CodeDeploy deployment " + identifier
                        + " did not finish within " + TIMEOUT.toSeconds() + " seconds."));
            }
            try {
                sleeper.sleep(Duration.ofNanos(Math.min(remaining, POLL_INTERVAL.toNanos())));
            } catch (InterruptedException failure) {
                IllegalStateException interrupted = stopping(region, identifier, new IllegalStateException(
                        "Interrupted while waiting for CodeDeploy deployment " + identifier, failure));
                Thread.currentThread().interrupt();
                throw interrupted;
            }
        }
    }

    private static boolean terminal(String status) {
        return "Succeeded".equals(status) || "Failed".equals(status) || "Stopped".equals(status);
    }

    private static AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }
}
