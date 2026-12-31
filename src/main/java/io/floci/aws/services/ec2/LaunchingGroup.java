package io.floci.aws.services.ec2;

/**
 * The Auto Scaling group that the launches of this thread are made for. An instance's record names it from its first
 * store on, so that a deletion of the group knows its own instances even when Floci stopped before the group heard of
 * them. The group's name in the instance's tags says less: an attached instance carries it too, and so does one that an
 * earlier group of the name left.
 */
public final class LaunchingGroup {

    private static final ThreadLocal<String> CURRENT = new ThreadLocal<>();

    private LaunchingGroup() {
    }

    /** A stretch of the thread's work for one group. */
    public interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    /** Has the instances this thread launches name the group {@code arn} until the scope is closed. */
    public static Scope enter(String arn) {
        String previous = CURRENT.get();
        CURRENT.set(arn);
        return () -> {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
        };
    }

    /** The group's ARN; null for a launch that no group makes. */
    static String current() {
        return CURRENT.get();
    }
}
