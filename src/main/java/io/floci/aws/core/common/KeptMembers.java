package io.floci.aws.core.common;

/**
 * The rules an update is held to when it names every member of a resource each time, changed or not, as a stack's does.
 * What the resource took before a rule was there is then no reason to refuse the update of another member.
 */
public final class KeptMembers {

    private KeptMembers() {
    }

    /**
     * Refuses what {@code asked} refuses, unless the update repeats the member the resource has and that broke the same
     * rule already.
     *
     * @param kept   whether the update names the member as the resource has it
     * @param asked  the rule for the member as the update leaves the resource
     * @param stored the same rule for the resource as it is
     */
    public static void check(boolean kept, Runnable asked, Runnable stored) {
        try {
            asked.run();
        } catch (AwsException refused) {
            if (!kept || !refused.getMessage().equals(refusalOf(stored))) {
                throw refused;
            }
        }
    }

    private static String refusalOf(Runnable rule) {
        try {
            rule.run();
            return null;
        } catch (AwsException refused) {
            return refused.getMessage();
        }
    }
}
