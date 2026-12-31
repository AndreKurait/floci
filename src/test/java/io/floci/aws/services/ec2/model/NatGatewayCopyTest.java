package io.floci.aws.services.ec2.model;

import io.floci.aws.core.common.JacksonConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class NatGatewayCopyTest {

    /** A record holds the setting as a word with one for the Elastic IPs, or as a truth value alone. */
    @ParameterizedTest
    @CsvSource(textBlock = """
            '"availabilityMode":"regional","autoProvisionZones":"enabled","autoScalingIps":"enabled"',   enabled,  true
            '"availabilityMode":"regional","autoProvisionZones":true',                                   enabled,  true
            '"availabilityMode":"regional","autoProvisionZones":true,"state":"failed"',                  enabled,  false
            '"availabilityMode":"regional","autoProvisionZones":"disabled","autoScalingIps":"disabled"', disabled, false
            '"availabilityMode":"regional","autoProvisionZones":false',                                  disabled, false
            '"availabilityMode":null,"autoProvisionZones":false',                                        disabled, false
            '"state":"available"',                                                                       ,         false
            """)
    void eitherStoredFormOfTheZoneSettingIsRead(String members, String setting, boolean follows) {
        NatGateway stored = JacksonConfig.jsonMapper().readValue("{" + members + "}", NatGateway.class);

        assertEquals(setting, stored.getAutoProvisionZones());
        assertEquals(setting, stored.getAutoScalingIps());
        assertEquals(follows, stored.followsItsVpc());
        assertEquals(follows, new NatGateway(stored).followsItsVpc());
    }

    @Test
    void copiedGatewayRetainsItsCreationFingerprints() {
        NatGateway source = new NatGateway();
        source.setClientToken(" Case-sensitive token ");
        source.setCreationAccountId("111122223333");
        source.setCreationAvailabilityZone("us-east-1a");
        source.setCreationParameters(Map.of("SubnetId", List.of("subnet-1"), "Tags", List.of("name", "original")));

        NatGateway copied = new NatGateway(source);

        assertEquals(" Case-sensitive token ", copied.getClientToken());
        assertEquals("111122223333", copied.getCreationAccountId());
        assertEquals("us-east-1a", copied.getCreationAvailabilityZone());
        assertEquals(Map.of("SubnetId", List.of("subnet-1"), "Tags", List.of("name", "original")),
                copied.getCreationParameters());
    }

    @Test
    void changingTheSourceOrCopyCannotChangeTheOthersCreationParameters() {
        NatGateway source = new NatGateway();
        source.setCreationParameters(Map.of("SubnetId", List.of("subnet-1")));
        NatGateway copied = new NatGateway(source);

        source.getCreationParameters().get("SubnetId").set(0, "source-change");
        assertEquals(List.of("subnet-1"), copied.getCreationParameters().get("SubnetId"));

        copied.getCreationParameters().put("copy-only", new ArrayList<>(List.of("value")));
        assertFalse(source.getCreationParameters().containsKey("copy-only"));
        assertEquals(List.of("source-change"), source.getCreationParameters().get("SubnetId"));
    }

    @Test
    void creationParameterSettersDetachTheCallersMutableCollections() {
        List<String> subnets = new ArrayList<>(Arrays.asList("subnet-1", null));
        Map<String, List<String>> parameters = new LinkedHashMap<>();
        parameters.put("SubnetId", subnets);
        NatGateway gateway = new NatGateway();
        gateway.setCreationParameters(parameters);

        subnets.set(0, "external-change");
        parameters.put("Tags", List.of("external-change"));

        assertEquals(Arrays.asList("subnet-1", null), gateway.getCreationParameters().get("SubnetId"));
        assertFalse(gateway.getCreationParameters().containsKey("Tags"));
    }
}
