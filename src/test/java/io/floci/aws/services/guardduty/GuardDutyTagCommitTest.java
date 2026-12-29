package io.floci.aws.services.guardduty;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.guardduty.model.AdminAccount;
import io.floci.aws.services.guardduty.model.Detector;
import io.floci.aws.services.guardduty.model.MemberAccount;
import io.floci.aws.services.iam.IamService;
import io.floci.aws.testing.RefusingStore;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;

import static io.floci.aws.testing.TagCommitAssertions.assertRefusedWritesLeaveTags;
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
        RefusingStore<Detector> detectors = new RefusingStore<>();
        GuardDutyService service = new GuardDutyService(detectors, new InMemoryStorage<String, AdminAccount>(),
                new InMemoryStorage<String, MemberAccount>(), mock(IamService.class));
        Detector detector = service.createDetector(REGION, ACCOUNT, JacksonConfig.jsonMapper().readTree(
                "{\"enable\":false,\"tags\":{\"owner\":\"platform\",\"env\":\"prod\"}}"));
        String arn = "arn:aws:guardduty:" + REGION + ":" + ACCOUNT + ":detector/" + detector.getId();

        assertRefusedWritesLeaveTags(detectors::refuse, tags -> service.tagResource(arn, tags),
                keys -> service.untagResource(arn, keys), () -> service.storedTags(arn));
    }
}
