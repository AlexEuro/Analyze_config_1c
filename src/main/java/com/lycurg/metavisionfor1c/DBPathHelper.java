package com.lycurg.metavisionfor1c;

import java.io.File;
import java.sql.Connection;
import java.sql.SQLException;

public class DBPathHelper {

    public static boolean isWindows() {
        return System.getProperty("os.name").toLowerCase().contains("win");
    }

    public static boolean isLinux() {
        String os = System.getProperty("os.name").toLowerCase();
        return os.contains("nix") || os.contains("nux") || os.contains("aix");
    }

    public static String getDbUrl() {
        return DatabaseRegistry.entry(DatabaseRegistry.getDefaultSlug()).jdbcUrl();
    }

    public static String getDbUser() {
        return DatabaseRegistry.entry(DatabaseRegistry.getDefaultSlug()).dbUser();
    }

    public static String getDbPassword() {
        return DatabaseRegistry.entry(DatabaseRegistry.getDefaultSlug()).dbPassword();
    }

    public static Connection getConnection() throws SQLException {
        return DatabaseRegistry.getConnection(DatabaseRegistry.getCurrentSlugOrDefault());
    }

    public static Connection getConnection(String slug) throws SQLException {
        return DatabaseRegistry.getConnection(slug);
    }

    public static void closeDataSource() {
        DatabaseRegistry.closeAll();
    }

    public static File getDataDir() {
        return new File(System.getProperty("user.dir"), "data");
    }

    @Deprecated
    public static String getDbPath() {
        return System.getProperty("user.dir") + File.separator + "data" + File.separator + "metavision.db";
    }

    @Deprecated
    public static void applyCommonPragmas(java.sql.Statement stmt) throws SQLException {
    }

    @Deprecated
    public static String getSqliteJournalMode() {
        return "DELETE";
    }

    @Deprecated
    public static boolean isWalJournalMode() {
        return false;
    }

    public static void main(String[] args) {
        System.out.println("OS: " + System.getProperty("os.name"));
        System.out.println("isWindows: " + isWindows());
        System.out.println("isLinux: " + isLinux());
        System.out.println("DB URL: " + getDbUrl());
        System.out.println("DB User: " + getDbUser());
        System.out.println("DB Slug: " + DatabaseRegistry.getDefaultSlug());
    }
}
