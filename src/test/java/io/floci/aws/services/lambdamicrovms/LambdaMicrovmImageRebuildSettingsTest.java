package io.floci.aws.services.lambdamicrovms;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.StorageFactory;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

class LambdaMicrovmImageRebuildSettingsTest {

    @Test
    void aSecondCreateUnderTheNameIsRefusedAndLeavesTheImageAsItWas() {
        LambdaMicrovmsService service = new LambdaMicrovmsService(
                mock(RegionResolver.class), mock(StorageFactory.class));
        LambdaMicrovmsService.RuntimeSettings original = new LambdaMicrovmsService.RuntimeSettings(
                List.of("original-connector"), "/original", false,
                Map.of("STAGE", "one"), List.of("ALL"), List.of("ARM_64"), "original-stream", 512, null);
        LambdaMicrovmsService.RuntimeSettings replacement = new LambdaMicrovmsService.RuntimeSettings(
                List.of("replacement-connector"), null, true,
                Map.of("STAGE", "two"), List.of(), List.of("X86_64"), null, 1024, null);
        service.createImage("us-east-1", "000000000000", "rebuild-settings",
                "original-base", "original-role", "s3://bucket/original.zip", "original description",
                "9", original, Map.of("owner", "original"));

        AwsException refused = assertThrows(AwsException.class, () -> service.createImage(
                "us-east-1", "000000000000", "rebuild-settings",
                "replacement-base", "replacement-role", "s3://bucket/replacement.zip", "replacement description",
                "10", replacement, Map.of("owner", "replacement", "new", "tag")));

        LambdaMicrovmsService.MicrovmImage kept = service.getImage("us-east-1", "rebuild-settings");
        assertAll(
                () -> assertEquals("ValidationException", refused.getErrorCode()),
                () -> assertEquals("A MicroVM image with the name 'rebuild-settings' already exists in this account",
                        refused.getMessage()),
                () -> assertEquals(1, kept.versions.size()),
                () -> assertEquals("original-base", kept.baseImageArn),
                () -> assertEquals("original-role", kept.buildRoleArn),
                () -> assertEquals("s3://bucket/original.zip", kept.codeArtifactUri),
                () -> assertEquals("original description", kept.description),
                () -> assertEquals("9", kept.baseImageVersion),
                () -> assertEquals(original, kept.runtimeSettings),
                () -> assertEquals(original, kept.versions.getFirst().runtimeSettings),
                () -> assertEquals(Map.of("owner", "original"), kept.tags));
    }
}
