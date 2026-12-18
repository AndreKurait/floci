package io.floci.aws.core.common.docker;

/**
 * A volume name this Floci wanted is held by a volume it did not create. {@link #unlabelled()} tells whether that volume
 * carries no Floci label at all (a plain Docker volume, or one an unlabelled earlier build made), as against one with
 * another Floci's labels or owner, whose data is not this Floci's to move.
 */
public final class ForeignVolumeException extends IllegalStateException {

    private final boolean unlabelled;

    public ForeignVolumeException(String message, boolean unlabelled) {
        super(message);
        this.unlabelled = unlabelled;
    }

    /** Whether the holder has no Floci label at all. */
    public boolean unlabelled() {
        return unlabelled;
    }
}
