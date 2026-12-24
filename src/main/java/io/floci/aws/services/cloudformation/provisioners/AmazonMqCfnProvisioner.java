package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.ApiShapeConverter;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.amazonmq.AmazonMqConfigurationService;
import io.floci.aws.services.amazonmq.AmazonMqResourceType;
import io.floci.aws.services.amazonmq.AmazonMqService;
import io.floci.aws.services.amazonmq.AmazonMqService.BrokerSettings;
import io.floci.aws.services.amazonmq.CreateBrokerParams;
import io.floci.aws.services.amazonmq.model.Broker;
import io.floci.aws.services.amazonmq.model.BrokerInstance;
import io.floci.aws.services.amazonmq.model.BrokerState;
import io.floci.aws.services.amazonmq.model.ConfigurationState.Configuration;
import io.floci.aws.services.amazonmq.model.ConfigurationState.Revision;
import io.floci.aws.services.amazonmq.model.MqUser;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.core.type.TypeReference;
import tools.jackson.databind.JsonNode;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Provisions Amazon MQ brokers and configurations. A broker is there once its container answers. The administrator in
 * {@code Users} is made with it, and an update leaves it: "one and only one administrative user is accepted and
 * created when a broker is first provisioned"
 * (https://docs.aws.amazon.com/AWSCloudFormation/latest/TemplateReference/aws-resource-amazonmq-broker.html).
 */
@ApplicationScoped
public class AmazonMqCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String BROKER = "AWS::AmazonMQ::Broker";
    private static final String CONFIGURATION = "AWS::AmazonMQ::Configuration";
    private static final Duration STARTUP = Duration.ofMinutes(30);

    private final AmazonMqService brokers;
    private final AmazonMqConfigurationService configurations;

    @Inject
    public AmazonMqCfnProvisioner(AmazonMqService brokers, AmazonMqConfigurationService configurations) {
        this.brokers = brokers;
        this.configurations = configurations;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(BROKER, CONFIGURATION);
    }

    @Override
    public Map<String, Set<String>> listAttributes() {
        return Map.of(BROKER, Set.of("AmqpEndpoints", "ConsoleURLs", "IpAddresses", "MqttEndpoints",
                "OpenWireEndpoints", "StompEndpoints", "WssEndpoints"));
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        Map<String, String> tags = ctx.resolveTags(props, "Tags");
        switch (r.getResourceType()) {
            case BROKER -> broker(r, values, tags, creates, ctx);
            case CONFIGURATION -> configuration(r, values, tags, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, tags, digest);
    }

    private void broker(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                        ProvisionContext ctx) {
        requireConfiguration(values);
        if (creates) {
            r.setPhysicalId(createBroker(values, tags).getBrokerId());
            awaitRunning(r.getPhysicalId());
        } else {
            String id = r.getPhysicalId();
            change(r, brokers.describeBroker(id).getBrokerArn(), tags, ctx, () -> brokers.updateBroker(id,
                    new BrokerSettings(text(values, "EngineVersion"), text(values, "HostInstanceType"),
                            flag(values, "AutoMinorVersionUpgrade"), texts(values, "SecurityGroups"),
                            members(values, "Logs"), members(values, "MaintenanceWindowStartTime"),
                            members(values, "Configuration"))));
        }
        publish(r, brokers.describeBroker(r.getPhysicalId()));
    }

    private Broker createBroker(JsonNode values, Map<String, String> tags) {
        String name = text(values, "BrokerName");
        // "Set to true by default, if no value is specified."
        boolean upgrades = Objects.requireNonNullElse(flag(values, "AutoMinorVersionUpgrade"), true);
        CreateBrokerParams request = new CreateBrokerParams(name, text(values, "EngineType"),
                text(values, "EngineVersion"), text(values, "DeploymentMode"), text(values, "HostInstanceType"),
                Boolean.TRUE.equals(flag(values, "PubliclyAccessible")), upgrades, users(values), tags,
                texts(values, "SecurityGroups"), texts(values, "SubnetIds"), members(values, "Logs"),
                members(values, "MaintenanceWindowStartTime"), text(values, "StorageType"),
                text(values, "AuthenticationStrategy"), members(values, "EncryptionOptions"),
                members(values, "Configuration"));
        try {
            return brokers.createBroker(request);
        } catch (AwsException refused) {
            if ("ConflictException".equals(refused.getErrorCode())) {
                throw CfnExceptions.alreadyExists(BROKER, name);
            }
            if ("InternalServerErrorException".equals(refused.getErrorCode())) {
                // The broker of a container that did not start is kept, and would hold the name of the next try.
                brokers.listBrokers().stream().filter(broker -> name.equals(broker.getBrokerName())
                                && broker.getBrokerState() == BrokerState.CREATION_FAILED)
                        .forEach(broker -> brokers.deleteBroker(broker.getBrokerId()));
            }
            throw refused;
        }
    }

    private static List<MqUser> users(JsonNode values) {
        return values.path("Users").valueStream().map(user -> new MqUser(text(user, "Username"),
                text(user, "Password"), Boolean.TRUE.equals(flag(user, "ConsoleAccess")), texts(user, "Groups")))
                .toList();
    }

    /** A configuration a template names has to be there, with its revision when that is named too. */
    private void requireConfiguration(JsonNode values) {
        JsonNode wanted = values.path("Configuration");
        if (wanted.isObject()) {
            configurations.describe(text(wanted, "Id"));
            if (wanted.hasNonNull("Revision")) {
                configurations.revision(text(wanted, "Id"), text(wanted, "Revision"));
            }
        }
    }

    /** The structure {@code name} of {@code values} with the names the API has for its members, null without one. */
    private static Map<String, Object> members(JsonNode values, String name) {
        return values.path(name).isObject() ? MAPPER.convertValue(
                ApiShapeConverter.convert(values.get(name), ApiShapeConverter.OMIT_NULL_PROPERTIES),
                new TypeReference<Map<String, Object>>() {}) : null;
    }

    private void awaitRunning(String id) {
        Instant deadline = Instant.now().plus(STARTUP);
        BrokerState state = brokers.describeBroker(id).getBrokerState();
        while (state != BrokerState.RUNNING) {
            if (state == BrokerState.CREATION_FAILED || Instant.now().isAfter(deadline)) {
                throw new AwsException("NotStabilized", "The broker " + id + " did not start: it is " + state + ".",
                        400);
            }
            try {
                Thread.sleep(200);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("Interrupted waiting for the broker " + id, e);
            }
            state = brokers.describeBroker(id).getBrokerState();
        }
    }

    private static void publish(StackResource r, Broker broker) {
        r.getAttributes().put("Id", broker.getBrokerId());
        r.getAttributes().put("Arn", broker.getBrokerArn());
        r.getAttributes().put("EngineVersionCurrent", broker.getEngineVersion());
        r.getAttributes().put("AmqpEndpoints", String.join(",", broker.getBrokerInstances().stream()
                .flatMap(instance -> instance.getEndpoints().stream()).toList()));
        r.getAttributes().put("ConsoleURLs", String.join(",", broker.getBrokerInstances().stream()
                .map(BrokerInstance::getConsoleURL).toList()));
        // A RabbitMQ broker has neither the other protocols nor an address of its own.
        r.getAttributes().put("IpAddresses", "");
        r.getAttributes().put("MqttEndpoints", "");
        r.getAttributes().put("OpenWireEndpoints", "");
        r.getAttributes().put("StompEndpoints", "");
        r.getAttributes().put("WssEndpoints", "");
        Map<String, Object> configuration = broker.getConfiguration() == null ? Map.of() : broker.getConfiguration();
        r.getAttributes().put("ConfigurationId", Objects.toString(configuration.get("id"), ""));
        r.getAttributes().put("ConfigurationRevision", Objects.toString(configuration.get("revision"), ""));
    }

    private void configuration(StackResource r, JsonNode values, Map<String, String> tags, boolean creates,
                               ProvisionContext ctx) {
        if (creates) {
            r.setPhysicalId(configurations.create(new AmazonMqConfigurationService.Create(text(values, "Name"),
                    text(values, "EngineType"), text(values, "EngineVersion"),
                    text(values, "AuthenticationStrategy"), tags), arn -> { }).id());
            revise(r.getPhysicalId(), values);
        } else {
            change(r, configurations.describe(r.getPhysicalId()).arn(), tags, ctx,
                    () -> revise(r.getPhysicalId(), values));
        }
        Configuration configuration = configurations.describe(r.getPhysicalId());
        r.getAttributes().put("Id", configuration.id());
        r.getAttributes().put("Arn", configuration.arn());
        r.getAttributes().put("Revision", String.valueOf(configuration.latest().revision()));
    }

    /** Appends a revision when the template has other data than the last one, or another description of it. */
    private void revise(String id, JsonNode values) {
        String data = text(values, "Data");
        Revision held = configurations.describe(id).latest();
        String description = Objects.requireNonNullElse(text(values, "Description"), held.description());
        if (data != null && !(data.trim().equals(held.data()) && description.equals(held.description()))) {
            configurations.update(id, data, description);
        }
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return BROKER.equals(resourceType) ? brokers.brokerSettings(physicalId) : configurations.describe(physicalId);
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        if (BROKER.equals(resourceType)) {
            brokers.putBrokerSettings(physicalId, MAPPER.convertValue(held, BrokerSettings.class));
        } else {
            configurations.restore(MAPPER.convertValue(held, Configuration.class));
        }
    }

    private static String idOf(String arn) {
        return AwsArnUtils.parse(arn).resourceId();
    }

    private static boolean isBroker(String arn) {
        return AwsArnUtils.parse(arn).resource().startsWith(AmazonMqResourceType.BROKER.prefix());
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return isBroker(arn) ? brokers.storedTags(arn) : configurations.describe(idOf(arn)).tags();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
        Map<String, String> merged = new HashMap<>(heldTags(arn, region));
        merged.putAll(tags);
        putTags(arn, merged);
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
        Map<String, String> left = new HashMap<>(heldTags(arn, region));
        left.keySet().removeAll(Set.copyOf(keys));
        putTags(arn, left);
    }

    private void putTags(String arn, Map<String, String> tags) {
        if (isBroker(arn)) {
            brokers.putBrokerTags(idOf(arn), tags);
        } else {
            configurations.putTags(idOf(arn), tags);
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        CfnDeletes.safeDelete(resourceType, physicalId, () -> {
            if (BROKER.equals(resourceType)) {
                brokers.deleteBroker(physicalId);
            } else {
                configurations.delete(physicalId);
            }
        }, "NotFoundException");
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
