package io.floci.aws.services.ecr;

import io.floci.aws.services.ecr.registry.EcrRegistryManager;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.RestAssuredJsonUtils;
import io.quarkus.test.InjectMock;
import io.quarkus.test.junit.QuarkusTest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.ecr.EcrClient;
import software.amazon.awssdk.services.ecr.model.CreateRepositoryResponse;
import software.amazon.awssdk.services.ecr.model.ImageTagMutability;
import software.amazon.awssdk.services.ecr.model.ImageTagMutabilityExclusionFilter;
import software.amazon.awssdk.services.ecr.model.ImageTagMutabilityExclusionFilterType;
import software.amazon.awssdk.services.ecr.model.InvalidParameterException;
import software.amazon.awssdk.services.ecr.model.PutImageTagMutabilityResponse;
import software.amazon.awssdk.services.ecr.model.Repository;
import software.amazon.awssdk.services.ecr.model.RepositoryNotFoundException;

import java.util.List;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * {@code imageTagMutability} {@code *_WITH_EXCLUSION} and {@code imageTagMutabilityExclusionFilters} on
 * {@code CreateRepository}, {@code PutImageTagMutability} and {@code DescribeRepositories}, through the AWS SDK.
 * Control plane only: it starts no registry, so it needs no Docker.
 */
@QuarkusTest
class EcrImageTagMutabilityExclusionIntegrationTest {
    private static final AtomicLong ACCOUNTS = new AtomicLong(741683200000L);
    private static final String REGION = "eu-west-2";
    private static final String NAME = "excl/app";

    @InjectMock
    EcrRegistryManager registry;

    private EcrClient client;

    @BeforeAll
    static void configureAwsJson() {
        RestAssuredJsonUtils.configureAwsContentTypes();
    }

    @BeforeEach
    void openClient() {
        when(registry.internalRepoName(anyString(), anyString(), anyString()))
                .thenAnswer(call -> call.getArgument(0) + "/" + call.getArgument(1) + "/" + call.getArgument(2));
        // A private account per test keeps each one's repositories to itself.
        client = AwsTestClients.create(EcrClient.builder(), String.valueOf(ACCOUNTS.incrementAndGet()),
                Region.of(REGION));
    }

    @AfterEach
    void deleteRepositoriesAndCloseClient() {
        try {
            client.describeRepositories().repositories().forEach(repository ->
                    client.deleteRepository(r -> r.repositoryName(repository.repositoryName())));
        } finally {
            client.close();
        }
    }

    private static ImageTagMutabilityExclusionFilter wildcard(String filter) {
        return ImageTagMutabilityExclusionFilter.builder()
                .filterType(ImageTagMutabilityExclusionFilterType.WILDCARD).filter(filter).build();
    }

    private Repository describe() {
        return client.describeRepositories(r -> r.repositoryNames(NAME)).repositories().getFirst();
    }

    @Test
    void createRepositoryStoresAnExclusionModeWithItsFilters() {
        CreateRepositoryResponse created = client.createRepository(r -> r.repositoryName(NAME)
                .imageTagMutability(ImageTagMutability.IMMUTABLE_WITH_EXCLUSION)
                .imageTagMutabilityExclusionFilters(wildcard("latest"), wildcard("dev-*")));
        assertEquals(ImageTagMutability.IMMUTABLE_WITH_EXCLUSION, created.repository().imageTagMutability());
        assertEquals(List.of(wildcard("latest"), wildcard("dev-*")),
                created.repository().imageTagMutabilityExclusionFilters());

        Repository described = describe();
        assertEquals(ImageTagMutability.IMMUTABLE_WITH_EXCLUSION, described.imageTagMutability());
        assertEquals(List.of(wildcard("latest"), wildcard("dev-*")), described.imageTagMutabilityExclusionFilters());
    }

    @Test
    void aPlainRepositoryReportsNoFilters() {
        Repository created = client.createRepository(r -> r.repositoryName(NAME)).repository();
        assertEquals(ImageTagMutability.MUTABLE, created.imageTagMutability());
        assertFalse(created.hasImageTagMutabilityExclusionFilters());
    }

