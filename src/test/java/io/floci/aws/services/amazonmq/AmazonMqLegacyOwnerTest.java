package io.floci.aws.services.amazonmq;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.amazonmq.container.RabbitMqManager;
import io.floci.aws.services.amazonmq.model.Broker;
import io.floci.aws.testing.LegacyOwnerContract;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** Amazon MQ brokers saved before stores kept accounts apart. */
class AmazonMqLegacyOwnerTest extends LegacyOwnerContract {

    private static final String BROKERS = "amazonmq-brokers.json";

    private AmazonMqService service;

    @AfterEach
    void stopPoller() {
        if (service != null) {
            service.shutdown();
        }
    }

    @Override
    protected List<Saved> saved() {
        return List.of(Saved.byArn(BROKERS, REGION + "::b-1", "mq", "broker:orders:b-1",
                AmazonMqLegacyOwnerTest::broker));
    }

    @Override
    protected void start(StorageFactory stores) {
        stopPoller();
        EmulatorConfig config = mock(EmulatorConfig.class, RETURNS_DEEP_STUBS);
        when(config.services().amazonmq().mock()).thenReturn(true);
        service = new AmazonMqService(stores, config, regions, mock(RabbitMqManager.class));
        service.init();
    }

    /** Saved before keys had a Region as well: it moves to its account, then onto the key of its Region. */
    @Test
    void aBrokerKeyedByItsIdGoesToTheAccountItsArnNamesUnderTheKeyOfItsRegion() {
        raw(BROKERS).put("b-1", broker("arn:aws:mq:eu-west-1:" + OWNER + ":broker:orders:b-1"));

        start();

        assertEquals(Set.of(OWNER + "/eu-west-1::b-1"), raw(BROKERS).keys());
    }

    @Test
    void aBrokerWithoutAnArnGoesToTheAccountItWasMadeIn() {
        Broker broker = broker(null);
        broker.setAccountId(OWNER);
        raw(BROKERS).put(REGION + "::b-1", broker);

        start();

        assertEquals(Set.of(OWNER + "/" + REGION + "::b-1"), raw(BROKERS).keys());
    }

    private static Broker broker(String arn) {
        return new Broker("b-1", arn, "orders", "RABBITMQ", "3.13", "SINGLE_INSTANCE", "mq.t3.micro");
    }
}
