package io.floci.aws.core.common;

import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ReservedTagKeysTest {

    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    @Test
    void aKeyIsReservedWhenItBeginsWithTheAwsPrefixInAnyLetterCase() {
        assertTrue(ReservedTagKeys.isReserved("aws:cloudformation:stack-name"));
        assertTrue(ReservedTagKeys.isReserved("AWS:owner"));
        assertTrue(ReservedTagKeys.isReserved("aWs:"));
    }

    @Test
    void aKeyThatOnlyContainsOrResemblesThePrefixIsNotReserved() {
        assertFalse(ReservedTagKeys.isReserved("team-aws:owner"));
        assertFalse(ReservedTagKeys.isReserved("aws-owner"));
        assertFalse(ReservedTagKeys.isReserved("aws"));
        assertFalse(ReservedTagKeys.isReserved(""));
        assertFalse(ReservedTagKeys.isReserved(null));
    }

    @Test
    void aServiceWithARecordedAnswerRefusesWithItsOwnCodeStatusAndMessage() {
        ReservedTagKeys.Refusal kms = ReservedTagKeys.ofKeys("kms:TagResource", List.of("aws:x"), List.of(), false)
                .orElseThrow();
        assertEquals("TagException", kms.code());
        assertEquals(400, kms.status());
        assertEquals("Tags beginning with aws: are reserved", kms.message());

        ReservedTagKeys.Refusal cloudwatch = ReservedTagKeys
                .ofKeys("cloudwatch:TagResource", List.of("AWS:x"), List.of(), false).orElseThrow();
        assertEquals("AccessDenied", cloudwatch.code());
        assertEquals(403, cloudwatch.status());
    }

    @Test
    void theKeyIsNamedInTheMessageOfAServiceThatNamesIt() {
        ReservedTagKeys.Refusal dynamodb = ReservedTagKeys
                .ofKeys("dynamodb:TagResource", List.of("aws:reserved"), List.of(), false).orElseThrow();
        assertEquals("ValidationException", dynamodb.code());
        assertEquals("Tag Key cannot be prefixed with aws:, Key: aws:reserved", dynamodb.message());
    }

    @Test
    void theIndexOfTheFirstReservedKeyIsNamedInTheMessageOfAServiceThatNamesIt() {
        ReservedTagKeys.Refusal firehose = ReservedTagKeys
                .ofKeys("firehose:TagDeliveryStream", List.of("a", "b", "aws:c"), List.of(), false).orElseThrow();
        assertTrue(firehose.message().contains("'tags.3.member.key'"), firehose.message());
    }

    @Test
    void aServiceThatAnswersAnotherLetterCaseDifferentlyDoesSo() {
        String lower = ReservedTagKeys.ofKeys("s3:PutBucketTagging", List.of("aws:x"), List.of(), true)
                .orElseThrow().message();
        String upper = ReservedTagKeys.ofKeys("s3:PutBucketTagging", List.of("AWS:x"), List.of(), true)
                .orElseThrow().message();
        assertEquals("System tags cannot be added/updated by requester", lower);
        assertTrue(upper.contains("case insensitive"), upper);
    }

    @Test
    void aServiceWithNoRecordedAnswerIsRefusedInTheCodeOfItsProtocol() {
        ReservedTagKeys.Refusal json = ReservedTagKeys
                .ofKeys("nosuchservice:TagResource", List.of("aws:x"), List.of(), false).orElseThrow();
        ReservedTagKeys.Refusal xml = ReservedTagKeys
                .ofKeys("nosuchservice:TagResource", List.of("aws:x"), List.of(), true).orElseThrow();
        assertEquals("ValidationException", json.code());
        assertEquals("InvalidParameterValue", xml.code());
        assertEquals(400, json.status());
        assertEquals("Tag keys starting with 'aws:' are reserved for AWS use.", json.message());
    }

    @Test
    void aReservedKeyBeingRemovedIsRefusedAsOneBeingAdded() {
        assertTrue(ReservedTagKeys.ofKeys("sns:UntagResource", List.of(), List.of("ok", "aws:x"), false).isPresent());
        assertTrue(ReservedTagKeys.ofKeys("sns:UntagResource", List.of(), List.of("ok", "team-aws:x"), false)
                .isEmpty());
    }

    @Test
    void aServiceWhoseOwnCheckRefusesIsAskedAndItsAnswerIsGiven() {
        ReservedTagKeys.Refusal ec2 = ReservedTagKeys
                .ofKeys("ec2:CreateTags", List.of("aws:x"), List.of(), false).orElseThrow();
        assertEquals("InvalidParameterValue", ec2.code());
        assertEquals("Value ( aws:x ) for parameter key is invalid. Tag keys starting with 'aws:' are reserved for "
                + "internal use", ec2.message());
    }

    @Test
    void theSessionTagsOfStsAreNotResourceTagsAndAreNotRead() {
        assertFalse(ReservedTagKeys.reads("sts:AssumeRole"));
        assertFalse(ReservedTagKeys.reads("sts:TagSession"));
    }

    @Test
    void anOperationTheTableOfTagsDoesNotReadIsNotRead() {
        assertFalse(ReservedTagKeys.reads("sqs:SendMessage"));
        assertFalse(ReservedTagKeys.reads("nosuchservice:TagResource"));
        assertFalse(ReservedTagKeys.reads(null));
        assertFalse(ReservedTagKeys.reads("TagResource"));
        assertTrue(ReservedTagKeys.reads("sqs:TagQueue"));
    }

    @Test
    void aJsonRequestIsReadAsTheServiceReadsItsTags() throws Exception {
        Optional<ReservedTagKeys.Refusal> kms = ReservedTagKeys.ofBody("kms:CreateKey", MAPPER.readTree(
                "{\"Tags\":[{\"TagKey\":\"ok\",\"TagValue\":\"v\"},{\"TagKey\":\"aws:x\",\"TagValue\":\"v\"}]}"));
        assertEquals("TagException", kms.orElseThrow().code());

        Optional<ReservedTagKeys.Refusal> sqs = ReservedTagKeys.ofBody("sqs:TagQueue", MAPPER.readTree(
                "{\"QueueUrl\":\"u\",\"Tags\":{\"AWS:x\":\"v\"}}"));
        assertEquals("InvalidParameterValue", sqs.orElseThrow().code());

        assertTrue(ReservedTagKeys.ofBody("kms:CreateKey", MAPPER.readTree(
                "{\"Tags\":[{\"TagKey\":\"team-aws:x\",\"TagValue\":\"v\"}]}")).isEmpty());
        assertTrue(ReservedTagKeys.ofBody("kms:CreateKey", null).isEmpty());
    }

    @Test
    void aFormRequestIsReadAsTheServiceReadsItsTags() {
        Optional<ReservedTagKeys.Refusal> refusal = ReservedTagKeys.ofForm("sns:CreateTopic", Map.of(
                "Name", "t", "Tags.member.1.Key", "aws:x", "Tags.member.1.Value", "v"));
        assertEquals("InvalidParameter", refusal.orElseThrow().code());

        assertTrue(ReservedTagKeys.ofForm("sns:CreateTopic", Map.of(
                "Name", "t", "Tags.member.1.Key", "team-aws:x", "Tags.member.1.Value", "v")).isEmpty());
    }

    @Test
    void aHandlerThatTakesTheKeysItselfRefusesWithWhatTheTableGives() {
        AwsException refusal = assertThrows(AwsException.class, () -> ReservedTagKeys
                .requireNone("tag:TagResources", List.of("aws:x"), List.of(), false));
        assertEquals("InvalidParameterException", refusal.getErrorCode());
        assertEquals(400, refusal.getHttpStatus());
        ReservedTagKeys.requireNone("tag:TagResources", List.of("env"), List.of(), false);
    }
}
