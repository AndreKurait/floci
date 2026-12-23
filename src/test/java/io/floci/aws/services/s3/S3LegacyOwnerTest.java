package io.floci.aws.services.s3;

import io.floci.aws.core.common.RequestContext;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.s3.model.Bucket;
import io.floci.aws.services.s3.model.S3Object;
import io.floci.aws.testutil.LogCapture;
import io.floci.core.storage.InMemoryStorage;
import jakarta.enterprise.inject.Instance;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * S3 kept one account before accounts existed, and neither a bucket nor an object names its account (a bucket's ARN
 * has none). So a bucket or an object saved under a bare key is the default account's: the service moves it there when
 * it starts, and no other account is given it by asking first.
 */
class S3LegacyOwnerTest {

    private static final String DEFAULT_ACCOUNT = "000000000000";
    private static final String OTHER = "222222222222";
    private static final List<String> OTHER_FIRST = List.of(OTHER, DEFAULT_ACCOUNT);

    private static final String BUCKET = "legacy-bucket";
    private static final String OBJECT_KEY = BUCKET + "/docs/a.txt";
    private static final byte[] BODY = "old body".getBytes(StandardCharsets.UTF_8);
    private static final String DENY_DELETE_POLICY = "{\"Version\":\"2012-10-17\",\"Statement\":[{\"Effect\":\"Deny\","
            + "\"Principal\":\"*\",\"Action\":\"s3:DeleteBucket\",\"Resource\":\"arn:aws:s3:::" + BUCKET + "\"}]}";

    private final AtomicReference<String> caller = new AtomicReference<>(DEFAULT_ACCOUNT);
    private final InMemoryStorage<String, Bucket> rawBuckets = new InMemoryStorage<>();
    private final InMemoryStorage<String, S3Object> rawObjects = new InMemoryStorage<>();
    private final Instance<RequestContext> requests = requestsFrom(caller);
    private final AccountAwareStorageBackend<Bucket> buckets =
            new AccountAwareStorageBackend<>(rawBuckets, requests, DEFAULT_ACCOUNT);
    private final AccountAwareStorageBackend<S3Object> objects =
            new AccountAwareStorageBackend<>(rawObjects, requests, DEFAULT_ACCOUNT);

    @SuppressWarnings("unchecked")
    private static Instance<RequestContext> requestsFrom(AtomicReference<String> account) {
        RequestContext context = mock(RequestContext.class);
        when(context.getAccountId()).thenAnswer(invocation -> account.get());
        Instance<RequestContext> instance = mock(Instance.class);
        when(instance.get()).thenReturn(context);
        return instance;
    }

    private S3Service start() {
        return new S3Service(buckets, objects, Path.of("s3-legacy-owner-test"), true, true);
    }

    private static S3Object object() {
        return new S3Object(BUCKET, "docs/a.txt", BODY, "text/plain");
    }

    /** The accounts that find {@code key}, each asking in turn in the order given, so that an account may ask first. */
    private Set<String> accountsFinding(AccountAwareStorageBackend<?> store, String key, List<String> asking) {
        Set<String> found = new TreeSet<>();
        for (String account : asking) {
            caller.set(account);
            if (store.get(key).isPresent()) {
                found.add(account);
            }
        }
        return found;
    }

    @Test
    void aLegacyBucketGoesToTheDefaultAccountAtStartAndToNoOtherAccount() {
        rawBuckets.put(BUCKET, new Bucket(BUCKET));

        start();

        assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + BUCKET), rawBuckets.keys());
        assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(buckets, BUCKET, OTHER_FIRST));
    }

    @Test
    void aLegacyObjectGoesToTheDefaultAccountAtStartAndToNoOtherAccount() {
        rawObjects.put(OBJECT_KEY, object());

        start();

        assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + OBJECT_KEY), rawObjects.keys());
        assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(objects, OBJECT_KEY, OTHER_FIRST));
    }

    @Test
    void aLegacyBucketAndObjectPlantedAfterStartAreNotGivenToAnotherAccountThatAsksFirst() {
        start();
        rawBuckets.put(BUCKET, new Bucket(BUCKET));
        rawObjects.put(OBJECT_KEY, object());

        assertAll(
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(buckets, BUCKET, OTHER_FIRST)),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT), accountsFinding(objects, OBJECT_KEY, OTHER_FIRST)));
    }

    @Test
    void theOwnersOfALegacyBucketAndObjectStillReadThemThroughTheServiceAfterARestart() {
        rawBuckets.put(BUCKET, new Bucket(BUCKET));
        rawObjects.put(OBJECT_KEY, object());
        start();

        S3Service restarted = start();

        assertAll(
                () -> assertEquals(List.of(BUCKET), restarted.listBuckets().stream().map(Bucket::getName).toList()),
                () -> assertEquals("docs/a.txt", restarted.getObject(BUCKET, "docs/a.txt").getKey()),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + BUCKET), rawBuckets.keys()),
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + OBJECT_KEY), rawObjects.keys()));
    }

    @Test
    void whereTheDefaultAccountAlreadyHoldsTheBucketKeyItsBucketStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        theOwnersEntryStaysAndTheOldOneGoes(rawBuckets, BUCKET, new Bucket(BUCKET), new Bucket(BUCKET));
    }

    @Test
    void whereTheDefaultAccountAlreadyHoldsTheObjectKeyItsObjectStaysTheOldOneIsDroppedAndOneWarningSaysSo() {
        theOwnersEntryStaysAndTheOldOneGoes(rawObjects, OBJECT_KEY, object(), object());
    }

    @Test
    void aSecondStartLeavesWhatTheFirstMovedAloneAndWarnsOfNothing() {
        rawBuckets.put(BUCKET, new Bucket(BUCKET));
        rawBuckets.put(DEFAULT_ACCOUNT + "/" + BUCKET, new Bucket(BUCKET));
        start();
        Set<String> keysAfterFirstStart = Set.copyOf(rawBuckets.keys());

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + BUCKET), keysAfterFirstStart);
        assertAll(
                () -> assertEquals(keysAfterFirstStart, rawBuckets.keys()),
                () -> assertTrue(warnings.isEmpty(), warnings::toString));
    }

    @Test
    void aPolicyWrittenFromAnotherAccountLeavesNoBareCopyThatComesBackWhenTheOwnerDeletesTheBucket() {
        rawBuckets.put(BUCKET, new Bucket(BUCKET));
        S3Service service = start();

        caller.set(OTHER);
        service.putBucketPolicy(BUCKET, DENY_DELETE_POLICY);
        caller.set(DEFAULT_ACCOUNT);
        assertEquals(DENY_DELETE_POLICY, service.getBucketPolicy(BUCKET));
        service.deleteBucket(BUCKET);

        assertAll(
                () -> assertTrue(service.listBuckets().isEmpty()),
                () -> assertEquals(Set.of(), rawBuckets.keys()));
    }

    private <V> void theOwnersEntryStaysAndTheOldOneGoes(InMemoryStorage<String, V> raw, String key, V stale,
                                                          V current) {
        raw.put(key, stale);
        raw.put(DEFAULT_ACCOUNT + "/" + key, current);

        List<String> warnings = LogCapture.warnings(LogCapture.captureFromThisThread(
                AccountAwareStorageBackend.class, this::start));

        assertAll(
                () -> assertEquals(Set.of(DEFAULT_ACCOUNT + "/" + key), raw.keys()),
                () -> assertSame(current, raw.get(DEFAULT_ACCOUNT + "/" + key).orElseThrow()),
                () -> assertEquals(1, warnings.size(), warnings::toString));
    }
}
