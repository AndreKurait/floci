package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.LaunchTemplateData;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** What a device keeps of the performance settings below it when a launch's entry changes its type. */
class Ec2BlockDevicesTest {

    @ParameterizedTest(name = "{0} over gp3")
    @CsvSource(nullValues = "-", value = {
        "gp3a, 4000, 250",
        "io1,  4000, -",
        "gp2,  -,    -"
    })
    void anEntryOverATemplatesDeviceKeepsWhatItsTypeTakes(String type, Integer iops, Integer throughput) {
        LaunchTemplateData.Ebs merged = Ec2BlockDevices.mergeOverTemplate(
                List.of(device("/dev/xvdf", "gp3", 4000, 250)), List.of(device("xvdf", type, null, null)))
                .getFirst().getEbs();

        assertEquals(type, merged.getVolumeType());
        assertEquals(iops, merged.getIops());
        assertEquals(throughput, merged.getThroughput());
    }

    @ParameterizedTest(name = "{0} over gp3")
    @CsvSource(nullValues = "-", value = {
        "gp3, 4000, 250",
        "io1, -,    -",
        "gp2, -,    -"
    })
    void anEntryOverAnImagesDeviceLeavesTheImagesWithItsType(String type, Integer iops, Integer throughput) {
        LaunchTemplateData.Ebs merged = Ec2BlockDevices.merge(
                List.of(device("/dev/xvdf", "gp3", 4000, 250)), List.of(device("xvdf", type, null, null)))
                .getFirst().getEbs();

        assertEquals(type, merged.getVolumeType());
        assertEquals(iops, merged.getIops());
        assertEquals(throughput, merged.getThroughput());
    }

    private static LaunchTemplateData.BlockDeviceMapping device(String name, String type, Integer iops,
                                                                Integer throughput) {
        LaunchTemplateData.Ebs ebs = new LaunchTemplateData.Ebs();
        ebs.setVolumeType(type);
        ebs.setIops(iops);
        ebs.setThroughput(throughput);
        LaunchTemplateData.BlockDeviceMapping mapping = new LaunchTemplateData.BlockDeviceMapping();
        mapping.setDeviceName(name);
        mapping.setEbs(ebs);
        return mapping;
    }
}
