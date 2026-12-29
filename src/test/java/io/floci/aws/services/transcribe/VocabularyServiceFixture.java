package io.floci.aws.services.transcribe;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.s3.S3Service;
import io.floci.aws.services.s3.ServiceFiles;
import io.floci.aws.testing.UnenforcedS3Access;

import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Optional;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

final class VocabularyServiceFixture {

    private VocabularyServiceFixture() {
    }

    static VocabularyService service(StorageFactory storage, RegionResolver regions) {
        return service(storage, regions, mock(S3Service.class));
    }

    static VocabularyService service(StorageFactory storage, RegionResolver regions, S3Service s3) {
        EmulatorConfig config = mock(EmulatorConfig.class);
        when(config.hostname()).thenReturn(Optional.empty());
        VocabularyFileAccess unchecked = new VocabularyFileAccess(mock(IamEnforcementFilter.class), null,
                UnenforcedS3Access.over(s3), s3, regions);
        return new VocabularyService(storage, regions, s3, mock(ServiceFiles.class), unchecked,
                Clock.fixed(Instant.parse("2026-12-15T10:00:00.250Z"), ZoneOffset.UTC), config);
    }
}
