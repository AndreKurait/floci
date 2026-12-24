package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.services.acmpca.AcmPcaService;
import io.floci.aws.services.cloudformation.CfnResourceAccess;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;

/**
 * Provisions a certificate a private authority issues, and the activation of an authority with its own certificate.
 *
 * <p>A certificate stays once its resource is gone, as AWS's handler has no right to revoke one. Deleting an activation
 * disables its authority, which on AWS has to be so before that can be deleted.
 */
@ApplicationScoped
public class AcmPcaCertificateCfnProvisioner extends InPlaceCfnLifecycle {

    private static final String CERTIFICATE = "AWS::ACMPCA::Certificate";
    private static final String ACTIVATION = "AWS::ACMPCA::CertificateAuthorityActivation";
    private static final String AUTHORITY_ARN = "CertificateAuthorityArn";
    private static final String STATUS = "Status";
    private static final String ACTIVE = "ACTIVE";
    private static final String CERTIFICATE_MEMBER = "Certificate";
    private static final String CHAIN = "CertificateChain";

    private final AcmPcaService acmPca;
    private final CfnResourceAccess access;
    private final EmulatorConfig config;

    @Inject
    public AcmPcaCertificateCfnProvisioner(AcmPcaService acmPca, CfnResourceAccess access, EmulatorConfig config) {
        this.acmPca = acmPca;
        this.access = access;
        this.config = config;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CERTIFICATE, ACTIVATION);
    }

    /** An activation is known by the ARN of its authority. */
    @Override
    public boolean takesParentPhysicalId(String resourceType) {
        return ACTIVATION.equals(resourceType);
    }

    @Override
    public boolean serviceDisabled() {
        return config != null && !config.services().acmPca().enabled();
    }

    @Override
    public String serviceEnabledFlag() {
        return "floci.services.acm-pca.enabled";
    }

    @Override
    public boolean requiresItsRequests(String resourceType) {
        return true;
    }

    @Override
    public void provision(StackResource r, JsonNode props, ProvisionContext ctx) {
        boolean stub = begin(r, ctx);
        boolean creates = !ctx.isUpdate() || stub || ctx.changes(r.getResourceType(), props).requiresReplacement();
        String digest = SettledValues.digest(props, ctx);
        if (!creates && SettledValues.unchanged(r, props, digest, ctx)) {
            return;
        }
        JsonNode values = values(r, props, ctx);
        switch (r.getResourceType()) {
            case CERTIFICATE -> certificate(r, values, creates, ctx.region());
            case ACTIVATION -> activation(r, values, creates, ctx);
            default -> throw new IllegalArgumentException("Unhandled resource type " + r.getResourceType());
        }
        settle(r, Map.of(), digest);
    }

    /** Every property is create-only. */
    private void certificate(StackResource r, JsonNode values, boolean creates, String region) {
        if (!creates) {
            return;
        }
        ObjectNode request = take(values, AUTHORITY_ARN, "SigningAlgorithm", "TemplateArn", "Validity",
                "ValidityNotBefore", "ApiPassthrough");
        request.put("Csr", blob(text(values, "CertificateSigningRequest")));
        ObjectNode read = take(values, AUTHORITY_ARN);
        access.require("acm-pca:IssueCertificate", request, region);
        access.require("acm-pca:GetCertificate", read, region);
        String arn = text(acmPca.issue(request, region), "CertificateArn");
        r.setPhysicalId(arn + "|" + text(values, AUTHORITY_ARN));
        r.getAttributes().put("Arn", arn);
        r.getAttributes().put("Certificate",
                text(acmPca.certificate(read.put("CertificateArn", arn), region), "Certificate"));
    }

    private void activation(StackResource r, JsonNode values, boolean creates, ProvisionContext ctx) {
        String region = ctx.region();
        ObjectNode wanted = take(values, AUTHORITY_ARN, CERTIFICATE_MEMBER, CHAIN);
        String authority = text(values, AUTHORITY_ARN);
        String status = text(values, STATUS);
        if (creates) {
            install(wanted, region);
            r.setPhysicalId(authority);
            setStatus(authority, status, region);
        } else {
            change(r, null, Map.of(), ctx, () -> converge(wanted, status, region));
        }
        String chain = text(values, CHAIN);
        String certificate = text(values, CERTIFICATE_MEMBER).strip();
        r.getAttributes().put("CompleteCertificateChain",
                chain == null ? certificate : certificate + "\n" + chain.strip());
    }

    /** Gives an authority the certificate and the status wanted. One that stays disabled takes no other certificate. */
    private void converge(ObjectNode wanted, String status, String region) {
        String authority = text(wanted, AUTHORITY_ARN);
        if (ACTIVE.equals(status)) {
            setStatus(authority, status, region);
        }
        if (!sameCertificate(wanted, installed(authority, region))) {
            install(wanted, region);
        }
        setStatus(authority, status, region);
    }

    private void install(ObjectNode wanted, String region) {
        ObjectNode request = authority(text(wanted, AUTHORITY_ARN));
        take(wanted, CERTIFICATE_MEMBER, CHAIN).properties()
                .forEach(pem -> request.put(pem.getKey(), blob(pem.getValue().asString())));
        access.require("acm-pca:ImportCertificateAuthorityCertificate", request, region);
        acmPca.importCertificate(request, region);
    }

    /** A PEM text as a JSON request has it. */
    private static String blob(String pem) {
        return Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.UTF_8));
    }

    /** A null {@code status} leaves the authority as it is. */
    private void setStatus(String authority, String status, String region) {
        if (status != null && !status.equals(statusOf(authority, region))) {
            ObjectNode request = authority(authority).put(STATUS, status);
            access.require("acm-pca:UpdateCertificateAuthority", request, region);
            acmPca.update(request, region);
        }
    }

    private String statusOf(String authority, String region) {
        return text(acmPca.describe(authority(authority), region).path("CertificateAuthority"), STATUS);
    }

    private ObjectNode installed(String authority, String region) {
        return acmPca.caCertificate(authority(authority), region);
    }

    private static boolean sameCertificate(JsonNode wanted, JsonNode installed) {
        return Stream.of(CERTIFICATE_MEMBER, CHAIN).allMatch(member -> lines(wanted, member)
                .equals(lines(installed, member)));
    }

    /** The PEM text {@code member} without its line ends, which the API may write in another way. */
    private static String lines(JsonNode values, String member) {
        String pem = text(values, member);
        return pem == null ? "" : pem.replaceAll("\\s", "");
    }

    private static ObjectNode authority(String arn) {
        return MAPPER.createObjectNode().put(AUTHORITY_ARN, arn);
    }

    @Override
    Object held(String resourceType, String physicalId, String region) {
        return installed(physicalId, region).put(AUTHORITY_ARN, physicalId).put(STATUS, statusOf(physicalId, region));
    }

    @Override
    void restore(String resourceType, String physicalId, JsonNode held, String region) {
        converge(take(held, AUTHORITY_ARN, CERTIFICATE_MEMBER, CHAIN), text(held, STATUS), region);
    }

    /** An authority that is pending, expired or deleted has nothing to disable. */
    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (ACTIVATION.equals(resourceType)) {
            CfnDeletes.safeDelete(resourceType, physicalId, () -> {
                if (ACTIVE.equals(statusOf(physicalId, region))) {
                    setStatus(physicalId, "DISABLED", region);
                }
            }, "ResourceNotFoundException");
        }
    }

    @Override
    Map<String, String> heldTags(String arn, String region) {
        return Map.of();
    }

    @Override
    void tag(String arn, Map<String, String> tags, String region) {
    }

    @Override
    void untag(String arn, List<String> keys, String region) {
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        return undoUpdate(resource);
    }
}
