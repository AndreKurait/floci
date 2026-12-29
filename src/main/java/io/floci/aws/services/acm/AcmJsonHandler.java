package io.floci.aws.services.acm;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsErrorResponse;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.EpochSeconds;
import io.floci.aws.core.common.JsonNodes;
import io.floci.aws.core.common.PaginatedResult;
import io.floci.aws.core.common.Pagination;
import io.floci.aws.core.common.SignedMarkers;
import io.floci.aws.core.common.SmithyValidationErrors;
import io.floci.aws.services.acm.model.AmazonN2;
import io.floci.aws.services.acm.model.Certificate;
import io.floci.aws.services.acm.model.CertificateOptions;
import io.floci.aws.services.acm.model.CertificateStatus;
import io.floci.aws.services.acm.model.CertificateType;
import io.floci.aws.services.acm.model.DomainValidation;
import io.floci.aws.services.acm.model.KeyAlgorithm;
import io.floci.aws.services.acm.model.ListResult;
import io.floci.aws.services.acm.model.ResourceRecord;
import io.floci.aws.services.acm.model.RevocationReason;
import io.floci.aws.services.acm.model.ValidationMethod;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.Response;
import org.jboss.logging.Logger;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * JSON handler for AWS Certificate Manager (ACM) API operations.
 *
 * <p>Implements the AWS JSON 1.1 protocol for ACM operations including
 * certificate request, import, export, listing, and lifecycle management.</p>
 *
 * @see <a href="https://docs.aws.amazon.com/acm/latest/APIReference/Welcome.html">AWS ACM API Reference</a>
 */
@ApplicationScoped
public class AcmJsonHandler {

    private static final Logger LOG = Logger.getLogger(AcmJsonHandler.class);

    private final AcmService service;
    private final AcmCertificateSearch search;
    private final ObjectMapper objectMapper;
    private final SignedMarkers validationMarkers = new SignedMarkers();

    @Inject
    public AcmJsonHandler(AcmService service, AcmCertificateSearch search, ObjectMapper objectMapper) {
        this.service = service;
        this.search = search;
        this.objectMapper = objectMapper;
    }

    public Response handle(String action, JsonNode request, String region) {
        return switch (action) {
            case "RequestCertificate" -> handleRequestCertificate(request, region);
            case "DescribeCertificate" -> handleDescribeCertificate(request, region);
            case "GetCertificate" -> handleGetCertificate(request, region);
            case "ListCertificates" -> handleListCertificates(request, region);
            case "DeleteCertificate" -> handleDeleteCertificate(request, region);
            case "ImportCertificate" -> handleImportCertificate(request, region);
            case "ExportCertificate" -> handleExportCertificate(request, region);
            case "AddTagsToCertificate" -> handleAddTagsToCertificate(request, region);
            case "ListTagsForCertificate" -> handleListTagsForCertificate(request, region);
            case "RemoveTagsFromCertificate" -> handleRemoveTagsFromCertificate(request, region);
            case "GetAccountConfiguration" -> handleGetAccountConfiguration(request, region);
            case "PutAccountConfiguration" -> handlePutAccountConfiguration(request, region);
            case "UpdateCertificateOptions" -> handleUpdateCertificateOptions(request, region);
            case "RevokeCertificate" -> handleRevokeCertificate(request, region);
            case "RenewCertificate" -> handleRenewCertificate(request, region);
            case "ResendValidationEmail" -> handleResendValidationEmail(request, region);
            case "SearchCertificates" -> Response.ok(search.search(request, region)).build();
            case "ListCertificateDomainValidations" -> handleListCertificateDomainValidations(request, region);
            case "TagResource" -> throw noTaggableResource(action, "AddTagsToCertificate", request);
            case "UntagResource" -> throw noTaggableResource(action, "RemoveTagsFromCertificate", request);
            case "ListTagsForResource" -> throw noTaggableResource(action, "ListTagsForCertificate", request);
            default -> Response.status(400)
                .entity(new AwsErrorResponse("UnsupportedOperation", "Operation " + action + " is not supported."))
                .build();
        };
    }

