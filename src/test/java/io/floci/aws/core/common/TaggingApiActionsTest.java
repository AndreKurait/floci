package io.floci.aws.core.common;

import io.floci.aws.core.common.TaggingApiActions.Needed;
import io.floci.aws.core.common.TaggingApiActions.Refusal;
import io.floci.aws.core.common.TaggingApiActions.Side;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

/**
 * The tagging permission of the service owning a resource, which the Resource Groups Tagging API's writes need on it
 * beside their own, as the generated table gives it for the resource's type.
 */
class TaggingApiActionsTest {

    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:q1";
    private static final String INSTANCE = "arn:aws:ec2:us-east-1:000000000000:instance/i-0123456789abcdef0";
    private static final String BUCKET = "arn:aws:s3:::my-bucket";

    @Test
    void aQueueNeedsSqsTagQueueOrUntagQueue() {
        assertNeeds(QUEUE, Side.TAG, List.of("sqs:TagQueue"), List.of());
        assertNeeds(QUEUE, Side.UNTAG, List.of("sqs:UntagQueue"), List.of());
    }

    /** As the TagResources page's example says: "tag:TagResources, ec2:CreateTags". */
    @Test
    void anInstanceNeedsEc2CreateTagsOrDeleteTags() {
        assertNeeds(INSTANCE, Side.TAG, List.of("ec2:CreateTags"), List.of());
        assertNeeds(INSTANCE, Side.UNTAG, List.of("ec2:DeleteTags"), List.of());
    }

    @Test
    void eachLoadBalancingTypeHasItsOwnAction() {
        assertNeeds("arn:aws:elasticloadbalancing:us-east-1:000000000000:loadbalancer/app/web/50dc6c495c0c9188",
                Side.TAG, List.of("elasticloadbalancing:AddTags"), List.of());
        assertNeeds("arn:aws:elasticloadbalancing:us-east-1:000000000000:proxy/db:0123", Side.TAG,
                List.of("elasticloadbalancing:TagResource"), List.of());
    }

    @Test
    void aHostedZoneNeedsChangeTagsForResourceOnBothSides() {
        String zone = "arn:aws:route53:::hostedzone/Z123";
        assertNeeds(zone, Side.TAG, List.of("route53:ChangeTagsForResource"), List.of());
        assertNeeds(zone, Side.UNTAG, List.of("route53:ChangeTagsForResource"), List.of());
    }

    /**
     * A bucket takes either of S3's own tagging actions and also needs reading its tags, as the TagResources page
     * says: "to tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging permission".
     */
    @Test
    void aBucketTakesEitherNativeActionAndAlsoNeedsGetBucketTagging() {
        assertNeeds(BUCKET, Side.TAG, List.of("s3:PutBucketTagging", "s3:TagResource"),
                List.of("s3:GetBucketTagging"));
        assertNeeds(BUCKET, Side.UNTAG, List.of("s3:PutBucketTagging", "s3:UntagResource"),
                List.of("s3:GetBucketTagging"));
    }

    /** "to untag AWS Glue Connection, you must also have the glue:GetConnection permission" */
    @Test
    void untaggingAGlueConnectionAlsoNeedsGetConnection() {
        String connection = "arn:aws:glue:us-east-1:000000000000:connection/c1";
        assertNeeds(connection, Side.UNTAG, List.of("glue:UntagResource"), List.of("glue:GetConnection"));
        assertNeeds(connection, Side.TAG, List.of("glue:TagResource"), List.of());
    }

    /**
     * As the FailureInfo page says: "to tag a Amazon CloudWatch alarm resource, you need permission to call both
     * TagResources and TagResource in the CloudWatch API".
     */
    @Test
    void anAlarmNeedsCloudWatchsTagResourceOrUntagResource() {
        String alarm = "arn:aws:cloudwatch:us-east-1:000000000000:alarm:a1";
        assertNeeds(alarm, Side.TAG, List.of("cloudwatch:TagResource"), List.of());
        assertNeeds(alarm, Side.UNTAG, List.of("cloudwatch:UntagResource"), List.of());
    }

