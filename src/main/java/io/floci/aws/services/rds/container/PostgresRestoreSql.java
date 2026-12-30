package io.floci.aws.services.rds.container;

/**
 * What {@link PostgresRestorePlan} runs beside the dump. {@code @FLOCI@} stands for the prefix of the restore's own
 * names, 10 is the OID of the bootstrap superuser and 16384 the first one of what is not PostgreSQL's own.
 */
final class PostgresRestoreSql {

    /** Who was a superuser when the dump was taken, before {@code Additions.roles()} changes the master user. */
    static final String FORMER_ROLES_SQL = """
            CREATE SCHEMA @FLOCI@_roles;
            CREATE TABLE @FLOCI@_roles.former AS SELECT oid, rolsuper, rolreplication FROM pg_catalog.pg_roles
                WHERE oid <> 10 AND rolname !~ '^pg_';
            """;

    /** RDS gives no role of a user SUPERUSER or REPLICATION, but the roles that stand for them there. */
    static final String NO_OTHER_SUPERUSER_SQL = """
            DO $floci$
            DECLARE
                former record;
            BEGIN
                FOR former IN SELECT f.*, r.rolname, r.rolsuper AS still FROM @FLOCI@_roles.former f
                        JOIN pg_catalog.pg_roles r ON r.oid = f.oid WHERE f.rolsuper OR f.rolreplication LOOP
                    IF former.rolsuper THEN
                        EXECUTE pg_catalog.format('ALTER ROLE %I NOSUPERUSER CREATEDB CREATEROLE', former.rolname);
                        IF NOT pg_catalog.pg_has_role('rds_superuser', former.oid, 'MEMBER') THEN
                            EXECUTE pg_catalog.format('GRANT rds_superuser TO %I WITH ADMIN OPTION', former.rolname);
                        END IF;
                        IF former.still THEN
                            RAISE WARNING 'role "%" is a member of rds_superuser now and no superuser', former.rolname;
                        END IF;
                    END IF;
                    IF former.rolreplication THEN
                        EXECUTE pg_catalog.format('ALTER ROLE %I NOREPLICATION', former.rolname);
                        IF NOT pg_catalog.pg_has_role(former.oid, 'rds_replication', 'MEMBER') THEN
                            EXECUTE pg_catalog.format('GRANT rds_replication TO %I', former.rolname);
                            RAISE WARNING 'role "%" is a member of rds_replication now, without REPLICATION',
                                    former.rolname;
                        END IF;
                    END IF;
                END LOOP;
            END
            $floci$;
            """;

    /**
     * Nothing kept a superuser's materialized views and indexes from what others have, so such a role may read all of
     * it until the end, past row level security.
     */
    static final String NO_LOGIN_SQL = """
            CREATE TABLE @FLOCI@_roles.rights AS
                SELECT oid, rolcanlogin, rolcreaterole, rolsuper, rolbypassrls, rolinherit
                FROM pg_catalog.pg_roles WHERE oid <> 10 AND rolname !~ '^pg_';
            DO $floci$
            DECLARE
                role record;
            BEGIN
                IF EXISTS (SELECT FROM @FLOCI@_roles.former WHERE rolsuper) THEN
                    CREATE ROLE @FLOCI@_reader;
                END IF;
                FOR role IN SELECT r.rolname, f.rolsuper FROM pg_catalog.pg_roles r
                        LEFT JOIN @FLOCI@_roles.former f ON f.oid = r.oid
                        WHERE r.oid <> 10 AND r.rolname !~ '^pg_' LOOP
                    EXECUTE pg_catalog.format('ALTER ROLE %I NOLOGIN NOCREATEROLE NOSUPERUSER INHERIT', role.rolname)
                        || CASE WHEN role.rolsuper THEN ' BYPASSRLS' ELSE '' END;
                    IF role.rolsuper THEN
                        EXECUTE pg_catalog.format('GRANT @FLOCI@_reader TO %I', role.rolname);
                    END IF;
                END LOOP;
            END
            $floci$;
            """;

