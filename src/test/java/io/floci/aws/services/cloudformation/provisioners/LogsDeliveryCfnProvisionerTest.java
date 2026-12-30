package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudwatch.logs.CloudWatchLogsDeliveryService;
import io.floci.aws.services.cloudwatch.logs.model.Delivery;
import io.floci.aws.services.cloudwatch.logs.model.DeliverySource;
import io.floci.aws.testing.AwsRefusals;
import io.floci.aws.testing.InMemoryStorageFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The three types of a vended log delivery against a real in-memory delivery service. */
class LogsDeliveryCfnProvisionerTest {

    private static final String ACCOUNT = "000000000000";
    private static final String REGION = "us-east-1";
    private static final String SOURCE = "AWS::Logs::DeliverySource";
    private static final String DESTINATION = "AWS::Logs::DeliveryDestination";
    private static final String DELIVERY = "AWS::Logs::Delivery";
    private static final String ARN = "arn:aws:logs:us-east-1:000000000000:";
    private static final String BUS = "arn:aws:events:us-east-1:000000000000:event-bus/";

    private final CloudWatchLogsDeliveryService deliveries = new CloudWatchLogsDeliveryService(
            new InMemoryStorageFactory(ACCOUNT), new RegionResolver(REGION, ACCOUNT));
    private final LogsDeliveryCfnProvisioner provisioner = new LogsDeliveryCfnProvisioner(deliveries);

    /** The properties {@code json} with the tag {@code key} beside them. */
    private static ObjectNode tagged(String json, String key) {
        ObjectNode props = (ObjectNode) ProvisionContexts.json(json);
        props.putArray("Tags").addObject().put("Key", key).put("Value", "v");
        return props;
    }

    private static ObjectNode source(String name) {
        return tagged("""
                {"Name":"%s","ResourceArn":"%sorders","LogType":"ERROR_LOGS",
                 "DeliverySourceConfiguration":{"Level":"one"}}""".formatted(name, BUS), "old");
    }

    private static ObjectNode destination(String name) {
        return tagged("""
                {"Name":"%s","OutputFormat":"json","DestinationResourceArn":"%slog-group:/orders"}"""
                .formatted(name, ARN), "old");
    }

    private static ObjectNode delivery(String settings) {
        return tagged("""
                {"DeliverySourceName":"bus","DeliveryDestinationArn":"%sdelivery-destination:group"%s}"""
                .formatted(ARN, settings), "old");
    }

    /** A source {@code bus}, a destination {@code group} or the delivery between the two. */
    private static ObjectNode required(String type) {
        return switch (type) {
            case SOURCE -> source("bus");
            case DESTINATION -> destination("group");
            default -> delivery("");
        };
    }

    private StackResource create(String type, JsonNode props) {
        return ProvisionContexts.provisionCreate(provisioner, type, props.toString());
    }

    private StackResource update(StackResource previous, JsonNode before, JsonNode after) {
        StackResource updated = ProvisionContexts.updated(provisioner, previous, before, after);
        assertEquals("CREATE_COMPLETE", updated.getStatus(), updated.getStatusReason());
        return updated;
    }

    private Map<String, String> tags(StackResource resource) {
        return deliveries.listTags(resource.getAttributes().get("Arn"), REGION);
    }

    @Test
    void theRefAndTheAttributesAreThoseOfTheService() {
        StackResource source = create(SOURCE, source("bus"));
        assertEquals("bus", source.getPhysicalId());
        assertEquals(Map.of("Arn", ARN + "delivery-source:bus", "ResourceArns", "[\"" + BUS + "orders\"]", "Service",
                "events"), source.getAttributes());
        assertEquals(ProvisionContexts.json("[\"" + BUS + "orders\"]"), provisioner.attributeValue(SOURCE,
                "ResourceArns", source.getAttributes().get("ResourceArns")));

        StackResource destination = create(DESTINATION, destination("group"));
        assertEquals("group", destination.getPhysicalId());
        assertEquals(Map.of("Arn", ARN + "delivery-destination:group"), destination.getAttributes());

        StackResource delivery = create(DELIVERY, delivery(""));
        String id = delivery.getPhysicalId();
        assertEquals(Map.of("DeliveryId", id, "Arn", ARN + "delivery:" + id, "DeliveryDestinationType", "CWL"),
                delivery.getAttributes());
        for (StackResource resource : List.of(source, destination, delivery)) {
            assertEquals(Map.of("old", "v"), tags(resource));
        }

        for (StackResource resource : List.of(delivery, destination, source)) {
            provisioner.delete(resource, REGION);
            provisioner.delete(resource, REGION);
        }
        assertEquals(List.of(), deliveries.describeDeliverySources(null, null, null, REGION).items());
        assertEquals(List.of(), deliveries.describeDeliveryDestinations(null, null, null, REGION).items());
        assertEquals(List.of(), deliveries.describeDeliveries(null, null, null, REGION).items());
    }

