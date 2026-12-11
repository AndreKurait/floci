package io.floci.aws.services.ec2.model;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class NatGatewayCopyTest {

    @Test
    void copiedGatewayRetainsBothCreationFingerprintsAndOriginalRequestMetadata() {
        NatGateway source = new NatGateway();
        source.setClientToken(" Case-sensitive token ");
        source.setCreationAccountId("111122223333");
        source.setCreationAvailabilityZone("us-east-1a");
        source.setCreationParameters(Map.of("SubnetId", List.of("subnet-1")));
        source.setRequestParameters(Arrays.asList("subnet-1", null, "public"));
        source.setRequestTags(Map.of("name", "original"));

        NatGateway copied = new NatGateway(source);

        assertEquals(" Case-sensitive token ", copied.getClientToken());
        assertEquals("111122223333", copied.getCreationAccountId());
        assertEquals("us-east-1a", copied.getCreationAvailabilityZone());
        assertEquals(Map.of("SubnetId", List.of("subnet-1")), copied.getCreationParameters());
        assertEquals(Arrays.asList("subnet-1", null, "public"), copied.getRequestParameters());
        assertEquals(Map.of("name", "original"), copied.getRequestTags());
    }

    @Test
    void changingTheSourceOrCopyCannotChangeTheOthersRequestMetadata() {
        NatGateway source = new NatGateway();
        source.setRequestParameters(Arrays.asList("subnet-1", null));
        source.setRequestTags(Map.of("name", "original"));
        NatGateway copied = new NatGateway(source);

        source.getRequestParameters().set(0, "source-change");
        source.getRequestTags().put("name", "source-change");
        assertEquals(Arrays.asList("subnet-1", null), copied.getRequestParameters());
        assertEquals(Map.of("name", "original"), copied.getRequestTags());

        copied.getRequestTags().put("copy-only", "value");
        copied.getRequestParameters().add("copy-only");
        assertFalse(source.getRequestTags().containsKey("copy-only"));
        assertEquals(Arrays.asList("source-change", null), source.getRequestParameters());
    }

    @Test
    void requestMetadataSettersDetachTheCallersMutableCollections() {
        List<String> parameters = new ArrayList<>(Arrays.asList("subnet-1", null));
        Map<String, String> tags = new LinkedHashMap<>(Map.of("name", "original"));
        NatGateway gateway = new NatGateway();
        gateway.setRequestParameters(parameters);
        gateway.setRequestTags(tags);

        parameters.set(0, "external-change");
        tags.put("name", "external-change");

        assertEquals(Arrays.asList("subnet-1", null), gateway.getRequestParameters());
        assertEquals(Map.of("name", "original"), gateway.getRequestTags());
    }
}
