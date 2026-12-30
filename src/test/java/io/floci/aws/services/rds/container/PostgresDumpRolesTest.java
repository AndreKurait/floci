package io.floci.aws.services.rds.container;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

/** The role is "a" here, and "b" once it is renamed. */
class PostgresDumpRolesTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            CREATE ROLE a; | CREATE ROLE "b";
            ALTER ROLE a WITH NOSUPERUSER INHERIT LOGIN PASSWORD 'a'; | \
                ALTER ROLE "b" WITH NOSUPERUSER INHERIT LOGIN PASSWORD 'a';
            ALTER ROLE a SET search_path TO 'a', 'public'; | ALTER ROLE "b" SET search_path TO 'a', 'public';
            COMMENT ON ROLE "a" IS 'TO a;'; | COMMENT ON ROLE "b" IS 'TO a;';
            GRANT a TO c; | GRANT "b" TO c;
            GRANT c TO a WITH ADMIN OPTION; | GRANT c TO "b" WITH ADMIN OPTION;
            GRANT c TO a WITH ADMIN OPTION, INHERIT FALSE GRANTED BY a; | \
                GRANT c TO "b" WITH ADMIN OPTION, INHERIT FALSE;
            ALTER TABLE a.a OWNER TO a; | ALTER TABLE a.a OWNER TO "b";
            ALTER FUNCTION s."x OWNER TO a;"(a integer) OWNER TO a; | \
                ALTER FUNCTION s."x OWNER TO a;"(a integer) OWNER TO "b";
            GRANT SELECT(a),INSERT ON TABLE s.a TO a WITH GRANT OPTION; | \
                GRANT SELECT(a),INSERT ON TABLE s.a TO "b" WITH GRANT OPTION;
            REVOKE ALL ON SCHEMA a FROM a; | REVOKE ALL ON SCHEMA a FROM "b";
            ALTER DEFAULT PRIVILEGES FOR ROLE a IN SCHEMA a GRANT ALL ON TABLES TO a; | \
                ALTER DEFAULT PRIVILEGES FOR ROLE "b" IN SCHEMA a GRANT ALL ON TABLES TO "b";
            SET SESSION AUTHORIZATION a; | SET SESSION AUTHORIZATION "b";
            CREATE USER MAPPING FOR a SERVER a OPTIONS (user 'a'); | \
                CREATE USER MAPPING FOR "b" SERVER a OPTIONS (user 'a');
            CREATE POLICY a ON s.a FOR SELECT TO c, a, "a, a" USING ((a = 1)); | \
                CREATE POLICY a ON s.a FOR SELECT TO c, "b", "a, a" USING ((a = 1));
            CREATE POLICY a ON a AS RESTRICTIVE TO a WITH CHECK ((a = 'x TO a;')); | \
                CREATE POLICY a ON a AS RESTRICTIVE TO "b" WITH CHECK ((a = 'x TO a;'));
            """)
    void aRoleIsRenamedWhereItIsOne(String statement, String renamed) {
        assertEquals(renamed, PostgresDumpRoles.rename(statement, name -> name.equals("a") ? "b" : name));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', textBlock = """
            CREATE TABLE a.a (a integer);
            COMMENT ON TABLE a.a IS 'ALTER TABLE a OWNER TO a;';
            CREATE FUNCTION a.a() RETURNS void LANGUAGE sql AS $$ GRANT a TO a; $$;
            CREATE POLICY a ON s.a USING ((a = 1));
            GRANT ALL ON SCHEMA a TO PUBLIC;
            """)
    void whatNamesNoRoleStaysAsItIs(String statement) {
        assertEquals(statement, PostgresDumpRoles.rename(statement, name -> "b"));
        assertEquals(List.of(), PostgresDumpRoles.of(statement));
    }

    @Test
    void theNamesAreThoseTheServerKnows() {
        assertEquals(List.of("A \"b\"", "c"), PostgresDumpRoles.of("GRANT \"A \"\"b\"\"\" TO c;"));
        assertEquals(List.of("public"), PostgresDumpRoles.of("ALTER TABLE t OWNER TO \"public\";"));
        assertEquals("CREATE ROLE \"x\"\"; DROP ROLE y\";",
                PostgresDumpRoles.rename("CREATE ROLE a;", name -> "x\"; DROP ROLE y"));
    }
}
