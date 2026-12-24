package io.floci.aws.services.apigateway;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.CertificateReferenceResolver;
import io.floci.aws.core.common.CertificateReferenceResolver.CertificateMaterial;
import io.floci.aws.core.common.tls.ServerNameCertificates;
import io.floci.aws.services.apigateway.ApiGatewayService.CustomDomainRoute;
import io.floci.aws.services.apigateway.ApiGatewayService.DomainCertificate;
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
        return apiGateway.certificateOfDomain(host).filter(named -> AwsArnUtils.isArn(named.arn())).map(this::material);
    }

    /** API Gateway's ARNs have no account, so the domain's owner is named for the resolver, which compares it. */
    private CertificateMaterial material(DomainCertificate named) {
        CustomDomainRoute domain = named.domain();
        String owner = AwsArnUtils.Arn.of("apigateway", domain.region(), domain.accountId(),
                ApiGatewayResourceType.DOMAIN_NAME.prefix() + domain.domainName()).toString();
        String region = named.region() == null ? AwsArnUtils.parse(named.arn()).region() : named.region();
        return certificates.materialWithoutWaiting(owner, region, named.arn());
    }
}
