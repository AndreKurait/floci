package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.IamResourceType;
import io.floci.aws.core.storage.StorageFactory;
import io.floci.aws.services.iam.model.ContextProvider;
import io.floci.aws.services.iam.model.SAMLProvider;
import io.floci.core.storage.StorageBackend;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import org.jboss.logging.Logger;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.NodeList;
import tools.jackson.core.type.TypeReference;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static io.floci.aws.core.storage.AccountAwareStorageBackend.deleteInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.getInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.putInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.readInAccount;
import static io.floci.aws.core.storage.AccountAwareStorageBackend.scanInAccount;

/** Minimal IAM SAML provider registry used by STS assertion verification. */
@ApplicationScoped
public class SAMLProviderService {
    private static final Logger LOG = Logger.getLogger(SAMLProviderService.class);
    private static final Pattern ARN = Pattern.compile(
            "^arn:" + AwsArnUtils.PARTITION_REGEX + ":iam::(\\d{12}):"
                    + IamResourceType.SAML_PROVIDER.prefix() + "[A-Za-z0-9+=,.@_-]{1,128}$");
    /** {@code tagListType} / {@code tagKeyListType} are both {@code max: 50}, as elsewhere in IAM. */
    static final int MAX_TAGS_PER_SAML_PROVIDER = 50;
    private final StorageBackend<String, SAMLProvider> providers;
    private final Object providerLock = new Object();

    @Inject
    public SAMLProviderService(StorageFactory storageFactory) {
        this(storageFactory.create("iam", "iam-saml-providers.json", new TypeReference<>() {}));
    }

    SAMLProviderService(StorageBackend<String, SAMLProvider> providers) {
        this.providers = providers;
    }

    public SAMLProvider create(String partition, String accountId, String name, String metadata,
                               Map<String, String> tags) {
        return create(partition, accountId, name, metadata, tags, null, null);
    }

    /** With trusted identity propagation, where {@code contextProvider} is given. */
    public SAMLProvider create(String partition, String accountId, String name, String metadata,
                               Map<String, String> tags, ContextProvider contextProvider,
                               String identityCenterInstanceArn) {
        IamService.validatePropagation(contextProvider, identityCenterInstanceArn);
        String arn = AwsArnUtils.Arn.global(partition, "iam", accountId, IamResourceType.SAML_PROVIDER.prefix() + name).toString();
        if (!ARN.matcher(arn).matches()) {
            throw new AwsException("InvalidInput", "Invalid SAML provider name.", 400);
        }
        if (metadata == null || metadata.isBlank()) {
            throw new AwsException("InvalidInput", "SAML metadata document must not be empty.", 400);
        }
        // Checked before anything is stored: AWS documents that if any tag is invalid or the list
        // exceeds the maximum, "the entire request fails and the resource is not created". The
        // sent-list length is a wire-shape rule enforced in IamQueryHandler, which can still see
        // the members before duplicate keys collapse; what is left here is the quota on what the
        // provider would actually end up holding.
        if (tags != null && tags.size() > MAX_TAGS_PER_SAML_PROVIDER) {
            throw new AwsException("LimitExceeded",
                    "Cannot exceed quota for TagsPerSAMLProvider: " + MAX_TAGS_PER_SAML_PROVIDER, 409);
        }
        SAMLMetadata.Parsed parsed;
        try {
            parsed = SAMLMetadata.parse(metadata);
        } catch (Exception e) {
            throw new AwsException("InvalidInput", "The SAML metadata document is invalid.", 400);
        }
        SAMLProvider provider = new SAMLProvider();
        provider.setArn(arn);
        provider.setUuid(UUID.randomUUID().toString().replace("-", "").toUpperCase(Locale.ROOT));
        provider.setEntityId(parsed.entityId());
        provider.setCertificate(parsed.certificateBase64());
        provider.setMetadataDocument(metadata);
        provider.setTags(tags);
        provider.setContextProvider(contextProvider == null ? null : contextProvider.copy());
        provider.setIdentityCenterInstanceArn(identityCenterInstanceArn);
        synchronized (providerLock) {
            if (findForAccount(accountId, arn).isPresent()) {
                throw new AwsException("EntityAlreadyExists",
                        "SAML provider " + arn + " already exists.", 409);
            }
            putInAccount(providers, accountId, arn, provider);
        }
        return provider;
    }

