package io.floci.aws.core.common.docker;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerVpcSource.Told;
import io.floci.core.docker.FlociLabels;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class WorkloadVpcLabelTest {

    private static final VpcNetworkOwner X = new VpcNetworkOwner("111111111111", "us-east-1", "vpc-x");

    private final EmulatorConfig config = floci(4566);

    @Test
    void whatFlociLabelsAContainerWithItReadsBack() {
        assertEquals("111111111111/us-east-1/vpc-x@4566", WorkloadVpcLabel.of(config, X));
        assertEquals(Optional.of(new Told(X)), read(WorkloadVpcLabel.of(config, X)));
        assertEquals("none", WorkloadVpcLabel.of(config, null));
        assertEquals(Optional.of(Told.NO_VPC), read("none"));
    }

    // Catches: a container whose VPC could not be told read back as one in no VPC, which every VPC's listeners admit.
    @Test
    void aVpcThatCannotBeToldTellsNothing() {
        assertEquals("untold", WorkloadVpcLabel.of(config, VpcNetworkOwner.UNKNOWN));
        assertEquals(Optional.empty(), read("untold"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "None", "vpc-x", "111111111111/us-east-1/vpc-x", "111111111111/us-east-1/vpc-x@",
            "111111111111/us-east-1/vpc-x@4567", "us-east-1/vpc-x@4566", "111111111111/us-east-1/@4566",
            "111111111111//vpc-x@4566", "/us-east-1/vpc-x@4566", "1/us-east-1/vpc-x/more@4566"})
    void anotherFlocisOrAnIncompleteValueTellsNothing(String value) {
        assertEquals(Optional.empty(), read(value));
    }

    // Catches: a container an older Floci made, without the label, taken for one in no VPC.
    @Test
    void withoutTheLabelOnlyAContainerFlociDidNotMakeIsInNoVpc() {
        assertEquals(Optional.of(Told.NO_VPC), WorkloadVpcLabel.read(config, Map.of()));
        assertEquals(Optional.of(Told.NO_VPC),
                WorkloadVpcLabel.read(config, Map.of("com.docker.compose.project", "app")));
        assertEquals(Optional.empty(), WorkloadVpcLabel.read(config, Map.of(FlociLabels.MANAGED, "true")));
    }

    private Optional<Told> read(String value) {
        return WorkloadVpcLabel.read(config, Map.of(FlociLabels.MANAGED, "true", WorkloadVpcLabel.KEY, value));
    }

    static EmulatorConfig floci(int port) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.port()).thenReturn(port);
        return config;
    }
}
