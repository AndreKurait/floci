package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.kinesis.KinesisService;
import io.floci.aws.services.kinesis.model.KinesisConsumer;
import io.floci.aws.testing.StorageFactories;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.json;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.provisionUpdate;
import static io.floci.aws.services.cloudformation.provisioners.ProvisionContexts.standalone;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** {@code AWS::Kinesis::StreamConsumer} over a Kinesis service in memory. */
class KinesisStreamConsumerCfnProvisionerTest {

    private static final String TYPE = "AWS::Kinesis::StreamConsumer";
    private static final String REGION = "us-east-1";
    private static final String STREAM = "arn:aws:kinesis:us-east-1:000000000000:stream/orders";
    private static final String READER = "{'ConsumerName':'reader','StreamARN':'" + STREAM
            + "','Tags':[{'Key':'team','Value':'one'}]}";

    @TempDir
    Path directory;

    private StorageFactory storage;
    private KinesisService kinesis;
    private KinesisStreamConsumerCfnProvisioner provisioner;

    @BeforeEach
    void openStream() {
        storage = StorageFactories.open(StorageFactories.config(directory, "000000000000"), "memory");
        kinesis = new KinesisService(storage, new RegionResolver(REGION, "000000000000"));
        kinesis.createStream("orders", 1, REGION);
        provisioner = new KinesisStreamConsumerCfnProvisioner(kinesis);
    }

    @AfterEach
    void closeStorage() {
        storage.shutdownAll();
    }

    @Test
    void aConsumerIsRegisteredAndDeregistered() {
        StackResource resource = created(READER);

        KinesisConsumer consumer = only();
        assertEquals("reader", consumer.getConsumerName());
        assertEquals(Map.of("team", "one"), consumer.getTags());
        assertEquals(consumer.getConsumerArn(), resource.getPhysicalId());
        assertEquals(Map.of("ConsumerARN", consumer.getConsumerArn(), "ConsumerName", "reader", "ConsumerStatus",
                "ACTIVE", "ConsumerCreationTimestamp", consumer.getConsumerCreationTimestamp().toString(),
                "StreamARN", STREAM), resource.getAttributes());

        provisioner.delete(TYPE, resource.getPhysicalId(), REGION);
        assertEquals(List.of(), kinesis.listStreamConsumers(STREAM, REGION));
        provisioner.delete(TYPE, resource.getPhysicalId(), REGION);
        provisioner.delete(TYPE, "Resource-0a1b2c3d", REGION);
    }

    @Test
    void aConsumerDeletedWithItsStreamIsDeleted() {
        StackResource resource = created(READER);
        kinesis.deleteStream("orders", REGION);

        provisioner.delete(TYPE, resource.getPhysicalId(), REGION);
    }

    @Test
    void anotherNameReplacesTheConsumerAndTheSamePropertiesKeepIt() {
        StackResource resource = created(READER);
        String first = resource.getPhysicalId();
        assertEquals(first, updated(resource, READER, READER).getPhysicalId());

        StackResource replaced = updated(resource, READER, READER.replace("reader", "other"));
        assertEquals("other", replaced.getAttributes().get("ConsumerName"));
        assertEquals(2, kinesis.listStreamConsumers(STREAM, REGION).size());
        assertTrue(provisioner.rollbackUpdate(replaced));
        assertEquals(first, only().getConsumerArn());
        assertEquals(first, replaced.getPhysicalId());

        provisioner.completeUpdate(updated(replaced, READER, READER.replace("reader", "third")));
        assertEquals("third", only().getConsumerName());
    }

    /** A name is unique in its stream, and the replacement is registered before the old consumer goes. */
    @Test
    void otherTagsNeedAnotherName() {
        StackResource resource = created(READER);

        StackResource failed = updated(resource, READER, READER.replace("one", "two"));

        assertEquals("CREATE_FAILED", failed.getStatus());
        assertTrue(failed.getStatusReason().contains("already exists"), failed.getStatusReason());
        assertEquals(Map.of("team", "one"), only().getTags());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            {'StreamARN':'arn:aws:kinesis:us-east-1:000000000000:stream/orders'} | InvalidArgumentException
            {'ConsumerName':'a'} | InvalidArgumentException
            {'ConsumerName':'no spaces','StreamARN':'arn:aws:kinesis:us-east-1:000000000000:stream/orders'} | InvalidArgumentException
            {'ConsumerName':'a','StreamARN':'arn:aws:kinesis:us-east-1:000000000000:stream/none'} | ResourceNotFoundException
            {'ConsumerName':'a','StreamARN':'arn:aws:kinesis:us-east-1:111111111111:stream/orders'} | ResourceNotFoundException
            {'ConsumerName':'taken','StreamARN':'arn:aws:kinesis:us-east-1:000000000000:stream/orders'} | AlreadyExists
            """)
    void whatKinesisRefusesRegistersNothing(String properties, String code) {
        kinesis.registerStreamConsumer(STREAM, "taken", REGION);

        AwsException refused = assertThrows(AwsException.class, () -> created(properties));

        assertEquals(code, refused.getErrorCode());
        assertEquals("taken", only().getConsumerName());
    }

    private KinesisConsumer only() {
        List<KinesisConsumer> consumers = kinesis.listStreamConsumers(STREAM, REGION);
        assertEquals(1, consumers.size());
        return consumers.getFirst();
    }

    private StackResource created(String properties) {
        StackResource resource = ProvisionContexts.resource(TYPE, "Resource");
        provisioner.provision(resource, props(properties), standalone(null, null));
        return resource;
    }

    private StackResource updated(StackResource resource, String before, String after) {
        return provisionUpdate(provisioner, resource, props(after),
                standalone(resource.getPhysicalId(), props(before)));
    }

    private static JsonNode props(String properties) {
        return json(properties.replace('\'', '"'));
    }
}