    static final String ROLES_BACK_SQL = """
            DO $floci$
            DECLARE
                role record;
            BEGIN
                FOR role IN SELECT r.rolname, s.* FROM @FLOCI@_roles.rights s
                        JOIN pg_catalog.pg_roles r ON r.oid = s.oid LOOP
                    EXECUTE pg_catalog.format('ALTER ROLE %I', role.rolname)
                        || CASE WHEN role.rolsuper THEN ' SUPERUSER' ELSE ' NOSUPERUSER' END
                        || CASE WHEN role.rolcreaterole THEN ' CREATEROLE' ELSE ' NOCREATEROLE' END
                        || CASE WHEN role.rolbypassrls THEN ' BYPASSRLS' ELSE ' NOBYPASSRLS' END
                        || CASE WHEN role.rolinherit THEN ' INHERIT' ELSE ' NOINHERIT' END
                        || CASE WHEN role.rolcanlogin THEN ' LOGIN' ELSE ' NOLOGIN' END;
                END LOOP;
                DROP ROLE IF EXISTS @FLOCI@_reader;
                DROP TABLE @FLOCI@_roles.rights, @FLOCI@_roles.former;
                DROP SCHEMA @FLOCI@_roles;
            END
            $floci$;
            """;

    /**
     * For a backend whose roles stay. Nobody but a superuser may connect to the database until {@link #LET_IN_SQL},
     * and {@code created} has the roles of the dump that the backend has not, which come after it.
     */
    static final String KEEP_OUT_SQL = """
            CREATE SCHEMA @FLOCI@_roles;
            CREATE TABLE @FLOCI@_roles.access AS SELECT datacl FROM pg_catalog.pg_database
                WHERE datname = pg_catalog.current_database();
            UPDATE pg_catalog.pg_database SET datacl = ARRAY[pg_catalog.makeaclitem(10, 10, 'CONNECT', false)]
                WHERE datname = pg_catalog.current_database();
            CREATE TABLE @FLOCI@_roles.created AS SELECT DISTINCT name
                FROM pg_catalog.unnest(@NAMES@::pg_catalog.name[]) AS name
                WHERE name NOT IN ('public', 'none') AND NOT pg_catalog.starts_with(name::pg_catalog.text, 'pg_')
                    AND NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = name);
            """;

    /**
     * The roles that the dump names without making them. Until the end each role has what its groups have without
     * asking, or an owner would not have what {@code prepare()} gives him.
     */
    static final String NAMED_ROLES_SQL = """
            DO $floci$
            DECLARE
                missing name;
                role name;
            BEGIN
                FOR missing IN SELECT name FROM @FLOCI@_roles.created
                        WHERE NOT EXISTS (SELECT FROM pg_catalog.pg_roles WHERE rolname = name) LOOP
                    EXECUTE pg_catalog.format('CREATE ROLE %I LOGIN', missing);
                    RAISE WARNING 'user "%" has no password: the snapshot names it and does not have it', missing;
                END LOOP;
                CREATE TABLE @FLOCI@_roles.asking AS SELECT rolname AS name FROM pg_catalog.pg_roles
                    WHERE NOT rolinherit AND oid >= 16384;
                FOR role IN SELECT name FROM @FLOCI@_roles.asking LOOP
                    EXECUTE pg_catalog.format('ALTER ROLE %I INHERIT', role);
                END LOOP;
            END
            $floci$;
            """;

    static final String NO_SESSIONS_SQL = """
            DO $floci$
            BEGIN
                FOR i IN 1..600 LOOP
                    PERFORM pg_catalog.pg_terminate_backend(pid) FROM pg_catalog.pg_stat_activity
                        WHERE datname = pg_catalog.current_database() AND pid <> pg_catalog.pg_backend_pid()
                            AND backend_type = 'client backend';
                    EXIT WHEN NOT FOUND;
                    IF i = 600 THEN
                        RAISE EXCEPTION 'a session of a user does not end';
                    END IF;
                    PERFORM pg_catalog.pg_sleep(0.05);
                    PERFORM pg_catalog.pg_stat_clear_snapshot();
                END LOOP;
            END
            $floci$;
            """;

    static final String LET_IN_SQL = """
            DO $floci$
            DECLARE
                role name;
            BEGIN
                FOR role IN SELECT name FROM @FLOCI@_roles.asking JOIN pg_catalog.pg_roles ON rolname = name LOOP
                    EXECUTE pg_catalog.format('ALTER ROLE %I NOINHERIT', role);
                END LOOP;
            END
            $floci$;
            UPDATE pg_catalog.pg_database SET datacl = (SELECT datacl FROM @FLOCI@_roles.access)
                WHERE datname = pg_catalog.current_database();
            DROP SCHEMA @FLOCI@_roles CASCADE;
            """;

