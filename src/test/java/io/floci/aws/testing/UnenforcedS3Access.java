package io.floci.aws.testing;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.ServiceRoleS3Access;

import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;

/** The S3 access of a service with IAM enforcement off: it calls the given S3 and asks no role. */
public final class UnenforcedS3Access {

    private UnenforcedS3Access() {
    }

    public static ServiceRoleS3Access over(S3Service s3) {
        return new ServiceRoleS3Access(mock(EmulatorConfig.class, RETURNS_DEEP_STUBS), null, null, null, null, s3);
    }
}
