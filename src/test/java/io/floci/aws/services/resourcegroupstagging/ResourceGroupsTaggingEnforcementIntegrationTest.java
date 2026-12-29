package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.EnforcementFixtures;
import io.floci.aws.testing.GlueRequests;
import io.floci.aws.testing.IamEnforcementProfile;
import io.floci.aws.testing.OrganizationsRequests;
import io.floci.aws.testing.PartitionCleanup;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.common.http.TestHTTPResource;
import io.quarkus.test.junit.QuarkusTest;
import io.quarkus.test.junit.TestProfile;
import io.restassured.response.Response;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import software.amazon.awssdk.core.SdkClient;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.apigateway.ApiGatewayClient;
import software.amazon.awssdk.services.ec2.Ec2Client;
import software.amazon.awssdk.services.ecs.EcsClient;
import software.amazon.awssdk.services.kinesis.KinesisClient;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.secretsmanager.SecretsManagerClient;
import software.amazon.awssdk.services.sqs.SqsClient;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static io.floci.aws.testing.EnforcementFixtures.auth;
import static io.restassured.RestAssured.given;
import static org.hamcrest.MatcherAssert.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The Resource Groups Tagging API's writes need, beside {@code tag:TagResources} or {@code tag:UntagResources}, the
 * tagging permission of the service that owns each resource they name: "In addition to the tag:TagResources
 * permission required by this operation, you must also have the tagging permission defined by the service that
 * created the resource". A resource the caller may not tag is answered in {@code FailedResourcesMap} with
 * {@code AccessDeniedException}, as {@code FailureInfo} gives it, and is left as it was, while the others are written.
 *
 * <p>{@code anScpDenyOfTheOwningActionRefusesTheResource} relies on the SCP enforcement {@link IamEnforcementProfile}
 * turns on next to IAM enforcement, and removes the organization it creates once it ends.
 */
@QuarkusTest
@TestProfile(IamEnforcementProfile.class)
class ResourceGroupsTaggingEnforcementIntegrationTest {

    private static final String ACCOUNT = "000000000000";
    private static final String TARGET = "ResourceGroupsTaggingAPI_20170126.";
    private static final ObjectMapper JSON = JacksonConfig.jsonMapper();
    private static final ObjectMapper CBOR = JacksonConfig.cborMapper();
    private static final String TAGGING = """
            {"Effect":"Allow","Action":["tag:TagResources","tag:UntagResources","tag:GetResources"],"Resource":"*"}""";

    @TestHTTPResource("/")
    URI baseUri;

    @RegisterExtension
    final PartitionCleanup cleanup = new PartitionCleanup();

    /** The shared Glue and Organizations senders send their bodies as text of the AWS JSON content types. */
    @BeforeAll
    static void encodeAwsJsonBodies() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    /** The negative control: before this check, the same call tagged the VPC with an empty FailedResourcesMap. */
    @Test
    void aCallerAllowedOnlyTheTaggingApiIsRefusedForTheVpcAndItIsLeftAlone() {
        String vpc = vpc(ACCOUNT);
        String caller = user(ACCOUNT);

        JsonNode failed = tag(caller, List.of(vpc), Map.of("team", "a"));

        assertAccessDenied(failed, vpc, "ec2:CreateTags");
        assertEquals(Map.of(), listedTags(vpc));
    }

    @Test
    void aCallerAllowedTheQueuesTagActionTagsIt() {
        String queue = queue(ACCOUNT);
        String caller = user(ACCOUNT, statement("sqs:TagQueue", queue));

        assertTrue(tag(caller, List.of(queue), Map.of("team", "a")).isEmpty());

        assertEquals(Map.of("team", "a"), queueTags(ACCOUNT, queue));
    }

    /** The negative control: before this check, the same call tagged the queue with an empty FailedResourcesMap. */
    @Test
    void aCallerAllowedOnlyTheTaggingApiIsRefusedForTheQueueAndTheQueueIsLeftAlone() {
        String queue = queue(ACCOUNT);
        String caller = user(ACCOUNT);

        JsonNode failed = tag(caller, List.of(queue), Map.of("team", "a"));

        assertAccessDenied(failed, queue, "sqs:TagQueue");
        assertEquals(Map.of(), queueTags(ACCOUNT, queue));
    }

    @Test
    void anUntagByACallerAllowedOnlyTheTaggingApiIsRefusedAndTheTagStays() {
        String queue = queue(ACCOUNT);
        tag(ACCOUNT, List.of(queue), Map.of("team", "a"));
        String caller = user(ACCOUNT);

        JsonNode failed = untag(caller, List.of(queue), List.of("team"));

        assertAccessDenied(failed, queue, "sqs:UntagQueue");
        assertEquals(Map.of("team", "a"), queueTags(ACCOUNT, queue));
    }

    /** A call naming one allowed and one refused resource succeeds, writing the first and reporting the second. */
    @Test
    void aMixedCallWritesTheAllowedQueueAndReportsTheRefusedOne() {
        String allowed = queue(ACCOUNT);
        String refused = queue(ACCOUNT);
        String caller = user(ACCOUNT, statement("sqs:TagQueue", allowed));

        JsonNode failed = tag(caller, List.of(allowed, refused), Map.of("team", "a"));

        assertEquals(List.of(refused), fieldNames(failed));
        assertAccessDenied(failed, refused, "sqs:TagQueue");
        assertEquals(Map.of("team", "a"), queueTags(ACCOUNT, allowed));
        assertEquals(Map.of(), queueTags(ACCOUNT, refused));
    }

    /** The owning action is checked with the tags the request writes as {@code aws:RequestTag/<key>}. */
    @Test
    void aGrantConditionedOnTheRequestsTagsRefusesAnotherValue() {
        String queue = queue(ACCOUNT);
        String caller = user(ACCOUNT, """
                {"Effect":"Allow","Action":"sqs:TagQueue","Resource":"%s",
                 "Condition":{"StringEquals":{"aws:RequestTag/team":"a"}}}""".formatted(queue));

        assertAccessDenied(tag(caller, List.of(queue), Map.of("team", "b")), queue, "sqs:TagQueue");
        assertEquals(Map.of(), queueTags(ACCOUNT, queue));
        assertTrue(tag(caller, List.of(queue), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), queueTags(ACCOUNT, queue));
    }

