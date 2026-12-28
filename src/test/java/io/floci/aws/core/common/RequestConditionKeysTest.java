package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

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
    /** A case holds where each of its members holds one of the values it takes. */
    @ParameterizedTest
    @CsvSource(delimiter = '|', emptyValue = "", nullValues = "-", textBlock = """
            on    | on    | true
            on    | ' ON '| true
            on    | off   | false
            on    | -     | false
            ''    | -     | true
            ''    | ' '   | true
            ''    | on    | false
            *     | on    | true
            *     | -     | false
            1     | 01    | true
            1     | 2     | false
            >1    | +2    | true
            >1    | 1     | false
            >1    | -1    | false
            >1    | 99999999999999999999 | true
            >1    | two   | false
            on,'' | -     | true
            on    | on;off | false
            on,off | on;off | true
            """)
    void aCaseTakesWhatItsMemberMayHold(String accepted, String given, boolean holds) {
        RequestConditionKeys.MemberCase one = new RequestConditionKeys.MemberCase(
                Map.of("Mode", List.of(accepted.replace("''", "").split(",", -1))), "true");
        assertEquals(holds, one.holds(member -> given == null || !"Mode".equals(member) ? List.of()
                : List.of(given.split(";"))));
    }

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