    @Test
    void putImageTagMutabilityReplacesTheModeAndTheFilters() {
        client.createRepository(r -> r.repositoryName(NAME));

        PutImageTagMutabilityResponse excluded = client.putImageTagMutability(r -> r.repositoryName(NAME)
                .imageTagMutability(ImageTagMutability.MUTABLE_WITH_EXCLUSION)
                .imageTagMutabilityExclusionFilters(wildcard("release-*")));
        assertEquals(ImageTagMutability.MUTABLE_WITH_EXCLUSION, excluded.imageTagMutability());
        assertEquals(List.of(wildcard("release-*")), excluded.imageTagMutabilityExclusionFilters());
        assertEquals(NAME, excluded.repositoryName());
        assertEquals(List.of(wildcard("release-*")), describe().imageTagMutabilityExclusionFilters());

        PutImageTagMutabilityResponse swapped = client.putImageTagMutability(r -> r.repositoryName(NAME)
                .imageTagMutability(ImageTagMutability.IMMUTABLE_WITH_EXCLUSION)
                .imageTagMutabilityExclusionFilters(wildcard("latest")));
        assertEquals(List.of(wildcard("latest")), swapped.imageTagMutabilityExclusionFilters());

        PutImageTagMutabilityResponse plain = client.putImageTagMutability(r -> r.repositoryName(NAME)
                .imageTagMutability(ImageTagMutability.IMMUTABLE));
        assertEquals(ImageTagMutability.IMMUTABLE, plain.imageTagMutability());
        assertFalse(plain.hasImageTagMutabilityExclusionFilters());
        assertFalse(describe().hasImageTagMutabilityExclusionFilters());
    }

    @Test
    void createRepositoryRefusesFiltersTheModelOrTheModeRules() {
        assertThrows(InvalidParameterException.class, () -> client.createRepository(r -> r.repositoryName(NAME)
                .imageTagMutability(ImageTagMutability.IMMUTABLE).imageTagMutabilityExclusionFilters(wildcard("a"))));
        assertThrows(InvalidParameterException.class, () -> client.createRepository(r -> r.repositoryName(NAME)
                .imageTagMutability(ImageTagMutability.IMMUTABLE_WITH_EXCLUSION)
                .imageTagMutabilityExclusionFilters(wildcard("has space"))));
        assertThrows(InvalidParameterException.class, () -> client.createRepository(r -> r.repositoryName(NAME)
                .imageTagMutability(ImageTagMutability.IMMUTABLE_WITH_EXCLUSION)
                .imageTagMutabilityExclusionFilters(List.of())));
        assertThrows(InvalidParameterException.class, () -> client.createRepository(r -> r.repositoryName(NAME)
                .imageTagMutability(ImageTagMutability.IMMUTABLE_WITH_EXCLUSION)
                .imageTagMutabilityExclusionFilters(wildcard("a"), wildcard("b"), wildcard("c"), wildcard("d"),
                        wildcard("e"), wildcard("f"))));
        assertThrows(RepositoryNotFoundException.class, this::describe, "a refused create leaves no repository");
    }

    @Test
    void putImageTagMutabilityRefusesAnUnknownModeAndNamesNoRepository() {
        client.createRepository(r -> r.repositoryName(NAME));
        InvalidParameterException unknown = assertThrows(InvalidParameterException.class,
                () -> client.putImageTagMutability(r -> r.repositoryName(NAME).imageTagMutability("SOMETIMES")));
        assertTrue(unknown.getMessage().contains("imageTagMutability"), unknown.getMessage());
        assertThrows(InvalidParameterException.class, () -> client.putImageTagMutability(r -> r.repositoryName(NAME)
                .imageTagMutability(ImageTagMutability.MUTABLE).imageTagMutabilityExclusionFilters(wildcard("a"))));
        assertThrows(RepositoryNotFoundException.class, () -> client.putImageTagMutability(r -> r
                .repositoryName("absent").imageTagMutability(ImageTagMutability.IMMUTABLE_WITH_EXCLUSION)
                .imageTagMutabilityExclusionFilters(wildcard("a"))));
        assertEquals(ImageTagMutability.MUTABLE, describe().imageTagMutability(), "a refused request changes nothing");
    }
}
