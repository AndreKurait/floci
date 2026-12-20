package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

/**
 * Where a request one service sends another as a JSON object of the SDK's input members, as a Scheduler or EventBridge
 * v2 universal target sends one, carries each member the request condition key table reads a key from.
 */
class RequestConditionKeysTest {

    /**
     * A member a direct request sends in a header, or in a body the SDK's input wraps in a member of its own, is at the
     * path the SDK's input gives it: a PutObject's {@code ACL} for {@code x-amz-acl}, and a CreateBucket's
     * {@code LocationConstraint} inside its {@code CreateBucketConfiguration}.
     */
    @Test
    void aMemberSentOutsideTheBodyIsAtTheSdkInputsPath() {
        assertEquals("ACL", RequestConditionKeys.inputMember("s3:PutObject", "^x-amz-acl"));
        assertEquals("GrantRead", RequestConditionKeys.inputMember("s3:PutObject", "^x-amz-grant-read"));
        assertEquals("ServerSideEncryption",
                RequestConditionKeys.inputMember("s3:PutObject", "^x-amz-server-side-encryption"));
        assertEquals("StorageClass", RequestConditionKeys.inputMember("s3:PutObject", "^x-amz-storage-class"));
        assertEquals("CreateBucketConfiguration.LocationConstraint",
                RequestConditionKeys.inputMember("s3:CreateBucket", "LocationConstraint"));
    }

    /** A member the SDK's input names as the request carries it is at its own path. */
    @Test
    void aMemberTheSdkNamesAsTheRequestCarriesItIsAtItsOwnPath() {
        assertEquals("DbUser", RequestConditionKeys.inputMember("redshift:GetClusterCredentials", "DbUser"));
        assertEquals("^x-amz-no-such-header",
                RequestConditionKeys.inputMember("s3:PutObject", "^x-amz-no-such-header"));
    }

    /**
     * Every member the table reads a key from in a header, a query parameter or a label of the URI has a path in the
     * SDK's input, so a regeneration leaving one out fails here rather than leaving its key unread in such a request.
     */
    @Test
    void everyMemberSentOutsideTheBodyHasAnSdkInputPath() {
        List<String> unread = new ArrayList<>();
        RequestConditionKeys.section("members").properties().forEach(action -> action.getValue().properties()
                .forEach(key -> key.getValue().forEach(node -> {
                    String member = JsonNodes.asText(node);
                    if ((member.startsWith("^") || member.startsWith("?") || member.startsWith("/"))
                            && member.equals(RequestConditionKeys.inputMember(action.getKey(), member))) {
                        unread.add(action.getKey() + " " + member);
                    }
                })));

        assertFalse(RequestConditionKeys.section("inputMembers").isEmpty());
        assertEquals(List.of(), unread);
    }
}
