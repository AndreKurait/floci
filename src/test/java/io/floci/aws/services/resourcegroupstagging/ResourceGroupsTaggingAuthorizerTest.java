package io.floci.aws.services.resourcegroupstagging;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.IamEnforcementFilter;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Each resource a tagging API write names is checked for the tagging permission of the service that owns it: any one
 * of its type's candidates, every action it also needs, and a refusal for a type whose permission is not known.
 */
class ResourceGroupsTaggingAuthorizerTest {

    private static final String AUTHORIZATION = "AWS4-HMAC-SHA256 Credential=AKIAEXAMPLE/20261220/us-east-1/tagging/"
            + "aws4_request, SignedHeaders=host, Signature=0";
    private static final String QUEUE = "arn:aws:sqs:us-east-1:000000000000:q1";
    private static final String BUCKET = "arn:aws:s3:::my-bucket";
    private static final IamEnforcementFilter.CallerRefusal REFUSED = new IamEnforcementFilter.CallerRefusal(
            "arn:aws:iam::000000000000:user/u", "because no identity-based policy allows the action",
            "User: arn:aws:iam::000000000000:user/u is not authorized to perform: sqs:TagQueue on resource: " + QUEUE);

    private IamEnforcementFilter filter;
    private ResourceGroupsTaggingAuthorizer authorizer;

    @BeforeEach
    void setUp() {
        filter = mock(IamEnforcementFilter.class);
        when(filter.checksCaller(AUTHORIZATION)).thenReturn(true);
        when(filter.taggingEntryRefusal(eq(AUTHORIZATION), anyString(), anyString(), any()))
                .thenReturn(Optional.empty());
        authorizer = new ResourceGroupsTaggingAuthorizer(filter);
    }

    @Test
    void aQueueIsCheckedForSqsTagQueueWithTheTagsItWrites() {
        assertEquals(Optional.empty(), authorizer.forTagging(AUTHORIZATION, Map.of("team", "a")).refusal(QUEUE));
        verify(filter).taggingEntryRefusal(AUTHORIZATION, "sqs:TagQueue", QUEUE,
                Map.of("aws:RequestTag/team", List.of("a"), "aws:TagKeys", List.of("team")));
    }

    @Test
    void aRefusedCandidateIsTheArnsAccessDeniedWithIamsSentence() {
        when(filter.taggingEntryRefusal(AUTHORIZATION, "sqs:UntagQueue", QUEUE, Map.of("aws:TagKeys", List.of("team"))))
                .thenReturn(Optional.of(REFUSED));

        AwsException refused = authorizer.forUntagging(AUTHORIZATION, List.of("team")).refusal(QUEUE).orElseThrow();

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals(REFUSED.message(), refused.getMessage());
    }

    /** Any one of a bucket's native tagging actions will do, and reading its tags is needed beside it. */
    @Test
    void anyOneCandidateWillDoButEveryAlsoActionIsNeeded() {
        when(filter.taggingEntryRefusal(eq(AUTHORIZATION), eq("s3:TagResource"), eq(BUCKET), any()))
                .thenReturn(Optional.of(REFUSED));
        assertEquals(Optional.empty(), authorizer.forTagging(AUTHORIZATION, Map.of("k", "v")).refusal(BUCKET));

        when(filter.taggingEntryRefusal(eq(AUTHORIZATION), eq("s3:GetBucketTagging"), eq(BUCKET), any()))
                .thenReturn(Optional.of(REFUSED));
        assertEquals("AccessDeniedException", authorizer.forTagging(AUTHORIZATION, Map.of("k", "v")).refusal(BUCKET)
                .orElseThrow().getErrorCode());
    }

