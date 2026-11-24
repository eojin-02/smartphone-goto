package com.skygoto.server;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.*;
import java.security.MessageDigest;
import java.util.HexFormat;

/** 원본은 파일로, DB에는 경로와 해시만 (3.6). */
@Component
public class Storage {
    private final Path root;

    Storage(@Value("${goto.storage}") String root) {
        this.root = Paths.get(root).toAbsolutePath().normalize();
    }

    public static String sha256(byte[] body) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** 세션 디렉터리 밖으로 나가는 이름은 거부한다. */
    public Path put(String sessionId, String name, byte[] body, boolean append) {
        Path dir = resolveDir(sessionId);
        Path file = dir.resolve(name).normalize();
        if (!file.startsWith(dir)) throw new IllegalArgumentException("bad name: " + name);
        try {
            Files.createDirectories(dir);
            if (append) Files.write(file, body, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            else Files.write(file, body);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return root.relativize(file);
    }

    public byte[] read(String relPath) {
        try {
            return Files.readAllBytes(resolve(relPath));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    public Path resolve(String relPath) {
        Path p = root.resolve(relPath).normalize();
        if (!p.startsWith(root)) throw new IllegalArgumentException("bad path: " + relPath);
        return p;
    }

    private Path resolveDir(String sessionId) {
        Path dir = root.resolve(sessionId).normalize();
        if (!dir.startsWith(root)) throw new IllegalArgumentException("bad session: " + sessionId);
        return dir;
    }
}
