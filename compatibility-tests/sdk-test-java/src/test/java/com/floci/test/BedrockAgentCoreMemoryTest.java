package com.floci.test;

import org.junit.jupiter.api.*;
import software.amazon.awssdk.services.bedrockagentcorecontrol.BedrockAgentCoreControlClient;
import software.amazon.awssdk.services.bedrockagentcorecontrol.model.*;
import software.amazon.awssdk.services.kms.KmsClient;

import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.*;

@DisplayName("Bedrock AgentCore Memory")
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
class BedrockAgentCoreMemoryTest {

    private static BedrockAgentCoreControlClient client;
    private static KmsClient kms;
    private static String keyArn;
    private static String memoryName;
    private static String memoryId;

    @BeforeAll
    static void setup() {
        client = TestFixtures.bedrockAgentCoreControlClient();
        kms = TestFixtures.kmsClient();
        keyArn = kms.createKey().keyMetadata().arn();
        memoryName = "mem" + UUID.randomUUID().toString().replace("-", "").substring(0, 8);
    }

    @AfterAll
    static void cleanup() {
        if (client != null) {
            try {
                client.deleteMemory(DeleteMemoryRequest.builder().memoryId(memoryId).build());
            } catch (Exception ignored) {
            }
            client.close();
        }
        if (kms != null) {
            if (keyArn != null) {
                kms.scheduleKeyDeletion(request -> request.keyId(keyArn).pendingWindowInDays(7));
            }
            kms.close();
        }
    }

    @Test
    @Order(1)
    void createMemory() {
        CreateMemoryResponse response = client.createMemory(CreateMemoryRequest.builder()
                .name(memoryName)
                .eventExpiryDuration(30)
                .description("v1")
                .encryptionKeyArn(keyArn)
                .memoryExecutionRoleArn("arn:aws:iam::000000000000:role/mem-role")
                .tags(Map.of("team", "core"))
                .build());
        memoryId = response.memory().id();
        assertThat(memoryId).isNotBlank();
        assertThat(response.memory().name()).isEqualTo(memoryName);
        assertThat(response.memory().arn()).contains(":memory/");
        assertThat(response.memory().statusAsString()).isEqualTo("ACTIVE");
        assertThat(response.memory().encryptionKeyArn())
                .isEqualTo(keyArn);
        assertThat(response.memory().memoryExecutionRoleArn())
                .isEqualTo("arn:aws:iam::000000000000:role/mem-role");
    }

    @Test
    @Order(2)
    void getMemory() {
        GetMemoryResponse response = client.getMemory(GetMemoryRequest.builder().memoryId(memoryId).build());
        assertThat(response.memory().name()).isEqualTo(memoryName);
        assertThat(response.memory().encryptionKeyArn())
                .isEqualTo(keyArn);
    }

    @Test
    @Order(3)
    void listMemories() {
        ListMemoriesResponse response = client.listMemories(ListMemoriesRequest.builder().build());
        assertThat(response.memories()).extracting(MemorySummary::id).contains(memoryId);
    }

    @Test
    @Order(4)
    void updateMemory() {
        UpdateMemoryResponse response = client.updateMemory(UpdateMemoryRequest.builder()
                .memoryId(memoryId).description("v2").eventExpiryDuration(60).build());
        assertThat(response.memory().id()).isEqualTo(memoryId);
        assertThat(response.memory().eventExpiryDuration()).isEqualTo(60);

        GetMemoryResponse after = client.getMemory(GetMemoryRequest.builder().memoryId(memoryId).build());
        assertThat(after.memory().eventExpiryDuration()).isEqualTo(60);
    }

    @Test
    @Order(5)
    void deleteMemory() {
        DeleteMemoryResponse response = client.deleteMemory(DeleteMemoryRequest.builder()
                .memoryId(memoryId).build());
        assertThat(response.statusAsString()).isEqualTo("DELETING");

        assertThatThrownBy(() -> client.getMemory(GetMemoryRequest.builder().memoryId(memoryId).build()))
                .isInstanceOf(ResourceNotFoundException.class);
    }
}
