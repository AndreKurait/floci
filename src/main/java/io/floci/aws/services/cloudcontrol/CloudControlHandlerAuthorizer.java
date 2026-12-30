package io.floci.aws.services.cloudcontrol;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamConditionContextResolver;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.SentRequest;
import io.floci.aws.services.cloudformation.CfnHandlerPermissions.Handler;
import io.floci.aws.services.cloudformation.CfnHandlerRequests;
import io.floci.aws.services.cloudformation.CfnHandlerRequests.HandlerRequest;
import io.floci.aws.services.cloudformation.CfnPropertyValues;
import io.floci.aws.services.cloudformation.CloudFormationServiceRole;
import io.floci.aws.services.cloudformation.provisioners.CfnResourceDispatcher;
import io.floci.aws.services.iam.AccessDeniedMessages;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer;
import io.floci.aws.services.iam.RoleResourceAccessAuthorizer.HeldDecision;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;

/**
 * Decides the call a resource handler makes to the service behind its resource. Cloud Control makes it with the
 * request's {@code RoleArn}, or with "a temporary session created using your AWS user credentials" when the request
 * names none (API reference, {@code CreateResource}), so the role's policies or the caller's have to allow it on the
 * resource, as they would the same request made directly ({@link RoleResourceAccessAuthorizer#requestRefusalAs}).
 *
 * <p>Only the calls {@link CfnHandlerRequests} gives are decided. The schema of a type lists every permission
 * its handler may need, so refusing a request for lacking one of the others would refuse some that AWS serves.
 *
 * <p>Only active with IAM enforcement on.
 */
@ApplicationScoped
class CloudControlHandlerAuthorizer {

    private static final Logger LOG = Logger.getLogger(CloudControlHandlerAuthorizer.class);

    private final IamEnforcementFilter enforcement;
    /** A request's role, which CloudFormation assumes: Cloud Control runs its handlers. */
    private final CloudFormationServiceRole serviceRoles;
    private final RoleResourceAccessAuthorizer roleAccess;
    private final CfnResourceDispatcher provisioner;

    @Inject
    CloudControlHandlerAuthorizer(IamEnforcementFilter enforcement, CloudFormationServiceRole serviceRoles,
                                  RoleResourceAccessAuthorizer roleAccess, CfnResourceDispatcher provisioner) {
        this.enforcement = enforcement;
        this.serviceRoles = serviceRoles;
        this.roleAccess = roleAccess;
        this.provisioner = provisioner;
    }

    /**
     * A handler's call that was refused.
     *
     * @param request what the handler called
     * @param message the access denied message of the service it called
     */
    record Refusal(HandlerRequest request, String message) {
    }

    /** What decides an update before its handler runs. */
    @FunctionalInterface
    interface UpdateAuthorization {

        /**
         * Why the call the update handler makes to take a resource from {@code before} to {@code after} is refused, or
         * empty when it is not; {@code model} is the properties the resource is known by. What else the change takes,
         * as for its tags and the roles it passes, is asked where the update runs.
         */
        Optional<Refusal> refusal(JsonNode model, JsonNode before, JsonNode after);
    }

    /** What decides a create before its handler runs. */
    @FunctionalInterface
    interface CreateAuthorization {

        /** Why the create handler's call for {@code desiredState} is refused, or empty when it is not. */
        Optional<Refusal> refusal(JsonNode desiredState);

        /** The desired state to decide and to create. */
        default JsonNode named(JsonNode desiredState) {
            return desiredState;
        }
    }

    /**
     * Refuses a request whose {@code roleArn} CloudFormation cannot assume, before its handler runs, as AWS's
     * evaluation suite records it ({@link CloudControlHandlerRefusals#unassumableRole}). A request naming no role
     * passes.
     *
     * @throws AwsException as the refusal the suite records
     */
    void requireAssumable(String roleArn, String accountId) {
        if (roleArn == null || roleArn.isBlank()) {
            return;
        }
        serviceRoles.refusal(roleArn, accountId, null).ifPresent(reason -> {
            LOG.infov("IAM enforcement DENY: Cloud Control request: {0}", reason);
            throw CloudControlHandlerRefusals.unassumableRole(roleArn);
        });
    }

    /**
     * Decides the creates of a request, whose generated name is one its check and its handler share.
     *
     * @param roleArn the request's role, or null when it names none
     */
    CreateAuthorization creates(String typeName, String roleArn, String region, String accountId) {
        return new CreateAuthorization() {
            @Override
            public JsonNode named(JsonNode desiredState) {
                return withGeneratedName(typeName, desiredState);
            }

            @Override
            public Optional<Refusal> refusal(JsonNode desiredState) {
                return createRefusal(typeName, desiredState, roleArn, region, accountId);
            }
        };
    }

