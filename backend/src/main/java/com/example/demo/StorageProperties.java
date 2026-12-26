package com.example.demo;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.nio.file.Path;

@ConfigurationProperties("therapy.storage")
public record StorageProperties(Path root) {
    public StorageProperties {
        if (root == null || root.toString().isBlank()) {
            throw new IllegalArgumentException("therapy.storage.root is required");
        }
        root = root.toAbsolutePath().normalize();
        if (root.getParent() == null) {
            throw new IllegalArgumentException("Storage cannot be a filesystem root");
        }
    }

    public Path patientDirectory() {
        return root.resolve("patients");
    }

    public String resourceLocation() {
        String uri = root.toUri().toASCIIString();
        return uri.endsWith("/") ? uri : uri + "/";
    }
}
