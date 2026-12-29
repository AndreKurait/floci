package io.floci.aws.services.sns.model;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.services.sqs.model.MessageAttributeValue;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.Map;

/**
 * A message in the archive of a FIFO topic, as it was published.
 *
 * @param publishedAt the message's {@code Timestamp}, in milliseconds as notifications show it
 * @param kmsKey the key the topic was encrypted with then, or null
 * @param sequenceNumber its {@code SequenceNumber}, or null for one published to a standard topic or archived before
 *        Floci gave them. The archive stores it in the record's key
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
@JsonInclude(JsonInclude.Include.NON_NULL)
public record ArchivedMessage(String topicArn, String messageId, Instant publishedAt, String message, String subject,
                              String messageStructure, Map<String, MessageAttributeValue> attributes,
                              String messageGroupId, String deduplicationId, String kmsKey, String sequenceNumber) {

    /** The message with another sequence number, or with none. */
    public ArchivedMessage withSequenceNumber(String number) {
        return new ArchivedMessage(topicArn, messageId, publishedAt, message, subject, messageStructure, attributes,
                messageGroupId, deduplicationId, kmsKey, number);
    }
}
