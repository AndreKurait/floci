package io.floci.aws.services.acm;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateOptions;
import io.floci.aws.services.acm.model.CertificateStatus;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.cloudformation.provisioners.AcmCfnProvisioner;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContext;
import io.floci.aws.services.cloudformation.provisioners.ProvisionContexts;
import io.floci.aws.services.route53.Route53Service;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;

import java.util.HashMap;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AcmCfnCompletionTest {

    private static final String REGION = "us-east-1";
    private static final String ARN =
            "arn:aws:acm:us-east-1:000000000000:certificate/11111111-2222-3333-4444-555555555555";
    private static final String PROPS = "{\"DomainName\":\"cfn.example.com\"}";

    private final AcmService acm = mock(AcmService.class);

    private void provision(String priorPhysicalId) throws Exception {
        StackResource resource = new StackResource();
        resource.setLogicalId("Cert");
        resource.setResourceType("AWS::CertificateManager::Certificate");
        resource.setPhysicalId(priorPhysicalId);
        resource.setAttributes(new HashMap<>());
        new AcmCfnProvisioner(acm, mock(Route53Service.class)).provision(resource, new ObjectMapper().readTree(PROPS),
                new ProvisionContext(ProvisionContexts.passthroughEngine(), REGION, "000000000000",
                        "my-stack", priorPhysicalId));
    }

    @Test
    void aCertificateWhoseValidationFailsIsDeletedSoARollbackLeavesNothingBehind() {
        Certificate cert = new Certificate();
        cert.setArn(ARN);
        whenRequested(cert);
        doThrow(new IllegalStateException("sign failed")).when(acm).completeValidation(ARN, REGION);

        assertThrows(IllegalStateException.class, () -> provision(null));

        verify(acm).deleteCertificate(ARN, REGION);
    }

    private void whenRequested(Certificate cert) {
        when(acm.requestCertificate(anyString(), any(), any(), any(), any(), any(), any(), anyMap(), anyMap(), any(),
                eq(REGION))).thenReturn(cert);
    }

    // Catches: a stack that completes with a certificate its private CA could not sign, or leaves it behind.
    @Test
    void aCertificateItsPrivateCaCannotSignFailsTheResourceAndIsDeleted() {
        Certificate cert = new Certificate();
        cert.setArn(ARN);
        cert.setStatus(CertificateStatus.FAILED);
        cert.setFailureReason("PCA_INVALID_STATE");
        whenRequested(cert);

        AwsException refused = assertThrows(AwsException.class, () -> provision(null));

        assertEquals("The certificate for cfn.example.com was not issued: PCA_INVALID_STATE", refused.getMessage());
        verify(acm).deleteCertificate(ARN, REGION);
        verify(acm, never()).completeValidation(ARN, REGION);
    }

    @Test
    void aReusedCertificateStillPendingIsCompletedOnUpdate() throws Exception {
        Certificate existing = new Certificate();
        existing.setArn(ARN);
        existing.setDomainName("cfn.example.com");
        existing.setSubjectAlternativeNames(List.of("cfn.example.com"));
        existing.setKeyAlgorithm(KeyAlgorithm.RSA_2048);
        existing.setCertOptions(CertificateOptions.defaultOptions());
        when(acm.describeCertificate(ARN, REGION)).thenReturn(existing);

        provision(ARN);

        verify(acm).completeValidation(ARN, REGION);
        verify(acm, never()).requestCertificate(anyString(), any(), any(), any(), any(), any(), any(), anyMap(),
                anyMap(), any(), anyString());
    }
}
