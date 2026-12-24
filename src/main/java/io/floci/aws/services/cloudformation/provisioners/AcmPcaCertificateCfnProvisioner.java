package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.config.EmulatorConfig;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.services.acmpca.AcmPcaService;
import io.floci.aws.services.cloudformation.model.StackResource;
import jakarta.enterprise.context.ApplicationScoped;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Set;

/**
 * Provisions {@code AWS::ACMPCA::Certificate} and {@code AWS::ACMPCA::CertificateAuthorityActivation}, which take an
 * authority of a template from its CSR to {@code ACTIVE}.
 *
 * <p>A certificate is issued with {@code IssueCertificate} and read with {@code GetCertificate}. Its physical id is the
 * type's primary identifier, the ARNs of the certificate and of its authority. Every property is create-only, so a
 * change issues another certificate. The type's delete handler only reads the certificate, so deleting the resource
 * revokes nothing.
 *
 * <p>An activation installs a certificate with {@code ImportCertificateAuthorityCertificate} and sets {@code Status},
 * {@code ACTIVE} unless the template says {@code DISABLED}, with {@code UpdateCertificateAuthority}. {@code Ref} is the
 * authority's ARN, so a certificate that names its issuer by the issuer's activation waits for it. {@code Status}
 * updates in place. A changed certificate is imported, too, which the service refuses for an authority that has one.
 * Deleting the resource disables an {@code ACTIVE} authority.
 */
@ApplicationScoped
public class AcmPcaCertificateCfnProvisioner implements CfnResourceProvisioner {

    private static final String CERTIFICATE = "AWS::ACMPCA::Certificate";
    private static final String ACTIVATION = "AWS::ACMPCA::CertificateAuthorityActivation";
    private static final ObjectMapper MAPPER = JacksonConfig.jsonMapper();

    private final AcmPcaService acmPca;
    private final EmulatorConfig config;

    public AcmPcaCertificateCfnProvisioner(AcmPcaService acmPca, EmulatorConfig config) {
        this.acmPca = acmPca;
        this.config = config;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(CERTIFICATE, ACTIVATION);
    }

    @Override
    public boolean serviceDisabled() {
        return config != null && !config.services().acmPca().enabled();
    }

    @Override
    public String serviceEnabledFlag() {
        return "floci.services.acm-pca.enabled";
    }

