package me.Navoei.customdiscsplugin.musiccenter;

import java.sql.Connection;
import java.sql.SQLException;

@FunctionalInterface
public interface MigrationAction {

    void apply(Connection connection) throws SQLException;
}