    /**
     * The roles with the given OIDs, and what {@link #KEEP_OUT_SQL} and all after it have made, where
     * {@link #LET_IN_SQL} did not come.
     */
    static final String CLEAN_UP_SQL = """
            DO $floci$
            DECLARE
                unfinished name;
                prefix text;
                role name;
                made name[];
                gone oid[] := '{@ROLES@}';
            BEGIN
                PERFORM pg_catalog.set_config('search_path', 'pg_catalog, pg_temp', true);
                FOR unfinished IN SELECT nspname FROM pg_namespace
                        WHERE nspname ~ '^floci_[0-9a-f]{16}_roles$' AND nspowner = 10 LOOP
                    prefix := left(unfinished, -length('roles'));
                    PERFORM pg_terminate_backend(pid) FROM pg_stat_activity WHERE starts_with(usename, prefix);
                    FOR role IN EXECUTE format('SELECT name FROM %I.asking JOIN pg_roles ON rolname = name',
                            unfinished) LOOP
                        EXECUTE format('ALTER ROLE %I NOINHERIT', role);
                    END LOOP;
                    EXECUTE format('SELECT array_agg(name) FROM %I.created', unfinished) INTO made;
                    gone := gone || ARRAY(SELECT oid FROM pg_roles
                        WHERE rolname = ANY (made) OR starts_with(rolname, prefix));
                END LOOP;
                FOR role IN SELECT rolname FROM pg_roles WHERE oid = ANY (gone) LOOP
                    EXECUTE format('DROP OWNED BY %I', role);
                    BEGIN
                        EXECUTE format('DROP ROLE %I', role);
                    EXCEPTION WHEN dependent_objects_still_exist THEN
                        RAISE WARNING 'user "%" of the snapshot stays, for another database needs him: %', role,
                            SQLERRM;
                    END;
                END LOOP;
                -- Behind the roles: what they may do in the database is in it until DROP OWNED has taken it away.
                FOR unfinished IN SELECT nspname FROM pg_namespace
                        WHERE nspname ~ '^floci_[0-9a-f]{16}_roles$' AND nspowner = 10 LOOP
                    EXECUTE format('UPDATE pg_database SET datacl = (SELECT datacl FROM %I.access)'
                        || ' WHERE datname = current_database()', unfinished);
                    EXECUTE format('DROP SCHEMA %I CASCADE', unfinished);
                END LOOP;
                -- Those of what stays, which quiet() has hidden.
                UPDATE pg_constraint SET contype = 'c' WHERE contype = '~';
            END
            $floci$;
            """;

