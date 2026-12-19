package io.floci.aws.services.guardduty;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.guardduty.model.AdminAccount;
import io.floci.aws.services.guardduty.model.Detector;
import io.floci.aws.services.guardduty.model.MemberAccount;
import io.floci.aws.services.iam.IamService;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;

/**
 * The tags of a detector are an authorization input IAM reads from the stored detector: a store that refuses a tag
 * write must leave the tags it reads unchanged.
 */
class GuardDutyTagCommitTest {
    private static final String REGION = "us-east-1";
    private static final String ACCOUNT = "000000000000";

    @Test
    void aRefusedDetectorTagOrUntagWriteLeavesTheTagsIamReads() throws Exception {
        AtomicBoolean refuse = new AtomicBoolean();
        InMemoryStorage<String, Detector> detectors = new InMemoryStorage<>() {
            @Override
            public synchronized void put(String key, Detector value) {
                if (refuse.get()) {
                    throw new IllegalStateException("the detector store refused the write");
                }
                super.put(key, value);
            }
        };
        GuardDutyService service = new GuardDutyService(detectors, new InMemoryStorage<String, AdminAccount>(),
                new InMemoryStorage<String, MemberAccount>(), mock(IamService.class));
        Detector detector = service.createDetector(REGION, ACCOUNT, JacksonConfig.jsonMapper().readTree(
                "{\"enable\":false,\"tags\":{\"owner\":\"platform\",\"env\":\"prod\"}}"));
        String arn = "arn:aws:guardduty:" + REGION + ":" + ACCOUNT + ":detector/" + detector.getId();
        Map<String, String> tags = Map.of("owner", "platform", "env", "prod");
        assertEquals(tags, service.storedTags(arn));
        refuse.set(true);

        assertThrows(IllegalStateException.class, () -> service.tagResource(arn, Map.of("env", "dev", "extra", "x")));
        assertEquals(tags, service.storedTags(arn));
        assertThrows(IllegalStateException.class, () -> service.untagResource(arn, List.of("owner", "env")));
        assertEquals(tags, service.storedTags(arn));

        refuse.set(false);
        service.untagResource(arn, List.of("owner"));
        assertEquals(Map.of("env", "prod"), service.storedTags(arn));
    }
}