    @ParameterizedTest
    @CsvSource({SOURCE + ", Name", DESTINATION + ", Name", DELIVERY + ", DeliverySourceName",
            DELIVERY + ", DeliveryDestinationArn"})
    void aRequiredPropertyIsRefusedByName(String type, String required) {
        ObjectNode props = required(type);
        props.remove(required);

        AwsRefusals.assertRefused("InvalidRequest", "Model validation failed (#: required key [" + required
                + "] not found)", () -> create(type, props));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            SOURCE + " | Service | \"mine\"",
            SOURCE + " | ResourceArns | [\"arn:aws:events:us-east-1:000000000000:event-bus/mine\"]",
            SOURCE + " | Arn | \"arn:aws:logs:us-east-1:000000000000:mine\"",
            SOURCE + " | Status | \"mine\"",
            SOURCE + " | StatusReason | \"mine\"",
            DESTINATION + " | Arn | \"arn:aws:logs:us-east-1:000000000000:mine\"",
            DELIVERY + " | DeliveryId | \"mine\"",
            DELIVERY + " | Arn | \"arn:aws:logs:us-east-1:000000000000:mine\"",
            DELIVERY + " | DeliveryDestinationType | \"S3\""})
    void aTemplateThatSetsAReadOnlyPropertyMakesNothing(String type, String property, String value) {
        if (DELIVERY.equals(type)) {
            create(SOURCE, source("bus"));
            create(DESTINATION, destination("group"));
        }
        ObjectNode props = required(type);
        props.set(property, ProvisionContexts.json(value));

        AwsRefusals.assertRefused("InvalidRequest",
                property + " is a ReadOnly property which cannot be specified in the template",
                () -> create(type, props));
        assertEquals(List.of(), deliveries.describeDeliveries(null, null, null, REGION).items());
        if (!DELIVERY.equals(type)) {
            assertEquals(List.of(), deliveries.describeDeliverySources(null, null, null, REGION).items());
            assertEquals(List.of(), deliveries.describeDeliveryDestinations(null, null, null, REGION).items());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {SOURCE, DESTINATION})
    void aCreateRefusesTheNameThatIsTaken(String type) {
        create(type, SOURCE.equals(type) ? source("taken") : destination("taken"));

        ObjectNode again = SOURCE.equals(type) ? source("taken").put("LogType", "INFO_LOGS")
                : destination("taken").put("OutputFormat", "plain");
        AwsRefusals.assertRefused("AlreadyExists", "Resource of type '" + type
                + "' with identifier 'taken' already exists.", () -> create(type, again));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aSourceChangesInPlaceAndARollbackPutsItBack(boolean committed) {
        StackResource created = create(SOURCE, source("bus"));
        deliveries.tag(ARN + "delivery-source:bus", Map.of("outside", "v"), REGION);

        StackResource updated = update(created, source("bus"), tagged("""
                {"Name":"bus","ResourceArn":"arn:aws:bedrock:us-east-1:000000000000:knowledge-base/K",
                 "LogType":"APPLICATION_LOGS"}""", "new"));
        assertEquals("bedrock", updated.getAttributes().get("Service"));
        ProvisionContexts.settle(provisioner, updated, committed);

        DeliverySource held = deliveries.getDeliverySource("bus", REGION);
        assertEquals(committed ? "APPLICATION_LOGS" : "ERROR_LOGS", held.getLogType());
        assertEquals(committed ? Map.of() : Map.of("Level", "one"), held.getDeliverySourceConfiguration());
        assertEquals(committed ? "bedrock" : "events", held.getService());
        assertEquals(held.getService(), updated.getAttributes().get("Service"));
        assertEquals(Map.of("outside", "v", committed ? "new" : "old", "v"), tags(updated));
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void theTagsOfADestinationChangeInPlaceAndARollbackPutsThemBack(boolean committed) {
        StackResource created = create(DESTINATION, destination("group"));

        StackResource updated = update(created, destination("group"),
                (ObjectNode) destination("group").set("Tags", ProvisionContexts.json("[]")));
        assertEquals(Map.of(), tags(updated));
        ProvisionContexts.settle(provisioner, updated, committed);

        assertEquals(committed ? Map.of() : Map.of("old", "v"), tags(updated));
    }

    /** UpdateDeliveryConfiguration leaves what it isn't given, so the suffix the template drops stays. */
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void aDeliveryKeepsTheSettingATemplateDropsAndARollbackPutsTheRestBack(boolean committed) {
        create(SOURCE, source("bus").put("LogType", "OTHER"));
        create(DESTINATION, destination("group"));
        ObjectNode before = delivery(",\"RecordFields\":[\"event_id\",\"details\"],\"S3SuffixPath\":\"{yyyy}/\"");
        StackResource created = create(DELIVERY, before);

        StackResource updated = update(created, before, delivery(
                ",\"RecordFields\":[\"event_id\"],\"FieldDelimiter\":\",\",\"S3EnableHiveCompatiblePath\":true"));
        assertEquals("event_id|,|true|{yyyy}/", settings(updated));
        ProvisionContexts.settle(provisioner, updated, committed);

        assertEquals(created.getPhysicalId(), updated.getPhysicalId());
        assertEquals(committed ? "event_id|,|true|{yyyy}/" : "event_id+details|null|null|{yyyy}/", settings(updated));
    }

    private String settings(StackResource resource) {
        Delivery held = deliveries.getDelivery(resource.getPhysicalId(), REGION);
        return String.join("+", held.getRecordFields()) + "|" + held.getFieldDelimiter() + "|"
                + held.getEnableHiveCompatiblePath() + "|" + held.getSuffixPath();
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void anotherNameMakesAnotherSource(boolean committed) {
        StackResource created = create(SOURCE, source("bus"));

        StackResource updated = update(created, source("bus"), source("other"));
        assertEquals("other", updated.getPhysicalId());
        ProvisionContexts.settle(provisioner, updated, committed);

        assertEquals(List.of(committed ? "other" : "bus"),
                deliveries.describeDeliverySources(null, null, null, REGION).items().stream()
                        .map(DeliverySource::getName).toList());
        assertEquals(committed ? "other" : "bus", updated.getPhysicalId());
    }

    @ParameterizedTest
    @ValueSource(strings = {SOURCE, DESTINATION, DELIVERY})
    void whatWasDeletedOutsideTheStackIsNotFound(String type) {
        StackResource source = create(SOURCE, source("bus"));
        StackResource destination = create(DESTINATION, destination("group"));
        StackResource delivery = create(DELIVERY, delivery(""));
        provisioner.delete(delivery, REGION);
        provisioner.delete(destination, REGION);
        provisioner.delete(source, REGION);
        StackResource gone = SOURCE.equals(type) ? source : DESTINATION.equals(type) ? destination : delivery;
        ObjectNode props = required(type);

        StackResource updated = ProvisionContexts.updated(provisioner, gone, props, props);

        assertEquals("Resource of type '" + type + "' with identifier '" + gone.getPhysicalId() + "' was not found.",
                updated.getStatusReason());
    }

    /** The schema asks for a log type only where the resource sends several. */
    @Test
    void aSourceWithoutALogTypeCanBeDelivered() {
        ObjectNode untyped = source("bus");
        untyped.remove("LogType");
        create(SOURCE, untyped);
        create(DESTINATION, destination("group"));

        StackResource delivery = create(DELIVERY, delivery(""));

        assertEquals("|null|null|null", settings(delivery));
    }

    @Test
    void aStubGetsASourceAndARollbackLeavesTheStub() {
        StackResource stub = ProvisionContexts.stub(SOURCE, "Resource");
        String id = stub.getPhysicalId();

        StackResource updated = update(stub, source("bus"), source("bus"));

        assertEquals("bus", updated.getPhysicalId());
        assertTrue(provisioner.rollbackUpdate(updated));
        assertEquals(id, updated.getPhysicalId());
        assertEquals(List.of(), deliveries.describeDeliverySources(null, null, null, REGION).items());
    }
}
