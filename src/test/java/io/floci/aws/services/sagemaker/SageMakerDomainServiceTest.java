package io.floci.aws.services.sagemaker;

import io.floci.aws.core.common.AwsException;
import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.core.storage.AccountAwareStorageBackend;
import io.floci.aws.services.sagemaker.SageMakerKeyAccess.KeyUse;
import io.floci.aws.services.sagemaker.model.SageMakerDomainEntities.DomainResource;
import io.floci.aws.services.sagemaker.model.SageMakerDomainEntities.UserProfileResource;
import io.floci.core.storage.InMemoryStorage;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SageMakerDomainServiceTest {

    private static final String REGION = "us-east-1";
    private static final String OWNER = "000000000000";

    private final ObjectMapper mapper = JacksonConfig.jsonMapper();
    private final AccountAwareStorageBackend<DomainResource> domains = AccountAwareStorageBackend.inMemory(OWNER);
    private final AccountAwareStorageBackend<UserProfileResource> profiles = AccountAwareStorageBackend.inMemory(OWNER);

    /**
     * The service as a thread outside any request sees it: the resolver's own account and Region, us-east-1, are the
     * thread's, whatever account and Region a call it checks names.
     */
    private SageMakerDomainService serviceOnAThreadOf(String account) {
        return new SageMakerDomainService(domains, profiles, new RegionResolver(REGION, account), mapper,
                Clock.systemUTC());
    }

    /** User profile {@code Alice} of a new domain in eu-west-1, tagged team=a; its ARN. */
    private String aliceInEuWest1(SageMakerDomainService service) throws Exception {
        String domainId = service.createDomain(mapper.readTree("""
                {"DomainName":"studio","AuthMode":"IAM","DefaultUserSettings":{}}
                """), "eu-west-1", KeyUse.UNASKED).path("DomainId").asText();
        return service.createUserProfile(mapper.readTree("""
                {"DomainId":"%s","UserProfileName":"Alice","Tags":[{"Key":"team","Value":"a"}]}
                """.formatted(domainId)), "eu-west-1").path("UserProfileArn").asText();
    }

    /**
     * A user profile a request names in another case is the stored one, resolved in the account and Region its ARN
     * names, not in the ones of the request the thread serves: a call one service makes for another is checked before
     * it runs in its target's account and Region.
     */
    @Test
    void aUserProfileNamedInAnotherCaseResolvesInTheAccountAndRegionItsArnNames() throws Exception {
        String alice = aliceInEuWest1(serviceOnAThreadOf(OWNER));
        String alias = alice.replace("/Alice", "/alice");

        assertEquals("arn:aws:sagemaker:eu-west-1:" + OWNER + ":user-profile/", alice.substring(0, alice.indexOf("d-")));
        assertEquals(Optional.of(alice), serviceOnAThreadOf(OWNER).resolveStoredArn(alias));
        assertEquals(Optional.of(alice), serviceOnAThreadOf("111122223333").resolveStoredArn(alias));
        assertEquals(Optional.empty(), serviceOnAThreadOf(OWNER).resolveStoredArn(alias.replace("eu-west-1", REGION)));
    }

    /** A domain's or user profile's tags are read in the account and Region its ARN names. */
    @Test
    void aUserProfilesTagsAreReadInTheAccountItsArnNames() throws Exception {
        String alice = aliceInEuWest1(serviceOnAThreadOf(OWNER));

        assertEquals(Map.of("team", "a"), serviceOnAThreadOf(OWNER).storedTags(alice));
        assertEquals(Map.of("team", "a"), serviceOnAThreadOf("111122223333").storedTags(alice));
        assertEquals(Map.of(), serviceOnAThreadOf(OWNER).storedTags(alice.replace(OWNER, "111122223333")));
    }

    @Test
    void listUserProfilesKeepsItsSortPositionWhenAnchorIsUpdated() throws Exception {
        AtomicLong now = new AtomicLong(1_000);
        Clock clock = mock(Clock.class);
        when(clock.millis()).thenAnswer(ignored -> now.get());
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        SageMakerDomainService service = new SageMakerDomainService(
                new InMemoryStorage<String, DomainResource>(),
                new InMemoryStorage<String, UserProfileResource>(),
                new RegionResolver(REGION, "000000000000"), mapper, clock);
        String domainId = service.createDomain(mapper.readTree("""
                {"DomainName":"cursor-domain","AuthMode":"IAM","DefaultUserSettings":{}}
                """), REGION, KeyUse.UNASKED).path("DomainId").asText();
        List<String> profiles = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            now.addAndGet(1_000);
            String name = "cursor-user-" + i;
            service.createUserProfile(mapper.readTree("""
                    {"DomainId":"%s","UserProfileName":"%s"}
                    """.formatted(domainId, name)), REGION);
            profiles.add(name);
        }

        ObjectNode first = service.listUserProfiles(mapper.readTree("""
                {"DomainIdEquals":"%s","SortBy":"LastModifiedTime","SortOrder":"Ascending","MaxResults":1}
                """.formatted(domainId)), REGION);
        assertEquals(profiles.getFirst(), first.path("UserProfiles").get(0).path("UserProfileName").asText());
        String token = first.path("NextToken").asText();
        now.addAndGet(1_000);
        service.updateUserProfile(mapper.readTree("""
                {"DomainId":"%s","UserProfileName":"%s","UserSettings":{}}
                """.formatted(domainId, profiles.getFirst())), REGION);

        ObjectNode next = service.listUserProfiles(mapper.readTree("""
                {"DomainIdEquals":"%s","SortBy":"LastModifiedTime","SortOrder":"Ascending",
                 "MaxResults":1,"NextToken":"%s"}
                """.formatted(domainId, token)), REGION);
        assertEquals(profiles.get(1), next.path("UserProfiles").get(0).path("UserProfileName").asText());

        AwsException invalidSort = assertThrows(AwsException.class,
                () -> service.listUserProfiles(mapper.readTree("{\"SortBy\":\"Name\"}"), REGION));
        assertEquals("ValidationException", invalidSort.getErrorCode());
        assertEquals("1 validation error detected: Value 'Name' at 'sortBy' failed to satisfy constraint: "
                + "Member must satisfy enum value set: [CreationTime, LastModifiedTime]", invalidSort.getMessage());
    }
}
