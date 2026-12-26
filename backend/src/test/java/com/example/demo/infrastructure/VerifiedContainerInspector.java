package com.example.demo.infrastructure;

import com.example.demo.infrastructure.IsolatedPostgres.Evidence;
import com.example.demo.infrastructure.IsolationPolicy.Inspection;
import com.github.dockerjava.api.model.ExposedPort;
import com.github.dockerjava.api.model.Ports;
import com.github.dockerjava.transport.DockerHttpClient.Request;
import org.testcontainers.dockerclient.NpipeSocketClientProviderStrategy;
import org.testcontainers.shaded.com.github.dockerjava.core.DockerClientImpl;
import org.testcontainers.utility.TestcontainersConfiguration;
import tools.jackson.databind.JsonNode;

import java.io.IOException;

import static com.example.demo.infrastructure.IsolatedPostgres.string;

final class VerifiedContainerInspector {
    static final int MAX_BYTES = 1_048_576;
    private static final String PORT = "5432/tcp";

    private VerifiedContainerInspector() {}

    static Inspection inspect(String id, String daemonId, Evidence evidence, String pin, String label) {
        return inspect(id, daemonId, evidence, pin, label, new NpipeSocketClientProviderStrategy(),
                System.getProperty("os.name", ""), TestcontainersConfiguration.getInstance().getTransportType());
    }

    static Inspection inspect(String id, String daemonId, Evidence evidence, String pin, String label,
                              NpipeSocketClientProviderStrategy provider, String os, String transport) {
        try {
            return verify(read(id, daemonId, provider, os, transport), id, evidence, pin, label);
        } catch (RuntimeException failure) {
            throw new IllegalStateException("Container inspection rejected");
        }
    }

    static JsonNode read(String id, String daemonId, NpipeSocketClientProviderStrategy provider,
                         String os, String transport) {
        try {
            require(id != null && id.matches("[0-9a-f]{64}"));
            require(os.startsWith("Windows") && "httpclient5".equals(transport));
            IsolatedPostgres.requireLocalPipe(provider.getTransportConfig());
            // A fresh strategy owns this client. Its close also releases the underlying transport.
            try (var client = provider.getDockerClient()) {
                require(client instanceof DockerClientImpl);
                require(daemonId.equals(IsolatedPostgres.checkedDaemon(client).getId()));
                var http = ((DockerClientImpl) client).getHttpClient();
                var request = Request.builder().method("GET").path("/v1.48/containers/" + id + "/json").build();
                try (var response = http.execute(request)) {
                    require(response.getStatusCode() == 200);
                    var bytes = response.getBody().readNBytes(MAX_BYTES + 1);
                    require(bytes.length <= MAX_BYTES);
                    var root = IsolatedPostgres.document(bytes);
                    require(id.equals(string(root, "Id")));
                    return root;
                }
            }
        } catch (IOException | RuntimeException failure) {
            // Discard parser, transport and suppressed close diagnostics, which may contain secrets.
            throw new IllegalStateException("Container inspection rejected");
        }
    }

    private static Inspection verify(JsonNode root, String id, Evidence evidence, String pin, String label) {
        require(id.equals(string(root, "Id")));
        IsolatedPostgres.verifyDescriptor(root, evidence);
        var config = root.path("Config");
        var exposed = config.path("ExposedPorts");
        var published = root.path("HostConfig").path("PublishAllPorts");
        require(pin.equals(string(config, "Image")) && evidence.image().indexDigest().equals(string(root, "Image"))
                && published.isBoolean() && !published.booleanValue()
                && exposed.size() == 1 && exposed.path(PORT).isObject());
        var ports = root.path("NetworkSettings").path("Ports");
        var bindings = ports.path(PORT);
        require(ports.size() == 1 && bindings.isArray() && bindings.size() == 1);
        var binding = bindings.path(0);
        var endpoint = IsolatedPostgres.binding(new Ports(ExposedPort.tcp(5432),
                new Ports.Binding(string(binding, "HostIp"), string(binding, "HostPort"))));
        var running = root.path("State").path("Running");
        return new Inspection(id, string(config.path("Labels"), label),
                running.isBoolean() && running.booleanValue(), true, 5432, "tcp", endpoint, evidence.image());
    }

    private static void require(boolean valid) {
        if (!valid) {
            throw new IllegalStateException();
        }
    }
}
