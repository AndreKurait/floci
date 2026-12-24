package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;
import io.floci.aws.core.common.tls.ServerNameCertificates;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.Optional;

/** A custom domain answers with the certificate it was created with, which on AWS its endpoint presents. */
@ApplicationScoped
public class ApiGatewayDomainCertificates implements ServerNameCertificates {

    private final ApiGatewayService apiGateway;
    private final CertificateReferenceResolver certificates;

    @Inject
    public ApiGatewayDomainCertificates(ApiGatewayService apiGateway, CertificateReferenceResolver certificates) {
        this.apiGateway = apiGateway;
        this.certificates = certificates;
    }

    @Override
    public Optional<CertificateMaterial> certificateOf(String host) {
        return apiGateway.certificateOfDomain(host).filter(AwsArnUtils::isArn)
                .map(arn -> certificates.publishedMaterial(arn, AwsArnUtils.parse(arn).region(), arn));
    }
}
