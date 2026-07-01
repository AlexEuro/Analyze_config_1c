package com.lycurg.metavisionfor1c;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.SQLException;

final class FileIndexService {
    private static final String ENGINE_JAVA = "java";

    private FileIndexService() {
    }

    static FileFingerprint fingerprint(File file) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[8192];
            try (FileInputStream input = new FileInputStream(file)) {
                int read;
                while ((read = input.read(buffer)) != -1) {
                    digest.update(buffer, 0, read);
                }
            }
            return new FileFingerprint(
                    file.getAbsolutePath(),
                    toHex(digest.digest()),
                    file.lastModified(),
                    file.length());
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 недоступен", e);
        }
    }

    static boolean isCurrent(Connection conn, File file, String language) throws IOException, SQLException {
        FileFingerprint fingerprint = fingerprint(file);
        return MetadataDbManager.isFileIndexCurrent(
                conn,
                fingerprint.path(),
                fingerprint.contentHash(),
                fingerprint.mtime(),
                fingerprint.fileSize(),
                ENGINE_JAVA);
    }

    static void markIndexed(Connection conn, File file, String language) throws IOException, SQLException {
        FileFingerprint fingerprint = fingerprint(file);
        MetadataDbManager.upsertFileIndex(
                conn,
                fingerprint.path(),
                fingerprint.contentHash(),
                null,
                fingerprint.mtime(),
                fingerprint.fileSize(),
                language,
                ENGINE_JAVA);
    }

    private static String toHex(byte[] bytes) {
        StringBuilder out = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            out.append(String.format("%02x", b));
        }
        return out.toString();
    }

    record FileFingerprint(String path, String contentHash, long mtime, long fileSize) {
    }
}
