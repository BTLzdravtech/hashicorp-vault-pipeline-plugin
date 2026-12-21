package io.jenkins.plugins.vault;

import com.datapipe.jenkins.vault.exception.VaultPluginException;
import io.github.jopenlibs.vault.json.Json;
import io.github.jopenlibs.vault.json.JsonObject;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.*;

class VaultTemplateTest {

    private static final JsonObject DATA = Json.parse(
            "{\"access_key\":\"AK\",\"secret_key\":\"SK\",\"security_token\":\"TOK\",\"ttl\":3600,\"none\":null}")
            .asObject();

    private static String render(String template) throws VaultPluginException {
        return VaultTemplate.render(template, DATA, "aws/sts/deploy");
    }

    @Test
    void replacesFieldsAndAlternatives() throws Exception {
        assertEquals("k=AK s=SK t=TOK ttl=3600", render("k={{access_key}} s={{ secret_key }} t={{session_token|security_token}} ttl={{ttl}}"));
    }

    @Test
    void optionalFieldThatExistsKeepsItsLine() throws Exception {
        assertEquals("a\nk=AK\nb\n", render("a\nk={{?access_key}}\nb\n"));
    }

    @Test
    void optionalFieldThatIsMissingDropsItsLine() throws Exception {
        assertEquals("a\nb\n", render("a\nt={{?session_token}}\nb\n"));
    }

    @Test
    void nullFieldCountsAsMissing() throws Exception {
        assertEquals("a\n", render("a\nn={{?none}}\n"));
    }

    @Test
    void optionalAlternativesUseTheFirstThatExists() throws Exception {
        assertEquals("t=TOK\n", render("t={{?session_token|security_token}}\n"));
        assertEquals("", render("t={{? session_token | other }}\n"));
    }

    @Test
    void droppingTheLastLineWithoutLineBreak() throws Exception {
        assertEquals("a\n", render("a\nt={{?session_token}}"));
    }

    @Test
    void keepsWindowsLineBreaks() throws Exception {
        assertEquals("a\r\nb\r\n", render("a\r\nt={{?session_token}}\r\nb\r\n"));
    }

    @Test
    void oneMissingOptionalFieldDropsTheWholeLine() throws Exception {
        assertEquals("", render("k={{access_key}} t={{?session_token}}\n"));
    }

    @Test
    void requiredFieldsFailEvenOnADroppedLine() {
        VaultPluginException e = assertThrows(VaultPluginException.class,
                () -> render("x={{?session_token}} y={{nope}}\nz={{other|alt}}\n"));
        assertEquals("Template field(s) [nope, other|alt] not found at Vault path 'aws/sts/deploy'", e.getMessage());
    }

    @Test
    void errorNeverContainsValues() {
        VaultPluginException e = assertThrows(VaultPluginException.class,
                () -> render("{{access_key}} {{secret_key}} {{nope}}"));
        assertFalse(e.getMessage().contains("AK"));
        assertFalse(e.getMessage().contains("SK"));
    }
}
