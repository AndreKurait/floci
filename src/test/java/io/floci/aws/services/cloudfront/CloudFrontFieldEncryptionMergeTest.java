package io.floci.aws.services.cloudfront;

import io.floci.aws.core.common.XmlParser;
import io.floci.aws.services.cloudfront.model.FieldLevelEncryptionConfig;
import io.floci.aws.services.cloudfront.model.FieldLevelEncryptionProfile;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.api.Test;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class CloudFrontFieldEncryptionMergeTest {
    private static final String CONFIG = """
            <FieldLevelEncryptionConfig><CallerReference>ref</CallerReference>
              <QueryArgProfileConfig><ForwardWhenQueryArgProfileIsUnknown>true</ForwardWhenQueryArgProfileIsUnknown>
                <QueryArgProfiles><Quantity>1</Quantity><Items><QueryArgProfile>
                  <ProfileId>profile</ProfileId><QueryArg>customer &amp; id</QueryArg>
                </QueryArgProfile></Items></QueryArgProfiles>
              </QueryArgProfileConfig><FutureMember>preserved</FutureMember>
            </FieldLevelEncryptionConfig>
            """;
    private static final String PROFILE = """
            <FieldLevelEncryptionProfileConfig><Name>profile</Name><CallerReference>ref</CallerReference>
              <EncryptionEntities><Quantity>1</Quantity><Items><EncryptionEntity>
                <PublicKeyId>key</PublicKeyId><ProviderId>provider</ProviderId>
                <FieldPatterns><Quantity>1</Quantity><Items><FieldPattern>Card*</FieldPattern></Items></FieldPatterns>
              </EncryptionEntity></Items></EncryptionEntities><FutureMember>preserved</FutureMember>
            </FieldLevelEncryptionProfileConfig>
            """;

    @Test
    void creatingConfigValidatesStructuredFieldsAndRetainsTheWholeXml() {
        CloudFrontService service = mock(CloudFrontService.class);
        when(service.createFieldLevelEncryptionConfig(any())).thenAnswer(call -> {
            FieldLevelEncryptionConfig config = call.getArgument(0);
            assertNotNull(config.getQueryArgProfileConfig());
            assertNotNull(config.getConfigXml());
            assertEquals("customer & id", XmlParser.extractFirst(config.getConfigXml(), "QueryArg", null));
            config.setId("config");
            config.setEtag("etag");
            config.setLastModifiedTime(Instant.EPOCH);
            return config;
        });
        try (Response response = new CloudFrontController(service).createFieldLevelEncryptionConfig(CONFIG)) {
            assertEquals(201, response.getStatus());
            assertEquals("preserved", XmlParser.extractFirst((String) response.getEntity(), "FutureMember", null));
            assertEquals("customer & id", XmlParser.extractFirst((String) response.getEntity(), "QueryArg", null));
        }
    }

    @Test
    void creatingProfileRetainsStructuredEntitiesAndTheWholeXml() {
        CloudFrontService service = mock(CloudFrontService.class);
        when(service.createFieldLevelEncryptionProfile(any())).thenAnswer(call -> {
            FieldLevelEncryptionProfile profile = call.getArgument(0);
            assertNotNull(profile.getEncryptionEntities());
            assertNotNull(profile.getConfigXml());
            profile.setId("profile");
            profile.setEtag("etag");
            profile.setLastModifiedTime(Instant.EPOCH);
            return profile;
        });
        try (Response response = new CloudFrontController(service).createFieldLevelEncryptionProfile(PROFILE)) {
            assertEquals(201, response.getStatus());
            assertEquals("preserved", XmlParser.extractFirst((String) response.getEntity(), "FutureMember", null));
            assertEquals("Card*", XmlParser.extractFirst((String) response.getEntity(), "FieldPattern", null));
        }
    }

    @Test
    void legacyStructuredRecordsWithoutStoredXmlKeepTheirNestedFields() {
        FieldLevelEncryptionConfig config = FieldLevelEncryptionConfigCodec.parse(CONFIG);
        FieldLevelEncryptionProfile profile = FieldLevelEncryptionConfigCodec.parseProfile(PROFILE);

        String configXml = CloudFrontController.fleConfigXml(config);
        String profileXml = CloudFrontController.fleProfileConfigXml(profile);

        assertEquals(config.getQueryArgProfileConfig(),
                FieldLevelEncryptionConfigCodec.parse(configXml).getQueryArgProfileConfig());
        assertEquals(profile.getEncryptionEntities(),
                FieldLevelEncryptionConfigCodec.parseProfile(profileXml).getEncryptionEntities());
        assertTrue(configXml.contains("customer &amp; id"));
    }

    @Test
    void invalidQuantityIsRejectedBeforeEitherResourceReachesStorage() {
        CloudFrontService service = mock(CloudFrontService.class);
        CloudFrontController controller = new CloudFrontController(service);
        try (Response config = controller.createFieldLevelEncryptionConfig(CONFIG.replace("<Quantity>1", "<Quantity>2"));
             Response profile = controller.createFieldLevelEncryptionProfile(PROFILE.replace("<Quantity>1", "<Quantity>2"))) {
            assertEquals(400, config.getStatus());
            assertEquals(400, profile.getStatus());
        }
        verify(service, never()).createFieldLevelEncryptionConfig(any());
        verify(service, never()).createFieldLevelEncryptionProfile(any());
    }
}
