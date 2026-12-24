package io.floci.aws.services.cognito;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.CidrCanonicalizer;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.services.cognito.model.RiskConfiguration;
import io.floci.aws.services.cognito.model.UserPool;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.List;
import java.util.Map;

/**
 * The risk configuration of threat protection, of a user pool and of an app client that has its own. Floci evaluates no
 * risk, so of its settings only the "always block" addresses act ({@link CognitoClientAddress}).
 */
@ApplicationScoped
public class CognitoRiskConfigurationService {

    private static final String EXCEPTIONS = "RiskExceptionConfiguration";
    private static final List<String> SETTINGS = List.of("CompromisedCredentialsRiskConfiguration",
            "AccountTakeoverRiskConfiguration", EXCEPTIONS);

    private final CognitoService cognito;
    private final ObjectMapper mapper;
    private final Clock clock;

    @Inject
    public CognitoRiskConfigurationService(CognitoService cognito, ObjectMapper mapper, Clock clock) {
        this.cognito = cognito;
        this.mapper = mapper;
        this.clock = clock;
    }

    /** SetRiskConfiguration, which resets what the ids name when it has no other member. */
    public ObjectNode set(JsonNode request) {
        CognitoRequestShapes.check("SetRiskConfiguration", request);
        String poolId = JsonNodes.asText(request.path("UserPoolId"));
        String clientId = JsonNodes.asText(request.path("ClientId"), null);
        UserPool pool = cognito.describeUserPool(poolId);
        CognitoService.requireThreatProtection(pool);
        ObjectNode settings = mapper.createObjectNode();
        for (String name : SETTINGS) {
            if (request.hasNonNull(name)) {
                settings.set(name, request.get(name));
            }
        }
        requireRanges(settings.path(EXCEPTIONS), "BlockedIPRangeList");
        requireRanges(settings.path(EXCEPTIONS), "SkippedIPRangeList");
        JsonNode sender = settings.path("AccountTakeoverRiskConfiguration").path("NotifyConfiguration")
                .path("SourceArn");
        if (!sender.isMissingNode()) {
            cognito.requireSesIdentity("NotifyConfiguration", JsonNodes.asText(sender), pool.getArn());
        }
        RiskConfiguration configuration = settings.isEmpty() ? null : new RiskConfiguration(
                mapper.convertValue(settings, new TypeReference<Map<String, Object>>() { }),
                clock.instant().getEpochSecond());
        put(poolId, clientId, configuration);
        return response(poolId, clientId, configuration);
    }

    private static void requireRanges(JsonNode exceptions, String name) {
        for (JsonNode range : exceptions.path(name)) {
            if (CidrCanonicalizer.canonicalize(JsonNodes.asText(range)).isEmpty()) {
                throw new AwsException("InvalidParameterException",
                        name + " must hold IP address ranges in CIDR notation: " + JsonNodes.asText(range), 400);
            }
        }
    }

    /** DescribeRiskConfiguration: what the ids name was given, and the ids alone when that is nothing. */
    public ObjectNode describe(JsonNode request) {
        CognitoRequestShapes.check("DescribeRiskConfiguration", request);
        String poolId = JsonNodes.asText(request.path("UserPoolId"));
        String clientId = JsonNodes.asText(request.path("ClientId"), null);
        CognitoService.requireThreatProtection(cognito.describeUserPool(poolId));
        return response(poolId, clientId, find(poolId, clientId));
    }

    /** What the app client was given or, with a null {@code clientId}, the user pool; null for nothing. */
    public RiskConfiguration find(String poolId, String clientId) {
        return clientId == null ? cognito.describeUserPool(poolId).getRiskConfiguration()
                : cognito.describeUserPoolClient(poolId, clientId).getRiskConfiguration();
    }

    /** Gives the app client or the user pool {@code configuration} as {@link #find} answered it, null for none. */
    public void put(String poolId, String clientId, RiskConfiguration configuration) {
        if (clientId == null) {
            cognito.changeUserPool(poolId, pool -> pool.setRiskConfiguration(configuration));
        } else {
            cognito.changeUserPoolClient(poolId, clientId, client -> client.setRiskConfiguration(configuration));
        }
    }

    private ObjectNode response(String poolId, String clientId, RiskConfiguration configuration) {
        ObjectNode response = mapper.createObjectNode();
        ObjectNode risk = response.putObject("RiskConfiguration").put("UserPoolId", poolId);
        if (clientId != null) {
            risk.put("ClientId", clientId);
        }
        if (configuration != null) {
            configuration.settings().forEach((name, value) -> risk.set(name, mapper.valueToTree(value)));
            risk.put("LastModifiedDate", configuration.lastModifiedDate());
        }
        return response;
    }
}
