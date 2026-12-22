package io.floci.aws.services.ecr.registry;

import java.util.Optional;
import java.util.regex.Pattern;

/**
 * Which account and Region a name in the backing registry belongs to, when it has the form Floci gives an
 * account's storage there ({@code <account>/<region>/<repository>}).
 *
 * <p>A repository name can have that form too, so a name in the registry's catalog is never taken as a
 * repository's own storage when it belongs to another account or Region than the repository.
 */
public final class EcrStorageNames {

    private static final Pattern ACCOUNT = Pattern.compile("[0-9]{12}");
    private static final Pattern REGION = Pattern.compile("[a-z0-9-]+");

    /** The account, the Region and the repository name a storage name is made of. */
    public record Scope(String account, String region, String repositoryName) {
    }

    private EcrStorageNames() {
    }

    /** The scope a name has when it has the form of an account's storage, empty for any other name. */
    public static Optional<Scope> scopeOf(String registryName) {
        if (registryName == null) {
            return Optional.empty();
        }
        String[] parts = registryName.split("/", 3);
        if (parts.length != 3 || parts[2].isEmpty() || !ACCOUNT.matcher(parts[0]).matches()
                || !REGION.matcher(parts[1]).matches()) {
            return Optional.empty();
        }
        return Optional.of(new Scope(parts[0], parts[1], parts[2]));
    }

    /** Whether {@code registryName} is storage of another account or Region than {@code account} in {@code region}. */
    public static boolean belongsToAnother(String registryName, String account, String region) {
        return scopeOf(registryName)
                .filter(scope -> !scope.account().equals(account) || !scope.region().equals(region))
                .isPresent();
    }
}