    /**
     * An API Gateway resource is tagged by method on its tags resource and also needs {@code apigateway:PATCH} on the
     * resource itself, where its own tags decide: a PATCH refused there refuses the write, on either side.
     */
    @Test
    void anApiGatewayResourceAlsoNeedsPatchOnItself() {
        String api = "arn:aws:apigateway:us-east-1::/restapis/a1b2c3";
        String tags = "arn:aws:apigateway:us-east-1::/tags/"
                + "arn%3Aaws%3Aapigateway%3Aus-east-1%3A%3A%2Frestapis%2Fa1b2c3";
        assertEquals(Optional.empty(), authorizer.forTagging(AUTHORIZATION, Map.of("k", "v")).refusal(api));
        verify(filter).taggingEntryRefusal(eq(AUTHORIZATION), eq("apigateway:PUT"), eq(tags), any());
        verify(filter).taggingEntryRefusal(eq(AUTHORIZATION), eq("apigateway:PATCH"), eq(api), any());
        verify(filter, never()).taggingEntryRefusal(eq(AUTHORIZATION), eq("apigateway:PATCH"), eq(tags), any());

        when(filter.taggingEntryRefusal(eq(AUTHORIZATION), eq("apigateway:PATCH"), eq(api), any()))
                .thenReturn(Optional.of(REFUSED));
        assertEquals("AccessDeniedException", authorizer.forTagging(AUTHORIZATION, Map.of("k", "v")).refusal(api)
                .orElseThrow().getErrorCode());
        assertEquals("AccessDeniedException", authorizer.forUntagging(AUTHORIZATION, List.of("k")).refusal(api)
                .orElseThrow().getErrorCode());
    }

    @Test
    void whenEveryCandidateIsRefusedTheFirstRefusalIsTheAnswer() {
        IamEnforcementFilter.CallerRefusal second = new IamEnforcementFilter.CallerRefusal("c", "r", "second");
        when(filter.taggingEntryRefusal(eq(AUTHORIZATION), eq("s3:PutBucketTagging"), eq(BUCKET), any()))
                .thenReturn(Optional.of(REFUSED));
        when(filter.taggingEntryRefusal(eq(AUTHORIZATION), eq("s3:TagResource"), eq(BUCKET), any()))
                .thenReturn(Optional.of(second));

        assertEquals(REFUSED.message(), authorizer.forTagging(AUTHORIZATION, Map.of("k", "v")).refusal(BUCKET)
                .orElseThrow().getMessage());
        verify(filter, never()).taggingEntryRefusal(eq(AUTHORIZATION), eq("s3:GetBucketTagging"), anyString(), any());
    }

    /** A type the tagging API does not tag is answered as one it does not support, and nothing is checked. */
    @Test
    void anObjectIsAnUnsupportedResourceType() {
        AwsException refused = authorizer.forTagging(AUTHORIZATION, Map.of("k", "v"))
                .refusal("arn:aws:s3:::my-bucket/key.txt").orElseThrow();

        assertEquals("InternalServiceException", refused.getErrorCode());
        assertEquals(500, refused.getHttpStatus());
    }

    /** A type whose permission the tables do not give is refused, never allowed on tag:TagResources alone. */
    @Test
    void anUnmappedResourceIsRefused() {
        AwsException refused = authorizer.forTagging(AUTHORIZATION, Map.of("k", "v"))
                .refusal("arn:aws:nosuchservice:us-east-1:000000000000:thing/t1").orElseThrow();

        assertEquals("AccessDeniedException", refused.getErrorCode());
        assertEquals(403, refused.getHttpStatus());
        assertEquals(ResourceGroupsTaggingAuthorizer.UNKNOWN_PERMISSION, refused.getMessage());
    }

    /** A caller IAM does not evaluate, as with enforcement off, is not checked for any resource. */
    @Test
    void aCallerIamDoesNotEvaluateIsNotChecked() {
        when(filter.checksCaller(AUTHORIZATION)).thenReturn(false);

        ResourceGroupsTaggingService.ArnAuthorizer unchecked = authorizer.forTagging(AUTHORIZATION, Map.of("k", "v"));

        assertTrue(unchecked.refusal("arn:aws:nosuchservice:us-east-1:000000000000:thing/t1").isEmpty());
        assertTrue(unchecked.refusal(QUEUE).isEmpty());
        verify(filter, never()).taggingEntryRefusal(anyString(), anyString(), anyString(), any());
    }

    /** API Gateway's tagging is checked as the method of the API's own TagResource, on its tags resource. */
    @Test
    void anHttpApiIsCheckedAsAPostOnItsTagsResource() {
        String api = "arn:aws:apigateway:us-east-1::/apis/a1";
        authorizer.forTagging(AUTHORIZATION, Map.of("k", "v")).refusal(api);

        verify(filter).taggingEntryRefusal(eq(AUTHORIZATION), eq("apigateway:POST"),
                eq("arn:aws:apigateway:us-east-1::/tags/arn%3Aaws%3Aapigateway%3Aus-east-1%3A%3A%2Fapis%2Fa1"), any());
    }
}
