package io.floci.aws.services.s3;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

class S3PolicyAndListBucketsMergeTest {
    @ParameterizedTest
    @CsvSource(value = {
            "StringEquals|aws:PrincipalOrgPaths|\"o-example/r-root/ou-example\"|false",
            "StringLike|aws:PrincipalOrgPaths|\"o-example/*\"|true",
            "StringEquals|aws:PrincipalArn|\"\"|false",
            "ArnEquals|aws:PrincipalArn|[]|false",
            "StringLike|aws:PrincipalArn|\"\"|true",
            "ArnLike|aws:PrincipalArn|\"arn:aws:iam::123456789012:role/team-*\"|false",
            "ArnLike|s3:DataAccessPointArn|\"arn:aws:s3:us-east-1:123456789012:accesspoint/team-*\"|false",
            "ArnLike|s3:DataAccessPointArn|\"arn:aws:s3:us-east-1:*:accesspoint/team-*\"|true",
            "IpAddress|aws:SourceIp|\"192.0.2.1/32\"|false",
            "IpAddress|aws:SourceIp|\"0.0.0.0/0\"|true"
    }, delimiter = '|')
    void trustedKeyCatalogAndForkSpecialCasesKeepTheirPolicyClassification(String operator, String key,
                                                                          String value, boolean isPublic) {
        String policy = "{\"Statement\":{\"Effect\":\"Allow\",\"Principal\":\"*\","
                + "\"Action\":\"s3:GetObject\",\"Resource\":\"arn:aws:s3:::bucket/*\","
                + "\"Condition\":{\"" + operator + "\":{\"" + key + "\":" + value + "}}}}";
        assertEquals(isPublic, S3PublicAccessEvaluator.policyIsPublic(JacksonConfig.jsonMapper(), policy));
    }

    @Test
    void legacyPaginationAndUpstreamRegionPrefixFilteringRemainAvailable(@TempDir Path directory) {
        S3Service service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), directory, true);
        service.createBucket("alpha-east", "us-east-1");
        service.createBucket("alpha-west", "us-west-2");
        service.createBucket("beta-west", "us-west-2");

        PaginatedResult<Bucket> first = service.listBuckets(1, null);
        assertEquals(List.of("alpha-east"), first.items().stream().map(Bucket::getName).toList());
        PaginatedResult<Bucket> rest = service.listBuckets(null, first.nextToken());
        assertEquals(List.of("alpha-west", "beta-west"), rest.items().stream().map(Bucket::getName).toList());
        assertNull(rest.nextToken());
        assertEquals(List.of("alpha-west"), service.listBuckets(null, null, "alpha", "us-west-2")
                .items().stream().map(Bucket::getName).toList());
    }

    @Test
    void legacyPaginationStillRejectsInvalidLimitsAndTokens(@TempDir Path directory) {
        S3Service service = new S3Service(new InMemoryStorage<>(), new InMemoryStorage<>(), directory, true);
        AwsException limit = assertThrows(AwsException.class, () -> service.listBuckets(0, null));
        assertEquals("InvalidArgument", limit.getErrorCode());
        assertEquals(400, limit.getHttpStatus());
        service.createBucket("bucket", "us-east-1");
        AwsException token = assertThrows(AwsException.class, () -> service.listBuckets(1, "invalid-token"));
        assertEquals("InvalidArgument", token.getErrorCode());
        assertEquals(400, token.getHttpStatus());
    }
}
