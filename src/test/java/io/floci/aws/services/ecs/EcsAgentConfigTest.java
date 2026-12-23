package io.floci.aws.services.ecs;

import io.floci.aws.services.ecs.model.Attribute;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.params.provider.Arguments.arguments;

class EcsAgentConfigTest {

    static Stream<Arguments> userData() {
        return Stream.of(
                // The three examples of the ECS developer guide.
                arguments("""
                        #!/bin/bash
                        echo "ECS_CLUSTER=MyCluster" >> /etc/ecs/ecs.config
                        """, Map.of("ECS_CLUSTER", "MyCluster")),
                arguments("""
                        #!/bin/bash
                        cat <<'EOF' >> /etc/ecs/ecs.config
                        ECS_CLUSTER=MyCluster
                        ECS_ENGINE_AUTH_TYPE=docker
                        ECS_ENGINE_AUTH_DATA={"https://index.docker.io/v1/":{"username":"my_name","password":"example"}}
                        ECS_LOGLEVEL=debug
                        EOF
                        """, Map.of("ECS_CLUSTER", "MyCluster", "ECS_ENGINE_AUTH_TYPE", "docker", "ECS_ENGINE_AUTH_DATA",
                        "{\"https://index.docker.io/v1/\":{\"username\":\"my_name\",\"password\":\"example\"}}",
                        "ECS_LOGLEVEL", "debug")),
                arguments("""
                        #!/bin/bash
                        cat <<'EOF' >> ecs.config
                        ECS_INSTANCE_ATTRIBUTES={"envtype":"prod"}
                        EOF
                        """, Map.of("ECS_INSTANCE_ATTRIBUTES", "{\"envtype\":\"prod\"}")),
                // As the CDK writes it for a cluster's capacity.
                arguments("""
                        #!/bin/bash
                        echo ECS_CLUSTER=Cluster-EB0386A7 >> /etc/ecs/ecs.config
                        sudo iptables --insert FORWARD 1 --in-interface docker+ --destination 169.254.169.254/32 --jump DROP
                        sudo service iptables save
                        echo ECS_AWSVPC_BLOCK_IMDS=true >> /etc/ecs/ecs.config
                        """, Map.of("ECS_CLUSTER", "Cluster-EB0386A7", "ECS_AWSVPC_BLOCK_IMDS", "true")),
                arguments("""
                        #cloud-config
                        bootcmd:
                        - mkdir /docker
                        runcmd:
                          - |
                            #!/bin/bash -xe
                            echo ECS_CLUSTER=blue >> /etc/ecs/ecs.config
                            echo 'ECS_INSTANCE_ATTRIBUTES={"stack": "blue"}' >> /etc/ecs/ecs.config
                          - echo ECS_CONTAINER_STOP_TIMEOUT=2m >> /etc/ecs/ecs.config
                        """, Map.of("ECS_CLUSTER", "blue", "ECS_INSTANCE_ATTRIBUTES", "{\"stack\": \"blue\"}",
                        "ECS_CONTAINER_STOP_TIMEOUT", "2m")),
                arguments("""
                        #cloud-config
                        write_files:
                        - path: /etc/ecs/ecs.config
                          content: |
                            ECS_CLUSTER=arn:aws:ecs:us-east-1:111122223333:cluster/blue
                            ECS_LOGLEVEL=debug
                        """, Map.of("ECS_CLUSTER", "arn:aws:ecs:us-east-1:111122223333:cluster/blue", "ECS_LOGLEVEL", "debug")),
                arguments("#!/bin/sh\necho -e \"ECS_CLUSTER=blue\\nECS_LOGLEVEL=debug\" >> /etc/ecs/ecs.config",
                        Map.of("ECS_CLUSTER", "blue", "ECS_LOGLEVEL", "debug")),
                arguments("""
                        #!/bin/sh
                        echo ECS_CLUSTER=blue>>/etc/ecs/ecs.config && echo "ECS_LOGLEVEL=debug" >> /etc/ecs/ecs.config
                        """, Map.of("ECS_CLUSTER", "blue", "ECS_LOGLEVEL", "debug")),
                arguments("#!/bin/sh\nECS_CLUSTER=\"blue\"", Map.of("ECS_CLUSTER", "blue")),
                arguments("#!/bin/sh\necho \"ECS_INSTANCE_ATTRIBUTES={\\\"stack\\\":\\\"blue\\\"}\" >> /etc/ecs/ecs.config",
                        Map.of("ECS_INSTANCE_ATTRIBUTES", "{\"stack\":\"blue\"}")),
                // What only the shell knows is left out, and so is what does not run.
                arguments("""
                        #!/bin/bash
                        # echo ECS_CLUSTER=old >> /etc/ecs/ecs.config
                        echo ECS_CLUSTER=$NAME >> /etc/ecs/ecs.config
                        echo "ECS_LOGLEVEL=`cat level`" >> /etc/ecs/ecs.config
                        """, Map.of()),
                arguments("#!/bin/bash\nexport MY_ECS_CLUSTER=blue ECS_CLUSTER_NAMES=\n", Map.of()));
    }

    @ParameterizedTest
    @MethodSource("userData")
    void readsWhatUserDataWritesIntoTheAgentsFile(String userData, Map<String, String> variables) {
        assertEquals(variables, EcsAgentConfig.of(userData).variables());
        String encoded = Base64.getEncoder().encodeToString(userData.getBytes(StandardCharsets.UTF_8));
        assertEquals(variables, EcsAgentConfig.of(encoded).variables(), "encoded, as RunInstances takes it");
    }

    @Test
    void namesTheClusterAndTheAttributesOfTheInstance() {
        EcsAgentConfig config = EcsAgentConfig.of("""
                ECS_CLUSTER=blue
                ECS_INSTANCE_ATTRIBUTES={"stack":"prod","rack":"7"}
                """);

        assertEquals(Optional.of("blue"), config.cluster());
        assertEquals(List.of(new Attribute("stack", "prod", null, null), new Attribute("rack", "7", null, null)),
                config.attributes());
        assertEquals("ECS_CLUSTER=blue\nECS_INSTANCE_ATTRIBUTES={\"stack\":\"prod\",\"rack\":\"7\"}\n", config.text());
    }

    @Test
    void anInstanceWithoutSuchUserDataRunsNoAgent() {
        assertEquals(Optional.empty(), EcsAgentConfig.of(null).cluster());
        assertEquals(Optional.empty(), EcsAgentConfig.of("#!/bin/bash\nyum install -y httpd\n").cluster());
        assertEquals(List.of(), EcsAgentConfig.of("ECS_INSTANCE_ATTRIBUTES={broken").attributes());
    }
}