    public Optional<SAMLProvider> find(String arn) {
        Matcher matcher = ARN.matcher(arn == null ? "" : arn);
        if (matcher.matches()) {
            return findForAccount(matcher.group(1), arn);
        }
        return providers.get(arn);
    }

    /**
     * The tags of the SAML provider the ARN names, read in place in the ARN's account, a pre-multi-account entry of the
     * default account included, so reading them leaves the store as it is; empty when there is none.
     */
    public Map<String, String> heldTags(String arn) {
        return held(arn).map(SAMLProvider::getTags).map(Map::copyOf).orElse(Map.of());
    }

    /** The provider the ARN names, read in place as {@link #heldTags} reads it. */
    Optional<SAMLProvider> held(String arn) {
        Matcher matcher = ARN.matcher(arn == null ? "" : arn);
        return matcher.matches() ? readInAccount(providers, matcher.group(1), arn) : Optional.empty();
    }

    /**
     * The hashes of the provider's signing keys, "one hash for each distinct signing public key", and of the key its
     * assertions are verified with, which a provider stored before may have from another certificate of its document.
     */
    static List<String> keyHashes(SAMLProvider provider) {
        Set<String> hashes = new LinkedHashSet<>();
        if (provider.getMetadataDocument() != null) {
            hashes.addAll(SAMLMetadata.signingKeyHashes(provider.getMetadataDocument()));
        }
        if (provider.getCertificate() != null) {
            hashes.add(SAMLMetadata.keyHash(provider.getCertificate()));
        }
        return List.copyOf(hashes);
    }

    public Optional<SAMLProvider> findForAccount(String accountId, String arn) {
        Matcher matcher = ARN.matcher(arn == null ? "" : arn);
        if (!matcher.matches() || !matcher.group(1).equals(accountId)) {
            return Optional.empty();
        }
        return getInAccount(providers, accountId, arn);
    }

    public List<SAMLProvider> list(String accountId) {
        return scanInAccount(providers, accountId, k -> true);
    }

    public SAMLProvider getForAccount(String accountId, String arn) {
        return findForAccount(accountId, arn).orElseThrow(() -> new AwsException("NoSuchEntity",
                "The SAML provider with ARN " + arn + " cannot be found.", 404));
    }

    /**
     * Replaces the provider's metadata document when one is given. AWS's current
     * UpdateSAMLProvider also manages an {@code AssertionEncryptionMode} and a private-key
     * list for decrypting encrypted assertions; Floci's assertion verifier only checks
     * signatures against a single certificate and does not model encrypted assertions at all,
     * so those inputs are not modeled here either.
     */
    public SAMLProvider update(String accountId, String arn, String metadata) {
        return update(accountId, arn, metadata, null, null, false, false);
    }

    /**
     * As {@link #update(String, String, String)}, with the provider's trusted identity propagation. "A single request
     * can change either the context provider or the provider metadata, but not both", the IAM Identity Center
     * association being of the metadata.
     */
    public SAMLProvider update(String accountId, String arn, String metadata, ContextProvider contextProvider,
                               String identityCenterInstanceArn, boolean removeContextProvider,
                               boolean removeIdentityCenterInstance) {
        IamService.validatePropagationChange(contextProvider, identityCenterInstanceArn, removeContextProvider,
                removeIdentityCenterInstance);
        boolean changesContext = contextProvider != null || removeContextProvider;
        if (metadata != null && changesContext) {
            throw new AwsException("InvalidInput",
                    "Cannot update both ContextProvider and provider metadata in the same request.", 400);
        }
        if (metadata == null) {
            return !changesContext && identityCenterInstanceArn == null && !removeIdentityCenterInstance
                    ? getForAccount(accountId, arn)
                    : replace(accountId, arn, null, null, contextProvider, identityCenterInstanceArn,
                            removeContextProvider, removeIdentityCenterInstance);
        }
        // Request shape (parsing) before the read-modify-write, matching tag/untag's order.
        // An explicitly empty document is invalid input, the same as CreateSAMLProvider already
        // rejects it as; only an omitted document (metadata == null, above) is a no-op.
        if (metadata.isBlank()) {
            throw new AwsException("InvalidInput", "SAML metadata document must not be empty.", 400);
        }
        SAMLMetadata.Parsed parsed;
        try {
            parsed = SAMLMetadata.parse(metadata);
        } catch (Exception e) {
            throw new AwsException("InvalidInput", "The SAML metadata document is invalid.", 400);
        }
        return replace(accountId, arn, metadata, parsed, null, identityCenterInstanceArn, false,
                removeIdentityCenterInstance);
    }