    @Test
    void anObjectAndAScheduleAreNotTaggableAndAnUnknownNamespaceIsUnknown() {
        assertEquals(Refusal.NOT_TAGGABLE, TaggingApiActions.needed("arn:aws:s3:::my-bucket/key.txt", Side.TAG)
                .refusal());
        assertEquals(Refusal.NOT_TAGGABLE, TaggingApiActions.needed(
                "arn:aws:scheduler:us-east-1:000000000000:schedule/default/nightly", Side.TAG).refusal());
        assertEquals(Refusal.UNKNOWN, TaggingApiActions.needed("arn:aws:nosuchservice:us-east-1:000000000000:x/y",
                Side.TAG).refusal());
        assertEquals(Refusal.UNKNOWN, TaggingApiActions.needed("not-an-arn", Side.TAG).refusal());
    }

    /** A type with no untag action, MemoryDB's reserved node, is unknown on that side alone. */
    @Test
    void aOneSidedTypeIsUnknownOnItsMissingSide() {
        String node = "arn:aws:memorydb:us-east-1:000000000000:reservednode/r1";
        assertNeeds(node, Side.TAG, List.of("memorydb:TagResource"), List.of());
        assertEquals(Refusal.UNKNOWN, TaggingApiActions.needed(node, Side.UNTAG).refusal());
    }

    /**
     * The events namespace carries KMS's alias format, but an alias ARN's service segment is KMS's, whose alias the
     * table gives no tagging action, so no EventBridge action is ever checked for it; a key is KMS's to tag.
     */
    @Test
    void aKmsAliasIsNotMatchedUnderEvents() {
        Needed alias = TaggingApiActions.needed("arn:aws:kms:us-east-1:000000000000:alias/app", Side.TAG);
        assertEquals(Refusal.UNKNOWN, alias.refusal());
        assertNeeds("arn:aws:kms:us-east-1:000000000000:key/1234abcd-12ab-34cd-56ef-1234567890ab", Side.TAG,
                List.of("kms:TagResource"), List.of());
    }

    /**
     * API Gateway authorizes tagging by method on {@code /tags/<URL-encoded ARN>}: a REST API's TagResource is a PUT,
     * an HTTP or WebSocket API's a POST, and both untag with DELETE.
     */
    @Test
    void apiGatewayIsCheckedByItsClientsMethodOnTheTagsResource() {
        String restApi = "arn:aws:apigateway:us-east-1::/restapis/a1b2c3";
        String httpApi = "arn:aws:apigateway:us-east-1::/apis/d4e5f6";
        Needed rest = TaggingApiActions.needed(restApi, Side.TAG);
        assertEquals(List.of("apigateway:PUT"), rest.candidates());
        assertEquals("arn:aws:apigateway:us-east-1::/tags/arn%3Aaws%3Aapigateway%3Aus-east-1%3A%3A%2Frestapis%2Fa1b2c3",
                rest.checkedOn());
        assertEquals(List.of("apigateway:POST"), TaggingApiActions.needed(httpApi, Side.TAG).candidates());
        assertEquals(List.of("apigateway:DELETE"), TaggingApiActions.needed(httpApi, Side.UNTAG).candidates());
        assertEquals(List.of("apigateway:DELETE"), TaggingApiActions.needed(restApi, Side.UNTAG).candidates());
    }