    /**
     * What a generic tag operation answers. It takes every ACM resource but a certificate, and Floci holds nothing
     * but certificates.
     */
    private static AwsException noTaggableResource(String operation, String certificateOperation, JsonNode request) {
        AcmRequestShapes.check(operation, request);
        String arn = JsonNodes.asText(request.path("ResourceArn"));
        String type = AwsArnUtils.parse(arn).resourceType();
        if ("certificate".equals(type)) {
            return new AwsException("ValidationException", operation + " only supports non-certificate resource types."
                + " Resource " + arn + " is a certificate resource. Use " + certificateOperation + " API instead.",
                400);
        }
        return new AwsException("ResourceNotFoundException", "Could not find " + type + " " + arn + ".", 400);
    }

    /** Lists the certificate's names in alphabetical order, as AWS does whatever the order they were requested in. */
    private Response handleListCertificateDomainValidations(JsonNode request, String region) {
        AcmRequestShapes.check("ListCertificateDomainValidations", request);
        Certificate cert = service.describeCertificate(JsonNodes.asText(request.path("CertificateArn")), region);
        PaginatedResult<DomainValidation> page = Pagination.slice(
            cert.getDomainValidationOptions(), DomainValidation::domainName,
            JsonNodes.asInt(request.path("MaxItems"), 1000), JsonNodes.asText(request.path("NextToken"), null),
            validationMarkers, cert.getArn(),
            token -> new AwsException("ValidationException", "Invalid next token.", 400));

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaries = response.putArray("DomainValidationSummaryList");
        page.items().forEach(validation -> summaries.add(domainValidationSummary(validation)));
        if (page.nextToken() != null) {
            response.put("NextToken", page.nextToken());
        }
        return Response.ok(response).build();
    }

    /** A configuration is the requested one until the domain is validated with it, and the active one from then on. */
    private ObjectNode domainValidationSummary(DomainValidation validation) {
        ObjectNode summary = objectMapper.createObjectNode();
        summary.put("DomainName", validation.domainName());
        ObjectNode configuration = summary.putObject("SUCCESS".equals(validation.validationStatus())
            ? "ActiveValidationConfiguration" : "RequestedValidationConfiguration");
        configuration.put("ValidationMethod", validation.validationMethod());
        configuration.put("ValidationStatus", validation.validationStatus());
        if (validation.resourceRecord() != null) {
            configuration.putObject("ValidationChallenge").putObject("DnsValidationChallenge")
                .set("ResourceRecord", resourceRecordNode(validation));
        } else if (validation.validationEmails() != null && !validation.validationEmails().isEmpty()) {
            ObjectNode challenge = configuration.putObject("ValidationChallenge").putObject("EmailValidationChallenge");
            challenge.put("ValidationDomain", validation.validationDomain());
            ArrayNode emails = challenge.putArray("ValidationEmails");
            validation.validationEmails().forEach(emails::add);
        }
        return summary;
    }

    private ObjectNode resourceRecordNode(DomainValidation dv) {
        ObjectNode rrNode = objectMapper.createObjectNode();
        rrNode.put("Name", dv.resourceRecord().name());
        rrNode.put("Type", dv.resourceRecord().type());
        rrNode.put("Value", dv.resourceRecord().value());
        return rrNode;
    }