    /** The provider with what is given changed, {@code metadata} and what was {@code parsed} of it together. */
    private SAMLProvider replace(String accountId, String arn, String metadata, SAMLMetadata.Parsed parsed,
                                 ContextProvider contextProvider, String identityCenterInstanceArn,
                                 boolean removeContextProvider, boolean removeIdentityCenterInstance) {
        synchronized (providerLock) {
            SAMLProvider existing = getForAccount(accountId, arn);
            IamService.validatePropagationOf(existing.getContextProvider(), existing.getIdentityCenterInstanceArn(),
                    identityCenterInstanceArn, removeContextProvider);
            // A new object, not an in-place mutation of the existing one: assertion verification
            // (StsQueryHandler) reads a provider via find()/findForAccount() without taking this
            // lock, so setting entityId and certificate as two separate writes on the live,
            // already-published object could let it observe one field updated and the other not.
            // Publishing a fully-built replacement through the same ConcurrentHashMap-backed
            // store means any reader, synchronized or not, sees either the old provider intact
            // or the new one intact, never a mix.
            SAMLProvider updated = new SAMLProvider();
            updated.setArn(existing.getArn());
            updated.setUuid(existing.getUuid());
            updated.setCreateDate(existing.getCreateDate());
            updated.setTags(existing.getTags());
            updated.setEntityId(parsed == null ? existing.getEntityId() : parsed.entityId());
            updated.setCertificate(parsed == null ? existing.getCertificate() : parsed.certificateBase64());
            updated.setMetadataDocument(parsed == null ? existing.getMetadataDocument() : metadata);
            if (!removeContextProvider) {
                updated.setContextProvider(contextProvider == null ? existing.getContextProvider()
                        : contextProvider.copy());
            }
            if (!removeIdentityCenterInstance) {
                updated.setIdentityCenterInstanceArn(identityCenterInstanceArn == null
                        ? existing.getIdentityCenterInstanceArn() : identityCenterInstanceArn);
            }
            putInAccount(providers, accountId, arn, updated);
            return updated;
        }
    }

    /**
     * Deleting the provider does not check or update any role that references its ARN in a
     * trust policy: AWS documents that deletion succeeds regardless, and that an AssumeRole
     * against the now-dangling ARN is what fails afterward, not this call.
     */
    public void delete(String accountId, String arn) {
        // Existence check under the same lock as the delete: two concurrent deletes must not
        // both pass the check before either removes the provider, and a delete racing a
        // recreate of the same ARN must not remove the newly created one.
        synchronized (providerLock) {
            getForAccount(accountId, arn);
            deleteInAccount(providers, accountId, arn);
        }
    }

    public void tag(String accountId, String arn, Map<String, String> newTags) {
        synchronized (providerLock) {
            SAMLProvider provider = getForAccount(accountId, arn);
            Map<String, String> merged = new LinkedHashMap<>(provider.getTags());
            merged.putAll(newTags == null ? Map.of() : newTags);
            if (merged.size() > MAX_TAGS_PER_SAML_PROVIDER) {
                throw new AwsException("LimitExceeded",
                        "Cannot exceed quota for TagsPerSAMLProvider: " + MAX_TAGS_PER_SAML_PROVIDER, 409);
            }
            provider.setTags(merged);
            putInAccount(providers, accountId, arn, provider);
        }
    }

