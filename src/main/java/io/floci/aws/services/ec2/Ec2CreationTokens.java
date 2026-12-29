package io.floci.aws.services.ec2;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.Digests;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.common.concurrent.KeyedWriteLocks;
import io.floci.aws.core.storage.StorageBackend;
import io.floci.aws.core.storage.StorageFactory;
import io.quarkus.runtime.annotations.RegisterForReflection;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import jakarta.ws.rs.core.MultivaluedMap;
import tools.jackson.core.type.TypeReference;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * What the requests with a {@code ClientToken} made, for the EC2 calls whose resources do not keep the token they were
 * made with ({@link Ec2ClientTokens} serves the others). A request sent again with its token is answered with what the
 * first one made, as it is now, and makes nothing. A token whose resources are all gone may be used again.
 */
@ApplicationScoped
public class Ec2CreationTokens {

    /** Left out when two requests are compared: these do not say what to make, and a retry is signed anew. */
    private static final Set<String> NOT_COMPARED = Set.of("Action", "Version", "ClientToken", "DryRun",
            "AWSAccessKeyId", "Signature", "SignatureMethod", "SignatureVersion", "Timestamp", "Expires",
            "SecurityToken");

    /** One request: a digest of what it asked for, and the ids of what it made. */
    @RegisterForReflection
    public record Creation(String request, List<String> ids) {
    }

    private final StorageBackend<String, Creation> creations;
    private final RegionResolver regionResolver;
    /** Held while a request with a token is served, so that the same one sent twice at once is carried out once. */
    private final KeyedWriteLocks<String> locks = new KeyedWriteLocks<>();

    @Inject
    public Ec2CreationTokens(StorageFactory storageFactory, RegionResolver regionResolver) {
        this(storageFactory.create("ec2", "ec2-creation-tokens.json", new TypeReference<Map<String, Creation>>() {}),
                regionResolver);
    }

    Ec2CreationTokens(StorageBackend<String, Creation> creations, RegionResolver regionResolver) {
        this.creations = creations;
        this.regionResolver = regionResolver;
    }

    /** As {@link #all}, for a call that makes one resource. */
    <T> T one(String region, String action, MultivaluedMap<String, String> request, String mismatch,
              Function<T, String> idOf, Function<String, Optional<T>> find, Supplier<T> create) {
        return all(region, action, request, mismatch, idOf, find, () -> List.of(create.get())).getFirst();
    }

    /** As the longer {@link #all}, for a call that is carried out whole or not at all. */
    <T> List<T> all(String region, String action, MultivaluedMap<String, String> request, String mismatch,
                    Function<T, String> idOf, Function<String, Optional<T>> find, Supplier<List<T>> create) {
        return all(region, action, request, mismatch, idOf, find, create, () -> true);
    }

    /**
     * What {@code create} makes, or what an earlier request with the same token made. A dry run and a request without
     * a token are carried out as they are.
     *
     * @param mismatch what AWS says of a token sent again with another request, which is refused with
     *                 IdempotentParameterMismatch; null for a call that answers with the first request's resources then
     * @param find     the resource of an id as it is now, empty once it is gone
     * @param complete asked after {@code create}: false for a request that was carried out in part, whose token is not
     *                 kept, as a retry would hide what failed
     */
    <T> List<T> all(String region, String action, MultivaluedMap<String, String> request, String mismatch,
                    Function<T, String> idOf, Function<String, Optional<T>> find, Supplier<List<T>> create,
                    BooleanSupplier complete) {
        String token = request.getFirst("ClientToken");
        if (token == null || token.isBlank() || Ec2QueryHandler.dryRun(request)) {
            return create.get();
        }
        String ofAction = region + "::" + action + "::";
        String lock = lockOf(ofAction + token);
        try {
            locks.acquire(lock);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AwsException("InternalError", "The request was interrupted.", 500);
        }
        try {
            String asked = digest(request);
            Optional<Creation> earlier = creations.get(ofAction + token);
            List<T> made = earlier.map(creation -> found(creation, find)).orElseGet(List::of);
            if (!made.isEmpty()) {
                if (mismatch != null && !asked.equals(earlier.get().request())) {
                    throw new AwsException("IdempotentParameterMismatch", mismatch, 400);
                }
                return made;
            }
            made = create.get();
            forgetGone(ofAction, find);
            if (!made.isEmpty() && complete.getAsBoolean()) {
                creations.put(ofAction + token, new Creation(asked, made.stream().map(idOf).toList()));
            }
            return made;
        } finally {
            locks.release(lock);
        }
    }

    /** Drops the tokens of this call whose resources are gone, leaving one that a request is being served for. */
    private <T> void forgetGone(String ofAction, Function<String, Optional<T>> find) {
        for (String key : List.copyOf(creations.keys())) {
            if (!key.startsWith(ofAction) || !locks.tryAcquire(lockOf(key))) {
                continue;
            }
            try {
                if (creations.get(key).filter(creation -> found(creation, find).isEmpty()).isPresent()) {
                    creations.delete(key);
                }
            } finally {
                locks.release(lockOf(key));
            }
        }
    }

    private static <T> List<T> found(Creation creation, Function<String, Optional<T>> find) {
        return creation.ids().stream().map(find).flatMap(Optional::stream).toList();
    }

    private String lockOf(String key) {
        return regionResolver.getAccountId() + "::" + key;
    }

    private static String digest(MultivaluedMap<String, String> request) {
        return Digests.sha256Hex(new ArrayList<>(request.keySet()).stream().sorted()
                .filter(name -> !NOT_COMPARED.contains(name) && !name.startsWith("X-Amz-"))
                .map(name -> name + "=" + request.get(name)).collect(Collectors.joining("\n")));
    }
}