    /**
     * {@code quiet()} takes the body of every function that is neither PostgreSQL's nor the superuser's as part of an
     * extension, {@code loud()} gives it back. While it is quiet an event trigger does the same with what comes new,
     * and refuses an index that would hold what functions without a body return. What they return is no null where that
     * is easy, since a partition key that calls one with constants alone would be a constant itself. The owner decides:
     * whoever owns an extension may add a function to it. The checks of domains are away from the start, those of
     * tables once a partition's have met its parent's, and both until {@code show_checks()}: each row has met them, and
     * the role that loads it may not read what the function of a check asks for.
     *
     * <p>Where the master user is the superuser, what was there before the dump stays as it is, and
     * {@code loud_superuser()} gives back what superusers wrote, for their own tables. What others wrote ends such a
     * statement then with {@code insufficient_privilege}.
     *
     * <p>{@code prepare()} makes the roles for the owners and writes down what there is. An owner may have lost what
     * its index calls or its foreign key names, and the dump has the grants last, so it may do both until the end. The
     * role of the connection has that once {@code restricted} is true: from then on PostgreSQL runs what users wrote as
     * the owner, and rows run it as the role of the connection. What an extension keeps from everybody nobody gets.
     * {@code open()} lets them sign in, {@code close()} ends that, and {@code closed()} refuses to go on where their
     * code has put something else under a name. {@code turn()} tells who runs a statement, whether that needs
     * another connection, and whether code of a user may have run over this one.
     */
    static final String RESTORE_SQL = """
            CREATE SCHEMA @FLOCI@;
            CREATE TABLE @FLOCI@.functions (oid oid PRIMARY KEY, former pg_catalog.pg_proc);
            CREATE TABLE @FLOCI@.before AS SELECT oid FROM pg_catalog.pg_proc
                WHERE @MASTER_IS_SUPERUSER@ AND oid >= 16384 AND proowner = 10;
            CREATE TABLE @FLOCI@.domains (oid oid PRIMARY KEY);
            CREATE TABLE @FLOCI@.indexes (oid oid PRIMARY KEY);
            CREATE TABLE @FLOCI@.tables (number int PRIMARY KEY, name text, referenced text, oid oid,
                referenced_oid oid, owner oid);
            CREATE VIEW @FLOCI@.present AS
                SELECT 'pg_class'::pg_catalog.regclass AS catalog, oid, relname AS name, relnamespace AS schema,
                    relowner AS owner FROM pg_catalog.pg_class WHERE oid >= 16384 AND relnamespace <> 99
                UNION ALL SELECT 'pg_proc'::pg_catalog.regclass, oid, proname, pronamespace, proowner
                    FROM pg_catalog.pg_proc WHERE oid >= 16384
                UNION ALL SELECT 'pg_type'::pg_catalog.regclass, oid, typname, typnamespace, typowner
                    FROM pg_catalog.pg_type WHERE oid >= 16384 AND typnamespace <> 99
                UNION ALL SELECT 'pg_namespace'::pg_catalog.regclass, oid, nspname, 0, nspowner
                    FROM pg_catalog.pg_namespace;
            CREATE TABLE @FLOCI@.known AS SELECT * FROM @FLOCI@.present LIMIT 0;
            CREATE FUNCTION @FLOCI@.quiet(functions oid[], types oid[]) RETURNS void LANGUAGE plpgsql
            SET search_path = pg_catalog, pg_temp AS $quiet$
            DECLARE
                plpgsql oid := (SELECT oid FROM pg_language WHERE lanname = 'plpgsql');
                emptied oid[];
            BEGIN
                WITH saved AS (
                    INSERT INTO @FLOCI@.functions AS f SELECT p.oid, p FROM pg_proc p
                        WHERE p.oid = ANY (functions) AND p.prokind IN ('f', 'p')
                            AND p.prolang NOT IN (SELECT oid FROM pg_language WHERE lanname IN ('internal', 'c'))
                            AND p.pronamespace <> '@FLOCI@'::regnamespace AND NOT starts_with(p.prosrc, '/* @FLOCI@ */')
                            AND p.oid NOT IN (SELECT oid FROM @FLOCI@.before)
                            AND (p.proowner <> 10 OR p.oid >= 16384 AND NOT EXISTS (SELECT FROM pg_depend d
                                WHERE d.classid = 'pg_proc'::regclass AND d.objid = p.oid AND d.deptype = 'e'))
                        ON CONFLICT (oid) DO UPDATE SET former = excluded.former RETURNING f.oid)
                SELECT array_agg(oid) INTO emptied FROM saved;
                emptied := emptied || ARRAY(SELECT oid FROM pg_proc
                    WHERE starts_with(prosrc, '/* @FLOCI@ */ BEGIN RAISE EXCEPTION '));
                UPDATE pg_proc SET prolang = plpgsql, probin = NULL, proconfig = NULL, prosecdef = false,
                    prosrc = '/* @FLOCI@ */ BEGIN ' || CASE WHEN prokind = 'p' OR proretset OR prorettype IN
                        ('void'::regtype, 'event_trigger'::regtype) OR proargmodes && '{o,b,t}'::"char"[] THEN ''
                        ELSE 'RETURN ' || COALESCE((SELECT CASE typcategory WHEN 'N' THEN $$'1'$$ WHEN 'S' THEN $$''$$
                            WHEN 'B' THEN 'true' WHEN 'D' THEN $$'2000-01-01 00:00'$$ WHEN 'T' THEN $$'1 day'$$
                            WHEN 'A' THEN $$'{}'$$ END FROM pg_type WHERE oid = prorettype), 'NULL') || '; '
                        END || 'END'
                    WHERE oid = ANY (emptied);
                IF current_setting('server_version_num')::int >= 140000 THEN
                    UPDATE pg_proc SET prosqlbody = NULL WHERE oid = ANY (emptied) AND prosqlbody IS NOT NULL;
                END IF;
                UPDATE pg_constraint c SET contype = '~' FROM pg_type t
                    WHERE t.oid = ANY (types) AND c.contypid = t.oid AND c.contype = 'c' AND (t.typowner <> 10
                        OR NOT EXISTS (SELECT FROM pg_depend d WHERE d.classid = 'pg_type'::regclass
                            AND d.objid = t.oid AND d.deptype = 'e'));
                WITH nullable AS (UPDATE pg_type t SET typnotnull = false
                    WHERE t.oid = ANY (types) AND t.typnotnull RETURNING t.oid)
                INSERT INTO @FLOCI@.domains SELECT oid FROM nullable;
            END
            $quiet$;
            CREATE FUNCTION @FLOCI@.quiet() RETURNS void LANGUAGE plpgsql
            SET search_path = pg_catalog, pg_temp AS $quiet$
            BEGIN
                IF current_setting('server_version_num')::int >= 170000 THEN
                    PERFORM set_config('event_triggers', 'on', false);
                END IF;
                ALTER EVENT TRIGGER @FLOCI@ ENABLE ALWAYS;
                INSERT INTO @FLOCI@.indexes SELECT indexrelid FROM pg_index ON CONFLICT DO NOTHING;
                PERFORM @FLOCI@.quiet(ARRAY(SELECT oid FROM pg_proc),
                    ARRAY(SELECT oid FROM pg_type WHERE typtype = 'd'));
            END
            $quiet$;
            CREATE FUNCTION @FLOCI@.loud(owners oid[]) RETURNS void LANGUAGE plpgsql
            SET search_path = pg_catalog, pg_temp AS $loud$
            DECLARE
                given oid[] := ARRAY(SELECT f.oid FROM @FLOCI@.functions f JOIN pg_proc p ON p.oid = f.oid
                    WHERE owners IS NULL OR p.proowner = ANY (owners));
            BEGIN
                ALTER EVENT TRIGGER @FLOCI@ DISABLE;
                UPDATE pg_proc p SET prolang = (f.former).prolang, prosrc = (f.former).prosrc,
                    probin = (f.former).probin, proconfig = (f.former).proconfig, prosecdef = (f.former).prosecdef
                    FROM @FLOCI@.functions f WHERE p.oid = f.oid AND p.oid = ANY (given);
                IF current_setting('server_version_num')::int >= 140000 THEN
                    UPDATE pg_proc p SET prosqlbody = (f.former).prosqlbody FROM @FLOCI@.functions f
                        WHERE p.oid = f.oid AND p.oid = ANY (given) AND (f.former).prosqlbody IS NOT NULL;
                END IF;
                DELETE FROM @FLOCI@.functions WHERE oid = ANY (given);
            END
            $loud$;
            CREATE FUNCTION @FLOCI@.loud() RETURNS void LANGUAGE sql
            SET search_path = pg_catalog, pg_temp AS 'SELECT @FLOCI@.loud(NULL)';
            CREATE FUNCTION @FLOCI@.loud_superuser() RETURNS void LANGUAGE plpgsql
            SET search_path = pg_catalog, pg_temp AS $loud$
            BEGIN
                PERFORM @FLOCI@.loud(ARRAY(SELECT oid FROM pg_roles WHERE rolsuper));
                UPDATE pg_proc SET prosrc = '/* @FLOCI@ */ BEGIN RAISE EXCEPTION USING ERRCODE = '
                    || quote_literal('insufficient_privilege') || ', MESSAGE = '
                    || quote_literal('a restore does not run a function of a user as the superuser: '
                    || oid::regprocedure)
                    || '; END' WHERE oid IN (SELECT oid FROM @FLOCI@.functions);
            END
            $loud$;
            CREATE FUNCTION @FLOCI@.created() RETURNS event_trigger LANGUAGE plpgsql
            SET search_path = pg_catalog, pg_temp AS $created$
            BEGIN
                IF TG_TAG = 'REFRESH MATERIALIZED VIEW' OR TG_TAG IN ('CREATE INDEX', 'ALTER TABLE') AND EXISTS (
                        SELECT FROM pg_event_trigger_ddl_commands() c
                            JOIN pg_index i ON c.objid IN (i.indexrelid, i.indrelid)
                            JOIN pg_depend d ON d.classid = 'pg_class'::regclass AND d.objid = i.indexrelid
                                OR d.classid = 'pg_constraint'::regclass AND d.objid IN
                                    (SELECT oid FROM pg_constraint WHERE conindid = i.indexrelid)
                        WHERE c.classid = 'pg_class'::regclass AND NOT c.in_extension
                            AND NOT EXISTS (SELECT FROM @FLOCI@.indexes known WHERE known.oid = i.indexrelid)
                            AND d.refclassid IN ('pg_proc'::regclass, 'pg_operator'::regclass, 'pg_opclass'::regclass)
                            AND NOT EXISTS (SELECT FROM pg_depend e WHERE e.classid = d.refclassid
                                AND e.objid = d.refobjid AND e.deptype = 'e')) THEN
                    RAISE EXCEPTION 'a restore does not run functions of users as the superuser: %', TG_TAG;
                END IF;
                PERFORM @FLOCI@.quiet(ARRAY(SELECT objid FROM pg_event_trigger_ddl_commands()
                        WHERE classid = 'pg_proc'::regclass), ARRAY(SELECT objid FROM pg_event_trigger_ddl_commands()
                        WHERE classid = 'pg_type'::regclass));
            END
            $created$;
            CREATE EVENT TRIGGER @FLOCI@ ON ddl_command_end WHEN TAG IN ('CREATE FUNCTION', 'CREATE PROCEDURE',
                'ALTER FUNCTION', 'ALTER PROCEDURE', 'ALTER ROUTINE', 'CREATE DOMAIN', 'ALTER DOMAIN', 'CREATE INDEX',
                'ALTER TABLE', 'REFRESH MATERIALIZED VIEW') EXECUTE PROCEDURE @FLOCI@.created();
            CREATE FUNCTION @FLOCI@.hide_checks() RETURNS void LANGUAGE sql
            SET search_path = pg_catalog, pg_temp AS $hide$
                UPDATE pg_constraint SET contype = '~' WHERE contype = 'c' AND conrelid IN
                    (SELECT oid FROM pg_class WHERE oid >= 16384 AND relchecks > 0);
                UPDATE pg_class SET relchecks = 0 WHERE oid >= 16384 AND relchecks > 0;
            $hide$;
            CREATE FUNCTION @FLOCI@.show_checks() RETURNS void LANGUAGE plpgsql
            SET search_path = pg_catalog, pg_temp AS $show$
            DECLARE
                hidden record;
            BEGIN
                FOR hidden IN SELECT c.oid, c.relkind, count(*) AS checks FROM pg_constraint k JOIN pg_class c
                        ON c.oid = k.conrelid WHERE k.contype IN ('c', '~') AND c.oid >= 16384 GROUP BY c.oid, c.relkind
                LOOP
                    IF hidden.relkind IN ('r', 'p') THEN
                        -- An autovacuum that writes into the same row of pg_class ends before.
                        EXECUTE format('LOCK TABLE ONLY %s IN SHARE UPDATE EXCLUSIVE MODE', hidden.oid::regclass);
                    END IF;
                    UPDATE pg_class SET relchecks = hidden.checks WHERE oid = hidden.oid;
                END LOOP;
                UPDATE pg_constraint SET contype = 'c' WHERE contype = '~';
                UPDATE pg_type t SET typnotnull = true FROM @FLOCI@.domains d WHERE t.oid = d.oid;
            END
            $show$;
            CREATE FUNCTION @FLOCI@.prepare(restricted boolean) RETURNS void LANGUAGE plpgsql
            SET search_path = pg_catalog, pg_temp AS $prepare$
            DECLARE
                computed record;
                table_owner oid;
                member name;
                missing text;
            BEGIN
                -- What belongs to pg_database_owner is for the owner of the database.
                UPDATE @FLOCI@.tables t SET oid = to_regclass(name), referenced_oid = to_regclass(referenced),
                    owner = (SELECT CASE WHEN r.rolsuper THEN 10 ELSE r.oid END FROM pg_class c
                        JOIN pg_database d ON d.datname = current_database()
                        JOIN pg_roles r ON r.oid = CASE c.relowner WHEN 6171 THEN d.datdba ELSE c.relowner END
                        WHERE c.oid = to_regclass(name));
                SELECT t.name, f.oid::regprocedure AS function INTO computed FROM @FLOCI@.tables t
                    JOIN pg_attrdef a ON a.adrelid = t.oid
                    JOIN pg_depend d ON d.classid = 'pg_attrdef'::regclass AND d.objid = a.oid
                        AND d.refclassid = 'pg_proc'::regclass
                    JOIN @FLOCI@.functions f ON f.oid = d.refobjid
                    WHERE t.owner = 10 AND NOT @MASTER_IS_SUPERUSER@ LIMIT 1;
                IF FOUND THEN
                    RAISE EXCEPTION 'table % of the superuser computes a column with %', computed.name,
                        computed.function;
                END IF;
                IF to_regrole('@FLOCI@_caller') IS NULL THEN
                    CREATE ROLE @FLOCI@_caller;
                END IF;
                FOR missing IN SELECT p.oid::regprocedure FROM pg_proc p LEFT JOIN @FLOCI@.functions f ON f.oid = p.oid
                        JOIN pg_language l ON l.oid = COALESCE((f.former).prolang, p.prolang)
                        WHERE p.oid >= 16384 AND p.prokind IN ('f', 'p') AND l.lanpltrusted
                            AND NOT COALESCE((f.former).prosecdef, p.prosecdef)
                            AND NOT EXISTS (SELECT FROM pg_init_privs i
                                WHERE i.classoid = 'pg_proc'::regclass AND i.objoid = p.oid)
                            AND NOT has_function_privilege('@FLOCI@_caller', p.oid, 'EXECUTE') LOOP
                    EXECUTE format('GRANT EXECUTE ON ROUTINE %s TO @FLOCI@_caller', missing);
                END LOOP;
                FOR table_owner IN SELECT DISTINCT owner FROM @FLOCI@.tables WHERE owner <> 10 LOOP
                    member := '@FLOCI@_' || table_owner;
                    IF to_regrole(member) IS NULL THEN
                        EXECUTE format('CREATE ROLE %I NOLOGIN INHERIT', member);
                        EXECUTE format('GRANT %I TO %I' || CASE
                            WHEN current_setting('server_version_num')::int >= 160000
                            THEN ' WITH INHERIT TRUE, SET FALSE' ELSE '' END, pg_get_userbyid(table_owner), member);
                        EXECUTE format('GRANT @FLOCI@_caller TO %I', pg_get_userbyid(table_owner));
                        EXECUTE format('GRANT USAGE ON SCHEMA @FLOCI@ TO %I', member);
                    END IF;
                    FOR missing IN
                        SELECT format('CONNECT ON DATABASE %I', current_database())
                            WHERE NOT has_database_privilege(member, current_database(), 'CONNECT')
                        UNION ALL SELECT format('USAGE ON SCHEMA %I', nspname) FROM pg_namespace n
                            WHERE nspname !~ '^pg_' AND NOT has_schema_privilege(member, oid, 'USAGE')
                                AND (restricted OR EXISTS (SELECT FROM pg_class c JOIN @FLOCI@.tables t
                                    ON t.oid = c.oid WHERE c.relnamespace = n.oid AND t.owner = table_owner))
                        UNION ALL SELECT format('CREATE ON SCHEMA %I', nspname) FROM pg_namespace n
                            WHERE restricted AND NOT has_schema_privilege(member, oid, 'CREATE')
                                AND EXISTS (SELECT FROM pg_class c JOIN @FLOCI@.tables t ON t.oid = c.oid
                                    WHERE c.relnamespace = n.oid AND t.owner = table_owner)
                        UNION ALL SELECT format('CREATE ON TABLESPACE %I', spcname) FROM pg_tablespace
                            WHERE restricted AND spcname !~ '^pg_'
                                AND NOT has_tablespace_privilege(member, oid, 'CREATE')
                        UNION ALL SELECT DISTINCT format('INSERT ON %s', name) FROM @FLOCI@.tables
                            WHERE owner = table_owner AND NOT has_table_privilege(member, oid, 'INSERT')
                        UNION ALL SELECT DISTINCT format('REFERENCES ON %s', referenced) FROM @FLOCI@.tables
                            WHERE restricted AND owner = table_owner
                                AND NOT has_table_privilege(member, referenced_oid, 'REFERENCES')
                    LOOP
                        EXECUTE format('GRANT %s TO %I', missing, member);
                    END LOOP;
                END LOOP;
                IF to_regrole('@FLOCI@_reader') IS NOT NULL THEN
                    FOR missing IN SELECT quote_ident(nspname) FROM pg_namespace WHERE nspname !~ '^pg_' LOOP
                        EXECUTE format('GRANT USAGE ON SCHEMA %s TO @FLOCI@_reader', missing);
                        EXECUTE format('GRANT SELECT ON ALL TABLES IN SCHEMA %s TO @FLOCI@_reader', missing);
                        EXECUTE format('GRANT SELECT ON ALL SEQUENCES IN SCHEMA %s TO @FLOCI@_reader', missing);
                    END LOOP;
                END IF;
                DELETE FROM @FLOCI@.known;
                INSERT INTO @FLOCI@.known SELECT * FROM @FLOCI@.present;
            END
            $prepare$;
            CREATE FUNCTION @FLOCI@.turn(statement int, OUT role text, OUT turns boolean, OUT leaves boolean,
                OUT returns boolean, OUT discards boolean) LANGUAGE plpgsql SECURITY DEFINER
                SET search_path = pg_catalog, pg_temp AS $turn$
            DECLARE
                wanted @FLOCI@.tables;
                own boolean := session_user = current_user;
            BEGIN
                SELECT * INTO STRICT wanted FROM @FLOCI@.tables WHERE number = statement;
                IF wanted.oid IS DISTINCT FROM to_regclass(wanted.name)
                        OR wanted.referenced_oid IS DISTINCT FROM to_regclass(wanted.referenced)
                        OR NOT EXISTS (SELECT FROM @FLOCI@.known k
                            JOIN pg_class c ON c.oid = k.oid AND c.relowner = k.owner
                            WHERE k.catalog = 'pg_class'::regclass AND k.oid = wanted.oid) THEN
                    RAISE EXCEPTION 'table % of the dump is not there any more', wanted.name;
                END IF;
                role := '@FLOCI@_' || wanted.owner;
                returns := wanted.owner = 10 AND NOT own;
                leaves := wanted.owner <> 10 AND own;
                turns := returns OR wanted.owner <> 10 AND role <> session_user;
                discards := wanted.owner <> 10 OR @MASTER_IS_SUPERUSER@;
            END
            $turn$;
            CREATE FUNCTION @FLOCI@.open() RETURNS void LANGUAGE plpgsql
            SET search_path = pg_catalog, pg_temp AS $open$
            DECLARE
                member name;
            BEGIN
                PERFORM @FLOCI@.loud();
                FOR member IN SELECT rolname FROM pg_roles WHERE rolname ~ '^@FLOCI@_[0-9]+$' LOOP
                    EXECUTE format('ALTER ROLE %I LOGIN', member);
                END LOOP;
            END
            $open$;
            CREATE FUNCTION @FLOCI@.close() RETURNS void LANGUAGE plpgsql
            SET search_path = pg_catalog, pg_temp AS $close$
            DECLARE
                member name;
            BEGIN
                FOR member IN SELECT rolname FROM pg_roles WHERE rolname ~ '^@FLOCI@_[0-9]+$' LOOP
                    EXECUTE format('ALTER ROLE %I NOLOGIN', member);
                END LOOP;
            END
            $close$;
            CREATE FUNCTION @FLOCI@.closed() RETURNS void LANGUAGE plpgsql
            SET search_path = pg_catalog, pg_temp AS $closed$
            DECLARE
                changed record;
            BEGIN
                FOR i IN 1..600 LOOP
                    PERFORM pg_terminate_backend(pid) FROM pg_stat_activity WHERE starts_with(usename, '@FLOCI@_');
                    EXIT WHEN NOT FOUND;
                    PERFORM pg_sleep(0.05);
                    PERFORM pg_stat_clear_snapshot();
                    IF i = 600 THEN
                        RAISE EXCEPTION 'a connection of the restore does not end';
                    END IF;
                END LOOP;
                SELECT * INTO changed FROM (SELECT * FROM @FLOCI@.known EXCEPT SELECT * FROM @FLOCI@.present) c LIMIT 1;
                IF FOUND THEN
                    RAISE EXCEPTION '% of % is not what the dump has any more', changed.name, changed.catalog;
                END IF;
                PERFORM @FLOCI@.quiet();
            END
            $closed$;
            CREATE FUNCTION @FLOCI@.drop_roles() RETURNS void LANGUAGE plpgsql
            SET search_path = pg_catalog, pg_temp AS $drop$
            DECLARE
                member name;
            BEGIN
                FOR member IN SELECT rolname FROM pg_roles WHERE rolname ~ '^@FLOCI@_[0-9]+$' LOOP
                    EXECUTE format('REASSIGN OWNED BY %I TO %I', member,
                            pg_get_userbyid(substr(member, length('@FLOCI@_') + 1)::oid));
                    EXECUTE format('DROP OWNED BY %I', member);
                    EXECUTE format('DROP ROLE %I', member);
                END LOOP;
                IF to_regrole('@FLOCI@_caller') IS NOT NULL THEN
                    DROP OWNED BY @FLOCI@_caller;
                    DROP ROLE @FLOCI@_caller;
                END IF;
                IF to_regrole('@FLOCI@_reader') IS NOT NULL THEN
                    DROP OWNED BY @FLOCI@_reader;
                END IF;
            END
            $drop$;
            """;

    private PostgresRestoreSql() {
    }
}