    /** {@code desiredState} with the name it leaves out generated, or as it is with enforcement off. */
    private JsonNode withGeneratedName(String typeName, JsonNode desiredState) {
        HandlerRequest request = CfnHandlerRequests.of(typeName, Handler.CREATE).orElse(null);
        if (!enforcement.enforces() || request == null || !desiredState.isObject()) {
            return desiredState;
        }
        ObjectNode named = ((ObjectNode) desiredState).deepCopy();
        for (String property : request.generated()) {
            if (isBlank(JsonNodes.asText(desiredState.path(property), null))) {
                named.put(property, provisioner.generateStandaloneName(typeName, desiredState));
            }
        }
        return named;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** Why the create handler's call for {@code desiredState} is refused, or empty when it is not. */
    private Optional<Refusal> createRefusal(String typeName, JsonNode desiredState, String roleArn, String region,
                                            String accountId) {
        return refusal(typeName, Handler.CREATE, desiredState, roleArn, region, accountId, request -> {
            Map<String, String> values = new HashMap<>();
            for (String property : request.members().values()) {
                String value = JsonNodes.asText(desiredState.path(property), null);
                // A required name the request leaves out is one no policy names, and the handler refuses the request.
                values.put(property, isBlank(value) ? provisioner.generateStandaloneName(typeName, desiredState)
                        : value);
            }
            return values;
        });
    }

    /**
     * Why the call {@code handler} makes for the resource {@code identifier} names is refused, or empty when it is not.
     *
     * @param model the properties the resource was created with, or null when they are not known. They give the
     *              identifier's other properties where {@code identifier} is one of them alone, but for those the
     *              service assigns.
     */
    Optional<Refusal> refusal(String typeName, Handler handler, String identifier, JsonNode model, String roleArn,
                              String region, String accountId) {
        return refusal(typeName, handler, null, roleArn, region, accountId,
                request -> CfnHandlerRequests.identified(typeName, identifier, model));
    }

    /**
     * Why {@code roleArn}, or the caller when it is null, may not make the call the list handler of {@code typeName}
     * makes, or empty: the handler is called with the request's resource model ({@code ResourceModel}), so a member is
     * given by the property of the model it reads, and one the model leaves out is left out of the request.
     */
    Optional<Refusal> listingRefusal(String typeName, JsonNode resourceModel, String roleArn, String region,
                                     String accountId) {
        return refusal(typeName, Handler.LIST, null, roleArn, region, accountId,
                request -> CfnHandlerRequests.modelled(request.identifier(), resourceModel));
    }

    /** The values a request's properties take. */
    @FunctionalInterface
    private interface PropertyValues {
        Map<String, String> of(HandlerRequest request);
    }

    /**
     * {@code desiredState} is what a create makes, whose tags and other values the call's condition keys read, or null
     * for a handler given the identifier alone.
     */
    private Optional<Refusal> refusal(String typeName, Handler handler, JsonNode desiredState, String roleArn,
                                      String region, String accountId, PropertyValues values) {
        if (!enforcement.enforces()) {
            return Optional.empty();
        }
        HandlerRequest request = CfnHandlerRequests.of(typeName, handler).orElse(null);
        if (request == null) {
            return Optional.empty();
        }
        Map<String, String> given = values.of(request);
        ObjectNode body = CfnHandlerRequests.body(request.members(), request.conditions(),
                property -> given.get(property) == null ? null
                        : JsonNodeFactory.instance.stringNode(given.get(property)),
                CfnPropertyValues.given(desiredState, UnaryOperator.identity()));
        CfnHandlerRequests.addBucketRegion(body, request.call(), region);
        SentRequest sent = SentRequest.json(body);
        Map<String, String> tags = desiredState == null
                || IamConditionContextResolver.taggingActions(request.call()).isEmpty() ? Map.of()
                : CfnHandlerRequests.tags(typeName, desiredState);
        boolean asRole = roleArn != null && !roleArn.isBlank();
        Optional<String> refused = roleAccess.requestRefusalAs(request.call(), sent, AwsRegions.partitionFor(region),
                region, accountId, (check, context) -> {
                    Map<String, List<String>> keys = new HashMap<>(context);
                    keys.putAll(IamConditionContextResolver.requestTagKeys(check.action(), tags));
                    return asRole ? roleAccess.refusal(roleArn, check.action(), check.resource(), region, keys,
                                    sent.body()).map(message -> asSession(roleArn, message))
                            : enforcement.serviceRequestRefusal(check.action(), check.resource(), keys);
                }, asRole ? roleAccess.heldDecision(roleArn) : HeldDecision.unlessUnusable(held ->
                        enforcement.serviceRequestRefusal(held.use().action(), held.target(), held.context())));
        refused.ifPresent(message -> LOG.infov("IAM enforcement DENY: Cloud Control {0} handler of {1}: {2}",
                handler, typeName, message));
        return refused.map(message -> new Refusal(request, message));
    }

    /** {@code message}, the refusal of a call as {@code roleArn}, naming the session Cloud Control makes it under. */
    private static String asSession(String roleArn, String message) {
        return CloudControlHandlerRefusals.sessionName().map(session -> AccessDeniedMessages.withCaller(message,
                RoleResourceAccessAuthorizer.sessionArn(roleArn) + "/" + session)).orElse(message);
    }
}
