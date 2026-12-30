package io.floci.aws.core.common;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * How a session starts that Floci opens for itself, as a superuser, in a PostgreSQL database others work in.
 *
 * <p>The search path decides whose function, operator or view a name in Floci's SQL means, and what is found there
 * runs with the superuser's rights. A database's owner may give every session in it another one ({@code ALTER
 * DATABASE ... SET}), and on the default path a user's operator in {@code public} is taken before PostgreSQL's own
 * where its argument types fit better. So these sessions look into {@code pg_catalog} alone, whatever the database
 * says: what a client asks for at its start wins over the settings of a database and of a role.
 *
 * <p>The other settings here are those an owner may set as well that would change what Floci's SQL does, or keep it
 * from running. Text goes as the database holds it, {@code SQL_ASCII} asks for no conversion: not every encoding has
 * one to UTF-8, and a session that asks for one that does not exist is refused. Where Floci reads text it asks for
 * UTF-8 itself.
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

    private PostgresSuperuserSession() {
    }

    /**
     * Has a JDBC session look into {@code pg_catalog} alone, before it runs anything else: the one setting of
     * {@link #OPTIONS} that decides whose code runs.
     */
    public static void useCatalogOnly(Connection connection) throws SQLException {
        try (Statement statement = connection.createStatement()) {
            statement.execute(CATALOG_ONLY_SQL);
        }
    }
}
