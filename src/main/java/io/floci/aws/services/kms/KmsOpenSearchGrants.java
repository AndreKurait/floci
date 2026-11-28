package io.floci.aws.services.kms;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.AwsRegions;
import io.floci.aws.core.common.IamEnforcementFilter;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.ServicePrincipals;
import io.floci.aws.services.kms.model.KmsGrant;
import io.floci.aws.services.kms.model.KmsKey;
import io.floci.aws.services.kms.model.KmsKeySpec;
import io.floci.aws.services.kms.model.KmsKeyUsage;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.List;
import java.util.Map;

/**
 * The native OpenSearch service's delegated KMS calls. Service provenance comes from this internal invocation,
 * never from an account setting, a wire member or a caller-supplied header.
 */
@ApplicationScoped
public class KmsOpenSearchGrants {

    private static final List<String> OPERATIONS = List.of("Decrypt", "Encrypt", "GenerateDataKey",
            "GenerateDataKeyWithoutPlaintext", "CreateGrant", "DescribeKey");

    private final KmsService kms;
    private final RegionResolver regions;
    private final IamEnforcementFilter authorization;

    @Inject
    public KmsOpenSearchGrants(KmsService kms, RegionResolver regions, IamEnforcementFilter authorization) {
        this.kms = kms;
        this.regions = regions;
        this.authorization = authorization;
    }

    public KmsGrant create(String keyId, String domainArn, String region) {
        requireOwnDomain(domainArn, region);
        KmsKey key = kms.describeKey(keyId == null || keyId.isBlank() ? "alias/aws/es" : keyId, region);
        String principal = "es." + region + ServicePrincipals.of("es").substring("es".length());
        Map<String, List<String>> context = Map.of(
                "aws:ViaAWSService", List.of("true"),
                "kms:ViaService", List.of(principal),
                "kms:CallerAccount", List.of(regions.getAccountId()),
                "kms:GrantIsForAWSResource", List.of("true"),
                "kms:GranteePrincipal", List.of(principal),
                "kms:RetiringPrincipal", List.of(principal),
                "kms:GrantOperations", OPERATIONS,
                "kms:GrantConstraintType", List.of("EncryptionContextSubset"));
        if (key.getKeySpec() != KmsKeySpec.SYMMETRIC_DEFAULT || key.getKeyUsage() != KmsKeyUsage.ENCRYPT_DECRYPT) {
            throw new AwsException("InvalidKeyUsageException", "OpenSearch requires a symmetric encryption KMS key.", 400);
        }
        if (!kms.isEnabledKey(key.getArn())) {
            throw new AwsException("DisabledException", "The OpenSearch encryption key is not enabled.", 400);
        }
        authorization.authorizeDelegatedResource("kms:DescribeKey", key.getArn(), context);
        authorization.authorizeDelegatedResource("kms:CreateGrant", key.getArn(), context);
        return kms.createOpenSearchGrant(key.getArn(), principal, OPERATIONS,
                Map.of("EncryptionContextSubset", Map.of("domainARN", domainArn)), region);
    }

    public String keyArn(String keyId, String domainArn, String region) {
        requireOwnDomain(domainArn, region);
        KmsKey key = kms.describeKey(keyId, region);
        authorization.authorizeDelegatedResource("kms:DescribeKey", key.getArn(), Map.of(
                "aws:ViaAWSService", List.of("true"),
                "kms:CallerAccount", List.of(regions.getAccountId()),
                "kms:ViaService", List.of("es." + region + ServicePrincipals.of("es").substring("es".length()))));
        return key.getArn();
    }

    /** A service retires only the grant id its own domain persisted. */
    public void retire(String keyArn, String grantId, String domainArn, String region) {
        AwsArnUtils.Arn domain = AwsArnUtils.parse(domainArn);
        if (!"es".equals(domain.service()) || !domain.resource().startsWith("domain/")
                || !domain.region().equals(region) || !domain.partition().equals(AwsRegions.partitionFor(region))) {
            throw new AwsException("AccessDeniedException", "Invalid OpenSearch grant owner.", 400);
        }
        if (grantId != null) {
            kms.retireOpenSearchGrant(keyArn, grantId, domainArn, region);
        }
    }

    private void requireOwnDomain(String domainArn, String region) {
        AwsArnUtils.Arn arn = AwsArnUtils.parse(domainArn);
        if (!"es".equals(arn.service()) || !arn.resource().startsWith("domain/")
                || !arn.accountId().equals(regions.getAccountId()) || !arn.region().equals(region)
                || !arn.partition().equals(AwsRegions.partitionFor(region))) {
            throw new AwsException("AccessDeniedException",
                    "The delegated KMS grant must belong to this account's OpenSearch domain and region.", 400);
        }
    }
}
