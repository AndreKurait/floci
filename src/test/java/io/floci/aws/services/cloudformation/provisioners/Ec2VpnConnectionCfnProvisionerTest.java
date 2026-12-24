package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.ec2.Ec2Service;
import io.floci.aws.services.ec2.Ec2VpnConnectionService;
import io.floci.aws.services.ec2.model.VpnConnection;
import io.floci.aws.services.ec2.model.VpnTunnel;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

import java.time.Instant;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class Ec2VpnConnectionCfnProvisionerTest {

    private static final String TYPE = "AWS::EC2::VPNConnection";
    private static final String REGION = "us-east-1";
    private static final String ID = "vpn-0123456789abcdef0";

    @Test
    void whatTheStackHoldsForARollbackHasNoKey() {
        // Catches: the pre-shared keys stored with the stack's resource while an update runs.
        Ec2VpnConnectionService connections = mock(Ec2VpnConnectionService.class);
        Ec2VpnConnectionCfnProvisioner provisioner =
                new Ec2VpnConnectionCfnProvisioner(connections, mock(Ec2Service.class));
        VpnConnection before = connection("first.key_1");
        when(connections.describe(REGION, List.of(ID))).thenReturn(List.of(before));

        JsonNode held = InPlaceCfnLifecycle.MAPPER.valueToTree(provisioner.held(TYPE, ID, REGION));
        when(connections.describe(REGION, List.of(ID))).thenReturn(List.of(connection("second.key_2")));
        provisioner.restore(TYPE, ID, held, REGION);

        assertFalse(held.toString().contains("first.key_1"), held.toString());
        verify(connections).restore(REGION, before);
    }

    private static VpnConnection connection(String key) {
        return new VpnConnection(ID, VpnConnection.AVAILABLE, "cgw-1", "vgw-1", true, "0.0.0.0/0", "0.0.0.0/0",
                List.of(new VpnTunnel("192.0.2.7", "169.254.30.0/30", key, Map.of("DPDTimeoutAction", "none"),
                        Map.of("IKEVersion", List.of("ikev2")), Map.of())), List.of("10.70.0.0/16"),
                Instant.parse("2026-01-02T03:04:05Z"));
    }
}
