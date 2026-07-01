package com.lycurg.metavisionfor1c;

import java.io.File;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

public class BinBslExtractor {

    private static final int ADDRESS_BLOCK_1 = 18;
    private static final int ADDRESS_BLOCK_3 = 624;
    private static final int ADDRESS_BLOCK_4 = 691;
    private static final int OFFSET_END_ADDRESS = 722;
    private static final int HEX_SIZE = 8;
    private static final String SPECIAL_HEX = "7fffffff";

    public static File extractModuleToCache(File binFile, String objectFullName, String formName) throws IOException {
        String moduleText = extractModuleText(binFile);
        if (moduleText == null || moduleText.trim().isEmpty()) {
            return null;
        }

        File cacheDir = new File(new File(DBPathHelper.getDataDir(), "extracted-bsl"), safeFileName(objectFullName));
        if (!cacheDir.exists() && !cacheDir.mkdirs()) {
            throw new IOException("Не удалось создать каталог: " + cacheDir.getAbsolutePath());
        }

        String hash = sha256Hex(Files.readAllBytes(binFile.toPath())).substring(0, 12);
        File output = new File(cacheDir, safeFileName(formName) + "-" + hash + ".bsl");
        if (!output.exists() || output.length() == 0) {
            Files.writeString(output.toPath(), moduleText, StandardCharsets.UTF_8);
        }

        return output;
    }

    public static String extractModuleText(File binFile) throws IOException {
        byte[] buffer = Files.readAllBytes(binFile.toPath());
        if (buffer.length <= OFFSET_END_ADDRESS) {
            return null;
        }

        String check = readHex(buffer, ADDRESS_BLOCK_1 + HEX_SIZE * 2 + 2, HEX_SIZE);
        if (!SPECIAL_HEX.equals(check)) {
            return null;
        }

        String lastBlock3 = readHex(buffer, ADDRESS_BLOCK_3 + HEX_SIZE * 2 + 2, HEX_SIZE);
        int startAddress;
        int endAddress;

        if (SPECIAL_HEX.equals(lastBlock3)) {
            startAddress = ADDRESS_BLOCK_4 + HEX_SIZE * 3 + 2;
            String hexValue = readHex(buffer, ADDRESS_BLOCK_4 + HEX_SIZE + 1, HEX_SIZE);
            endAddress = hexToDecimal(hexValue) + OFFSET_END_ADDRESS;
        } else {
            String hexValue = readHex(buffer, ADDRESS_BLOCK_3 + HEX_SIZE + 1, HEX_SIZE);
            startAddress = hexToDecimal(hexValue) + OFFSET_END_ADDRESS + HEX_SIZE * 3 + 2;
            endAddress = hexToDecimal(lastBlock3);
        }

        if (startAddress < 0 || endAddress > buffer.length || endAddress <= startAddress) {
            return null;
        }

        return decodeModuleBytes(buffer, startAddress, endAddress - startAddress)
                .replace("\uFEFF", "")
                .replace("\u0000", "");
    }

    private static String decodeModuleBytes(byte[] buffer, int start, int length) {
        String utf8 = new String(buffer, start, length, StandardCharsets.UTF_8);
        if (looksLikeMojibake(utf8)) {
            return new String(buffer, start, length, Charset.forName("windows-1251"));
        }
        return utf8;
    }

    private static boolean looksLikeMojibake(String text) {
        int cyrillic = 0;
        int cjk = 0;
        int replacement = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch >= '\u0400' && ch <= '\u04FF') cyrillic++;
            if (ch >= '\u4E00' && ch <= '\u9FFF') cjk++;
            if (ch == '\uFFFD') replacement++;
        }
        return replacement > 0 || cjk > cyrillic;
    }

    public static void main(String[] args) throws Exception {
        if (args.length < 1 || args.length > 2) {
            System.out.println("Usage: BinBslExtractor <Form.bin> [Module.bsl]");
            return;
        }

        File binFile = new File(args[0]);
        String moduleText = extractModuleText(binFile);
        if (moduleText == null || moduleText.trim().isEmpty()) {
            System.err.println("BSL module not found in " + binFile.getPath());
            System.exit(2);
        }

        File output = args.length == 2
                ? new File(args[1])
                : new File(binFile.getParentFile(), stripExtension(binFile.getName()) + ".bsl");
        File parent = output.getParentFile();
        if (parent != null && !parent.exists() && !parent.mkdirs()) {
            throw new IOException("Не удалось создать каталог: " + parent.getAbsolutePath());
        }

        Files.writeString(output.toPath(), moduleText, StandardCharsets.UTF_8);
        System.out.println(output.getAbsolutePath());
    }

    private static String readHex(byte[] buffer, int offset, int length) {
        if (offset < 0 || offset + length > buffer.length) {
            return "";
        }
        return new String(buffer, offset, length, StandardCharsets.UTF_8).toLowerCase();
    }

    private static int hexToDecimal(String hex) {
        return Integer.parseInt(hex, 16);
    }

    private static String safeFileName(String value) {
        String source = value == null || value.isBlank() ? "module" : value;
        return source.replaceAll("[\\\\/:*?\"<>|\\s]+", "_");
    }

    private static String stripExtension(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private static String sha256Hex(byte[] data) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(digest.digest(data));
        } catch (NoSuchAlgorithmException e) {
            throw new IOException("SHA-256 недоступен", e);
        }
    }
}
