package io.floci.aws.services.iam;

import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.RequestConditionSpelling;
import io.floci.aws.services.iam.model.OpenIDConnectProvider;
import io.floci.aws.services.iam.model.SAMLProvider;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import tools.jackson.databind.JsonNode;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;

/**
 * The condition keys of a request on an identity provider that no one member of it holds, with the values the IAM User
 * Guide gives them ("IAM and AWS STS condition context keys"): what the request does to trusted identity propagation
 * and to the IAM Identity Center association, and the issuers and the Identity Center instance of the provider it makes
 * or acts on. A provider being created is described by the request: the guide's example on the issuers of the provider
 * "applies both to new and to existing providers".
 */
@ApplicationScoped
public class IdentityProviderConditionKeys implements RequestConditionSpelling {

    private static final String CREATE_OIDC = "iam:CreateOpenIDConnectProvider";
    private static final String UPDATE_OIDC = "iam:UpdateOpenIDConnectProvider";
    private static final String CREATE_SAML = "iam:CreateSAMLProvider";
    private static final String UPDATE_SAML = "iam:UpdateSAMLProvider";
    private static final Set<String> CREATES = Set.of(CREATE_OIDC, CREATE_SAML);
    private static final Set<String> UPDATES = Set.of(UPDATE_OIDC, UPDATE_SAML);
    private static final String DELETE_OIDC = "iam:DeleteOpenIDConnectProvider";
    private static final String DELETE_SAML = "iam:DeleteSAMLProvider";
    private static final Set<String> DELETES = Set.of(DELETE_OIDC, DELETE_SAML);
    private static final Set<String> OF_OIDC = Set.of(CREATE_OIDC, UPDATE_OIDC, DELETE_OIDC);
    private static final Set<String> OF_SAML = Set.of(CREATE_SAML, UPDATE_SAML, DELETE_SAML);
    private static final String CONTEXT_PROVIDER = "ContextProvider.";
    private static final String INSTANCE = "IdentityCenterInstanceArn";
    private static final String HTTPS = "https://";

    private final IamService iam;
    private final SAMLProviderService samlProviders;

    @Inject
    public IdentityProviderConditionKeys(IamService iam, SAMLProviderService samlProviders) {
        this.iam = iam;
        this.samlProviders = samlProviders;
    }

    @Override
    public String namespace() {
        return "iam";
    }

    @Override
    public String spell(String shape, String value) {
        return value;
    }

    /** An SDK input's members are those of the form, whatever letter case the SDK writes an abbreviation in. */
    @Override
    public Map<String, List<String>> made(String action, JsonNode body, String partition) {
        return madeOfForm(action, () -> {
            Map<String, String> form = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
            body.properties().forEach(member -> {
                if (member.getValue().isObject()) {
                    form.put(member.getKey() + ".", "");
                } else if (member.getValue().isValueNode() && !member.getValue().isNull()) {
                    form.put(member.getKey(), member.getValue().asString());
                }
            });
            return form;
        });
    }

    @Override
    public Map<String, List<String>> madeOfForm(String action, Supplier<Map<String, String>> parameters) {
        boolean creates = CREATES.contains(action);
        boolean updates = UPDATES.contains(action);
        if (!creates && !updates && !DELETES.contains(action)) {
            return Map.of();
        }
        Map<String, String> form = parameters.get();
        Map<String, List<String>> keys = new LinkedHashMap<>();
        if (creates || updates) {
            put(keys, "iam:EnableIdentityPropagation", change(givesContextProvider(form.keySet()),
                    updates && isTrue(form.get("RemoveContextProvider"))));
            put(keys, "iam:EnableIdentityCenterAssociation", change(form.get(INSTANCE) != null,
                    updates && isTrue(form.get("RemoveIdentityCenterInstance"))));
        }
        List<String> requested = requestIssuers(action, form);
        put(keys, "iam:RequestIdentityProviderIssuers", requested);
        put(keys, "iam:ResourceIdentityProviderIssuers", creates ? requested : heldIssuers(action, form));
        put(keys, "iam:ResourceIdentityCenterInstanceArn",
                (creates ? Optional.ofNullable(form.get(INSTANCE)) : heldInstance(action, form)).stream().toList());
        return keys;
    }

    /** Whether a request with these parameters gives a context provider, which is what turns propagation on. */
    static boolean givesContextProvider(Set<String> parameters) {
        return parameters.stream().anyMatch(name -> name.startsWith(CONTEXT_PROVIDER));
    }

    /** "The key is absent from requests that don't change" it; one that asks for both is held to both. */
    private static List<String> change(boolean given, boolean removed) {
        List<String> values = new ArrayList<>();
        if (given) {
            values.add("true");
        }
        if (removed) {
            values.add("false");
        }
        return values;
    }

    private static boolean isTrue(String value) {
        return "true".equalsIgnoreCase(value);
    }

    private static void put(Map<String, List<String>> keys, String key, List<String> values) {
        if (!values.isEmpty()) {
            keys.put(key, values);
        }
    }

    /**
     * "The host and path of the provider URL in the request, without the https:// prefix", with "letter case and any
     * trailing slash [...] kept", or the key hashes of the signing certificates in the SAML metadata.
     */
    private static List<String> requestIssuers(String action, Map<String, String> form) {
        String url = form.get("Url");
        String metadata = form.get("SAMLMetadataDocument");
        if (CREATE_OIDC.equals(action) && url != null) {
            return List.of(url.startsWith(HTTPS) ? url.substring(HTTPS.length()) : url);
        }
        return metadata == null || !CREATE_SAML.equals(action) && !UPDATE_SAML.equals(action) ? List.of()
                : SAMLProviderService.SAMLMetadata.signingKeyHashes(metadata);
    }

    private List<String> heldIssuers(String action, Map<String, String> form) {
        return oidcProvider(action, form).map(OpenIDConnectProvider::getUrl).map(List::of)
                .or(() -> samlProvider(action, form).map(SAMLProviderService::keyHashes)).orElse(List.of());
    }

    private Optional<String> heldInstance(String action, Map<String, String> form) {
        return oidcProvider(action, form).map(OpenIDConnectProvider::getIdentityCenterInstanceArn)
                .or(() -> samlProvider(action, form).map(SAMLProvider::getIdentityCenterInstanceArn));
    }

    /** The provider an action works on is of the action's own kind: it ignores the other kind's parameter. */
    private Optional<OpenIDConnectProvider> oidcProvider(String action, Map<String, String> form) {
        String arn = form.get("OpenIDConnectProviderArn");
        return OF_OIDC.contains(action) && AwsArnUtils.isArnFor(arn, "iam")
                ? iam.findOpenIDConnectProvider(AwsArnUtils.parse(arn).accountId(), arn) : Optional.empty();
    }

    private Optional<SAMLProvider> samlProvider(String action, Map<String, String> form) {
        return OF_SAML.contains(action) ? samlProviders.held(form.get("SAMLProviderArn")) : Optional.empty();
    }
}