    /** As the Service Reference lists the keys of Kinesis' tagging actions, in the row of each for the stream. */
    @Test
    void aConditionOnTheTagsHoldsForAStreamToo() {
        String stream = stream();
        String all = statement("kinesis:*", "*");
        String denied = user(ACCOUNT, all, """
                {"Effect":"Deny","Action":"kinesis:*","Resource":"*",
                 "Condition":{"StringEquals":{"aws:RequestTag/team":"b"}}}""", """
                {"Effect":"Deny","Action":"kinesis:*","Resource":"*",
                 "Condition":{"ForAnyValue:StringEquals":{"aws:TagKeys":["owner"]}}}""");
        String allowed = user(ACCOUNT, """
                {"Effect":"Allow","Action":"kinesis:*","Resource":"*",
                 "Condition":{"StringEquals":{"aws:RequestTag/team":"a"}}}""");

        assertAccessDenied(tag(denied, List.of(stream), Map.of("team", "b")), stream, "kinesis:");
        assertAccessDenied(untag(denied, List.of(stream), List.of("owner")), stream, "kinesis:");
        assertAccessDenied(tag(allowed, List.of(stream), Map.of("team", "b")), stream, "kinesis:");
        assertTrue(tag(allowed, List.of(stream), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(stream));
        assertTrue(untag(denied, List.of(stream), List.of("team")).isEmpty());
    }

    /** The owning action is checked with the resource's own tags as {@code aws:ResourceTag/<key>}. */
    @Test
    void aDenyConditionedOnTheResourcesTagRefusesTheUntag() {
        String queue = queue(ACCOUNT);
        tag(ACCOUNT, List.of(queue), Map.of("env", "prod", "team", "a"));
        String caller = user(ACCOUNT, statement("sqs:UntagQueue", "*"), """
                {"Effect":"Deny","Action":"sqs:UntagQueue","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/env":"prod"}}}""");

        assertAccessDenied(untag(caller, List.of(queue), List.of("team")), queue, "sqs:UntagQueue");
        assertEquals(Map.of("env", "prod", "team", "a"), queueTags(ACCOUNT, queue));
    }

    /** A tag written through the tagging API is the secret's own, so it decides over the secret's other actions. */
    @Test
    void aTagWrittenToASecretDecidesOverTheSecret() {
        String secret = secret();
        String caller = user(ACCOUNT, statement("secretsmanager:TagResource", secret),
                statement("secretsmanager:UntagResource", secret), """
                {"Effect":"Deny","Action":"secretsmanager:UntagResource","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/env":"prod"}}}""");

        assertTrue(tag(caller, List.of(secret), Map.of("team", "a")).isEmpty());
        assertTrue(untag(caller, List.of(secret), List.of("team")).isEmpty());
        assertTrue(tag(caller, List.of(secret), Map.of("env", "prod")).isEmpty());

        assertAccessDenied(untag(caller, List.of(secret), List.of("env")), secret, "secretsmanager:UntagResource");
        assertEquals(Map.of("env", "prod"), secretTags(secret));
    }

    /** An ARN without the secret's random characters is checked as sent, so what is allowed on it reaches no secret. */
    @Test
    void aPermissionOnAPartialSecretArnTagsNoSecret() {
        String secret = secret();
        String partial = secret.substring(0, secret.lastIndexOf('-'));
        String caller = user(ACCOUNT, statement("secretsmanager:TagResource", partial));

        assertAccessDenied(tag(caller, List.of(secret), Map.of("team", "a")), secret, "secretsmanager:TagResource");
        JsonNode failed = tag(caller, List.of(partial), Map.of("team", "a"));

        assertEquals(List.of(partial), fieldNames(failed));
        assertEquals("ResourceNotFoundException", failed.path(partial).path("ErrorCode").asString());
        assertEquals(Map.of(), secretTags(secret));
    }

    /**
     * A tag only the tagging store holds, on a cluster ECS does not hold, is the cluster's tag: a grant on it lets the
     * untag through, one on another value does not, and a Deny on it refuses.
     */
    @Test
    void aTagOnlyTheStoreHoldsDecidesTheUntagOfAClusterEcsDoesNotHold() {
        String cluster = clusterArn(uniqueName());
        tag(ACCOUNT, List.of(cluster), Map.of("team", "a", "env", "prod", "owner", "x"));
        String otherValue = user(ACCOUNT, untagWhere("Allow", "ecs:UntagResource", "team", "b"));
        String sameValue = user(ACCOUNT, untagWhere("Allow", "ecs:UntagResource", "team", "a"));
        String denied = user(ACCOUNT, statement("ecs:UntagResource", cluster),
                untagWhere("Deny", "ecs:UntagResource", "env", "prod"));

        assertAccessDenied(untag(otherValue, List.of(cluster), List.of("owner")), cluster, "ecs:UntagResource");
        assertAccessDenied(untag(denied, List.of(cluster), List.of("owner")), cluster, "ecs:UntagResource");
        assertEquals(Map.of("team", "a", "env", "prod", "owner", "x"), listedTags(cluster));
        assertTrue(untag(sameValue, List.of(cluster), List.of("owner")).isEmpty());
        assertEquals(Map.of("team", "a", "env", "prod"), listedTags(cluster));
    }

    /**
     * A tag the tagging API writes on a cluster ECS holds goes to the tagging store, as ECS takes none from it: a Deny
     * on it refuses, as one on the cluster's own tag does. The store's tag grants nothing, the cluster's own does.
     */
    @Test
    void aDenyOnATagTheStoreHoldsForAClusterEcsHoldsRefusesTheUntag() {
        String name = uniqueName();
        String cluster = clusterArn(name);
        try (EcsClient ecs = ecs()) {
            ecs.createCluster(r -> r.clusterName(name).tags(t -> t.key("team").value("red")));
        }
        registerDelete(this::ecs, owner -> owner.deleteCluster(r -> r.cluster(name)));
        tag(ACCOUNT, List.of(cluster), Map.of("env", "prod", "owner", "x"));
        String deniedOnCopy = user(ACCOUNT, statement("ecs:UntagResource", cluster),
                untagWhere("Deny", "ecs:UntagResource", "env", "prod"));
        String deniedOnOwn = user(ACCOUNT, statement("ecs:UntagResource", cluster),
                untagWhere("Deny", "ecs:UntagResource", "team", "red"));
        String grantOnCopy = user(ACCOUNT, untagWhere("Allow", "ecs:UntagResource", "env", "prod"));
        String grantOnOwn = user(ACCOUNT, untagWhere("Allow", "ecs:UntagResource", "team", "red"));

        for (String caller : List.of(deniedOnCopy, deniedOnOwn, grantOnCopy)) {
            assertAccessDenied(untag(caller, List.of(cluster), List.of("owner")), cluster, "ecs:UntagResource");
        }
        assertEquals(Map.of("team", "red", "env", "prod", "owner", "x"), listedTags(cluster));
        assertTrue(untag(grantOnOwn, List.of(cluster), List.of("owner")).isEmpty());
        assertEquals(Map.of("team", "red", "env", "prod"), listedTags(cluster));
    }

    /** A tag the store kept from before the cluster was created hides nothing: the cluster's own value decides. */
    @Test
    void theOwnTagOfAClusterEcsHoldsDecidesOverAnOldCopyInTheStore() {
        String name = uniqueName();
        String cluster = clusterArn(name);
        tag(ACCOUNT, List.of(cluster), Map.of("team", "stale", "owner", "x"));
        try (EcsClient ecs = ecs()) {
            ecs.createCluster(r -> r.clusterName(name).tags(t -> t.key("team").value("red")));
        }
        registerDelete(this::ecs, owner -> owner.deleteCluster(r -> r.cluster(name)));
        String denied = user(ACCOUNT, statement("ecs:UntagResource", cluster),
                untagWhere("Deny", "ecs:UntagResource", "team", "red"));
        String stale = user(ACCOUNT, untagWhere("Allow", "ecs:UntagResource", "team", "stale"));
        String own = user(ACCOUNT, untagWhere("Allow", "ecs:UntagResource", "team", "red"));

        assertAccessDenied(untag(denied, List.of(cluster), List.of("owner")), cluster, "ecs:UntagResource");
        assertAccessDenied(untag(stale, List.of(cluster), List.of("owner")), cluster, "ecs:UntagResource");
        assertTrue(untag(own, List.of(cluster), List.of("owner")).isEmpty());
    }

    /**
     * EC2 keeps nothing for a VPC without tags, so it cannot tell whether it holds one: a tag of the store refuses by a
     * Deny on it and grants nothing.
     */
    @Test
    void aDenyOnATagTheStoreHoldsForAnUntaggedVpcRefusesTheUntag() {
        String vpc;
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, baseUri)) {
            vpc = ec2.createVpc(r -> r.cidrBlock("10.210.0.0/16")).vpc().vpcId();
        }
        registerEc2Delete(owner -> owner.deleteVpc(r -> r.vpcId(vpc)));
        String arn = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":vpc/" + vpc;
        tag(ACCOUNT, List.of(arn), Map.of("env", "prod", "team", "a"));
        String denied = user(ACCOUNT, statement("ec2:DeleteTags", "*"),
                untagWhere("Deny", "ec2:DeleteTags", "env", "prod"));
        String grantOnCopy = user(ACCOUNT, untagWhere("Allow", "ec2:DeleteTags", "team", "a"));

