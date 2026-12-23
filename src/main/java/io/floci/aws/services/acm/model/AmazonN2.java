package io.floci.aws.services.acm.model;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.util.Arrays;
import java.util.List;

/** The root and the usage of an Amazon N2 certificate, both of which any other certificate has none of. */
@RegisterForReflection
public record AmazonN2(RootHierarchyType rootHierarchyType, CertificateUsage certificateUsage) {

    /**
     * What a request asks for, its usage {@code CLIENT_AND_SERVER_AUTH} when it names none, or null when it names no
     * root and so asks for no N2 certificate.
     *
     * @throws AwsException {@code ValidationException} for an unknown value, for a usage
     *         without a root, and for {@code CLIENT_AUTH_ONLY} with another root than {@code N2_AMAZON_MANAGED}
     */
    public static AmazonN2 requested(String rootHierarchyType, String certificateUsage) {
        RootHierarchyType root = value(RootHierarchyType.class, rootHierarchyType, "rootHierarchyType");
        CertificateUsage usage = value(CertificateUsage.class, certificateUsage, "certificateUsage");
        if (root == null) {
            if (usage != null) {
                throw new AwsException("ValidationException",
                        "CertificateUsage can be specified only with RootHierarchyType.", 400);
            }
            return null;
        }
        if (usage == CertificateUsage.CLIENT_AUTH_ONLY && root != RootHierarchyType.N2_AMAZON_MANAGED) {
            throw new AwsException("ValidationException",
                    "CertificateUsage CLIENT_AUTH_ONLY can be specified only with N2_AMAZON_MANAGED.", 400);
        }
        return new AmazonN2(root, usage == null ? CertificateUsage.CLIENT_AND_SERVER_AUTH : usage);
    }

    private static <E extends Enum<E>> E value(Class<E> type, String name, String path) {
        if (name == null) {
            return null;
        }
        List<E> values = Arrays.asList(type.getEnumConstants());
        return values.stream().filter(value -> value.name().equals(name)).findFirst()
                .orElseThrow(() -> SmithyValidationErrors.validationException(
                        SmithyValidationErrors.notInEnum(name, path, values.stream().map(Enum::name).toList())));
    }
}
