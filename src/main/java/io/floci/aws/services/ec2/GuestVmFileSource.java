package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.Instance;

import java.util.Map;

/**
 * Files a guest VM instance is handed before it boots, beside Floci's own EC2 Instance Connect trust anchor: copied
 * into its created container, where its launcher passes them to the guest on a read-only disk. A source answers only
 * for instances it launched itself, as it knows them, never by anything the instance's owner can set.
 */
public interface GuestVmFileSource {

    /**
     * The files for the instance's guest; {@link GuestVmFiles#none()} when this source has none for it. A source whose
     * files the guest cannot do without throws {@link Unavailable} when it cannot make them, and marks them required,
     * so the launch fails rather than boot a guest that only looks healthy.
     */
    GuestVmFiles guestVmFiles(Instance instance);

    /** Files by plain name, and whether the guest cannot do without them. */
    record GuestVmFiles(Map<String, byte[]> files, boolean required) {

        public GuestVmFiles {
            files = Map.copyOf(files);
        }

        public static GuestVmFiles none() {
            return new GuestVmFiles(Map.of(), false);
        }
    }

    /** The source owes the instance files it cannot make now; its launch fails. */
    final class Unavailable extends RuntimeException {
        public Unavailable(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
