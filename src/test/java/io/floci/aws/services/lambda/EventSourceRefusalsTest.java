package io.floci.aws.services.lambda;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** The recorded refusals of an event source are found by the kind of the source and never read short. */
class EventSourceRefusalsTest {

    private static final String CLUSTER = "arn:aws-cn:kafka:cn-north-1:123456789012:cluster/orders/0-2";

    @Test
    void aRefusalNamesTheSourceTheRequestDoes() {
        AwsException refusal = EventSourceRefusals.of(CLUSTER).orElseThrow().exception(CLUSTER);

        assertEquals("InvalidParameterValueException", refusal.getErrorCode());
        assertEquals(400, refusal.getHttpStatus());
        assertTrue(refusal.getMessage().startsWith("Cannot access cluster " + CLUSTER + ". "), refusal.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "arn:aws:kafka:us-east-1:123456789012:vpc-connection/210987654321/orders/0-2",
            "arn:aws:rds:us-east-1:123456789012:db:orders",
            "arn:aws:sqs:us-east-1:123456789012:orders"
    })
    void aSourceOfAnotherKindHasNone(String source) {
        assertTrue(EventSourceRefusals.of(source).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"refusals\":[]}", "{\"refusals\":[{\"service\":\"mq\"}]}",
            "{\"refusals\":[{\"service\":\"mq\",\"actions\":[[\"mq:DescribeBroker\"],[]]}]}"})
    void aFileWithoutTheActionsOfARefusalIsRefused(String document) {
        assertThrows(IllegalStateException.class,
                () -> EventSourceRefusals.parse(JacksonConfig.jsonMapper().readTree(document)));
    }

    @Test
    void eitherSetOfAClustersActionsIsEnough() {
        assertEquals(List.of(List.of("kafka:DescribeClusterV2"),
                        List.of("kafka:DescribeCluster", "kafka:GetBootstrapBrokers")),
                EventSourceRefusals.of(CLUSTER).orElseThrow().actions());
    }
}
