package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.services.ecs.EcsService;
import io.floci.aws.services.ecs.model.EcsServiceModel;
import io.floci.aws.services.ecs.model.UpdateServiceRequest;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class EcsCfnServiceRestoreTest {

    @Test
    void aRollbackPutsBackTheGracePeriodAndPlatformVersionTheUpdateChanged() {
        EcsServiceModel prior = new EcsServiceModel();
        prior.setHealthCheckGracePeriodSeconds(45);
        prior.setPlatformVersion("1.4.0");
        UpdateServiceRequest update = new UpdateServiceRequest();
        update.setCluster("c");
        update.setService("s");
        update.setHealthCheckGracePeriodSeconds(0);
        update.setPlatformVersion(EcsService.PLATFORM_VERSION_LATEST);

        UpdateServiceRequest restore = EcsCfnProvisioner.restoreRequest(update, prior);

        assertEquals(45, restore.getHealthCheckGracePeriodSeconds());
        assertEquals("1.4.0", restore.getPlatformVersion());
    }

    @Test
    void aRollbackPutsBackExecuteCommandAndPropagatedTags() {
        EcsServiceModel prior = new EcsServiceModel();
        prior.setEnableExecuteCommand(true);
        prior.setPropagateTags("SERVICE");
        UpdateServiceRequest update = new UpdateServiceRequest();
        update.setCluster("c");
        update.setService("s");
        update.setEnableExecuteCommand(false);
        update.setPropagateTags("NONE");

        UpdateServiceRequest restore = EcsCfnProvisioner.restoreRequest(update, prior);

        assertEquals(true, restore.getEnableExecuteCommand());
        assertEquals("SERVICE", restore.getPropagateTags());
    }

    @Test
    void aRollbackLeavesAnUndeclaredGracePeriodAndPlatformVersionAlone() {
        EcsServiceModel prior = new EcsServiceModel();
        prior.setHealthCheckGracePeriodSeconds(45);
        prior.setPlatformVersion("1.4.0");
        UpdateServiceRequest update = new UpdateServiceRequest();
        update.setCluster("c");
        update.setService("s");

        UpdateServiceRequest restore = EcsCfnProvisioner.restoreRequest(update, prior);

        assertNull(restore.getHealthCheckGracePeriodSeconds());
        assertNull(restore.getPlatformVersion());
    }
}
