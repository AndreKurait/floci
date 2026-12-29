package io.floci.aws.services.acm.model;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.floci.aws.core.common.AwsArnUtils;
import io.quarkus.runtime.annotations.RegisterForReflection;

import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Mutable certificate entity for Jackson serialization/deserialization.
 * Thread-safety is managed by the storage layer (ConcurrentHashMap).
 *
 * @see <a href="https://docs.aws.amazon.com/acm/latest/APIReference/API_CertificateDetail.html">AWS ACM CertificateDetail</a>
 */
@RegisterForReflection
@JsonIgnoreProperties(ignoreUnknown = true)
public class Certificate {
    private String arn;
    private String domainName;
    private List<String> subjectAlternativeNames;
    /** Volatile, since a TLS handshake reads it without AcmService's monitor and ISSUED shows the key set before it. */
    private volatile CertificateStatus status;
    private CertificateType type;
    private ValidationMethod validationMethod;
    /** The service that manages the certificate, {@code CLOUDFRONT} for one a distribution tenant requested. */
    private String managedBy;
    /** Null for a certificate that is no Amazon N2 one. */
    private AmazonN2 amazonN2;
    private Instant createdAt;
    private Instant issuedAt;
    private Instant importedAt;
    private Instant notBefore;
    private Instant notAfter;
    private String serial;
    private String subject;
    private String issuer;
    private KeyAlgorithm keyAlgorithm;
    private String signatureAlgorithm;
    private List<String> inUseBy;
    private volatile Map<String, String> tags;
    private String certificateBody;
    private String privateKey;
    private String certificateChain;
    private CertificateOptions certOptions;
    private String certAuthorityArn;
    private boolean managedPrivateAuthority;
    private String failureReason;
    private List<DomainValidation> domainValidationOptions;
    private String idempotencyToken;
    /** Whether ExportCertificate has returned this certificate's private key (the events' Exported). */
    private boolean exported;
    /** The RenewalSummary of the last managed or requested renewal; null before the first one. */
    private String renewalStatus;
    private Instant renewalUpdatedAt;
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private Instant revokedAt;

    public Certificate() {
        this.subjectAlternativeNames = new ArrayList<>();
        this.inUseBy = new ArrayList<>();
        this.tags = new HashMap<>();
        this.domainValidationOptions = new ArrayList<>();
    }

    // Getters and Setters
    public String getArn() {
        return arn;
    }

    public void setArn(String arn) {
        this.arn = arn;
    }

    public String getDomainName() {
        return domainName;
    }

    public void setDomainName(String domainName) {
        this.domainName = domainName;
    }

    public List<String> getSubjectAlternativeNames() {
        return subjectAlternativeNames;
    }

    public void setSubjectAlternativeNames(List<String> subjectAlternativeNames) {
        this.subjectAlternativeNames = subjectAlternativeNames != null ? new ArrayList<>(subjectAlternativeNames) : new ArrayList<>();
    }

    public CertificateStatus getStatus() {
        return status;
    }

    public void setStatus(CertificateStatus status) {
        this.status = status;
    }

    public CertificateType getType() {
        return type;
    }

    public void setType(CertificateType type) {
        this.type = type;
    }

    public String getManagedBy() {
        return managedBy;
    }

    public void setManagedBy(String managedBy) {
        this.managedBy = managedBy;
    }

    public AmazonN2 getAmazonN2() {
        return amazonN2;
    }

    public void setAmazonN2(AmazonN2 amazonN2) {
        this.amazonN2 = amazonN2;
    }

    public ValidationMethod getValidationMethod() {
        return validationMethod;
    }

    public void setValidationMethod(ValidationMethod validationMethod) {
        this.validationMethod = validationMethod;
    }

    public Instant getCreatedAt() {
        return createdAt;
    }

    public void setCreatedAt(Instant createdAt) {
        this.createdAt = createdAt;
    }

    public Instant getIssuedAt() {
        return issuedAt;
    }

    public void setIssuedAt(Instant issuedAt) {
        this.issuedAt = issuedAt;
    }

    public Instant getImportedAt() {
        return importedAt;
    }

    public void setImportedAt(Instant importedAt) {
        this.importedAt = importedAt;
    }

    public Instant getNotBefore() {
        return notBefore;
    }

    public void setNotBefore(Instant notBefore) {
        this.notBefore = notBefore;
    }

    public Instant getNotAfter() {
        return notAfter;
    }

    public void setNotAfter(Instant notAfter) {
        this.notAfter = notAfter;
    }

    public String getSerial() {
        return serial;
    }

    public void setSerial(String serial) {
        this.serial = serial;
    }

