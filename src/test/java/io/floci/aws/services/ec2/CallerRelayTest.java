package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.SecurityGroupNftCompiler.ControlListener;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class CallerRelayTest {

    /** The mark that the security groups decide on is the one {@link SecurityGroupNftCompiler} looks for. */
    @ParameterizedTest
    @CsvSource({"false,987328", "true,987329"})
    void aConnectionBeginsWithWhoseItIsAndWhereItGoes(boolean admitted, int mark) {
        assertEquals("198.51.100.7 40000 10.0.1.10 8080 " + mark + "\n", new String(
                CallerRelay.opening("198.51.100.7", 40000, "10.0.1.10", 8080, admitted), StandardCharsets.US_ASCII));
    }

    @ParameterizedTest
    @CsvSource({"2001:db8::1,10.0.1.10", "198.51.100.7,fd00::10", "'198.51.100.7 1 10.0.1.10 22',10.0.1.10", ",10.0.1.10"})
    void anAddressIsKeptOverIpv4Alone(String caller, String target) {
        assertThrows(IllegalArgumentException.class, () -> CallerRelay.opening(caller, 40000, target, 8080, false));
    }

    /** Floci reaches a namespace on this machine from this machine, and one without an IPv4 address not at all. */
    @Test
    void aNamespaceAdmitsFlociAloneToTheRelay() {
        assertEquals(List.of(new ControlListener("127.0.0.1", CallerRelay.PORT)), CallerRelay.listeners("127.0.0.1"));
        assertEquals(List.of(), CallerRelay.listeners("fd00::2"));
        assertEquals(List.of(), CallerRelay.listeners(null));
    }
}
