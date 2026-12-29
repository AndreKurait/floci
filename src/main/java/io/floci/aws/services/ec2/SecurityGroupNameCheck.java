package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;

import java.util.regex.Pattern;

/**
 * The name and the description of a new security group, checked as AWS does. Its answers are recorded for the
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/wire/ec2/security-group-reserved-name-length-and-charset-refusals.json">
 * reserved name, the length and the characters</a>, for a name in the
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_security_group_name_over_255_characters_or_sg_prefix_rejected.py">
 * form of an ID</a> and for a
 * <a href="https://github.com/aws/aws-emulator-evaluation-suite/blob/main/behavioral/ec2/check_create_security_group_description_with_non_ascii_letter_rejected.py">
 * description beyond ASCII</a>.
 */
final class SecurityGroupNameCheck {

    private static final int MAX_LENGTH = 255;
    private static final String ALLOWED = " characters from the following set:  a-zA-Z0-9. _-:/()#,@[]+=&;{}!$*";
    private static final Pattern CHARACTERS = Pattern.compile("[a-zA-Z0-9. _\\-:/()#,@\\[\\]+=&;{}!$*]*");
    private static final Pattern ASCII = Pattern.compile("\\p{ASCII}*");

    private SecurityGroupNameCheck() {
    }

    /**
     * @param generated whether a stack made the name up. AWS's record of the names in the form of an ID has none of
     *                  those, so one that begins with the name of a stack called {@code sg-*} is taken.
     */
    static void require(String groupName, String description, boolean generated) {
        if ("default".equalsIgnoreCase(groupName)) {
            throw refused("Cannot use reserved security group name: " + groupName);
        }
        if (groupName.length() > MAX_LENGTH) {
            throw refused("GroupName", groupName, "Length exceeds maximum of " + MAX_LENGTH + ".");
        }
        requireAscii("GroupName", groupName);
        if (!generated && groupName.startsWith("sg-")) {
            throw refused("GroupName", groupName, "Group names may not be in the format sg-*.");
        }
        if (!CHARACTERS.matcher(groupName).matches()) {
            throw refused("Invalid security group name. Valid names are non-empty strings less than "
                    + (MAX_LENGTH + 1) + ALLOWED);
        }
        requireAscii("GroupDescription", description);
        if (description.length() > MAX_LENGTH || !CHARACTERS.matcher(description).matches()) {
            throw refused("Invalid security group description. Valid descriptions are strings less than "
                    + (MAX_LENGTH + 1) + ALLOWED);
        }
    }

    private static void requireAscii(String parameter, String value) {
        if (!ASCII.matcher(value).matches()) {
            throw refused(parameter, value, "Character sets beyond ASCII are not supported.");
        }
    }

    private static AwsException refused(String parameter, String value, String reason) {
        return refused("Value (" + value + ") for parameter " + parameter + " is invalid. " + reason);
    }

    private static AwsException refused(String message) {
        return new AwsException("InvalidParameterValue", message, 400);
    }
}
