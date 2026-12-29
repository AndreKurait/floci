package io.floci.aws.services.secretsmanager;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.secretsmanager.model.Secret;
import io.floci.core.storage.InMemoryStorage;
import org.awaitility.Awaitility;
import org.awaitility.core.ConditionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

class ManagedSecretRotationServiceTest {
    private static final String REGION = "us-east-1";

    @Test
    void rotatesOwnerAndPublishesRequestedVersionExactlyOnce() throws Exception {
        AtomicInteger changes = new AtomicInteger();
        CountDownLatch firstRelease = new CountDownLatch(1);
        ManagedSecretRotator owner = owner(rotation -> rotation.commit(() -> {
            changes.incrementAndGet();
            return "new-password";
        }, () -> fail("unexpected rollback")), firstRelease::countDown);
        SecretsManagerService service = service(owner);
        try {
            Secret original = create(service);
            String previous = original.getCurrentVersionId();
            String token = UUID.randomUUID().toString();
            service.rotateSecret(original.getArn(), token, null, rules(), true, REGION);
            awaitPublishedRotation(service, original.getArn(), token);
            assertEquals(token, service.describeSecret(original.getArn(), REGION).getCurrentVersionId());
            assertEquals("new-password", service.getSecretValue(original.getArn(), null, null, REGION).getSecretString());
            assertEquals(previous, service.getSecretValue(original.getArn(), null, "AWSPREVIOUS", REGION).getVersionId());
            service.rotateSecret(original.getArn(), token, null, null, true, REGION);
            assertEquals(1, changes.get());
            assertTrue(firstRelease.await(5, TimeUnit.SECONDS));
            String secondToken = UUID.randomUUID().toString();
            service.rotateSecret(original.getArn(), secondToken, null, null, true, REGION);
            awaitPublishedRotation(service, original.getArn(), secondToken);
            assertEquals(token, service.getSecretValue(original.getArn(), null, "AWSPREVIOUS", REGION).getVersionId());
            service.rotateSecret(original.getArn(), token, null, null, true, REGION);
            assertEquals(secondToken, service.describeSecret(original.getArn(), REGION).getCurrentVersionId());
            assertEquals(2, changes.get());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void sameTokenRetryDuringReservationDoesNotReserveOrRotateTwice() throws Exception {
        CountDownLatch reserving = new CountDownLatch(1);
        CountDownLatch finishReservation = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        AtomicInteger reservations = new AtomicInteger();
        AtomicInteger changes = new AtomicInteger();
        ManagedSecretRotator owner = new ManagedSecretRotator() {
            public boolean supports(String arn, String region) {
                return true;
            }

            public void reserve(String arn, String region) {
                if (reservations.incrementAndGet() != 1) {
                    throw new AwsException("InvalidRequestException", "Owner already reserved", 400);
                }
                blockReserve(reserving, finishReservation);
            }

            public void rotate(String arn, String region, Rotation rotation) {
                rotation.commit(() -> {
                    changes.incrementAndGet();
                    return "new-password";
                }, () -> fail("unexpected rollback"));
            }

            public void release(String arn, String region) {
                released.countDown();
            }
        };
        SecretsManagerService service = service(owner);
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Secret original = create(service);
            String token = UUID.randomUUID().toString();
            Future<Secret> first = executor.submit(() -> service.rotateSecret(
                    original.getArn(), token, null, rules(), true, REGION));
            try {
                assertTrue(reserving.await(5, TimeUnit.SECONDS));
                assertDoesNotThrow(() -> service.rotateSecret(original.getArn(), token, null, rules(), true, REGION));
                assertThrows(AwsException.class, () -> service.rotateSecret(original.getArn(),
                        UUID.randomUUID().toString(), null, rules(), true, REGION));
                assertDoesNotThrow(() -> service.putSecretValue(
                        original.getArn(), "updated-password", null, null, REGION, null));
                assertEquals("updated-password",
                        service.getSecretValue(original.getArn(), null, null, REGION).getSecretString());
            } finally {
                finishReservation.countDown();
            }
            first.get(5, TimeUnit.SECONDS);
            assertTrue(released.await(5, TimeUnit.SECONDS));
            assertDoesNotThrow(() -> service.rotateSecret(original.getArn(), token, null, rules(), true, REGION));
            assertEquals(1, reservations.get());
            assertEquals(1, changes.get());
            assertEquals(token, service.describeSecret(original.getArn(), REGION).getCurrentVersionId());
        } finally {
            finishReservation.countDown();
            service.shutdown();
        }
    }

    @Test
    void ownerCanDeleteSecretWhileRotationWaitsForReservation() throws Exception {
        CountDownLatch reserving = new CountDownLatch(1);
        CountDownLatch finishReservation = new CountDownLatch(1);
        AtomicInteger releases = new AtomicInteger();
        SecretsManagerService service = service(new ManagedSecretRotator() {
            public boolean supports(String arn, String region) {
                return true;
            }

            public void reserve(String arn, String region) {
                blockReserve(reserving, finishReservation);
                throw new AwsException("ResourceNotFoundException", "Owner deleted", 400);
            }

            public void rotate(String arn, String region, Rotation rotation) {
                fail("deleted owner's secret must not rotate");
            }

            public void release(String arn, String region) {
                releases.incrementAndGet();
            }
        });
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Secret original = create(service);
            Future<AwsException> rotation = executor.submit(() -> assertThrows(AwsException.class,
                    () -> service.rotateSecret(original.getArn(), UUID.randomUUID().toString(),
                            null, rules(), true, REGION)));
            try {
                assertTrue(reserving.await(5, TimeUnit.SECONDS));
                assertTrue(service.deleteManagedSecretAfter(original.getArn(), REGION, () -> { }));
                AwsException missing = assertThrows(AwsException.class,
                        () -> service.describeSecret(original.getArn(), REGION));
                assertEquals("ResourceNotFoundException", missing.getErrorCode());
            } finally {
                finishReservation.countDown();
            }
            assertEquals("ResourceNotFoundException", rotation.get(5, TimeUnit.SECONDS).getErrorCode());
            assertEquals(0, releases.get());
        } finally {
            finishReservation.countDown();
            service.shutdown();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void versionSavedDuringReservationSurvivesWithoutRunningOwner(boolean ownerFails) throws Exception {
        CountDownLatch reserving = new CountDownLatch(1);
        CountDownLatch finishReservation = new CountDownLatch(1);
        CountDownLatch released = new CountDownLatch(1);
        AtomicInteger changes = new AtomicInteger();
        AtomicInteger reservations = new AtomicInteger();
        SecretsManagerService service = service(new ManagedSecretRotator() {
            public boolean supports(String arn, String region) {
                return true;
            }

            public void reserve(String arn, String region) {
                if (reservations.incrementAndGet() > 1) {
                    throw new AwsException("InvalidRequestException", "Owner unavailable", 400);
                }
                blockReserve(reserving, finishReservation);
            }

            public void rotate(String arn, String region, Rotation rotation) {
                changes.incrementAndGet();
                if (ownerFails) {
                    throw new IllegalStateException("backend refused password");
                }
                rotation.commit(() -> "rotated-password", () -> fail("unexpected rollback"));
            }

            public void release(String arn, String region) {
                released.countDown();
            }
        });
        try (ExecutorService executor = Executors.newSingleThreadExecutor()) {
            Secret original = create(service);
            String token = UUID.randomUUID().toString();
            Future<Secret> rotation = executor.submit(() -> service.rotateSecret(
                    original.getArn(), token, null, rules(), true, REGION));
            try {
                assertTrue(reserving.await(5, TimeUnit.SECONDS));
                service.putSecretValue(original.getArn(), "saved-password", null, token, REGION, null);
            } finally {
                finishReservation.countDown();
            }
            Secret result = rotation.get(5, TimeUnit.SECONDS);
            assertTrue(released.await(5, TimeUnit.SECONDS));
            assertEquals("saved-password",
                    service.getSecretValue(original.getArn(), token, null, REGION).getSecretString());
            assertEquals(token, result.getCurrentVersionId());
            assertEquals(0, changes.get());
            assertFalse(result.isRotationEnabled());
            assertNull(result.getLastRotatedDate());
            service.rotateSecret(original.getArn(), token, null, rules(), true, REGION);
            assertEquals(1, reservations.get());
            assertDoesNotThrow(() -> service.putSecretValue(
                    original.getArn(), "updated-password", null, null, REGION, null));
            AwsException unavailable = assertThrows(AwsException.class, () -> service.rotateSecret(
                    original.getArn(), UUID.randomUUID().toString(), null, rules(), true, REGION));
            assertEquals("Owner unavailable", unavailable.getMessage());
            assertEquals(2, reservations.get());
        } finally {
            finishReservation.countDown();
            service.shutdown();
        }
    }

    @Test
    void failedReservationAllowsCredentialUpdatesAndSameTokenRetry() throws Exception {
        AtomicInteger reservations = new AtomicInteger();
        AtomicInteger releases = new AtomicInteger();
        CountDownLatch released = new CountDownLatch(1);
        SecretsManagerService service = service(new ManagedSecretRotator() {
            public boolean supports(String arn, String region) {
                return true;
            }

            public void reserve(String arn, String region) {
                if (reservations.incrementAndGet() == 1) {
                    throw new AwsException("InvalidRequestException", "Owner unavailable", 400);
                }
            }

            public void rotate(String arn, String region, Rotation rotation) {
                rotation.commit(() -> "new-password", () -> fail("unexpected rollback"));
            }

            public void release(String arn, String region) {
                releases.incrementAndGet();
                released.countDown();
            }
        });
        try {
            Secret original = create(service);
            String token = UUID.randomUUID().toString();
            assertThrows(AwsException.class, () -> service.rotateSecret(
                    original.getArn(), token, null, rules(), true, REGION));
            assertEquals(0, releases.get());
            assertFalse(service.describeSecret(original.getArn(), REGION).isRotationEnabled());
            assertDoesNotThrow(() -> service.putSecretValue(original.getArn(), "updated-password", null, null,
                    REGION, null));
            service.rotateSecret(original.getArn(), token, null, rules(), true, REGION);
            assertTrue(released.await(5, TimeUnit.SECONDS));
            assertEquals(2, reservations.get());
            assertEquals(1, releases.get());
            assertEquals(token, service.describeSecret(original.getArn(), REGION).getCurrentVersionId());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void activeRotationBlocksMutationsAndCancellationSurvivesPublication() throws Exception {
        CountDownLatch changing = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        SecretsManagerService service = service(owner(rotation -> rotation.commit(() -> {
            changing.countDown();
            try {
                assertTrue(finish.await(5, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
            return "new-password";
        }, () -> { })));
        try {
            Secret original = create(service);
            String activeToken = UUID.randomUUID().toString();
            service.rotateSecret(original.getArn(), activeToken, null, rules(), true, REGION);
            assertTrue(changing.await(5, TimeUnit.SECONDS));
            assertThrows(AwsException.class, () -> service.rotateSecret(original.getArn(),
                    UUID.randomUUID().toString(), null, rules(), true, REGION));
            assertThrows(AwsException.class, () -> service.putSecretValue(original.getArn(), "other", null, null, REGION, null));
            assertThrows(AwsException.class, () -> service.updateSecret(original.getArn(), "other", null, REGION));
            assertThrows(AwsException.class, () -> service.deleteSecret(original.getArn(), null, true, REGION));
            service.cancelRotateSecret(original.getArn(), REGION);
            finish.countDown();
            awaitPublishedRotation(service, original.getArn(), activeToken);
            assertFalse(service.describeSecret(original.getArn(), REGION).isRotationEnabled());
            assertNull(service.describeSecret(original.getArn(), REGION).getNextRotationDate());
        } finally {
            finish.countDown();
            service.shutdown();
        }
    }

    @Test
    void failedOwnerChangeRollsBackAndSameTokenCanRetry() throws Exception {
        AtomicInteger attempts = new AtomicInteger();
        AtomicInteger rollbacks = new AtomicInteger();
        CountDownLatch firstFailure = new CountDownLatch(1);
        CountDownLatch firstRelease = new CountDownLatch(1);
        SecretsManagerService service = service(owner(rotation -> {
            try {
                rotation.commit(() -> {
                    if (attempts.incrementAndGet() == 1) {
                        throw new IllegalStateException("backend refused password");
                    }
                    return "new-password";
                }, rollbacks::incrementAndGet);
            } catch (IllegalStateException e) {
                firstFailure.countDown();
                throw e;
            }
        }, firstRelease::countDown));
        try {
            Secret original = create(service);
            String token = UUID.randomUUID().toString();
            service.rotateSecret(original.getArn(), token, null, rules(), true, REGION);
            assertTrue(firstFailure.await(5, TimeUnit.SECONDS));
            assertTrue(firstRelease.await(5, TimeUnit.SECONDS));
            awaitRotation("owner change to roll back").untilAsserted(() -> assertEquals(1, rollbacks.get()));
            assertTrue(service.describeSecret(original.getArn(), REGION).isRotationEnabled());
            assertEquals("old-password", service.getSecretValue(original.getArn(), null, null, REGION).getSecretString());
            assertNull(service.describeSecret(original.getArn(), REGION).getLastRotatedDate());
            assertEquals(1, rollbacks.get());
            service.rotateSecret(original.getArn(), token, null, null, true, REGION);
            awaitPublishedRotation(service, original.getArn(), token);
            assertEquals(token, service.describeSecret(original.getArn(), REGION).getCurrentVersionId());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void theSweepGoesOnWithTheValueOfARotationThatWasCutOff() throws Exception {
        List<String> tried = new CopyOnWriteArrayList<>();
        AtomicBoolean reachable = new AtomicBoolean();
        Semaphore ended = new Semaphore(0);
        SecretsManagerService service = service(owner(rotation -> {
            String value = rotation.staged() != null ? rotation.staged() : "password-" + tried.size();
            rotation.stage(value);
            rotation.commit(() -> {
                tried.add(value);
                if (!reachable.get()) {
                    throw new IllegalStateException("cut off");
                }
                return value;
            }, () -> {
                throw new IllegalStateException("the backend may have the new password");
            });
        }, ended::release));
        try {
            Secret original = create(service);
            String current = original.getCurrentVersionId();
            String token = UUID.randomUUID().toString();
            service.rotateSecret(original.getArn(), token, null, rules(), true, REGION);
            assertTrue(ended.tryAcquire(5, TimeUnit.SECONDS));

            assertEquals("password-0", service.getSecretValue(original.getArn(), null, "AWSPENDING", REGION)
                    .getSecretString());
            assertEquals(current, service.describeSecret(original.getArn(), REGION).getCurrentVersionId());
            assertThrows(AwsException.class, () -> service.rotateSecret(
                    original.getArn(), UUID.randomUUID().toString(), null, null, true, REGION));
            assertTrue(ended.tryAcquire(5, TimeUnit.SECONDS));

            Instant due = Instant.now().plusSeconds(31L * 86400);
            new SecretRotationScheduler(service).tick(due);
            assertTrue(ended.tryAcquire(5, TimeUnit.SECONDS));
            assertEquals(2, tried.size());
            assertEquals(token, service.getSecretValue(original.getArn(), null, "AWSPENDING", REGION).getVersionId());

            reachable.set(true);
            new SecretRotationScheduler(service).tick(due);
            awaitPublishedRotation(service, original.getArn(), token);
            assertEquals(List.of("password-0", "password-0", "password-0"), tried);
            assertEquals("password-0", service.getSecretValue(original.getArn(), null, null, REGION)
                    .getSecretString());
            assertEquals(List.of("AWSCURRENT"), service.describeSecret(original.getArn(), REGION)
                    .getVersions().get(token).getVersionStages());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void theOwnerGoesOnAtOnceWithARotationThatWasCutOff() {
        SecretsManagerService service = service(owner(rotation -> fail("rotated in the background"), () -> { }));
        try {
            Secret original = create(service);
            String arn = original.getArn();
            String current = original.getCurrentVersionId();
            assertFalse(service.hasIncompleteRotation(arn, REGION));
            assertThrows(IllegalStateException.class, () -> service.rotateManagedSecret(arn, "redshift", REGION,
                    rotation -> {
                        rotation.stage("cut-off-password");
                        rotation.commit(() -> {
                            throw new IllegalStateException("cut off");
                        }, () -> {
                            throw new IllegalStateException("the backend may have the new password");
                        });
                    }));
            assertTrue(service.hasIncompleteRotation(arn, REGION));
            String token = service.getSecretValue(arn, null, "AWSPENDING", REGION).getVersionId();

            // The backend refuses now, which doesn't tell what it took before.
            assertThrows(IllegalStateException.class, () -> service.rotateManagedSecret(arn, "redshift", REGION,
                    rotation -> rotation.commit(() -> {
                        throw new IllegalStateException("backend refused password");
                    }, () -> { })));
            assertEquals("cut-off-password", service.getSecretValue(arn, null, "AWSPENDING", REGION)
                    .getSecretString());

            service.rotateManagedSecret(arn, "redshift", REGION, rotation -> rotation.commit(rotation::staged,
                    () -> fail("unexpected rollback")));

            assertFalse(service.hasIncompleteRotation(arn, REGION));
            assertEquals(token, service.describeSecret(arn, REGION).getCurrentVersionId());
            assertEquals("cut-off-password", service.getSecretValue(arn, null, null, REGION).getSecretString());
            assertEquals(current, service.getSecretValue(arn, null, "AWSPREVIOUS", REGION).getVersionId());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void aRotationTheBackendRefusesAtOnceLeavesTheSecretAsItWas() {
        SecretsManagerService service = service(owner(rotation -> fail("rotated in the background"), () -> { }));
        try {
            Secret original = create(service);
            String arn = original.getArn();
            String current = original.getCurrentVersionId();

            assertThrows(IllegalStateException.class, () -> service.rotateManagedSecret(arn, "redshift", REGION,
                    rotation -> {
                        rotation.stage("new-password");
                        rotation.commit(() -> {
                            throw new IllegalStateException("backend refused password");
                        }, () -> { });
                    }));
            assertEquals(List.of(current),
                    List.copyOf(service.describeSecret(arn, REGION).getVersions().keySet()));
            assertThrows(AwsException.class, () -> service.rotateManagedSecret(arn, "rds", REGION,
                    rotation -> fail("another service's secret")));
            // Neither attempt holds the secret.
            service.deleteSecret(arn, null, true, REGION);
        } finally {
            service.shutdown();
        }
    }

    @Test
    void aRotationThatChangedNothingLeavesNoPendingValue() throws Exception {
        Semaphore ended = new Semaphore(0);
        SecretsManagerService service = service(owner(rotation -> {
            rotation.stage("new-password");
            rotation.commit(() -> {
                throw new IllegalStateException("backend refused password");
            }, () -> { });
        }, ended::release));
        try {
            Secret original = create(service);
            service.rotateSecret(original.getArn(), UUID.randomUUID().toString(), null, rules(), true, REGION);
            assertTrue(ended.tryAcquire(5, TimeUnit.SECONDS));

            assertEquals(List.of(original.getCurrentVersionId()), List.copyOf(
                    service.describeSecret(original.getArn(), REGION).getVersions().keySet()));
        } finally {
            service.shutdown();
        }
    }

    @Test
    void aCompletedChangeOfTheOwnerEndsAnIncompleteRotation() throws Exception {
        Semaphore ended = new Semaphore(0);
        SecretsManagerService service = service(owner(rotation -> {
            rotation.stage("cut-off-password");
            rotation.commit(() -> {
                throw new IllegalStateException("cut off");
            }, () -> {
                throw new IllegalStateException("the backend may have the new password");
            });
        }, ended::release));
        try {
            Secret original = create(service);
            String token = UUID.randomUUID().toString();
            service.rotateSecret(original.getArn(), token, null, rules(), true, REGION);
            assertTrue(ended.tryAcquire(5, TimeUnit.SECONDS));
            assertEquals(token, SecretsManagerService.incompleteRotation(
                    service.describeSecret(original.getArn(), REGION)));

            service.rotateManagedSecretAfter(original.getArn(), "redshift", REGION, () -> "another-password",
                    () -> fail("unexpected rollback"));

            assertNull(SecretsManagerService.incompleteRotation(service.describeSecret(original.getArn(), REGION)));
            assertEquals("another-password", service.getSecretValue(original.getArn(), null, null, REGION)
                    .getSecretString());
        } finally {
            service.shutdown();
        }
    }

    @Test
    void configureOnlyDoesNotChangePasswordAndSchedulerRotatesSupportedOwners() {
        AtomicInteger changes = new AtomicInteger();
        SecretsManagerService service = service(owner(rotation -> rotation.commit(() -> {
            changes.incrementAndGet();
            return "new-password";
        }, () -> { })));
        try {
            Secret original = create(service);
            service.rotateSecret(original.getArn(), UUID.randomUUID().toString(), null, rules(), false, REGION);
            assertEquals(0, changes.get());
            assertNull(original.getLastRotatedDate());
            new SecretRotationScheduler(service).tick(Instant.now().plusSeconds(31L * 86400));
            awaitRotation("scheduled rotation to update LastRotatedDate").untilAsserted(() ->
                    assertNotNull(service.describeSecret(original.getArn(), REGION).getLastRotatedDate()));
            assertEquals(1, changes.get());
        } finally {
            service.shutdown();
        }
    }

    private static SecretsManagerService service(ManagedSecretRotator owner) {
        return new SecretsManagerService(new InMemoryStorage<>(), 30,
                new RegionResolver(REGION, "000000000000"), null, JacksonConfig.jsonMapper(), null, List.of(owner));
    }

    private static Secret create(SecretsManagerService service) {
        return service.createSecret("managed", "old-password", null, null, null, null, "redshift", REGION);
    }

    private static Secret.RotationRules rules() {
        return new Secret.RotationRules(30, null, null);
    }

    private static ManagedSecretRotator owner(Consumer<ManagedSecretRotator.Rotation> action) {
        return owner(action, () -> { });
    }

    private static ManagedSecretRotator owner(Consumer<ManagedSecretRotator.Rotation> action, Runnable releaseAction) {
        return new ManagedSecretRotator() {
            public boolean supports(String arn, String region) {
                return true;
            }

            public void rotate(String arn, String region, Rotation rotation) {
                action.accept(rotation);
            }

            public void release(String arn, String region) {
                releaseAction.run();
            }
        };
    }

    private static void blockReserve(CountDownLatch reserving, CountDownLatch finishReservation) {
        reserving.countDown();
        try {
            assertTrue(finishReservation.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    private static void await(BooleanSupplier condition) {
        Awaitility.await("rotation finished").atMost(Duration.ofSeconds(5)).pollDelay(Duration.ZERO)
                .pollInterval(Duration.ofMillis(10)).until(condition::getAsBoolean);
    }

    private static void awaitPublishedRotation(SecretsManagerService service, String arn, String token) {
        awaitRotation("managed rotation to publish " + token).untilAsserted(() -> {
            Secret secret = service.describeSecret(arn, REGION);
            assertEquals(token, secret.getCurrentVersionId());
            assertNotNull(secret.getLastRotatedDate());
        });
    }

    private static ConditionFactory awaitRotation(String condition) {
        return Awaitility.await(condition).atMost(Duration.ofSeconds(5))
                .pollDelay(Duration.ZERO).pollInterval(Duration.ofMillis(10));
    }
}