    /**
     * Tagging an API Gateway resource also updates it, which API Gateway authorizes on the resource itself: "To update
     * the tags for a resource, the user must have PATCH permissions for that resource". So both sides also need
     * {@code apigateway:PATCH}, checked on the ARN, not on the tags resource the method is checked on, and every
     * other type's also stays where its candidates are checked.
     */
    @Test
    void apiGatewayAlsoNeedsPatchOnTheResourceItself() {
        String restApi = "arn:aws:apigateway:us-east-1::/restapis/a1b2c3";
        String httpApi = "arn:aws:apigateway:us-east-1::/apis/d4e5f6";
        for (String api : List.of(restApi, httpApi)) {
            for (Side side : Side.values()) {
                Needed needed = TaggingApiActions.needed(api, side);
                assertEquals(List.of("apigateway:PATCH"), needed.also(), api + " " + side);
                assertEquals(api, needed.alsoOn(), api + " " + side);
            }
        }
        Needed bucket = TaggingApiActions.needed(BUCKET, Side.TAG);
        assertEquals(List.of("s3:GetBucketTagging"), bucket.also());
        assertEquals(bucket.checkedOn(), bucket.alsoOn());
    }

    /**
     * The Service Reference gives {@code s3:UntagResource} the values of tags for some of its types alone, and
     * {@code route53:ChangeTagsForResource} its keys in the row of one type.
     */
    @Test
    void anActionTakesTheKeysTheServiceReferenceListsForIt() {
        assertEquals(Optional.of(new TaggingApiActions.RequestKeys(true, true, true)),
                TaggingApiActions.requestKeys("sqs:TagQueue"));
        assertEquals(Optional.of(new TaggingApiActions.RequestKeys(false, false, true)),
                TaggingApiActions.requestKeys("sqs:UntagQueue"));
        assertEquals(Optional.of(new TaggingApiActions.RequestKeys(true, false, true)),
                TaggingApiActions.requestKeys("s3:UntagResource"));
        assertEquals(Optional.of(new TaggingApiActions.RequestKeys(true, true, true)),
                TaggingApiActions.requestKeys("kinesis:AddTagsToStream"));
        assertEquals(Optional.of(new TaggingApiActions.RequestKeys(false, false, true)),
                TaggingApiActions.requestKeys("kinesis:UntagResource"));
        assertEquals(Optional.of(new TaggingApiActions.RequestKeys(true, false, false)),
                TaggingApiActions.requestKeys("route53:ChangeTagsForResource"));
        assertEquals(Optional.of(new TaggingApiActions.RequestKeys(true, true, true)),
                TaggingApiActions.requestKeys("apigateway:POST"));
        assertEquals(Optional.empty(), TaggingApiActions.requestKeys("s3:PutBucketTagging"));
        assertEquals(Optional.empty(), TaggingApiActions.requestKeys("nothing:TagResource"));
    }

    /** Cloud Map's tagging actions name no resource type, so they are checked on {@code *} for any of its ARNs. */
    @Test
    void aNamespaceWhoseTaggingNamesNoTypeIsCheckedOnAnyResource() {
        Needed needed = TaggingApiActions.needed("arn:aws:servicediscovery:us-east-1:000000000000:namespace/ns-1",
                Side.TAG);
        assertEquals(List.of("servicediscovery:TagResource"), needed.candidates());
        assertEquals("*", needed.checkedOn());
    }

