package io.floci.aws.core.common.docker;

import com.github.dockerjava.api.DockerClient;
import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.docker.ContainerVpcSource.Told;
import io.floci.core.docker.FlociLabels;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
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

    // Catches: a workload's groups lost, or taken for the VPC owner's where another account shares the VPC.
    @Test
    void theSecurityGroupsItWasStartedWithAreReadBackToo() {
        Told told = new Told(X, WorkloadGroups.of("222222222222", List.of("sg-2", "sg-1")));

        String value = WorkloadVpcLabel.ofTold(config, told);

        assertEquals("111111111111/us-east-1/vpc-x/222222222222/sg-1,sg-2@4566", value);
        assertEquals(Optional.of(told), read(value));
        assertEquals("untold", WorkloadVpcLabel.ofTold(config, new Told(VpcNetworkOwner.UNKNOWN, told.groups())));
        assertEquals(Optional.of(new Told(X)), read("111111111111/us-east-1/vpc-x/222222222222/@4566"));
        assertEquals(new Told(X), new Told(X, WorkloadGroups.of("222222222222", Arrays.asList("web", "sg-1/x", null))),
                "what is no group's id");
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
            "111111111111//vpc-x@4566", "/us-east-1/vpc-x@4566", "1/us-east-1/vpc-x/more@4566",
            "1/us-east-1/vpc-x/1/sg-1/more@4566", "1/us-east-1/vpc-x/1/sg-1@4567"})
    void anotherFlocisOrAnIncompleteValueTellsNothing(String value) {
        assertEquals(Optional.empty(), read(value));
    }

    @Test
    void aPortChangeKeepsWhatTheLabelTellsForTheFlociThatMovedAlone(@TempDir Path directory) throws IOException {
        DockerClient docker = StateDirectories.docker(new HashMap<>());
        Path moving = Files.createDirectory(directory.resolve("moving"));
        EmulatorConfig before = StateDirectories.start(moving, null, 4566, docker);
        Map<String, String> labels = new HashMap<>(FlociOwnership.labels(before));
        labels.put(WorkloadVpcLabel.KEY, WorkloadVpcLabel.of(before, X));

        EmulatorConfig after = StateDirectories.start(moving, null, 4577, docker);
        Path other = Files.createDirectory(directory.resolve("next"));
        EmulatorConfig next = StateDirectories.start(other, null, 4566, docker);

        assertEquals(Optional.of(new Told(X)), WorkloadVpcLabel.read(after, labels));
        assertEquals(Optional.empty(), WorkloadVpcLabel.read(next, labels));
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
