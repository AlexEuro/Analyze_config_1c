package com.lycurg.metavisionfor1c;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Minimal RESP2 client for FalkorDB GRAPH.QUERY commands.
 */
public class FalkorDbClient {
    private final String host;
    private final int port;
    private final String password;
    private final int connectTimeoutMs;
    private final int readTimeoutMs;

    private FalkorDbClient(String host, int port, String password, int connectTimeoutMs, int readTimeoutMs) {
        this.host = host;
        this.port = port;
        this.password = password;
        this.connectTimeoutMs = connectTimeoutMs;
        this.readTimeoutMs = readTimeoutMs;
    }

    public static FalkorDbClient fromEnv() {
        String url = envOrDefault("FALKORDB_URL", "");
        if (url.isBlank() || "disabled".equalsIgnoreCase(url)) {
            return null;
        }
        URI uri = URI.create(url);
        String host = uri.getHost() == null ? "localhost" : uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : 6379;
        String password = null;
        String userInfo = uri.getRawUserInfo();
        if (userInfo != null && !userInfo.isBlank()) {
            int separator = userInfo.indexOf(':');
            password = separator >= 0 ? userInfo.substring(separator + 1) : userInfo;
        }
        int connectTimeoutMs = parsePositiveInt(envOrDefault("FALKORDB_CONNECT_TIMEOUT_MS", "3000"), 3000);
        int readTimeoutMs = parsePositiveInt(envOrDefault("FALKORDB_READ_TIMEOUT_MS", "30000"), 30000);
        return new FalkorDbClient(host, port, password, connectTimeoutMs, readTimeoutMs);
    }

    public JSONObject info() {
        return new JSONObject()
                .put("host", host)
                .put("port", port)
                .put("configured", true);
    }

    public String ping() throws IOException {
        Object response = command(List.of("PING"));
        return String.valueOf(response);
    }

    public Object graphQuery(String graph, String query) throws IOException {
        return command(List.of("GRAPH.QUERY", graph, query));
    }

    public JSONArray graphQueryRows(String graph, String query) throws IOException {
        Object response = graphQuery(graph, query);
        JSONArray result = new JSONArray();
        if (!(response instanceof List<?> parts) || parts.size() < 2) {
            return result;
        }
        if (!(parts.get(0) instanceof List<?> headers) || !(parts.get(1) instanceof List<?> rows)) {
            return result;
        }
        for (Object rowObject : rows) {
            if (!(rowObject instanceof List<?> row)) {
                continue;
            }
            JSONObject item = new JSONObject();
            for (int i = 0; i < headers.size() && i < row.size(); i++) {
                item.put(String.valueOf(headers.get(i)), toJsonValue(row.get(i)));
            }
            result.put(item);
        }
        return result;
    }

    private Object command(List<String> args) throws IOException {
        try (Socket socket = new Socket()) {
            socket.connect(new java.net.InetSocketAddress(host, port), connectTimeoutMs);
            socket.setSoTimeout(readTimeoutMs);
            BufferedOutputStream out = new BufferedOutputStream(socket.getOutputStream());
            BufferedInputStream in = new BufferedInputStream(socket.getInputStream());
            if (password != null && !password.isBlank()) {
                writeCommand(out, List.of("AUTH", password));
                readResp(in);
            }
            writeCommand(out, args);
            return readResp(in);
        }
    }

    private static void writeCommand(BufferedOutputStream out, List<String> args) throws IOException {
        out.write(("*" + args.size() + "\r\n").getBytes(StandardCharsets.UTF_8));
        for (String arg : args) {
            byte[] bytes = arg.getBytes(StandardCharsets.UTF_8);
            out.write(("$" + bytes.length + "\r\n").getBytes(StandardCharsets.UTF_8));
            out.write(bytes);
            out.write("\r\n".getBytes(StandardCharsets.UTF_8));
        }
        out.flush();
    }

    private static Object readResp(InputStream in) throws IOException {
        int type = in.read();
        if (type < 0) {
            throw new EOFException("Unexpected end of FalkorDB response");
        }
        return switch (type) {
            case '+' -> readLine(in);
            case '-' -> throw new IOException(readLine(in));
            case ':' -> Long.parseLong(readLine(in));
            case '$' -> readBulkString(in);
            case '*' -> readArray(in);
            default -> throw new IOException("Unsupported RESP type: " + (char) type);
        };
    }

    private static String readBulkString(InputStream in) throws IOException {
        int length = Integer.parseInt(readLine(in));
        if (length < 0) {
            return null;
        }
        byte[] bytes = in.readNBytes(length);
        if (bytes.length != length) {
            throw new EOFException("Unexpected end of FalkorDB bulk string");
        }
        int cr = in.read();
        int lf = in.read();
        if (cr != '\r' || lf != '\n') {
            throw new IOException("Invalid RESP bulk string terminator");
        }
        return new String(bytes, StandardCharsets.UTF_8);
    }

    private static List<Object> readArray(InputStream in) throws IOException {
        int length = Integer.parseInt(readLine(in));
        if (length < 0) {
            return null;
        }
        List<Object> items = new ArrayList<>(length);
        for (int i = 0; i < length; i++) {
            items.add(readResp(in));
        }
        return items;
    }

    private static String readLine(InputStream in) throws IOException {
        StringBuilder builder = new StringBuilder();
        int previous = -1;
        while (true) {
            int current = in.read();
            if (current < 0) {
                throw new EOFException("Unexpected end of FalkorDB response line");
            }
            if (previous == '\r' && current == '\n') {
                builder.setLength(builder.length() - 1);
                return builder.toString();
            }
            builder.append((char) current);
            previous = current;
        }
    }

    private static Object toJsonValue(Object value) {
        if (value == null) {
            return JSONObject.NULL;
        }
        if (value instanceof List<?> list) {
            JSONArray array = new JSONArray();
            for (Object item : list) {
                array.put(toJsonValue(item));
            }
            return array;
        }
        return value;
    }

    private static String envOrDefault(String name, String defaultValue) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? defaultValue : value;
    }

    private static int parsePositiveInt(String value, int defaultValue) {
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(value.trim());
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
