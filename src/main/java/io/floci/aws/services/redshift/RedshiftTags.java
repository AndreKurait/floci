package io.floci.aws.services.redshift;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SystemTags;

import java.util.Locale;
import java.util.Map;

/** The limits Redshift places on the tags of any of its resources. */
final class RedshiftTags {

    private static final int MAX_TAGS = 50;
    private static final int MAX_KEY_LENGTH = 128;
    private static final int MAX_VALUE_LENGTH = 256;

    private RedshiftTags() {
    }

    /** Refuses more tags than a resource can have; those CloudFormation is giving it don't count. */
    static void requireCount(Map<String, String> tags) {
        if (SystemTags.counted(tags) > MAX_TAGS) {
            throw new AwsException("TagLimitExceededFault", "You have exceeded the number of tags allowed.", 400);
        }
    }

    static void validate(Map<String, String> tags) {
        if (tags == null) {
            return;
        }
        requireCount(tags);
        for (Map.Entry<String, String> tag : tags.entrySet()) {
            String key = tag.getKey();
            String value = tag.getValue();
            if (key == null || key.isBlank() || key.length() > MAX_KEY_LENGTH
                    || key.toLowerCase(Locale.ROOT).startsWith("aws:") && !SystemTags.given(key)
                    || value == null || value.length() > MAX_VALUE_LENGTH) {
                throw new AwsException("InvalidTagFault", "The tag is invalid.", 400);
            }
        }
    }
}