    private Response handleResendValidationEmail(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"), null);
        String domain = JsonNodes.asText(request.path("Domain"), null);
        String validationDomain = JsonNodes.asText(request.path("ValidationDomain"), null);
        if (certificateArn == null || certificateArn.isBlank() || domain == null || domain.isBlank() || validationDomain == null || validationDomain.isBlank()) {
            return Response.status(400).entity(new AwsErrorResponse("ValidationException", "Required parameter is missing")).build();
        }
        Certificate cert = service.describeCertificate(certificateArn, region);
        boolean domainMatchesCertificate = domain.equalsIgnoreCase(cert.getDomainName())
            || cert.getSubjectAlternativeNames().stream().anyMatch(domain::equalsIgnoreCase);
        if (!domainMatchesCertificate || !AcmService.isValidationDomainOf(domain, validationDomain)) {
            return Response.status(400)
                .entity(new AwsErrorResponse("InvalidDomainValidationOptionsException",
                    "One or more values in the DomainValidationOption structure is incorrect."))
                .build();
        }
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleRequestCertificate(JsonNode request, String region) {
        String domainName = JsonNodes.asText(request.path("DomainName"), null);
        if (domainName == null || domainName.isBlank()) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException",
                    SmithyValidationErrors.notNull("domainName")))
                .build();
        }
        JsonNode sanNode = request.path("SubjectAlternativeNames");
        if (sanNode.isArray() && sanNode.isEmpty()) {
            throw SmithyValidationErrors.validationException(
                "Value '[]' at 'subjectAlternativeNames' failed to satisfy "
                    + "constraint: Member must have length greater than or equal to 1");
        }
        List<String> sans = parseStringList(sanNode);
        AmazonN2 amazonN2 = AmazonN2.requested(JsonNodes.asText(request.path("RootHierarchyType"), null),
            JsonNodes.asText(request.path("CertificateUsage"), null));
        String requestedMethod = JsonNodes.asText(request.path("ValidationMethod"), null);
        // An N2 certificate has no default method: the service refuses a request that names none.
        ValidationMethod validationMethod = amazonN2 != null && requestedMethod == null
            ? null : parseValidationMethod(requestedMethod);
        String idempotencyToken = JsonNodes.asText(request.path("IdempotencyToken"), null);
        KeyAlgorithm keyAlgorithm = parseKeyAlgorithm(JsonNodes.asText(request.path("KeyAlgorithm"), null));
        String certAuthorityArn = JsonNodes.asText(request.path("CertificateAuthorityArn"), null);
        CertificateOptions options = parseOptions(request.path("Options"));
        Map<String, String> tags = parseTags(request.path("Tags"));
        Map<String, String> validationDomains = parseDomainValidationOptions(request.path("DomainValidationOptions"));

        Certificate cert = service.requestCertificate(domainName, sans, validationMethod,
            idempotencyToken, keyAlgorithm, certAuthorityArn, options, tags, validationDomains, amazonN2, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("CertificateArn", cert.getArn());
        return Response.ok(response).build();
    }

    private Response handleDescribeCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        Certificate cert = service.describeCertificate(certificateArn, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.set("Certificate", buildCertificateDetail(cert));
        return Response.ok(response).build();
    }

    private Response handleGetCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        Certificate cert = service.getCertificate(certificateArn, region);

        // AWS returns RequestInProgressException for certificates still pending validation
        if (cert.getStatus() == CertificateStatus.PENDING_VALIDATION) {
            throw new AwsException("RequestInProgressException",
                "Certificate " + certificateArn + " in account " + AwsArnUtils.parse(certificateArn).accountId()
                    + " not yet issued", 400);
        }
        if (cert.getCertificateBody() == null) {
            throw AcmService.notIssued(cert);
        }

        ObjectNode response = objectMapper.createObjectNode();
        response.put("Certificate", cert.getCertificateBody());
        if (cert.getCertificateChain() != null) {
            response.put("CertificateChain", cert.getCertificateChain());
        }
        return Response.ok(response).build();
    }

    private Response handleListCertificates(JsonNode request, String region) {
        List<CertificateStatus> statuses = parseCertificateStatuses(request.path("CertificateStatuses"));
        List<KeyAlgorithm> keyTypes = parseKeyTypes(request.path("Includes").path("keyTypes"));
        int maxItems = JsonNodes.asInt(request.path("MaxItems"), 100);
        String nextToken = JsonNodes.asText(request.path("NextToken"), null);

        ListResult result = service.listCertificates(statuses, keyTypes, region, maxItems, nextToken);

        Map<String, List<String>> consumers = service.certificateInUseBy(result.certificates());
        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode summaryList = objectMapper.createArrayNode();
        for (Certificate cert : result.certificates()) {
            summaryList.add(buildCertificateSummary(cert, consumers.get(cert.getArn())));
        }
        response.set("CertificateSummaryList", summaryList);
        if (result.nextToken() != null) {
            response.put("NextToken", result.nextToken());
        }
        return Response.ok(response).build();
    }

    private Response handleDeleteCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        service.deleteCertificate(certificateArn, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleImportCertificate(JsonNode request, String region) {
        String certificate = decodeBlob(JsonNodes.asText(request.path("Certificate")));
        String privateKey = decodeBlob(JsonNodes.asText(request.path("PrivateKey")));
        String chain = JsonNodes.asText(request.path("CertificateChain"), null);
        if (chain != null) {
            chain = decodeBlob(chain);
        }
        String existingArn = JsonNodes.asText(request.path("CertificateArn"), null);
        Map<String, String> tags = parseTags(request.path("Tags"));

        Certificate cert = service.importCertificate(certificate, privateKey, chain, existingArn, tags, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("CertificateArn", cert.getArn());
        return Response.ok(response).build();
    }

    private Response handleExportCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        String passphrase = JsonNodes.asText(request.path("Passphrase"));

        Certificate cert = service.exportCertificate(certificateArn, passphrase, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("Certificate", cert.getCertificateBody());
        if (cert.getCertificateChain() != null) {
            response.put("CertificateChain", cert.getCertificateChain());
        }
        response.put("PrivateKey", cert.getPrivateKey());
        return Response.ok(response).build();
    }

    private Response handleAddTagsToCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        Map<String, String> tags = parseTags(request.path("Tags"));

        service.addTagsToCertificate(certificateArn, tags, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleListTagsForCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        Map<String, String> tags = service.listTagsForCertificate(certificateArn, region);

        ObjectNode response = objectMapper.createObjectNode();
        ArrayNode tagsArray = objectMapper.createArrayNode();
        for (Map.Entry<String, String> entry : tags.entrySet()) {
            ObjectNode tagNode = objectMapper.createObjectNode();
            tagNode.put("Key", entry.getKey());
            tagNode.put("Value", entry.getValue());
            tagsArray.add(tagNode);
        }
        response.set("Tags", tagsArray);
        return Response.ok(response).build();
    }

    private Response handleRemoveTagsFromCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"));
        List<Map<String, String>> tagSpecs = new ArrayList<>();
        JsonNode tagsNode = request.path("Tags");
        if (tagsNode.isArray()) {
            for (JsonNode tagNode : tagsNode) {
                Map<String, String> spec = new HashMap<>();
                spec.put("Key", JsonNodes.asText(tagNode.path("Key")));
                if (tagNode.hasNonNull("Value")) {
                    spec.put("Value", JsonNodes.asText(tagNode.path("Value")));
                }
                tagSpecs.add(spec);
            }
        }

        service.removeTagsFromCertificate(certificateArn, tagSpecs, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleGetAccountConfiguration(JsonNode request, String region) {
        int daysBeforeExpiry = service.getAccountDaysBeforeExpiry();

        ObjectNode response = objectMapper.createObjectNode();
        ObjectNode expiryEvents = objectMapper.createObjectNode();
        expiryEvents.put("DaysBeforeExpiry", daysBeforeExpiry);
        response.set("ExpiryEvents", expiryEvents);
        return Response.ok(response).build();
    }

    private Response handlePutAccountConfiguration(JsonNode request, String region) {
        String idempotencyToken = JsonNodes.asText(request.path("IdempotencyToken"), null);
        int daysBeforeExpiry = JsonNodes.asInt(request.path("ExpiryEvents").path("DaysBeforeExpiry"), 45);

        service.putAccountConfiguration(daysBeforeExpiry, idempotencyToken);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleRevokeCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"), null);
        if (certificateArn == null || certificateArn.isBlank()) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException", "CertificateArn is required"))
                .build();
        }

        String reasonStr = JsonNodes.asText(request.path("RevocationReason"), null);
        if (reasonStr == null || reasonStr.isBlank()) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException", "RevocationReason is required"))
                .build();
        }

        RevocationReason reason;
        try {
            reason = RevocationReason.valueOf(reasonStr);
        } catch (IllegalArgumentException e) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException", "Invalid RevocationReason: " + reasonStr))
                .build();
        }

        Certificate cert = service.revokeCertificate(certificateArn, reason, region);

        ObjectNode response = objectMapper.createObjectNode();
        response.put("CertificateArn", cert.getArn());
        return Response.ok(response).build();
    }

    private Response handleRenewCertificate(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"), null);
        if (certificateArn == null || certificateArn.isBlank()) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException", "CertificateArn is required"))
                .build();
        }
        service.renewCertificate(certificateArn, region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private Response handleUpdateCertificateOptions(JsonNode request, String region) {
        String certificateArn = JsonNodes.asText(request.path("CertificateArn"), null);
        if (certificateArn == null || certificateArn.isBlank()) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException", "CertificateArn is required"))
                .build();
        }
        JsonNode optionsNode = request.path("Options");
        if (!optionsNode.isObject()) {
            return Response.status(400)
                .entity(new AwsErrorResponse("ValidationException", "Options is required"))
                .build();
        }
        service.updateCertificateOptions(certificateArn, parseUpdateOptions(optionsNode),
            optionsNode.has("ValidationMethod"), region);
        return Response.ok(objectMapper.createObjectNode()).build();
    }

    private CertificateOptions parseUpdateOptions(JsonNode optionsNode) {
        return new CertificateOptions(
            parseOptionValue(optionsNode, "CertificateTransparencyLoggingPreference"),
            parseOptionValue(optionsNode, "Export"));
    }

    private String parseOptionValue(JsonNode optionsNode, String field) {
        if (!optionsNode.has(field)) {
            return null;
        }
        String value = JsonNodes.asText(optionsNode.path(field));
        if (!"ENABLED".equals(value) && !"DISABLED".equals(value)) {
            throw new AwsException(
                "ValidationException", field + " must be ENABLED or DISABLED", 400);
        }
        return value;
    }

    // ============ Helper Methods ============

    private ObjectNode buildCertificateDetail(Certificate cert) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("CertificateArn", cert.getArn());
        node.put("DomainName", cert.getDomainName());

        ArrayNode sans = objectMapper.createArrayNode();
        if (cert.getSubjectAlternativeNames() != null) {
            cert.getSubjectAlternativeNames().forEach(sans::add);
        }
        node.set("SubjectAlternativeNames", sans);
        node.set("SubjectAlternativeNameSummaries", sans.deepCopy());
        node.put("HasAdditionalSubjectAlternativeNames", false);

        node.put("Status", cert.getStatus().name());
        node.put("Type", cert.getType().name());
        node.put("CertificateKeyPairOrigin", cert.keyPairOrigin());
        if (cert.getFailureReason() != null) {
            node.put("FailureReason", cert.getFailureReason());
        }
        if (cert.getCertAuthorityArn() != null && !cert.getCertAuthorityArn().isEmpty()) {
            node.put("CertificateAuthorityArn", cert.getCertAuthorityArn());
        }
        if (cert.getManagedBy() != null) {
            node.put("ManagedBy", cert.getManagedBy());
        }
        putAmazonN2(node, cert);

        if (cert.getKeyAlgorithm() != null) {
            node.put("KeyAlgorithm", cert.getKeyAlgorithm().getAwsName());
        }
        if (cert.getSignatureAlgorithm() != null) {
            node.put("SignatureAlgorithm", cert.getSignatureAlgorithm());
        }
        if (cert.getSerial() != null) {
            node.put("Serial", cert.getSerial());
        }
        if (cert.getSubject() != null) {
            node.put("Subject", cert.getSubject());
        }
        if (cert.getIssuer() != null) {
            node.put("Issuer", cert.getIssuer());
        }

        if (cert.getCreatedAt() != null) {
            node.put("CreatedAt", EpochSeconds.fromInstant(cert.getCreatedAt()));
        }
        if (cert.getIssuedAt() != null) {
            node.put("IssuedAt", EpochSeconds.fromInstant(cert.getIssuedAt()));
        }
        if (cert.getImportedAt() != null) {
            node.put("ImportedAt", EpochSeconds.fromInstant(cert.getImportedAt()));
        }
        if (cert.getNotBefore() != null) {
            node.put("NotBefore", EpochSeconds.fromInstant(cert.getNotBefore()));
        }
        if (cert.getNotAfter() != null) {
            node.put("NotAfter", EpochSeconds.fromInstant(cert.getNotAfter()));
        }

        ArrayNode inUseBy = objectMapper.createArrayNode();
        service.certificateInUseBy(cert).forEach(inUseBy::add);
        node.set("InUseBy", inUseBy);

        if (cert.getDomainValidationOptions() != null && !cert.getDomainValidationOptions().isEmpty()) {
            ArrayNode validations = objectMapper.createArrayNode();
            for (DomainValidation dv : cert.getDomainValidationOptions()) {
                ObjectNode dvNode = objectMapper.createObjectNode();
                dvNode.put("DomainName", dv.domainName());
                dvNode.put("ValidationDomain", dv.validationDomain());
                dvNode.put("ValidationStatus", dv.validationStatus());
                dvNode.put("ValidationMethod", dv.validationMethod());
                if (dv.resourceRecord() != null) {
                    dvNode.set("ResourceRecord", resourceRecordNode(dv));
                }
                if (dv.httpRedirect() != null) {
                    ObjectNode redirect = objectMapper.createObjectNode();
                    redirect.put("RedirectFrom", dv.httpRedirect().redirectFrom());
                    redirect.put("RedirectTo", dv.httpRedirect().redirectTo());
                    dvNode.set("HttpRedirect", redirect);
                }
                if (dv.validationEmails() != null && !dv.validationEmails().isEmpty()) {
                    ArrayNode emails = objectMapper.createArrayNode();
                    dv.validationEmails().forEach(emails::add);
                    dvNode.set("ValidationEmails", emails);
                }
                validations.add(dvNode);
            }
            node.set("DomainValidationOptions", validations);
        }

        node.put("RenewalEligibility", renewalEligibility(cert));
        if (cert.getRenewalStatus() != null) {
            ObjectNode renewal = objectMapper.createObjectNode();
            renewal.put("RenewalStatus", cert.getRenewalStatus());
            if (cert.getRenewalUpdatedAt() != null) {
                renewal.put("UpdatedAt", EpochSeconds.fromInstant(cert.getRenewalUpdatedAt()));
            }
            node.set("RenewalSummary", renewal);
        }

        CertificateDetails details = CertificateDetails.of(cert);
        ArrayNode keyUsages = node.putArray("KeyUsages");
        details.keyUsages().forEach(usage -> keyUsages.addObject().put("Name", usage));
        ArrayNode extendedKeyUsages = node.putArray("ExtendedKeyUsages");
        details.extendedKeyUsages().forEach(purpose ->
            extendedKeyUsages.addObject().put("Name", purpose.name()).put("OID", purpose.oid()));

        if (cert.getCertOptions() != null) {
            ObjectNode opts = objectMapper.createObjectNode();
            opts.put("CertificateTransparencyLoggingPreference",
                cert.getCertOptions().certificateTransparencyLoggingPreference());
            opts.put("Export", cert.getCertOptions().export());
            node.set("Options", opts);
        }

        return node;
    }

    private ObjectNode buildCertificateSummary(Certificate cert, List<String> consumers) {
        ObjectNode node = objectMapper.createObjectNode();
        node.put("CertificateArn", cert.getArn());
        node.put("DomainName", cert.getDomainName());

        ArrayNode sans = objectMapper.createArrayNode();
        if (cert.getSubjectAlternativeNames() != null) {
            cert.getSubjectAlternativeNames().forEach(sans::add);
        }
        node.set("SubjectAlternativeNameSummaries", sans);
        node.put("HasAdditionalSubjectAlternativeNames", false);

        node.put("Status", cert.getStatus().name());
        node.put("Type", cert.getType().name());
        if (cert.getManagedBy() != null) {
            node.put("ManagedBy", cert.getManagedBy());
        }
        putAmazonN2(node, cert);

        if (cert.getKeyAlgorithm() != null) {
            node.put("KeyAlgorithm", cert.getKeyAlgorithm().getAwsName());
        }

        CertificateDetails details = CertificateDetails.of(cert);
        ArrayNode keyUsages = node.putArray("KeyUsages");
        details.keyUsages().forEach(keyUsages::add);
        ArrayNode extendedKeyUsages = node.putArray("ExtendedKeyUsages");
        details.extendedKeyUsages().forEach(purpose -> extendedKeyUsages.add(purpose.name()));

        if (cert.getCreatedAt() != null) {
            node.put("CreatedAt", EpochSeconds.fromInstant(cert.getCreatedAt()));
        }
        if (cert.getIssuedAt() != null) {
            node.put("IssuedAt", EpochSeconds.fromInstant(cert.getIssuedAt()));
        }
        if (cert.getImportedAt() != null) {
            node.put("ImportedAt", EpochSeconds.fromInstant(cert.getImportedAt()));
        }
        if (cert.getNotBefore() != null) {
            node.put("NotBefore", EpochSeconds.fromInstant(cert.getNotBefore()));
        }
        if (cert.getNotAfter() != null) {
            node.put("NotAfter", EpochSeconds.fromInstant(cert.getNotAfter()));
        }

        node.put("RenewalEligibility", renewalEligibility(cert));
        node.put("InUse", !consumers.isEmpty());

        return node;
    }

    /** The members only an Amazon N2 certificate has. */
    private static void putAmazonN2(ObjectNode node, Certificate cert) {
        if (cert.getAmazonN2() != null) {
            node.put("RootHierarchyType", cert.getAmazonN2().rootHierarchyType().name());
            node.put("CertificateUsage", cert.getAmazonN2().certificateUsage().name());
        }
    }

    private List<String> parseStringList(JsonNode node) {
        if (!node.isArray()) return null;
        List<String> list = new ArrayList<>();
        node.forEach(n -> list.add(JsonNodes.asText(n)));
        return list;
    }

    private Map<String, String> parseTags(JsonNode tagsNode) {
        if (!tagsNode.isArray()) return null;
        Map<String, String> tags = new HashMap<>();
        for (JsonNode tagNode : tagsNode) {
            String key = JsonNodes.asText(tagNode.path("Key"));
            String value = JsonNodes.asText(tagNode.path("Value"), null);
            tags.put(key, value);
        }
        return tags;
    }

    /**
     * Reads the requested {@code DomainValidationOptions} into a {@code ValidationDomain} per
     * {@code DomainName}. Both members are required, so an entry missing either is rejected rather
     * than dropped back to the default of validating the domain against itself.
     */
    private Map<String, String> parseDomainValidationOptions(JsonNode optionsNode) {
        if (!optionsNode.isArray()) {
            return Map.of();
        }
        Map<String, String> validationDomains = new LinkedHashMap<>();
        for (JsonNode option : optionsNode) {
            String domainName = JsonNodes.asText(option.path("DomainName"), null);
            String validationDomain = JsonNodes.asText(option.path("ValidationDomain"), null);
            if (domainName == null || domainName.isBlank() || validationDomain == null || validationDomain.isBlank()) {
                throw new AwsException(
                    "InvalidDomainValidationOptionsException",
                    "One or more values in the DomainValidationOption structure is incorrect.",
                    400);
            }
            validationDomains.put(domainName, validationDomain);
        }
        return validationDomains;
    }

    /** By its exact name, as a policy conditions the request on it. */
    private static KeyAlgorithm parseKeyAlgorithm(String name) {
        try {
            return KeyAlgorithm.requested(name);
        } catch (IllegalArgumentException e) {
            throw new AwsException("ValidationException", "Invalid key algorithm: " + name + ". Must be one of "
                + Arrays.stream(KeyAlgorithm.values()).map(Enum::name).collect(Collectors.joining(", ")) + ".", 400);
        }
    }

    /** By its exact name too. */
    private ValidationMethod parseValidationMethod(String method) {
        if (method == null) return ValidationMethod.DNS;
        try {
            return ValidationMethod.requestable(method);
        } catch (IllegalArgumentException e) {
            throw new AwsException(
                "ValidationException",
                "Invalid validation method: " + method + ". Must be DNS or EMAIL.",
                400);
        }
    }

    private CertificateOptions parseOptions(JsonNode optionsNode) {
        if (optionsNode.isMissingNode()) return null;
        String logging = parseOptionValue(optionsNode, "CertificateTransparencyLoggingPreference");
        // The request is the one place Export can be set: "You cannot update the value of Export after the
        // certificate is created" (CertificateOptions in the model).
        String export = parseOptionValue(optionsNode, "Export");
        return new CertificateOptions(logging == null ? "ENABLED" : logging, export == null ? "DISABLED" : export);
    }

    private List<CertificateStatus> parseCertificateStatuses(JsonNode node) {
        if (!node.isArray()) return null;
        List<CertificateStatus> list = new ArrayList<>();
        for (JsonNode n : node) {
            try {
                list.add(CertificateStatus.valueOf(JsonNodes.asText(n)));
            } catch (IllegalArgumentException e) {
                LOG.debugv("Ignoring unknown certificate status: {0}", JsonNodes.asText(n));
            }
        }
        return list.isEmpty() ? null : list;
    }

    /**
     * Decodes a base64-encoded blob field from the AWS JSON 1.1 wire protocol.
     * AWS SDKs send binary fields (Certificate, PrivateKey, Passphrase, etc.)
     * as base64-encoded strings. If the value is already in PEM format (e.g. from
     * direct HTTP calls), it is returned as-is.
     */
    private String decodeBlob(String value) {
        if (value == null || value.startsWith("-----")) {
            return value;
        }
        try {
            return new String(Base64.getDecoder().decode(value));
        } catch (IllegalArgumentException e) {
            // Not valid base64 — return as-is
            return value;
        }
    }

    private List<KeyAlgorithm> parseKeyTypes(JsonNode node) {
        if (!node.isArray()) return null;
        List<KeyAlgorithm> list = new ArrayList<>();
        for (JsonNode n : node) {
            KeyAlgorithm alg = KeyAlgorithm.fromAwsName(JsonNodes.asText(n));
            if (alg != null) {
                list.add(alg);
            }
        }
        return list.isEmpty() ? null : list;
    }

    /**
     * ELIGIBLE for a private certificate ACM requested from a private CA, which ACM renews 60 days before it
     * expires (and on RenewCertificate); INELIGIBLE otherwise, as imported certificates and the public ones
     * Floci cannot validate again are not renewed.
     */
    static String renewalEligibility(Certificate cert) {
        return cert.getType() == CertificateType.PRIVATE && cert.getCertAuthorityArn() != null
                && !cert.getCertAuthorityArn().isEmpty() ? "ELIGIBLE" : "INELIGIBLE";
    }
}
