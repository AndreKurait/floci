package io.floci.aws.services.ec2;

import io.floci.aws.services.ec2.model.VpcEncryptionExclusion;

/**
 * A resource of a VPC whose traffic may be unencrypted, so that it keeps the VPC from enforcing encryption.
 *
 * @param exclusion what has to be excluded for the VPC to keep it, or null when nothing can be
 */
public record VpcEncryptionBlocker(String id, String type, String description, VpcEncryptionExclusion exclusion) {

    boolean isExcludable() {
        return exclusion != null;
    }
}
