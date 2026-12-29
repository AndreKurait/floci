package io.floci.aws.services.acmpca;

import io.floci.aws.core.common.AwsArnUtils;

import java.util.List;

/**
 * A certificate template the service issues by: a self-signed root's, that of a subordinate CA with its path length, or
 * the one of an end entity, which a request that names none takes.
 */
record PrivateCaTemplate(String name, boolean root, Integer pathLength) {

    static final PrivateCaTemplate END_ENTITY = new PrivateCaTemplate("EndEntityCertificate/V1", false, null);

    private static final List<PrivateCaTemplate> SUPPORTED = List.of(END_ENTITY,
            new PrivateCaTemplate("RootCACertificate/V1", true, null), subordinate(0), subordinate(1), subordinate(2),
            subordinate(3));

    /** The template {@code arn} names in {@code partition}, the end entity's for null; refused for any other. */
    static PrivateCaTemplate of(String arn, String partition) {
        return arn == null ? END_ENTITY
                : SUPPORTED.stream().filter(template -> template.arn(partition).equals(arn)).findFirst()
                .orElseThrow(() -> PrivateCaRequests.invalid("Only RootCACertificate/V1, "
                        + "SubordinateCACertificate_PathLen0/V1 to PathLen3/V1 and EndEntityCertificate/V1 templates "
                        + "are supported"));
    }

    String arn(String partition) {
        return AwsArnUtils.Arn.global(partition, "acm-pca", "", AcmPcaResourceType.TEMPLATE.resource(name)).toString();
    }

    private static PrivateCaTemplate subordinate(int pathLength) {
        return new PrivateCaTemplate("SubordinateCACertificate_PathLen" + pathLength + "/V1", false, pathLength);
    }
}