    /** An activation has the id of its authority, so a stack that drops both in one update deletes it first. */
    @Override
    public boolean takesParentPhysicalId(String resourceType) {
        return ACTIVATION.equals(resourceType);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate()) {
            ReplacementCleanup.endRollbackRetry(resource);
        }
        if (ACTIVATION.equals(resource.getResourceType())) {
            activate(resource, props, ctx);
        } else {
            issue(resource, props, ctx);
        }
        // replacement-policy.tsv gives both types to the engine, which records a replacement once this returns.
    }

    private void issue(StackResource resource, JsonNode props, ProvisionContext ctx) {
        if (ctx.isUpdate() && !ctx.changes(CERTIFICATE, props).requiresReplacement()
                && resource.getAttributes().containsKey("Certificate")) {
            return;
        }
        String authority = required(ctx, props, CERTIFICATE, "CertificateAuthorityArn");
        ObjectNode request = request(authority)
                .put("Csr", blob(required(ctx, props, CERTIFICATE, "CertificateSigningRequest")))
                .put("SigningAlgorithm", required(ctx, props, CERTIFICATE, "SigningAlgorithm"));
        String template = ctx.resolveOptional(props, "TemplateArn");
        if (present(template)) {
            request.put("TemplateArn", template);
        }
        JsonNode validity = validity(ctx, props, "Validity");
        if (validity == null) {
            throw missing(CERTIFICATE, "Validity");
        }
        request.set("Validity", validity);
        JsonNode notBefore = validity(ctx, props, "ValidityNotBefore");
        if (notBefore != null) {
            request.set("ValidityNotBefore", notBefore);
        }
        JsonNode passthrough = ctx.engine().resolveNodeOmittingNoValue(props.path("ApiPassthrough"));
        if (passthrough.isObject()) {
            request.set("ApiPassthrough", passthrough);
        }
        ctx.requireCreate(resource, props);
        String arn = acmPca.issue(request, ctx.region()).path("CertificateArn").asString();
        JsonNode issued = acmPca.certificate(request(authority).put("CertificateArn", arn), ctx.region());
        resource.setPhysicalId(arn + "|" + authority);
        resource.getAttributes().put("Arn", arn);
        resource.getAttributes().put("Certificate", issued.path("Certificate").asString());
    }

    private void activate(StackResource resource, JsonNode props, ProvisionContext ctx) {
        String authority = required(ctx, props, ACTIVATION, "CertificateAuthorityArn");
        String certificate = required(ctx, props, ACTIVATION, "Certificate");
        String chain = ctx.resolveOptional(props, "CertificateChain");
        String status = ctx.resolveOrDefault(props, "Status", "ACTIVE");
        if (!Set.of("ACTIVE", "DISABLED").contains(status)) {
            throw new AwsException("ValidationError", ACTIVATION + " Status must be ACTIVE or DISABLED", 400);
        }
        String complete = complete(certificate, chain);
        if (!sameText(complete, installed(authority, ctx.region()))) {
            ObjectNode request = request(authority).put("Certificate", blob(certificate));
            if (present(chain)) {
                request.put("CertificateChain", blob(chain));
            }
            ctx.requireCreate(resource, props);
            acmPca.importCertificate(request, ctx.region());
        }
        // Before the status, so that a create which fails there is rolled back.
        resource.setPhysicalId(authority);
        if (!status.equals(status(authority, ctx.region()))) {
            acmPca.update(request(authority).put("Status", status), ctx.region());
        }
        resource.getAttributes().put("CompleteCertificateChain", complete);
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (!ACTIVATION.equals(resourceType)) {
            return;
        }
        CfnDeletes.safeDelete("certificate authority activation", physicalId, () -> {
            if ("ACTIVE".equals(status(physicalId, region))) {
                acmPca.update(request(physicalId).put("Status", "DISABLED"), region);
            }
        }, "ResourceNotFoundException");
    }

    private String status(String authority, String region) {
        return acmPca.describe(request(authority), region).path("CertificateAuthority").path("Status").asString();
    }

    /** The authority's own certificate and its chain, empty while it waits for one. */
    private String installed(String authority, String region) {
        if ("PENDING_CERTIFICATE".equals(status(authority, region))) {
            return "";
        }
        JsonNode answer = acmPca.caCertificate(request(authority), region);
        return complete(answer.path("Certificate").asString(), answer.path("CertificateChain").asString(""));
    }

    /** "The complete Base64 PEM-encoded certificate chain, including the certificate authority certificate." */
    private static String complete(String certificate, String chain) {
        return present(chain) ? certificate.strip() + "\n" + chain.strip() + "\n" : certificate.strip() + "\n";
    }

    /** Whether two PEM texts have the same certificates, however their lines end. */
    private static boolean sameText(String one, String other) {
        return one.replaceAll("\\s", "").equals(other.replaceAll("\\s", ""));
    }

    /** A period of the template, whose number may be written as text; null when the template gives none. */
    private static JsonNode validity(ProvisionContext ctx, JsonNode props, String name) {
        JsonNode period = ctx.engine().resolveNodeOmittingNoValue(props.path(name));
        if (!period.isObject()) {
            return null;
        }
        BigInteger value = ctx.resolveOptionalBigInteger(period, "Value");
        if (value == null) {
            throw missing(CERTIFICATE, name + " with a Value");
        }
        return ((ObjectNode) period.deepCopy()).put("Value", value);
    }

    private static String required(ProvisionContext ctx, JsonNode props, String type, String name) {
        String value = ctx.resolveOptional(props, name);
        if (!present(value)) {
            throw missing(type, name);
        }
        return value;
    }

    private static AwsException missing(String type, String name) {
        return new AwsException("ValidationError", type + " requires " + name, 400);
    }

    /** Blank counts as absent: the engine resolves {@code AWS::NoValue} to an empty string. */
    private static boolean present(String value) {
        return value != null && !value.isBlank();
    }

    /** The API's members for certificates and requests are blobs, which its JSON carries in Base64. */
    private static String blob(String pem) {
        return Base64.getEncoder().encodeToString(pem.getBytes(StandardCharsets.UTF_8));
    }

    private static ObjectNode request(String authority) {
        return MAPPER.createObjectNode().put("CertificateAuthorityArn", authority);
    }
}