    public String getSubject() {
        return subject;
    }

    public void setSubject(String subject) {
        this.subject = subject;
    }

    public String getIssuer() {
        return issuer;
    }

    public void setIssuer(String issuer) {
        this.issuer = issuer;
    }

    public KeyAlgorithm getKeyAlgorithm() {
        return keyAlgorithm;
    }

    public void setKeyAlgorithm(KeyAlgorithm keyAlgorithm) {
        this.keyAlgorithm = keyAlgorithm;
    }

    public String getSignatureAlgorithm() {
        return signatureAlgorithm;
    }

    public void setSignatureAlgorithm(String signatureAlgorithm) {
        this.signatureAlgorithm = signatureAlgorithm;
    }

    public List<String> getInUseBy() {
        return inUseBy;
    }

    public void setInUseBy(List<String> inUseBy) {
        this.inUseBy = inUseBy != null ? new ArrayList<>(inUseBy) : new ArrayList<>();
    }

    public Map<String, String> getTags() {
        return tags;
    }

    public void setTags(Map<String, String> tags) {
        this.tags = tags != null ? new HashMap<>(tags) : new HashMap<>();
    }

    public String getCertificateBody() {
        return certificateBody;
    }

    public void setCertificateBody(String certificateBody) {
        this.certificateBody = certificateBody;
    }

    public String getPrivateKey() {
        return privateKey;
    }

    public void setPrivateKey(String privateKey) {
        this.privateKey = privateKey;
    }

    public String getCertificateChain() {
        return certificateChain;
    }

    public void setCertificateChain(String certificateChain) {
        this.certificateChain = certificateChain;
    }

    public CertificateOptions getCertOptions() {
        return certOptions;
    }

    public void setCertOptions(CertificateOptions certOptions) {
        this.certOptions = certOptions;
    }

    public boolean isManagedPrivateAuthority() {
        return managedPrivateAuthority;
    }

    public void setManagedPrivateAuthority(boolean managedPrivateAuthority) {
        this.managedPrivateAuthority = managedPrivateAuthority;
    }

    public String getCertAuthorityArn() {
        return certAuthorityArn;
    }

    public void setCertAuthorityArn(String certAuthorityArn) {
        this.certAuthorityArn = certAuthorityArn;
    }

    /** Why a FAILED certificate was not issued, as {@code DescribeCertificate}'s {@code FailureReason} names it. */
    public String getFailureReason() {
        return failureReason;
    }

    public void setFailureReason(String failureReason) {
        this.failureReason = failureReason;
    }

    public List<DomainValidation> getDomainValidationOptions() {
        return domainValidationOptions;
    }

    public void setDomainValidationOptions(List<DomainValidation> domainValidationOptions) {
        this.domainValidationOptions = domainValidationOptions != null ? new ArrayList<>(domainValidationOptions) : new ArrayList<>();
    }

    public String getIdempotencyToken() {
        return idempotencyToken;
    }

    public void setIdempotencyToken(String idempotencyToken) {
        this.idempotencyToken = idempotencyToken;
    }

    public Instant getRevokedAt() {
        return revokedAt;
    }

    public void setRevokedAt(Instant revokedAt) {
        this.revokedAt = revokedAt;
    }

    public boolean isExpired(Instant now) {
        return notAfter != null && now.isAfter(notAfter);
    }

    /** Who made its key pair, as {@code CertificateKeyPairOrigin} names it: the customer who imported it, or ACM. */
    public String keyPairOrigin() {
        return type == CertificateType.IMPORTED ? "CUSTOMER_PROVIDED" : "AWS_MANAGED";
    }

    @JsonIgnore
    public boolean canExport() {
        return type == CertificateType.PRIVATE ||
               type == CertificateType.IMPORTED ||
               (certOptions != null && "ENABLED".equals(certOptions.export()));
    }

    public String extractCertificateId() {
        return arn == null ? null : idFromArn(arn);
    }

    /** The id at the end of a certificate ARN. A value with no {@code /} is taken as the id itself. */
    public static String idFromArn(String arn) {
        return AwsArnUtils.afterLastSlash(arn);
    }

    public boolean isExported() {
        return exported;
    }

    public void setExported(boolean exported) {
        this.exported = exported;
    }

    public String getRenewalStatus() {
        return renewalStatus;
    }

    public void setRenewalStatus(String renewalStatus) {
        this.renewalStatus = renewalStatus;
    }

    public Instant getRenewalUpdatedAt() {
        return renewalUpdatedAt;
    }

    public void setRenewalUpdatedAt(Instant renewalUpdatedAt) {
        this.renewalUpdatedAt = renewalUpdatedAt;
    }
}
