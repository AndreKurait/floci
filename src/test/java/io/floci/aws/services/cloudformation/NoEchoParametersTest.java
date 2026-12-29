package io.floci.aws.services.cloudformation;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class NoEchoParametersTest {

    private static final Map<String, String> VALUES = Map.of("Password", "hunter2", "Name", "db");
    private static final Map<String, String> MASKED = Map.of("Password", "****", "Name", "db");

    @ParameterizedTest
    @ValueSource(strings = {
            "{'Parameters':{'Password':{'Type':'String','NoEcho':true},'Name':{'Type':'String'}}}",
            "{'Parameters':{'Password':{'Type':'String','NoEcho':'true'},'Name':{'NoEcho':'false'}}}",
            "{'Parameters':{'Password':{'Type':'String','NoEcho':'True'},'Name':{'NoEcho':false}}}",
            "{'Parameters':{'Password':{'Type':'String','No\\u0045cho':true},'Name':{'Type':'String'}}}"})
    void aParameterDeclaredWithNoEchoIsMasked(String template) {
        assertEquals(MASKED, NoEchoParameters.masked(VALUES, template.replace('\'', '"')));
    }

    @Test
    void aYamlTemplateIsReadWithItsShortForms() {
        assertEquals(MASKED, NoEchoParameters.masked(VALUES, """
                Parameters:
                  Password: {Type: String, NoEcho: true}
                  Name: {Type: String}
                Resources:
                  Param: {Type: AWS::SSM::Parameter, Properties: {Type: String, Value: !Ref Password}}
                """));
    }

    @Test
    void withoutNoEchoTheValuesAreTold() {
        assertEquals(VALUES, NoEchoParameters.masked(VALUES,
                "{\"Parameters\":{\"Password\":{\"Type\":\"String\"},\"Name\":{\"Type\":\"String\"}}}"));
        assertEquals(VALUES, NoEchoParameters.masked(VALUES, null, null));
        assertEquals(Map.of(), NoEchoParameters.masked(null, "{}"));
    }

    /** While an update runs or is not undone, a value can be that of the template before. */
    @Test
    void anyOfTheTemplatesOfAStackMasks() {
        assertEquals(MASKED, NoEchoParameters.masked(VALUES, "{\"Parameters\":{\"Password\":{\"Type\":\"String\"}}}",
                null, "{\"Parameters\":{\"Password\":{\"Type\":\"String\",\"NoEcho\":true}}}"));
    }

    @Test
    void aTemplateThatCannotBeReadMasksThemAll() {
        assertEquals(Map.of("Password", "****", "Name", "****"),
                NoEchoParameters.masked(VALUES, "{\"Parameters\":{\"Password\":{\"NoEcho\":true}"));
    }
}
