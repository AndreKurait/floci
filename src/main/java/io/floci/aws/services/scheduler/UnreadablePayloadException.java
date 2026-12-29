package io.floci.aws.services.scheduler;

import io.floci.aws.core.common.AwsException;

/**
 * Why Scheduler could not decrypt a schedule's payload for a delivery, as AWS KMS refuses it: neither the target nor
 * the dead-letter queue gets the payload then.
 */
final class UnreadablePayloadException extends AwsException {

    UnreadablePayloadException(String errorCode, String message) {
        super(errorCode, message, 400);
    }
}
