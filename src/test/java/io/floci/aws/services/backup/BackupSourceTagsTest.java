package io.floci.aws.services.backup;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.StoredResourceArns;
import io.floci.aws.services.s3.S3Service;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Which tags of a resource its recovery point gets
 * (https://docs.aws.amazon.com/aws-backup/latest/devguide/tags-on-backups.html).
 */
class BackupSourceTagsTest {
    private static final String ACCOUNT = "741677900015";
    private static final String REGION = "eu-west-2";
    private static final String TABLE = "arn:aws:dynamodb:eu-west-2:741677900015:table/orders";

    private final S3Service s3 = mock(S3Service.class);
    private final BackupSourceTags tags = new BackupSourceTags(readers(), s3,
            new RegionResolver(REGION, ACCOUNT));

    @Test
    void aResourcesTagsAreReadFromTheServiceThatHasIt() {
        assertEquals(Map.of("env", "prod"), tags.of(TABLE));
        assertEquals(Map.of(), tags.of("arn:aws:rds:eu-west-2:741677900015:db:orders"));
        assertEquals(Map.of(), tags.of("orders"));
        assertEquals(Map.of(), tags.of(null));
    }

    @Test
    void aResourceOfAnotherAccountOrRegionGivesNone() {
        assertEquals(Map.of(), tags.of(TABLE.replace(ACCOUNT, "741677900016")));
        assertEquals(Map.of(), tags.of(TABLE.replace(REGION, "eu-west-1")));
    }

    @Test
    void aBucketsTagsNeedNoAbac() {
        when(s3.getBucketTagging("missing")).thenThrow(new AwsException("NoSuchBucket", "none", 404));
        when(s3.getBucketTagging("orders")).thenReturn(Map.of("env", "prod"));

        assertEquals(Map.of("env", "prod"), tags.of("arn:aws:s3:::orders"));
        assertEquals(Map.of(), tags.of("arn:aws:s3:::missing"));
    }

    @SuppressWarnings("unchecked")
    private static Instance<StoredResourceArns> readers() {
        Instance<StoredResourceArns> readers = mock(Instance.class);
        when(readers.iterator()).thenAnswer(call -> List.of(new Tables()).iterator());
        return readers;
    }

    /** DynamoDB's reader, which answers for any table with the stack's tag as well as its own. */
    private static final class Tables implements StoredResourceArns {
        @Override
        public String namespace() {
            return "dynamodb";
        }

        @Override
        public Optional<String> find(String type, List<String> names, String region) {
            return Optional.empty();
        }

        @Override
        public Map<String, String> storedTags(String arn) {
            return Map.of("env", "prod", "aws:cloudformation:stack-name", "orders");
        }
    }
}
