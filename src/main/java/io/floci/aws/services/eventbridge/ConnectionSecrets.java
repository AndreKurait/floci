package io.floci.aws.services.eventbridge;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.eventbridge.model.Connection;
import io.floci.aws.services.secretsmanager.SecretsManagerService;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.aws.services.secretsmanager.model.SecretVersion;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * The Secrets Manager secret of a connection, which EventBridge owns. It holds what the connection's requests sign in
 * with, and changes and goes with the connection.
 */
@ApplicationScoped
public class ConnectionSecrets {

    private static final Logger LOG = Logger.getLogger(ConnectionSecrets.class);
    private static final String OWNING_SERVICE = "events";
    private static final Pattern WORD_START = Pattern.compile("(?<=[a-z0-9])(?=[A-Z])");

    private final SecretsManagerService secrets;
    private final ObjectMapper mapper;

    @Inject
    public ConnectionSecrets(SecretsManagerService secrets, ObjectMapper mapper) {
        this.secrets = secrets;
        this.mapper = mapper;
    }

    /** The name of a secret for the connection {@code name}, {@code id} telling it from any other. */
    static String nameOf(String name, String id) {
        return SecretsManagerService.managedSecretName(OWNING_SERVICE, "connection/" + name + "/" + id);
    }

    /** The ARN of the secret of {@code connection}, null where it has none that takes a value: it needs a new one. */
    String usable(Connection connection, String region) {
        return find(connection.getSecretArn(), region).filter(secret -> secret.getDeletedDate() == null)
                .map(Secret::getArn).orElse(null);
    }

    /**
     * Makes the secret {@code secretName} with the parameters of {@code connection}, and gives its ARN. A key
     * EventBridge took and Secrets Manager can't use, one that isn't there or is disabled, is left out.
     */
    String create(String secretName, Connection connection, String region) {
        String key = connection.getKmsKeyIdentifier();
        try {
            return create(secretName, connection, key, region);
        } catch (AwsException e) {
            if (key == null) {
                throw e;
            }
            warnOfKey(connection, e);
            return create(secretName, connection, null, region);
        }
    }

    private String create(String secretName, Connection connection, String key, String region) {
        return secrets.createSecret(secretName, valueOf(connection), null, null, key, null, OWNING_SERVICE, region)
                .getArn();
    }

    /**
     * Gives the secret {@code secretArn} the key and the parameters of {@code connection}, where it has others. It
     * keeps its key where Secrets Manager can't use the connection's.
     */
    void update(String secretArn, Connection connection, String region) {
        String key = Objects.requireNonNullElse(connection.getKmsKeyIdentifier(), "");
        Runnable writeValue = () -> writeValue(secretArn, valueOf(connection), region);
        if (!key.equals(Objects.requireNonNullElse(secrets.describeSecret(secretArn, region).getKmsKeyId(), ""))) {
            try {
                secrets.updateManagedSecretKey(secretArn, key, region, writeValue);
                return;
            } catch (AwsException e) {
                warnOfKey(connection, e);
            }
        }
        writeValue.run();
    }

    private void writeValue(String secretArn, String value, String region) {
        if (!holds(secretArn, value, region)) {
            secrets.putSecretValue(secretArn, value, null, null, region, null);
        }
    }

    /** Whether the secret {@code secretArn} has the parameters of {@code connection} already. */
    boolean holdsValueOf(Connection connection, String secretArn, String region) {
        return holds(secretArn, valueOf(connection), region);
    }

    private boolean holds(String secretArn, String value, String region) {
        Secret secret = secrets.describeSecret(secretArn, region);
        SecretVersion current = secret.getVersions().get(secret.getCurrentVersionId());
        return current != null && value.equals(current.getSecretString());
    }

    private static void warnOfKey(Connection connection, AwsException refusal) {
        LOG.warnv("The secret of connection {0} does not get the key {1}: {2}", connection.getName(),
                connection.getKmsKeyIdentifier(), refusal.getMessage());
    }

    /**
     * Deletes the secret of a connection that is gone. One that can't be deleted, as it has replicas, stays: its owner
     * can still read it.
     */
    void delete(Connection connection, String region) {
        find(connection.getSecretArn(), region).ifPresent(secret -> {
            try {
                secrets.deleteSecret(secret.getArn(), null, true, region);
            } catch (AwsException e) {
                LOG.warnv("The secret {0} of the deleted connection {1} stays: {2}", secret.getArn(),
                        connection.getName(), e.getMessage());
            }
        });
    }

    /** The secret {@code secretArn}, unless there is none or it isn't EventBridge's. */
    private Optional<Secret> find(String secretArn, String region) {
        if (secretArn == null) {
            return Optional.empty();
        }
        try {
            return Optional.of(secrets.describeSecret(secretArn, region))
                    .filter(secret -> OWNING_SERVICE.equals(secret.getOwningService())
                            && secretArn.equals(secret.getArn()));
        } catch (AwsException e) {
            if ("ResourceNotFoundException".equals(e.getErrorCode())) {
                return Optional.empty();
            }
            throw e;
        }
    }

    /**
     * What the secret holds: the members of the connection's kind of authorization, and the HTTP parameters it adds to
     * a request, in snake case, as {@code {"api_key_name": "...", "api_key_value": "..."}}.
     */
    String valueOf(Connection connection) {
        ObjectNode value = mapper.createObjectNode();
        JsonNode parameters = parameters(connection);
        switch (connection.getAuthorizationType()) {
            case "API_KEY" -> addMembers(value, parameters.path("ApiKeyAuthParameters"));
            case "BASIC" -> addMembers(value, parameters.path("BasicAuthParameters"));
            case "OAUTH_CLIENT_CREDENTIALS" -> {
                JsonNode oauth = parameters.path("OAuthParameters");
                addMembers(value, oauth.path("ClientParameters"));
                addMembers(value, oauth instanceof ObjectNode members ? members.deepCopy().without("ClientParameters")
                        : oauth);
            }
            case null, default -> { }
        }
        if (parameters.path("InvocationHttpParameters") instanceof ObjectNode http && !http.isEmpty()) {
            value.set("invocation_http_parameters", inSnakeCase(http));
        }
        return value.toString();
    }

    private JsonNode parameters(Connection connection) {
        try {
            return connection.getAuthParameters() == null ? mapper.createObjectNode()
                    : mapper.readTree(connection.getAuthParameters());
        } catch (JacksonException e) {
            LOG.debugv(e, "The authorization parameters of connection {0} are not JSON", connection.getName());
            return mapper.createObjectNode();
        }
    }

    private void addMembers(ObjectNode value, JsonNode members) {
        for (String name : members.propertyNames()) {
            value.set(snakeCase(name), inSnakeCase(members.get(name)));
        }
    }

    private JsonNode inSnakeCase(JsonNode node) {
        if (node instanceof ObjectNode) {
            ObjectNode renamed = mapper.createObjectNode();
            addMembers(renamed, node);
            return renamed;
        }
        if (node instanceof ArrayNode items) {
            ArrayNode renamed = mapper.createArrayNode();
            items.forEach(item -> renamed.add(inSnakeCase(item)));
            return renamed;
        }
        return node;
    }

    private static String snakeCase(String member) {
        return WORD_START.matcher(member).replaceAll("_").toLowerCase(Locale.ROOT);
    }
}
