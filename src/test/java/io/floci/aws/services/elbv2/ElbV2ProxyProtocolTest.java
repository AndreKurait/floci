package io.floci.aws.services.elbv2;

import io.floci.aws.services.elbv2.model.TargetGroup;
import io.vertx.core.net.SocketAddress;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.HexFormat;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The bytes of a proxy protocol header, version 2, as section 2.2 of HAProxy's specification lays them out. */
class ElbV2ProxyProtocolTest {
    private static final String SIGNATURE = "0d0a0d0a000d0a515549540a";

    @ParameterizedTest
    @CsvSource({
            "192.0.2.1, 192.0.2.2, 21 11 000c c0000201 c0000202 9c40 01bb",
            "2001:db8::1, 2001:db8::2, 21 21 0024 20010db8000000000000000000000001 20010db8000000000000000000000002 9c40 01bb",
            "192.0.2.1, 2001:db8::2, 21 21 0024 00000000000000000000ffffc0000201 20010db8000000000000000000000002 9c40 01bb"})
    void theHeaderHasTheAddressesAndPortsOfTheClientAndTheListener(String client, String listener, String bytes) {
        assertEquals(SIGNATURE + bytes.replace(" ", ""), HexFormat.of().formatHex(ElbV2ProxyProtocol.header(
                SocketAddress.inetSocketAddress(40000, client), SocketAddress.inetSocketAddress(443, listener))));
    }

    @Test
    void theHeaderOfAHealthCheckNamesNobody() {
        assertEquals(SIGNATURE + "20000000", HexFormat.of().formatHex(ElbV2ProxyProtocol.healthCheck()));
    }

    @ParameterizedTest
    @CsvSource({"true, true", "false, false", "'', false"})
    void aTargetGroupSaysWhetherItsTargetsReadIt(String value, boolean enabled) {
        TargetGroup group = new TargetGroup();
        assertEquals(false, ElbV2ProxyProtocol.enabled(group), "off unless somebody turns it on");
        group.setAttributes(Map.of("proxy_protocol_v2.enabled", value));
        assertEquals(enabled, ElbV2ProxyProtocol.enabled(group));
    }
}