    /**
     * Each action takes the request-tag keys the Service Reference lists for it: a tag gives
     * {@code aws:RequestTag/<key>} and {@code aws:TagKeys}, an untag {@code aws:TagKeys} alone, and S3's
     * {@code PutBucketTagging}, which lists neither, none. Nothing a create has, such as {@code ec2:CreateAction}.
     */
    @Test
    void eachActionTakesTheRequestTagKeysListedForIt() {
        Map<String, String> tags = Map.of("team", "a");
        assertEquals(Map.of("aws:RequestTag/team", List.of("a"), "aws:TagKeys", List.of("team")),
                TaggingApiActions.needed(QUEUE, Side.TAG).conditions("sqs:TagQueue", tags, null));
        assertEquals(Map.of("aws:TagKeys", List.of("team")),
                TaggingApiActions.needed(QUEUE, Side.UNTAG).conditions("sqs:UntagQueue", null, List.of("team")));
        assertEquals(Map.of("aws:RequestTag/team", List.of("a"), "aws:TagKeys", List.of("team")),
                TaggingApiActions.needed(INSTANCE, Side.TAG).conditions("ec2:CreateTags", tags, null));
        assertEquals(Map.of(), TaggingApiActions.needed(BUCKET, Side.TAG).conditions("s3:PutBucketTagging", tags, null));
        String stream = "arn:aws:kinesis:us-east-1:000000000000:stream/orders";
        for (String action : List.of("kinesis:AddTagsToStream", "kinesis:TagResource")) {
            assertEquals(Map.of("aws:RequestTag/team", List.of("a"), "aws:TagKeys", List.of("team")),
                    TaggingApiActions.needed(stream, Side.TAG).conditions(action, tags, null));
        }
        assertEquals(Map.of("aws:TagKeys", List.of("team")), TaggingApiActions.needed(stream, Side.UNTAG)
                .conditions("kinesis:RemoveTagsFromStream", null, List.of("team")));
    }

    /**
     * The tagging actions of RDS and DMS take the tags as {@code rds:req-tag/<key>} and {@code dms:req-tag/<key>} too.
     * An untag gives no value for it, as their own {@code RemoveTagsFromResource} does not.
     */
    @ParameterizedTest
    @CsvSource({"rds, db:orders", "dms, endpoint:ORDERS"})
    void anActionTakesTheTagsUnderItsNamespacesOwnKeyToo(String namespace, String resource) {
        String arn = "arn:aws:" + namespace + ":us-east-1:000000000000:" + resource;

        assertEquals(Map.of("aws:RequestTag/team", List.of("a"), namespace + ":req-tag/team", List.of("a"),
                        "aws:TagKeys", List.of("team")),
                TaggingApiActions.needed(arn, Side.TAG).conditions(namespace + ":AddTagsToResource",
                        Map.of("team", "a"), null));
        assertEquals(Map.of("aws:TagKeys", List.of("team")),
                TaggingApiActions.needed(arn, Side.UNTAG).conditions(namespace + ":RemoveTagsFromResource", null,
                        List.of("team")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{}",
        "{\"namespaces\": {\"sqs\": {}}, \"notTaggable\": {}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [], \"untag\": []}}}, \"notTaggable\": {}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"TagQueue\"], \"untag\": []}}}, \"notTaggable\": {}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"untag\": [], \"extra\": 1}}},"
                + " \"notTaggable\": {}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"untag\": [],"
                + " \"requestKeys\": {\"sqs:TagQueue\": [\"sqs:QueueName\"]}}}}, \"notTaggable\": {}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"untag\": [], \"on\": \"queue\"}}},"
                + " \"notTaggable\": {}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"untag\": [],"
                + " \"also\": {\"both\": [\"sqs:GetQueueUrl\"]}}}}, \"notTaggable\": {}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"untag\": [], \"alsoOn\": \"arn\"}}},"
                + " \"notTaggable\": {}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"untag\": [],"
                + " \"also\": {\"tag\": [\"sqs:GetQueueUrl\"]}, \"alsoOn\": \"tags\"}}}, \"notTaggable\": {}}",
        "{\"namespaces\": {\"sqs\": {\"queue\": {\"tag\": [\"sqs:TagQueue\"], \"untag\": []}}}}",
    })
    void aMalformedTableFailsToLoad(String document) {
        assertThrows(IllegalStateException.class, () -> TaggingApiActions.parse(
                new ByteArrayInputStream(document.getBytes(StandardCharsets.UTF_8))));
    }

    private static void assertNeeds(String arn, Side side, List<String> candidates, List<String> also) {
        Needed needed = TaggingApiActions.needed(arn, side);
        assertNull(needed.refusal(), arn + " " + side);
        assertEquals(candidates, needed.candidates(), arn + " " + side);
        assertEquals(also, needed.also(), arn + " " + side);
    }
}