        assertAccessDenied(untag(denied, List.of(arn), List.of("team")), arn, "ec2:DeleteTags");
        assertAccessDenied(untag(grantOnCopy, List.of(arn), List.of("env")), arn, "ec2:DeleteTags");
        assertEquals(Map.of("env", "prod", "team", "a"), listedTags(arn));
        assertTrue(untag(ACCOUNT, List.of(arn), List.of("team", "env")).isEmpty());
    }

    /** The keys a request writes are {@code aws:TagKeys}, so an allowlist of keys holds through the tagging API. */
    @Test
    void anAllowlistOfTagKeysIsHonoured() {
        String queue = queue(ACCOUNT);
        String caller = user(ACCOUNT, """
                {"Effect":"Allow","Action":"sqs:TagQueue","Resource":"*",
                 "Condition":{"ForAllValues:StringEquals":{"aws:TagKeys":["team"]}}}""");

        assertAccessDenied(tag(caller, List.of(queue), Map.of("owner", "x")), queue, "sqs:TagQueue");
        assertTrue(tag(caller, List.of(queue), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), queueTags(ACCOUNT, queue));
    }

    /**
     * A resource only the tagging store holds is checked too, a VPC EC2 does not have here, and a refused untag leaves
     * the store's copy alone.
     */
    @Test
    void aResourceOnlyTheTaggingStoreHoldsIsRefusedToACallerAllowedOnlyTheTaggingApiAndItsStoredTagsStay() {
        String vpc = vpc(ACCOUNT);
        String caller = user(ACCOUNT);

        assertAccessDenied(tag(caller, List.of(vpc), Map.of("team", "a")), vpc, "ec2:CreateTags");
        assertEquals(Map.of(), listedTags(vpc));

        tag(ACCOUNT, List.of(vpc), Map.of("team", "a"));
        assertAccessDenied(untag(caller, List.of(vpc), List.of("team")), vpc, "ec2:DeleteTags");
        assertEquals(Map.of("team", "a"), listedTags(vpc));
        untag(ACCOUNT, List.of(vpc), List.of("team"));
    }

    /**
     * A resource only the tagging store holds is checked too: Glue reads a job's tags, and its ABAC keys, from that
     * store, and a refused untag leaves the store's copy alone.
     */
    @Test
    void aGlueJobIsRefusedToACallerAllowedOnlyTheTaggingApiAndItsStoredTagsStay() {
        String job = glueJob();
        String caller = user(ACCOUNT);

        assertAccessDenied(tag(caller, List.of(job), Map.of("team", "a")), job, "glue:TagResource");
        assertEquals(Map.of(), glueTags(job));

        tag(ACCOUNT, List.of(job), Map.of("team", "a"));
        assertAccessDenied(untag(caller, List.of(job), List.of("team")), job, "glue:UntagResource");
        assertEquals(Map.of("team", "a"), glueTags(job));
        untag(ACCOUNT, List.of(job), List.of("team"));
    }

    /** An explicit deny of the owning action in the caller's permissions boundary refuses the resource. */
    @Test
    void aPermissionsBoundaryDenyOfTheOwningActionRefusesTheResource() {
        String queue = queue(ACCOUNT);
        String name = "tagging-boundary-" + UUID.randomUUID().toString().substring(0, 8);
        String caller = namedUser(ACCOUNT, name, statement("sqs:TagQueue", queue));
        String boundary = iam(ACCOUNT, "CreatePolicy", Map.of("PolicyName", name, "PolicyDocument", policy(TAGGING,
                "{\"Effect\":\"Deny\",\"Action\":\"sqs:TagQueue\",\"Resource\":\"*\"}")))
                .then().statusCode(200).extract().xmlPath().getString("CreatePolicyResponse.CreatePolicyResult.Policy.Arn");
        cleanup.register(() -> iam(ACCOUNT, "DeletePolicy", Map.of("PolicyArn", boundary)));
        iam(ACCOUNT, "PutUserPermissionsBoundary", Map.of("UserName", name, "PermissionsBoundary", boundary))
                .then().statusCode(200);
        cleanup.register(() -> iam(ACCOUNT, "DeleteUserPermissionsBoundary", Map.of("UserName", name)));

        assertAccessDenied(tag(caller, List.of(queue), Map.of("team", "a")), queue, "sqs:TagQueue");
        assertEquals(Map.of(), queueTags(ACCOUNT, queue));
    }

    /** An explicit deny of the owning action in a service control policy refuses the resource. */
    @Test
    void anScpDenyOfTheOwningActionRefusesTheResource() {
        String management = Long.toString(ThreadLocalRandom.current().nextLong(800000000000L, 899999999999L));
        org(management, "CreateOrganization", Map.of("FeatureSet", "ALL")).then().statusCode(200);
        cleanup.register(() -> org(management, "DeleteOrganization", Map.of()));
        String root = org(management, "ListRoots", Map.of()).then().statusCode(200).extract().path("Roots[0].Id");
        org(management, "EnablePolicyType", Map.of("RootId", root, "PolicyType", "SERVICE_CONTROL_POLICY"))
                .then().statusCode(200);
        String member = org(management, "CreateAccount", Map.of("AccountName", "tagging-member",
                "Email", UUID.randomUUID() + "@example.com")).then().statusCode(200).extract()
                .path("CreateAccountStatus.AccountId");
        cleanup.register(() -> org(management, "RemoveAccountFromOrganization", Map.of("AccountId", member)));
        String queue = queue(member);
        String caller = user(member, statement("sqs:TagQueue", queue));
        String policyId = org(management, "CreatePolicy", Map.of("Name", "deny-tag-queue",
                "Type", "SERVICE_CONTROL_POLICY", "Description", "Deny tagging queues", "Content",
                policy("{\"Effect\":\"Deny\",\"Action\":\"sqs:TagQueue\",\"Resource\":\"*\"}")))
                .then().statusCode(200).extract().path("Policy.PolicySummary.Id");
        cleanup.register(() -> org(management, "DeletePolicy", Map.of("PolicyId", policyId)));
        org(management, "AttachPolicy", Map.of("PolicyId", policyId, "TargetId", member)).then().statusCode(200);
        cleanup.register(() -> org(management, "DetachPolicy", Map.of("PolicyId", policyId, "TargetId", member)));

        assertAccessDenied(tag(caller, List.of(queue), Map.of("team", "a")), queue, "sqs:TagQueue");
        assertEquals(Map.of(), queueTags(member, queue));
    }

    /**
     * A resource whose tagging permission the tables do not give is refused, never allowed on the tagging API's own
     * permission alone; one the tagging API does not tag, an S3 object, is answered as an unsupported type.
     */
    @Test
    void anUnmappedResourceIsRefusedAndAnObjectIsUnsupported() {
        String scalingPolicy = "arn:aws:autoscaling:us-east-1:" + ACCOUNT
                + ":scalingPolicy:6d6b9f9b-0000-0000-0000-000000000000:autoScalingGroupName/tagging:policyName/out";
        String object = "arn:aws:s3:::tagging-" + UUID.randomUUID() + "/key.txt";
        String caller = user(ACCOUNT, statement("*", "*"));

        JsonNode failed = tag(caller, List.of(scalingPolicy, object), Map.of("team", "a"));

        assertEquals("AccessDeniedException", failed.path(scalingPolicy).path("ErrorCode").asString());
        assertEquals(403, failed.path(scalingPolicy).path("StatusCode").asInt());
        assertEquals(ResourceGroupsTaggingAuthorizer.UNKNOWN_PERMISSION,
                failed.path(scalingPolicy).path("ErrorMessage").asString());
        assertEquals("InternalServiceException", failed.path(object).path("ErrorCode").asString());
        assertEquals(500, failed.path(object).path("StatusCode").asInt());
    }

    /** A caller without the tagging API's own permission is refused the whole call, as before. */
    @Test
    void aCallerWithoutTagTagResourcesIsRefusedTheWholeCall() {
        String queue = queue(ACCOUNT);
        String caller = userWithout(ACCOUNT, statement("sqs:TagQueue", queue));

        Response response = tagRequest(caller, List.of(queue), Map.of("team", "a"));

        assertEquals(400, response.statusCode(), response.asString());
        assertThat(response.asString(), containsString("AccessDeniedException"));
        assertEquals(Map.of(), queueTags(ACCOUNT, queue));
    }

    /** S3's classic grant, PutBucketTagging and GetBucketTagging without s3:TagResource, tags a bucket. */
    @Test
    void aBucketIsTaggedWithS3sClassicTaggingPermissions() {
        String bucket = bucket();
        String arn = "arn:aws:s3:::" + bucket;
        String caller = user(ACCOUNT, """
                {"Effect":"Allow","Action":["s3:PutBucketTagging","s3:GetBucketTagging"],"Resource":"%s"}"""
                .formatted(arn));

        assertTrue(tag(caller, List.of(arn), Map.of("team", "a")).isEmpty());

        assertEquals(Map.of("team", "a"), listedTags(arn));
        untag(ACCOUNT, List.of(arn), List.of("team"));
    }

    /**
     * An account's root is checked on each resource too: its identity allows every action, but the bucket's own policy
     * still refuses it by an explicit Deny. Any one candidate will do, so a Deny of both refuses the tag.
     */
    @Test
    void theRootIsRefusedATagTheBucketsPolicyDeniesEveryCandidateOf() {
        String arn = "arn:aws:s3:::" + bucket();
        denyInBucketPolicy(arn, "s3:PutBucketTagging", "s3:TagResource");

        assertAccessDenied(tag(ACCOUNT, List.of(arn), Map.of("team", "a")), arn, "s3:PutBucketTagging");
        assertEquals(Map.of(), listedTags(arn));
    }

    /** What a bucket also needs is needed whatever the caller, so the bucket's Deny of reading its tags refuses root. */
    @Test
    void theRootIsRefusedATagWhenTheBucketsPolicyDeniesReadingItsTags() {
        String arn = "arn:aws:s3:::" + bucket();
        denyInBucketPolicy(arn, "s3:GetBucketTagging");

        assertAccessDenied(tag(ACCOUNT, List.of(arn), Map.of("team", "a")), arn, "s3:GetBucketTagging");
        assertEquals(Map.of(), listedTags(arn));
    }

    /** An untag is checked for root the same way, on the untag candidates, and the tag stays. */
    @Test
    void theRootIsRefusedAnUntagTheBucketsPolicyDeniesEveryCandidateOf() {
        String arn = "arn:aws:s3:::" + bucket();
        assertTrue(tag(ACCOUNT, List.of(arn), Map.of("team", "a")).isEmpty());
        denyInBucketPolicy(arn, "s3:PutBucketTagging", "s3:UntagResource");

        assertAccessDenied(untag(ACCOUNT, List.of(arn), List.of("team")), arn, "s3:PutBucketTagging");
        assertEquals(Map.of("team", "a"), listedTags(arn));
    }

    /** With no Deny in the bucket's policy, root tags and untags the bucket. */
    @Test
    void theRootTagsAndUntagsABucketWhosePolicyDeniesNothing() {
        String arn = "arn:aws:s3:::" + bucket();

        assertTrue(tag(ACCOUNT, List.of(arn), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(arn));
        assertTrue(untag(ACCOUNT, List.of(arn), List.of("team")).isEmpty());
        assertEquals(Map.of(), listedTags(arn));
    }

    /**
     * An EC2 resource's own keys reach the owning service's check as they reach EC2's own: a grant of ec2:CreateTags
     * for the network interfaces of one VPC tags one there through the tagging API, and a grant for another VPC's does
     * not.
     */
    @Test
    void anEc2GrantConditionedOnTheResourcesVpcHoldsThroughTheTaggingApi() {
        String vpc;
        String other;
        String eni;
        try (Ec2Client ec2 = AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, baseUri)) {
            vpc = ec2.createVpc(r -> r.cidrBlock("10.207.0.0/16")).vpc().vpcId();
            registerEc2Delete(owner -> owner.deleteVpc(r -> r.vpcId(vpc)));
            other = ec2.createVpc(r -> r.cidrBlock("10.208.0.0/16")).vpc().vpcId();
            registerEc2Delete(owner -> owner.deleteVpc(r -> r.vpcId(other)));
            String subnet = ec2.createSubnet(r -> r.vpcId(vpc).cidrBlock("10.207.1.0/24")).subnet().subnetId();
            registerEc2Delete(owner -> owner.deleteSubnet(r -> r.subnetId(subnet)));
            eni = ec2.createNetworkInterface(r -> r.subnetId(subnet)).networkInterface().networkInterfaceId();
            registerEc2Delete(owner -> owner.deleteNetworkInterface(r -> r.networkInterfaceId(eni)));
        }
        String arn = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":network-interface/" + eni;
        String grant = """
                {"Effect":"Allow","Action":"ec2:CreateTags","Resource":"*",
                 "Condition":{"StringEquals":{"ec2:Vpc":"arn:aws:ec2:us-east-1:%s:vpc/%s"}}}""";
        String inItsVpc = user(ACCOUNT, grant.formatted(ACCOUNT, vpc));
        String inAnother = user(ACCOUNT, grant.formatted(ACCOUNT, other));

        assertAccessDenied(tag(inAnother, List.of(arn), Map.of("team", "a")), arn, "ec2:CreateTags");
        assertEquals(Map.of(), listedTags(arn));
        assertTrue(tag(inItsVpc, List.of(arn), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(arn));
    }

    /** "to tag an Amazon S3 bucket, you must also have the s3:GetBucketTagging permission" */
    @Test
    void aBucketIsRefusedToACallerWhoMayNotReadItsTags() {
        String bucket = bucket();
        String arn = "arn:aws:s3:::" + bucket;
        String caller = user(ACCOUNT, statement("s3:PutBucketTagging", arn), statement("s3:TagResource", arn));

        assertAccessDenied(tag(caller, List.of(arn), Map.of("team", "a")), arn, "s3:GetBucketTagging");
        assertEquals(Map.of(), listedTags(arn));
    }

    /**
     * "to tag a Amazon CloudWatch alarm resource, you need permission to call both TagResources and TagResource in the
     * CloudWatch API", with the tags of the request as CloudWatch's own request has them.
     */
    @Test
    void anAlarmIsTaggedByACallerAllowedCloudWatchsTagResource() {
        String alarm = "arn:aws:cloudwatch:us-east-1:" + ACCOUNT + ":alarm:" + uniqueName();
        String caller = user(ACCOUNT);
        String tagger = user(ACCOUNT, """
                {"Effect":"Allow","Action":"cloudwatch:TagResource","Resource":"%s",
                 "Condition":{"StringEquals":{"aws:RequestTag/team":"a"}}}""".formatted(alarm));
        String untagger = user(ACCOUNT, statement("cloudwatch:UntagResource", alarm));

        assertAccessDenied(tag(caller, List.of(alarm), Map.of("team", "a")), alarm, "cloudwatch:TagResource");
        assertAccessDenied(tag(tagger, List.of(alarm), Map.of("team", "b")), alarm, "cloudwatch:TagResource");
        assertEquals(Map.of(), listedTags(alarm));
        assertTrue(tag(tagger, List.of(alarm), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(alarm));
        assertAccessDenied(untag(tagger, List.of(alarm), List.of("team")), alarm, "cloudwatch:UntagResource");
        assertTrue(untag(untagger, List.of(alarm), List.of("team")).isEmpty());
        assertEquals(Map.of(), listedTags(alarm));
    }

    /** "to untag AWS Glue Connection, you must also have the glue:GetConnection permission", which no tag needs. */
    @Test
    void aGlueConnectionIsUntaggedByACallerWhoMayReadItToo() {
        String connection = "arn:aws:glue:us-east-1:" + ACCOUNT + ":connection/" + uniqueName();
        String writer = user(ACCOUNT, statement("glue:TagResource", connection),
                statement("glue:UntagResource", connection));
        String reader = user(ACCOUNT, statement("glue:UntagResource", connection),
                statement("glue:GetConnection", connection));

        assertTrue(tag(writer, List.of(connection), Map.of("team", "a")).isEmpty());
        assertAccessDenied(untag(writer, List.of(connection), List.of("team")), connection, "glue:GetConnection");
        assertEquals(Map.of("team", "a"), listedTags(connection));
        assertTrue(untag(reader, List.of(connection), List.of("team")).isEmpty());
        assertEquals(Map.of(), listedTags(connection));
    }

    /**
     * Tagging an instance through the tagging API makes nothing, so {@code ec2:CreateAction} is not set and a grant of
     * {@code ec2:CreateTags} for launches alone does not reach it, as on AWS.
     */
    @Test
    void anEc2GrantForLaunchesAloneIsRefusedThroughTheTaggingApi() {
        String instance = "arn:aws:ec2:us-east-1:" + ACCOUNT + ":instance/i-" + UUID.randomUUID().toString()
                .replace("-", "").substring(0, 17);
        String launchOnly = user(ACCOUNT, """
                {"Effect":"Allow","Action":"ec2:CreateTags","Resource":"*",
                 "Condition":{"StringEquals":{"ec2:CreateAction":"RunInstances"}}}""");
        String anyTagging = user(ACCOUNT, statement("ec2:CreateTags", "*"));

        assertAccessDenied(tag(launchOnly, List.of(instance), Map.of("team", "a")), instance, "ec2:CreateTags");
        assertEquals(Map.of(), listedTags(instance));
        assertTrue(tag(anyTagging, List.of(instance), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(instance));
        untag(ACCOUNT, List.of(instance), List.of("team"));
    }

    /** An HTTP API is tagged as its own TagResource is authorized, a POST, and a PUT alone does not reach it. */
    @Test
    void anHttpApiIsTaggedWithApiGatewayPostAndRefusedWithPutAlone() {
        String api = "arn:aws:apigateway:us-east-1::/apis/" + UUID.randomUUID().toString().substring(0, 10);
        String put = user(ACCOUNT, statement("apigateway:PUT", "*"), statement("apigateway:PATCH", "*"));
        String post = user(ACCOUNT, statement("apigateway:POST", "*"), statement("apigateway:PATCH", "*"));

        assertAccessDenied(tag(put, List.of(api), Map.of("team", "a")), api, "apigateway:POST");
        assertEquals(Map.of(), listedTags(api));
        assertTrue(tag(post, List.of(api), Map.of("team", "a")).isEmpty());
        assertEquals(Map.of("team", "a"), listedTags(api));
        untag(ACCOUNT, List.of(api), List.of("team"));
    }

    /**
     * Tagging an API Gateway resource also updates it, so the caller needs {@code apigateway:PATCH} on the resource
     * itself beside the method on its tags resource ("To update the tags for a resource, the user must have PATCH
     * permissions for that resource"): a REST API and an HTTP API are refused without it, both to tag and to untag,
     * and written with it.
     */
    @Test
    void anApiGatewayResourceIsRefusedWithoutPatchOnItselfAndWrittenWithIt() {
        String id = UUID.randomUUID().toString().substring(0, 10);
        String methods = user(ACCOUNT, statement("apigateway:PUT", "*"), statement("apigateway:POST", "*"),
                statement("apigateway:DELETE", "*"));
        String withPatch = user(ACCOUNT, statement("apigateway:PUT", "*"), statement("apigateway:POST", "*"),
                statement("apigateway:DELETE", "*"), statement("apigateway:PATCH", "*"));
        for (String api : List.of("arn:aws:apigateway:us-east-1::/restapis/" + id,
                "arn:aws:apigateway:us-east-1::/apis/" + id)) {
            assertAccessDenied(tag(methods, List.of(api), Map.of("team", "a")), api, "apigateway:PATCH");
            assertEquals(Map.of(), listedTags(api), api);
            assertTrue(tag(withPatch, List.of(api), Map.of("team", "a")).isEmpty(), api);
            assertEquals(Map.of("team", "a"), listedTags(api), api);
            assertAccessDenied(untag(methods, List.of(api), List.of("team")), api, "apigateway:PATCH");
            assertEquals(Map.of("team", "a"), listedTags(api), api);
            assertTrue(untag(withPatch, List.of(api), List.of("team")).isEmpty(), api);
            assertEquals(Map.of(), listedTags(api), api);
        }
    }

    /**
     * The PATCH is checked with the API's own tags as {@code aws:ResourceTag/<key>}, so the API Gateway guide's Deny
     * on a resource tag refuses tagging and untagging the API through the tagging API, as it refuses its own calls.
     */
    @Test
    void aDenyOnARestApisOwnTagRefusesTaggingAndUntaggingIt() {
        String api = restApi(Map.of("env", "prod"));
        String caller = user(ACCOUNT, statement("apigateway:*", "*"), """
                {"Effect":"Deny","Action":"apigateway:*","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/env":"prod"}}}""");

        assertAccessDenied(tag(caller, List.of(api), Map.of("team", "a")), api, "apigateway:PATCH");
        assertAccessDenied(untag(caller, List.of(api), List.of("env")), api, "apigateway:PATCH");
        assertEquals(Map.of("env", "prod"), listedTags(api));
    }

    /** The same answers over rpc-v2-cbor, whose requests reach the same handler. */
    @Test
    void theSameAnswersHoldOverRpcV2Cbor() throws Exception {
        String allowed = queue(ACCOUNT);
        String refused = queue(ACCOUNT);
        String caller = user(ACCOUNT, statement("sqs:TagQueue", allowed));
        ObjectNode body = JSON.createObjectNode();
        body.putArray("ResourceARNList").add(allowed).add(refused);
        body.putObject("Tags").put("team", "a");

        Response response = given().port(baseUri.getPort())
                .header("Authorization", auth(caller, "tagging"))
                .header("smithy-protocol", "rpc-v2-cbor")
                .contentType("application/cbor").accept("application/cbor")
                .body(CBOR.writeValueAsBytes(body))
                .post("/service/ResourceGroupsTaggingAPI_20170126/operation/TagResources");

        assertEquals(200, response.statusCode());
        JsonNode failed = CBOR.readTree(response.asByteArray()).path("FailedResourcesMap");
        assertEquals(List.of(refused), fieldNames(failed));
        assertAccessDenied(failed, refused, "sqs:TagQueue");
        assertEquals(Map.of("team", "a"), queueTags(ACCOUNT, allowed));
        assertEquals(Map.of(), queueTags(ACCOUNT, refused));
    }

    private static void assertAccessDenied(JsonNode failed, String arn, String action) {
        JsonNode entry = failed.path(arn);
        assertEquals("AccessDeniedException", entry.path("ErrorCode").asString(), failed.toString());
        assertEquals(403, entry.path("StatusCode").asInt(), failed.toString());
        assertThat(entry.path("ErrorMessage").asString(), containsString("is not authorized to perform: " + action));
    }

    private static List<String> fieldNames(JsonNode node) {
        List<String> names = new ArrayList<>();
        node.propertyNames().iterator().forEachRemaining(names::add);
        return names;
    }

    private JsonNode tag(String caller, List<String> arns, Map<String, String> tags) {
        Response response = tagRequest(caller, arns, tags);
        assertEquals(200, response.statusCode(), response.asString());
        return JSON.readTree(response.asByteArray()).path("FailedResourcesMap");
    }

    private Response tagRequest(String caller, List<String> arns, Map<String, String> tags) {
        ObjectNode body = JSON.createObjectNode();
        arns.forEach(body.putArray("ResourceARNList")::add);
        ObjectNode tagged = body.putObject("Tags");
        tags.forEach(tagged::put);
        return tagging(caller, "TagResources", body);
    }

    private JsonNode untag(String caller, List<String> arns, List<String> keys) {
        ObjectNode body = JSON.createObjectNode();
        arns.forEach(body.putArray("ResourceARNList")::add);
        keys.forEach(body.putArray("TagKeys")::add);
        Response response = tagging(caller, "UntagResources", body);
        assertEquals(200, response.statusCode(), response.asString());
        return JSON.readTree(response.asByteArray()).path("FailedResourcesMap");
    }

    private Response tagging(String caller, String action, ObjectNode body) {
        return given().port(baseUri.getPort())
                .header("Authorization", auth(caller, "tagging"))
                .header("X-Amz-Target", TARGET + action)
                .contentType("application/x-amz-json-1.1")
                .body(body.toString().getBytes(StandardCharsets.UTF_8))
                .post("/");
    }

    /** A VPC of {@code account} EC2 does not hold, so that the tagging store alone keeps its tags, by its ARN. */
    private static String vpc(String account) {
        return "arn:aws:ec2:us-east-1:" + account + ":vpc/vpc-" + UUID.randomUUID().toString().replace("-", "")
                .substring(0, 17);
    }

    private String queue(String account) {
        String name = "tagging-" + UUID.randomUUID().toString().substring(0, 12);
        try (SqsClient sqs = sqs(account)) {
            String url = sqs.createQueue(r -> r.queueName(name)).queueUrl();
            registerDelete(() -> sqs(account), owner -> owner.deleteQueue(r -> r.queueUrl(url)));
        }
        return "arn:aws:sqs:us-east-1:" + account + ":" + name;
    }

    private Map<String, String> queueTags(String account, String queueArn) {
        try (SqsClient sqs = sqs(account)) {
            String url = sqs.getQueueUrl(r -> r.queueName(queueArn.substring(queueArn.lastIndexOf(':') + 1)))
                    .queueUrl();
            return sqs.listQueueTags(r -> r.queueUrl(url)).tags();
        }
    }

    private String secret() {
        try (SecretsManagerClient secrets = secrets()) {
            String arn = secrets.createSecret(r -> r.name(uniqueName()).secretString("value")).arn();
            registerDelete(this::secrets,
                    owner -> owner.deleteSecret(r -> r.secretId(arn).forceDeleteWithoutRecovery(true)));
            return arn;
        }
    }

    private Map<String, String> secretTags(String arn) {
        try (SecretsManagerClient secrets = secrets()) {
            Map<String, String> tags = new LinkedHashMap<>();
            secrets.describeSecret(r -> r.secretId(arn)).tags().forEach(tag -> tags.put(tag.key(), tag.value()));
            return tags;
        }
    }

    private SecretsManagerClient secrets() {
        return AwsTestClients.create(SecretsManagerClient.builder(), ACCOUNT, Region.US_EAST_1, baseUri);
    }

    /** A REST API of the account carrying {@code tags}, by its ARN, deleted after the test. */
    private String restApi(Map<String, String> tags) {
        try (ApiGatewayClient apigateway = AwsTestClients.create(ApiGatewayClient.builder(), ACCOUNT, Region.US_EAST_1,
                baseUri)) {
            String id = apigateway.createRestApi(r -> r.name("tagging-" + UUID.randomUUID().toString().substring(0, 8))
                    .tags(tags)).id();
            registerDelete(() -> AwsTestClients.create(ApiGatewayClient.builder(), ACCOUNT, Region.US_EAST_1, baseUri),
                    owner -> owner.deleteRestApi(r -> r.restApiId(id)));
            return "arn:aws:apigateway:us-east-1::/restapis/" + id;
        }
    }

    private EcsClient ecs() {
        return AwsTestClients.create(EcsClient.builder(), ACCOUNT, Region.US_EAST_1, baseUri);
    }

    private static String uniqueName() {
        return "tagging-" + UUID.randomUUID().toString().substring(0, 12);
    }

    private static String clusterArn(String name) {
        return "arn:aws:ecs:us-east-1:" + ACCOUNT + ":cluster/" + name;
    }

    private SqsClient sqs(String account) {
        return AwsTestClients.create(SqsClient.builder(), account, Region.US_EAST_1, baseUri);
    }

    private String stream() {
        String name = uniqueName();
        try (KinesisClient kinesis = kinesis()) {
            kinesis.createStream(r -> r.streamName(name).shardCount(1));
        }
        registerDelete(this::kinesis, owner -> owner.deleteStream(r -> r.streamName(name)));
        return "arn:aws:kinesis:us-east-1:" + ACCOUNT + ":stream/" + name;
    }

    private KinesisClient kinesis() {
        return AwsTestClients.create(KinesisClient.builder(), ACCOUNT, Region.US_EAST_1, baseUri);
    }

    private String bucket() {
        String name = "tagging-" + UUID.randomUUID().toString().substring(0, 12);
        try (S3Client s3 = s3()) {
            s3.createBucket(r -> r.bucket(name));
        }
        registerDelete(this::s3, owner -> owner.deleteBucket(r -> r.bucket(name)));
        return name;
    }

    /** The tags the tagging API lists for {@code arn}, read by the account's root. */
    private Map<String, String> listedTags(String arn) {
        ObjectNode body = JSON.createObjectNode();
        body.putArray("ResourceARNList").add(arn);
        Response response = tagging(ACCOUNT, "GetResources", body);
        assertEquals(200, response.statusCode(), response.asString());
        Map<String, String> tags = new LinkedHashMap<>();
        for (JsonNode mapping : JSON.readTree(response.asByteArray()).path("ResourceTagMappingList")) {
            for (JsonNode tag : mapping.path("Tags")) {
                tags.put(tag.path("Key").asString(), tag.path("Value").asString());
            }
        }
        return tags;
    }

    /** Puts a policy on the bucket {@code arn} names that denies {@code actions} on it to every principal. */
    private void denyInBucketPolicy(String arn, String... actions) {
        String policy = """
                {"Version":"2012-10-17","Statement":[{"Effect":"Deny","Principal":"*","Action":%s,"Resource":"%s"}]}"""
                .formatted(JSON.valueToTree(List.of(actions)).toString(), arn);
        try (S3Client s3 = s3()) {
            s3.putBucketPolicy(r -> r.bucket(arn.substring("arn:aws:s3:::".length())).policy(policy));
        }
    }

    private S3Client s3() {
        return AwsTestClients.create(S3Client.builder().forcePathStyle(true), ACCOUNT, Region.US_EAST_1, baseUri);
    }

    private void registerEc2Delete(Consumer<Ec2Client> delete) {
        registerDelete(() -> AwsTestClients.create(Ec2Client.builder(), ACCOUNT, Region.US_EAST_1, baseUri), delete);
    }

    /** One delete, run after the test on a client of its own, so a failed delete skips no other. */
    private <C extends SdkClient> void registerDelete(Supplier<C> client, Consumer<C> delete) {
        cleanup.register(() -> {
            try (C owner = client.get()) {
                delete.accept(owner);
            }
        });
    }

    private String glueJob() {
        String name = "tagging-" + UUID.randomUUID().toString().substring(0, 12);
        ObjectNode job = JSON.createObjectNode().put("Name", name)
                .put("Role", "arn:aws:iam::" + ACCOUNT + ":role/tagging-glue");
        job.putObject("Command").put("Name", "glueetl").put("ScriptLocation", "s3://tagging-scripts/job.py");
        Response created = glue("CreateJob", job);
        assertEquals(200, created.statusCode(), created.asString());
        cleanup.register(() -> glue("DeleteJob", JSON.createObjectNode().put("JobName", name)));
        return "arn:aws:glue:us-east-1:" + ACCOUNT + ":job/" + name;
    }

    private Response glue(String action, ObjectNode body) {
        return GlueRequests.call(action, ACCOUNT, "us-east-1", body.toString()).extract().response();
    }

    private Map<String, String> glueTags(String arn) {
        Response response = glue("GetTags", JSON.createObjectNode().put("ResourceArn", arn));
        assertEquals(200, response.statusCode(), response.asString());
        Map<String, String> tags = new LinkedHashMap<>();
        JSON.readTree(response.asByteArray()).path("Tags").properties()
                .forEach(tag -> tags.put(tag.getKey(), tag.getValue().asString()));
        return tags;
    }

    /** A user of {@code account} allowed the tagging API's own actions and {@code statements} beside them. */
    private String user(String account, String... statements) {
        return namedUser(account, "tagging-" + UUID.randomUUID().toString().substring(0, 8), statements);
    }

    private String namedUser(String account, String name, String... statements) {
        String[] all = new String[statements.length + 1];
        all[0] = TAGGING;
        System.arraycopy(statements, 0, all, 1, statements.length);
        return userWithPolicy(account, name, policy(all));
    }

    /** A user of {@code account} allowed {@code statements} and not the tagging API's own actions. */
    private String userWithout(String account, String... statements) {
        return userWithPolicy(account, "tagging-" + UUID.randomUUID().toString().substring(0, 8), policy(statements));
    }

    private String userWithPolicy(String account, String name, String document) {
        String key = EnforcementFixtures.createUser(cleanup, baseUri.getPort(), auth(account, "iam"), name)
                .accessKeyId();
        EnforcementFixtures.putUserPolicy(baseUri.getPort(), auth(account, "iam"), name, "tagging", document);
        return key;
    }

    /** A statement of {@code effect} on {@code action} for what is tagged {@code key} with {@code value}. */
    private static String untagWhere(String effect, String action, String key, String value) {
        return """
                {"Effect":"%s","Action":"%s","Resource":"*",
                 "Condition":{"StringEquals":{"aws:ResourceTag/%s":"%s"}}}""".formatted(effect, action, key, value);
    }

    private static String statement(String action, String resource) {
        return "{\"Effect\":\"Allow\",\"Action\":\"" + action + "\",\"Resource\":\"" + resource + "\"}";
    }

    private static String policy(String... statements) {
        return "{\"Version\":\"2012-10-17\",\"Statement\":[" + String.join(",", statements) + "]}";
    }

    private Response iam(String account, String action, Map<String, String> params) {
        return given().port(baseUri.getPort())
                .header("Authorization", auth(account, "iam"))
                .formParam("Action", action)
                .formParams(params)
                .post("/");
    }

    private Response org(String account, String action, Map<String, String> body) {
        ObjectNode request = JSON.createObjectNode();
        body.forEach(request::put);
        return OrganizationsRequests.request(account, action, request.toString()).port(baseUri.getPort()).post("/");
    }
}
