package io.floci.aws.services.acmpca.model;

import java.time.Instant;
import java.util.List;

/** A permission a private CA grants to the ACM service principal, as {@code CreatePermission} records it. */
public record CaPermission(String certificateAuthorityArn, String principal, String sourceAccount,
                           List<String> actions, Instant createdAt) {
}
