package io.floci.aws.services.cloudhsmv2;

import io.floci.aws.core.common.JacksonConfig;
import io.floci.aws.core.common.RegionResolver;
import io.floci.aws.services.cloudhsmv2.model.Backup;
import jakarta.ws.rs.core.Response;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class CloudHsmBackupArnTest {
    @ParameterizedTest
    @CsvSource({"us-east-1,aws", "cn-north-1,aws-cn", "us-gov-west-1,aws-us-gov"})
    void describeBackupsUsesTheCallerAccountAndRegionalPartition(String region, String partition) {
        CloudHsmV2Service service = mock(CloudHsmV2Service.class);
        Backup backup = new Backup();
        backup.setBackupId("backup-123");
        backup.setBackupState("READY");
        backup.setClusterId("cluster-123");
        when(service.describeBackups(any(), any(), any(), any(), any(), any(), any(), eq(region)))
                .thenReturn(List.of(backup));
        ObjectMapper mapper = JacksonConfig.jsonMapper();
        CloudHsmV2JsonHandler handler = new CloudHsmV2JsonHandler(service, mapper,
                new RegionResolver(region, "111122223333"));

        try (Response response = handler.handle("DescribeBackups", mapper.createObjectNode(), region)) {
            assertEquals(200, response.getStatus());
            JsonNode entity = (JsonNode) response.getEntity();
            assertEquals("arn:" + partition + ":cloudhsm:" + region + ":111122223333:backup/backup-123",
                    entity.path("Backups").get(0).path("BackupArn").asString());
            assertEquals("backup-123", entity.path("Backups").get(0).path("BackupId").asString());
        }
    }
}
