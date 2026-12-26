package com.example.demo.infrastructure;

import com.example.demo.infrastructure.IsolatedPostgres.Evidence;
import com.example.demo.infrastructure.IsolationPolicy.Endpoint;
import com.example.demo.infrastructure.IsolationPolicy.Image;
import com.example.demo.infrastructure.IsolationPolicy.Inspection;
import com.github.dockerjava.api.DockerClient;
import com.github.dockerjava.api.command.InfoCmd;
import com.github.dockerjava.api.model.Info;
import com.github.dockerjava.transport.DockerHttpClient;
import com.github.dockerjava.transport.DockerHttpClient.Request;
import com.github.dockerjava.transport.DockerHttpClient.Response;
import com.github.dockerjava.transport.SSLConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.testcontainers.dockerclient.NpipeSocketClientProviderStrategy;
import org.testcontainers.dockerclient.TransportConfig;
import org.testcontainers.shaded.com.github.dockerjava.core.DockerClientImpl;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.util.Arrays;
import java.util.List;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class VerifiedContainerInspectorTest {
    private static final String ID = "a".repeat(64);
    private static final String PIPE = "npipe:////./pipe/docker_engine";
    private static final Image IMAGE = new Image("sha256:" + "1".repeat(64),
            "sha256:" + "2".repeat(64), "sha256:" + "3".repeat(64));
    private static final Evidence EVIDENCE = new Evidence(IMAGE, 123);
    private static final String VALID = """
            {"Id":"%s","Image":"%s",
             "ImageManifestDescriptor":{"mediaType":"application/vnd.oci.image.manifest.v1+json",
               "digest":"%s","size":123,"platform":{"os":"linux","architecture":"amd64"}},
             "Config":{"Image":"pin","Labels":{"owner":"token"},"Env":["SECRET=hidden"],
                       "ExposedPorts":{"5432/tcp":{}}},
             "State":{"Running":true},"HostConfig":{"PublishAllPorts":false},
             "NetworkSettings":{"Ports":{"5432/tcp":[{"HostIp":"127.0.0.1","HostPort":"49152"}]}}}
            """.formatted(ID, IMAGE.indexDigest(), IMAGE.platformManifestDigest());

    // Only the injected overload is exercised. No strategy constructor or factory lookup.
    private final NpipeSocketClientProviderStrategy provider = mock(NpipeSocketClientProviderStrategy.class);
    private final DockerClientImpl client = mock(DockerClientImpl.class);
    private final DockerHttpClient http = mock(DockerHttpClient.class);
    private final Response response = mock(Response.class);
    private final Info info = mock(Info.class);

    @BeforeEach
    void prepare() {
        pipe(PIPE, null);
        when(provider.getDockerClient()).thenReturn(client);
        var command = mock(InfoCmd.class);
        when(client.infoCmd()).thenReturn(command);
        when(command.exec()).thenReturn(info);
        when(info.getOperatingSystem()).thenReturn("Docker Desktop");
        when(info.getOsType()).thenReturn("linux");
        when(info.getArchitecture()).thenReturn("amd64");
        when(info.getId()).thenReturn("daemon");
        when(client.getHttpClient()).thenReturn(http);
        when(http.execute(any())).thenReturn(response);
        when(response.getStatusCode()).thenReturn(200);
        when(response.getBody()).thenAnswer(call -> new ByteArrayInputStream(VALID.getBytes(UTF_8)));
    }

    private void pipe(String host, SSLConfig ssl) {
        when(provider.getTransportConfig()).thenReturn(TransportConfig.builder()
                .dockerHost(URI.create(host)).sslConfig(ssl).build());
    }

    private Inspection inspect(String id, String os, String transport) {
        return VerifiedContainerInspector.inspect(id, "daemon", EVIDENCE, "pin", "owner", provider, os, transport);
    }

    private Inspection inspect() {
        return inspect(ID, "Windows 11", "httpclient5");
    }

    private void rejected() {
        var failure = assertThrows(IllegalStateException.class, this::inspect);
        assertEquals("Container inspection rejected", failure.getMessage());
        assertNull(failure.getCause());
        assertEquals(0, failure.getSuppressed().length);
    }

    private void rejectBody(String body) {
        when(response.getBody()).thenReturn(new ByteArrayInputStream(body.getBytes(UTF_8)));
        rejected();
    }

    @Test
    void usesOneFixedGetAndClosesOwnedResources() throws IOException {
        assertEquals(new Inspection(ID, "token", true, true, 5432, "tcp",
                new Endpoint("127.0.0.1", 49152), IMAGE), inspect());
        var request = ArgumentCaptor.forClass(Request.class);
        verify(http).execute(request.capture());
        assertEquals("GET", request.getValue().method());
        assertEquals("/v1.48/containers/" + ID + "/json", request.getValue().path());
        assertNull(request.getValue().body());
        verifyNoMoreInteractions(http);
        verify(response).close();
        verify(client).close();
    }

    @Test
    void rejectsUnsafeIdsBeforeAcquisition() {
        for (String id : Arrays.asList(null, "", ID.substring(1), ID + "a", ID.toUpperCase(),
                "g" + ID.substring(1), ID + "/json", ID + "?x", ID + "\n", "../" + ID)) {
            assertThrows(IllegalStateException.class, () -> inspect(id, "Windows", "httpclient5"));
        }
        verifyNoInteractions(provider, client, http);
    }

    @Test
    void rejectsUnapprovedTransportBeforeAcquisition() {
        assertThrows(IllegalStateException.class, () -> inspect(ID, "Linux", "httpclient5"));
        assertThrows(IllegalStateException.class, () -> inspect(ID, "Windows", "zerodep"));
        for (String host : List.of("tcp://localhost:2375", PIPE + "/", PIPE + "?x", PIPE + "_other")) {
            pipe(host, null);
            rejected();
        }
        pipe(PIPE, mock(SSLConfig.class));
        rejected();
        verify(provider, never()).getDockerClient();
        verifyNoInteractions(http);
    }

    @Test
    void rejectsUnexpectedClientAndClosesIt() throws IOException {
        var other = mock(DockerClient.class);
        when(provider.getDockerClient()).thenReturn(other);
        rejected();
        verify(other).close();
        verifyNoInteractions(http);
    }

    @Test
    void rejectsChangedDaemonBeforeGet() throws IOException {
        when(info.getId()).thenReturn("another");
        rejected();
        verifyNoInteractions(http);
        verify(client).close();
    }

    @Test
    void rejectsNon200WithoutReadingBody() throws IOException {
        for (int status : List.of(201, 204, 301, 404, 500)) {
            when(response.getStatusCode()).thenReturn(status);
            rejected();
        }
        verify(response, never()).getBody();
        verify(response, times(5)).close();
        verify(client, times(5)).close();
    }

    @Test
    void boundsActualBytesEvenWithoutContentLength() {
        int limit = VerifiedContainerInspector.MAX_BYTES;
        String exact = VALID + " ".repeat(limit - VALID.getBytes(UTF_8).length);
        when(response.getBody()).thenReturn(new ByteArrayInputStream(exact.getBytes(UTF_8)));
        assertEquals(ID, inspect().containerId());
        var oversized = new ByteArrayInputStream((exact + "  ").getBytes(UTF_8));
        when(response.getBody()).thenReturn(oversized);
        rejected();
        assertEquals(1, oversized.available());
    }

    @Test
    void rejectsMalformedDocumentsDuplicatesAndIncorrectIds() {
        for (String body : List.of("", "null", "[]", "{", VALID + " {}", VALID.replace("Id", "missing"),
                VALID.replace(ID, "b".repeat(64)), VALID.replace("\"" + ID + "\"", "null"),
                VALID.replace("{\"Id\"", "{\"Id\":\"other\",\"Id\""),
                VALID.replace("\"size\":123", "\"size\":1,\"size\":123"))) {
            rejectBody(body);
        }
        byte[] invalid = VALID.getBytes(UTF_8);
        invalid[VALID.indexOf("hidden")] = (byte) 0xff;
        when(response.getBody()).thenReturn(new ByteArrayInputStream(invalid));
        rejected();
    }

    @Test
    void requiresExactManifestEvidence() {
        for (String field : List.of("ImageManifestDescriptor", "mediaType", "digest", "size",
                "platform", "os", "architecture")) {
            rejectBody(VALID.replace("\"" + field + "\"", "\"missing\""));
        }
        for (String size : List.of("124", "123.0", "\"123\"", "null", "4294967419")) {
            rejectBody(VALID.replace(":123,", ":" + size + ","));
        }
        rejectBody(VALID.replace("manifest.v1", "index.v1"));
        rejectBody(VALID.replace(IMAGE.platformManifestDigest(), IMAGE.indexDigest()));
        rejectBody(VALID.replace("linux", "windows"));
        rejectBody(VALID.replace("amd64", "arm64"));
    }

    @Test
    void acceptsOnlyApprovedIndexDigestAsContainerImage() {
        assertEquals(ID, inspect().containerId());
        rejectBody(VALID.replace(IMAGE.indexDigest(), IMAGE.configId()));
        rejectBody(VALID.replace(IMAGE.indexDigest(), IMAGE.platformManifestDigest()));
        rejectBody(VALID.replace(IMAGE.indexDigest(), "sha256:" + "4".repeat(64)));
        rejectBody(VALID.replace("\"Image\":\"" + IMAGE.indexDigest() + "\",", ""));
        rejectBody(VALID.replace("\"" + IMAGE.indexDigest() + "\"", "null"));
    }

    @Test
    void rejectsPinAndPublicationChangesInSameDocument() {
        rejectBody(VALID.replace("pin", "other"));
        rejectBody(VALID.replace("false", "true"));
        rejectBody(VALID.replace("false", "\"false\""));
        rejectBody(VALID.replace("5432/tcp", "5432/udp"));
        rejectBody(VALID.replace("127.0.0.1", "0.0.0.0"));
        rejectBody(VALID.replace("49152", "5432"));
        rejectBody(VALID.replace("[{", "[{}, {"));
        rejectBody(VALID.replace("{\"5432/tcp\"", "{\"80/tcp\":{},\"5432/tcp\""));
    }

    @Test
    void passesObservedOwnershipAndStateToPolicy() {
        String changed = VALID.replace("token", "other").replace("true", "false");
        when(response.getBody()).thenReturn(new ByteArrayInputStream(changed.getBytes(UTF_8)));
        var actual = inspect();
        assertEquals("other", actual.fixtureToken());
        assertFalse(actual.running());
    }

    @Test
    void sanitizesReadAndSuppressedCloseFailures() throws IOException {
        var body = mock(InputStream.class);
        when(body.readNBytes(anyInt())).thenThrow(new IOException("SECRET=hidden"));
        when(response.getBody()).thenReturn(body);
        doThrow(new IllegalStateException("hidden")).when(response).close();
        doThrow(new IOException("hidden")).when(client).close();
        rejected();
        verify(response).close();
        verify(client).close();
    }

    @Test
    void sanitizesTransportFailureAndClosesClient() throws IOException {
        when(http.execute(any())).thenThrow(new IllegalStateException("SECRET=hidden"));
        rejected();
        verify(client).close();
        verifyNoInteractions(response);
    }
}
