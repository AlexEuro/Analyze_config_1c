package com.lycurg.metavisionfor1c;

import java.sql.*;

public class MySettings {

    private static final String TABLE_NAME = "app_settings";

    public MySettings() {
        initDatabase();
    }

    private void initDatabase() {
        try {
            try (java.sql.Connection conn = DBPathHelper.getConnection();
                 Statement stmt = conn.createStatement()) {
                stmt.execute("""
                    CREATE TABLE IF NOT EXISTS app_settings (
                        setting_key TEXT PRIMARY KEY NOT NULL,
                        setting_value TEXT
                    )
                """);
            }
        } catch (SQLException e) {
            System.err.println("MySettings init error: " + e.getMessage());
        }
    }

    public void set(String key, String value) {
        if (key == null || key.trim().isEmpty()) {
            return;
        }
        String sql = "INSERT INTO " + TABLE_NAME + " (setting_key, setting_value) VALUES (?, ?) " +
                "ON CONFLICT(setting_key) DO UPDATE SET setting_value = excluded.setting_value";
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setString(1, key);
            pstmt.setString(2, value);
            pstmt.executeUpdate();
        } catch (SQLException e) {
            System.err.println("Failed to save: " + key);
        }
    }

    public String get(String key) {
        if (key == null || key.trim().isEmpty()) {
            return null;
        }
        String sql = "SELECT setting_value FROM " + TABLE_NAME + " WHERE setting_key = ?";
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setString(1, key);
            ResultSet rs = pstmt.executeQuery();
            if (rs.next()) {
                return rs.getString("setting_value");
            }
        } catch (SQLException e) {
            System.err.println("Failed to read: " + key);
        }
        return null;
    }

    public String get(String key, String defaultValue) {
        String value = get(key);
        return value != null ? value : defaultValue;
    }

    public boolean delete(String key) {
        if (key == null || key.trim().isEmpty()) {
            return false;
        }
        String sql = "DELETE FROM " + TABLE_NAME + " WHERE setting_key = ?";
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             PreparedStatement pstmt = conn.prepareStatement(sql)) {
            pstmt.setString(1, key);
            return pstmt.executeUpdate() > 0;
        } catch (SQLException e) {
            return false;
        }
    }

    public boolean exists(String key) {
        return get(key) != null;
    }

    public String getAllSettings() {
        StringBuilder sb = new StringBuilder();
        String sql = "SELECT setting_key, setting_value FROM " + TABLE_NAME + " ORDER BY setting_key";
        try (java.sql.Connection conn = DBPathHelper.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                sb.append(rs.getString("setting_key"))
                        .append(" = ")
                        .append(rs.getString("setting_value"))
                        .append("\n");
            }
        } catch (SQLException e) {
            System.err.println("Failed to read all settings");
        }
        return sb.toString();
    }

    public void close() {
    }
}
