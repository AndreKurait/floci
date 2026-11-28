package io.floci.aws.services.kms;

import io.floci.aws.config.EmulatorConfig;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * The accounts whose own CreateGrant on one of their AWS managed keys stands for the owning service's forward
 * access session. An AWS managed key's policy allows {@code kms:CreateGrant} only through the service that owns
 * the key: its statement "Allow access through <service> for all principals in the account that are authorized"
 * carries {@code kms:ViaService} (the service's regional endpoint) and {@code kms:CallerAccount}. When
 * that service runs outside Floci and calls KMS with the customer's own credential, as a local control plane does,
 * Floci cannot see the service the call came through. Which accounts call that way is deployment data, so
 * {@code floci.services.kms.service-grant-accounts} names them. Empty by default, which refuses every CreateGrant
 * on an AWS managed key; every other administration of one stays refused either way.
 */
@ApplicationScoped
public class KmsServiceGrantAccounts {

    private static final Pattern ACCOUNT = Pattern.compile("\\d{12}");

    private static final KmsServiceGrantAccounts NONE = new KmsServiceGrantAccounts(List.of());

    private final Set<String> accounts;

    @Inject
    public KmsServiceGrantAccounts(EmulatorConfig config) {
        this(config.services().kms().serviceGrantAccounts().orElse(List.of()));
    }

    KmsServiceGrantAccounts(List<String> entries) {
        Set<String> parsed = new HashSet<>();
        for (String raw : entries) {
            String account = raw.strip();
            if (account.isEmpty()) {
                continue;
            }
            if (!ACCOUNT.matcher(account).matches()) {
                throw new IllegalArgumentException("floci.services.kms.service-grant-accounts "
                        + "requires 12-digit account ids: " + account);
            }
            parsed.add(account);
        }
        accounts = Set.copyOf(parsed);
    }

    /** The setting's default: no account's CreateGrant stands for a service's. */
    static KmsServiceGrantAccounts none() {
        return NONE;
    }

    /** Whether CreateGrant on an AWS managed key of {@code account} is taken as its owning service's. */
    boolean admits(String account) {
        return account != null && accounts.contains(account);
    }
}
