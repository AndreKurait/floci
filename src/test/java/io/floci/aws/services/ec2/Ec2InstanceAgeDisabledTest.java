package io.floci.aws.services.ec2;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.RegionResolver;
import jakarta.ws.rs.core.HttpHeaders;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class Ec2InstanceAgeDisabledTest {

    @Test
    void theCallIsNotThereUnlessItIsSwitchedOn() {
        Ec2Service ec2 = mock(Ec2Service.class);
        HttpHeaders signed = mock(HttpHeaders.class);
        when(signed.getHeaderString(HttpHeaders.AUTHORIZATION)).thenReturn("AWS4-HMAC-SHA256"
                + " Credential=test/20260101/us-east-1/ec2/aws4_request, SignedHeaders=host, Signature=00");
        Ec2InstanceAgeController controller = new Ec2InstanceAgeController(ec2, mock(RegionResolver.class),
                mock(EmulatorConfig.class, RETURNS_DEEP_STUBS));

        assertEquals(404, controller.age(signed, "i-0123456789abcdef0", Map.of("seconds", 900)).getStatus());

        verifyNoInteractions(ec2);
    }
}
