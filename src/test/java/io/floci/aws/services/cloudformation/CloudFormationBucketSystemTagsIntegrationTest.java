package io.floci.aws.services.cloudformation;

import io.floci.aws.testing.CfnTestStack;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.awscore.exception.AwsErrorDetails;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.S3Exception;
import software.amazon.awssdk.services.s3.model.Tag;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

/** PutBucketTagging and DeleteBucketTagging name none of the tags they take from a bucket, which a stack may have made. */
@QuarkusTest
class CloudFormationBucketSystemTagsIntegrationTest {

    @RegisterExtension
    final CfnTestStack stack = new CfnTestStack("bucket-system-tags");

    @Test
    void aBucketKeepsTheTagsCloudFormationGave() {
        stack.create("""
                {"Resources": {"Bucket": {"Type": "AWS::S3::Bucket", "Properties": {"BucketName": "%s",
                  "Tags": [{"Key": "team", "Value": "storage"}]}}}}""".formatted(stack.name()));
        Map<String, String> given = tags();
        Map<String, String> system = new TreeMap<>(given);
        system.remove("team");
        assertEquals(Set.of("aws:cloudformation:stack-name", "aws:cloudformation:stack-id",
                "aws:cloudformation:logical-id"), system.keySet());

        AwsErrorDetails refused = assertThrows(S3Exception.class, () -> put(Map.of("cost", "7"))).awsErrorDetails();
        assertEquals("InvalidTag", refused.errorCode());
        assertEquals("System tags cannot be removed by requester", refused.errorMessage());
        assertEquals(given, tags());

        Map<String, String> replaced = new TreeMap<>(system);
        replaced.put("cost", "7");
        put(replaced);
        assertEquals(replaced, tags());

        s3().deleteBucketTagging(request -> request.bucket(stack.name()));
        assertEquals(system, tags());
    }

    private void put(Map<String, String> tags) {
        List<Tag> set = tags.entrySet().stream()
                .map(tag -> Tag.builder().key(tag.getKey()).value(tag.getValue()).build()).toList();
        s3().putBucketTagging(request -> request.bucket(stack.name()).tagging(tagging -> tagging.tagSet(set)));
    }

    private Map<String, String> tags() {
        return s3().getBucketTagging(request -> request.bucket(stack.name())).tagSet().stream()
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private S3Client s3() {
        return stack.client(S3Client.builder().forcePathStyle(true));
    }
}
