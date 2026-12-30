package io.floci.aws.core.common;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * How a session starts that Floci opens for itself, as a superuser, in a PostgreSQL database others work in. It asks
 * for its settings at its start, which PostgreSQL ranks above those of a database and of a role ({@code ALTER
 * DATABASE ... SET}), so Floci's SQL does the same in every database. Names in it are PostgreSQL's own: the session
 * looks into {@code pg_catalog} alone.
 *
 * <p>Text goes as the database holds it, {@code SQL_ASCII} asks for no conversion: not every encoding has one to
 * UTF-8, and a session that asks for one that does not exist is refused. Where Floci reads text it asks for UTF-8
 * itself.
 */
public final class PostgresSuperuserSession {

    /**
     * {@link #OPTIONS} without the search path, for a session that creates extensions: a path given at the start is
     * the session's default, and the script of an extension may add that default to a path of its own, as PostGIS's
     * {@code SetSearchPathForInstall} does. Such a session begins with {@link #CATALOG_ONLY_SQL} instead.
     */
    public static final String OPTIONS_BUT_SEARCH_PATH = "-c role=none -c local_preload_libraries="
            + " -c client_encoding=SQL_ASCII -c standard_conforming_strings=on -c default_transaction_read_only=off"
            + " -c statement_timeout=0 -c lock_timeout=0 -c idle_in_transaction_session_timeout=0";

    /** The settings as options of the server's command line, which a client may send for its session. */
    public static final String OPTIONS = "-c search_path=pg_catalog,pg_temp " + OPTIONS_BUT_SEARCH_PATH;

    /** Has a session look into {@code pg_catalog} alone and keeps its default search path. */
    public static final String CATALOG_ONLY_SQL = "SET search_path = pg_catalog, pg_temp";

    /** The environment entry that has psql, pg_dump and pg_dumpall start their sessions with {@link #OPTIONS}. */
    public static final String ENVIRONMENT = "PGOPTIONS=" + OPTIONS;

    /**
     * {@link #OPTIONS} for a session of a PostgreSQL superuser in which no trigger fires, and no event trigger, but one
     * enabled for replicas or for every session: the function of an event trigger may be anybody's, and it runs with
     * the rights of the session. Foreign keys are not looked after either, so a session that writes rows of a user must
     * not ask for it. PostgreSQL takes it from a superuser alone.
     *
     * @see <a href="https://www.postgresql.org/docs/current/runtime-config-client.html">session_replication_role</a>
     */
    public static final String OPTIONS_WITHOUT_TRIGGERS = OPTIONS + " -c session_replication_role=replica";

    /** {@link #ENVIRONMENT} with {@link #OPTIONS_WITHOUT_TRIGGERS}. */
    public static final String ENVIRONMENT_WITHOUT_TRIGGERS = "PGOPTIONS=" + OPTIONS_WITHOUT_TRIGGERS;

    private PostgresSuperuserSession() {
    }

    /**
     * {@code opened}, looking into {@code pg_catalog} alone and with the further {@code settings}, or closed where
     * it cannot be told to.
     */
    public static Connection catalogOnly(Connection opened, String... settings) throws SQLException {
        try {
            useCatalogOnly(opened);
            for (String setting : settings) {
                try (Statement statement = opened.createStatement()) {
                    statement.execute(setting);
                }
            }
            return opened;
        } catch (SQLException e) {
            try {
                opened.close();
            } catch (SQLException closing) {
                e.addSuppressed(closing);
            }
            throw e;
        }
    }

    /** Has a JDBC session look into {@code pg_catalog} alone, before it runs anything else. */
    public static void useCatalogOnly(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(CATALOG_ONLY_SQL);
        }
    }
}