    public void untag(String accountId, String arn, List<String> tagKeys) {
        synchronized (providerLock) {
            SAMLProvider provider = getForAccount(accountId, arn);
            Map<String, String> remaining = new LinkedHashMap<>(provider.getTags());
            if (tagKeys != null) {
                tagKeys.forEach(remaining::remove);
            }
            provider.setTags(remaining);
            putInAccount(providers, accountId, arn, provider);
        }
    }

    public Map<String, String> listTags(String accountId, String arn) {
        return getForAccount(accountId, arn).getTags();
    }

    /** Metadata parser shared by provider registration and the assertion verifier. */
    static final class SAMLMetadata {
        private SAMLMetadata() {
        }
        record Parsed(String entityId, String certificateBase64) {}

        static Parsed parse(String metadata) throws Exception {
            Document doc = SAMLXml.document(metadata);
            String entity = doc.getDocumentElement().getAttribute("entityID");
            String cert = signingCertificates(doc).stream().findFirst().orElse("");
            if (entity == null || entity.isBlank() || cert.isBlank()) {
                throw new Exception();
            }
            Base64.getDecoder().decode(cert);
            return new Parsed(entity, cert);
        }

        /**
         * The hashes of the document's signing keys, in the document's order and none twice; empty for a document that
         * can't be read, which no provider is made from.
         */
        static List<String> signingKeyHashes(String metadata) {
            try {
                return signingCertificates(SAMLXml.document(metadata)).stream().map(SAMLMetadata::keyHash).distinct()
                        .toList();
            } catch (Exception e) {
                LOG.debugv("SAML metadata without readable signing keys: {0}", e.getMessage());
                return List.of();
            }
        }

        /** The SHA-384 of the certificate's public key, as an assertion verified with it names its issuer. */
        static String keyHash(String certificate) {
            try {
                return Digests.sha384Hex(SAMLAssertionVerifier.certificate(certificate).getPublicKey().getEncoded());
            } catch (Exception e) {
                // It verifies nothing. The hash of its text keeps a policy on the issuers from passing over it.
                LOG.debugv("SAML signing certificate that is no X.509 one: {0}", e.getMessage());
                return Digests.sha384Hex(certificate.getBytes(StandardCharsets.UTF_8));
            }
        }

        /**
         * The certificates of the keys the document gives for signing, or without a use, which is for both; those of
         * an identity provider first, as the first is the one assertions are verified with. A document that says it of
         * none gives the first certificate it has.
         */
        private static List<String> signingCertificates(Document doc) {
            List<String> ofProvider = new ArrayList<>();
            List<String> others = new ArrayList<>();
            NodeList descriptors = doc.getElementsByTagNameNS("*", "KeyDescriptor");
            for (int i = 0; i < descriptors.getLength(); i++) {
                Element descriptor = (Element) descriptors.item(i);
                String use = descriptor.getAttribute("use").strip();
                if (use.isEmpty() || "signing".equals(use)) {
                    List<String> found = "IDPSSODescriptor".equals(descriptor.getParentNode().getLocalName())
                            ? ofProvider : others;
                    found.addAll(certificates(descriptor.getElementsByTagNameNS("*", "X509Certificate")));
                }
            }
            ofProvider.addAll(others);
            return !ofProvider.isEmpty() ? ofProvider
                    : certificates(doc.getElementsByTagNameNS("*", "X509Certificate")).stream().limit(1).toList();
        }

        private static List<String> certificates(NodeList nodes) {
            List<String> texts = new ArrayList<>();
            for (int i = 0; i < nodes.getLength(); i++) {
                String text = nodes.item(i).getTextContent().replaceAll("\\s+", "");
                if (!text.isEmpty()) {
                    texts.add(text);
                }
            }
            return texts;
        }
    }
}
