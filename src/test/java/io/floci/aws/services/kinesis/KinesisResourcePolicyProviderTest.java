package io.floci.aws.services.kinesis;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.iam.ResourcePolicyProvider.ResourcePolicy;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class KinesisResourcePolicyProviderTest {
    private static final String OWNER = "111122223333";
    private static final String REGION = "eu-west-1";
    private static final String STREAM = "arn:aws:kinesis:" + REGION + ":" + OWNER + ":stream/orders";
    private static final String CONSUMER = STREAM + "/consumer/reader:1700000000";
    private static final String POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
            + "\"Principal\":{\"AWS\":\"arn:aws:iam::444455556666:user/writer\"},\"Action\":[\"kinesis:PutRecord\"],"
            + "\"Resource\":\"" + STREAM + "\"}]}";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private KinesisService kinesis;
    private KinesisResourcePolicyProvider provider;

    @BeforeEach
    void setUp() {
        kinesis = mock(KinesisService.class);
        when(kinesis.storedResourcePolicy(anyString(), anyString())).thenReturn(Optional.empty());
        provider = new KinesisResourcePolicyProvider(kinesis, mapper);
    }

    @Test
    void aStreamComesWithItsStoredPolicyAndTheAccountItsArnNames() {
        when(kinesis.storedResourcePolicy(STREAM, REGION)).thenReturn(Optional.of(POLICY));

        assertEquals(List.of(new ResourcePolicy(POLICY, OWNER)), provider.getResourcePolicies("kinesis", STREAM));
        verify(kinesis).storedResourcePolicy(STREAM, REGION);
    }

    @Test
    void aRegisteredConsumerComesWithItsOwnPolicy() {
        when(kinesis.storedResourcePolicy(CONSUMER, REGION)).thenReturn(Optional.of(POLICY));

        assertEquals(List.of(new ResourcePolicy(POLICY, OWNER)), provider.getResourcePolicies("kinesis", CONSUMER));
    }

    @Test
    void aStreamWithNoPolicyStillHasItsOwnerSoAnotherAccountIsRefused() {
        assertEquals(List.of(new ResourcePolicy(null, OWNER)), provider.getResourcePolicies("kinesis", STREAM));
        assertEquals(List.of(new ResourcePolicy(null, OWNER)), provider.getResourcePolicies("kinesis", CONSUMER));
    }

    @Test
    void aStatementThatNamesNoResourceIsReadAsNamingTheResourceTheyAreSetOn() {
        String bare = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Allow\","
                + "\"Principal\":{\"AWS\":\"arn:aws:iam::444455556666:user/reader\"},"
                + "\"Action\":[\"kinesis:GetRecords\"]}]}";
        when(kinesis.storedResourcePolicy(STREAM, REGION)).thenReturn(Optional.of(bare));

        List<ResourcePolicy> supplied = provider.getResourcePolicies("kinesis", STREAM);

        assertEquals(1, supplied.size());
        assertEquals(OWNER, supplied.getFirst().ownerAccountId());
        JsonNode statement = mapper.readTree(supplied.getFirst().policyDocument()).path("Statement").get(0);
        assertEquals(STREAM, statement.path("Resource").stringValue());
    }

    @Test
    void anythingThatIsNotOneStreamOrConsumerIsLeftToOtherProviders() {
        assertTrue(provider.getResourcePolicies("kinesis", "*").isEmpty());
        assertTrue(provider.getResourcePolicies("kinesis", null).isEmpty());
        assertTrue(provider.getResourcePolicies("kinesis", "arn:aws:sqs:" + REGION + ":" + OWNER + ":orders").isEmpty());
        assertTrue(provider.getResourcePolicies("kinesis", "arn:aws:kinesis:" + REGION + "::stream/orders").isEmpty());
        assertTrue(provider.getResourcePolicies("kinesis", "arn:aws:kinesis::" + OWNER + ":stream/orders").isEmpty());
        assertTrue(provider.getResourcePolicies("kinesis",
                "arn:aws:kinesis:" + REGION + ":" + OWNER.substring(1) + ":stream/orders").isEmpty());
        verifyNoInteractions(kinesis);
    }
}
