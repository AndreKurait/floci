package io.floci.aws.services.s3.model;

import java.util.Objects;

/**
 * An AWS service that writes an object as itself, which no request is signed for, as VPC flow logs are delivered.
 *
 * @param service       the service, as {@link io.floci.aws.core.common.ServicePrincipals#of} names its principal by
 * @param sourceArn     the resource the service writes for, the {@code aws:SourceArn} of its requests
 * @param sourceAccount the account that owns that resource, their {@code aws:SourceAccount}
 */
public record ServiceWriter(String service, String sourceArn, String sourceAccount) {

    public ServiceWriter {
        Objects.requireNonNull(service);
        Objects.requireNonNull(sourceAccount);
    }
}
