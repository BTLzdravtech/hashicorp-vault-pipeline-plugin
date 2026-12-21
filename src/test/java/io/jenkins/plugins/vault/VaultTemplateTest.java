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

    // ---------- indentation ----------

    @Test
    void stripsIndentedGroovyTemplate() {
        // As written in a Jenkinsfile: line break after the opening ''', indented, closing ''' indented.
        String template = "\n        [vault]\n        key = {{k}}\n        ";
        assertEquals("[vault]\nkey = {{k}}\n", VaultTemplate.stripIndent(template));
    }

    @Test
    void templateWithoutLeadingLineBreakKeepsItsFirstLine() {
        assertEquals("a\nb\n", VaultTemplate.stripIndent("  a\n  b\n"));
        assertEquals("a\nb", VaultTemplate.stripIndent("a\nb"));
    }

    @Test
    void blankLinesDoNotCountAndBecomeEmpty() {
        assertEquals("a\n\n\nb\n", VaultTemplate.stripIndent("\n    a\n\n  \n    b\n"));
    }

    @Test
    void relativeIndentationIsKept() {
        assertEquals("root:\n  child: {{v}}\n    deeper: x\n",
                VaultTemplate.stripIndent("\n    root:\n      child: {{v}}\n        deeper: x\n    "));
    }

    @Test
    void tabsAndSpacesAreComparedAsCharacters() {
        // Only the tab is shared; the extra spaces on the second line stay.
        assertEquals("a\n  b\n", VaultTemplate.stripIndent("\ta\n\t  b\n"));
        // A tab never matches a space: nothing is shared, nothing is removed.
        assertEquals("\ta\n  b\n", VaultTemplate.stripIndent("\ta\n  b\n"));
    }

    @Test
    void windowsLineBreaksAreKept() {
        assertEquals("a\r\n  b\r\n", VaultTemplate.stripIndent("\r\n    a\r\n      b\r\n    "));
    }

    @Test
    void flushLeftTemplateIsUnchanged() {
        String template = "[default]\nk = {{access_key}}\n";
        assertEquals(template, VaultTemplate.stripIndent(template));
    }

    @Test
    void onlyBlankLinesBecomeEmpty() {
        assertEquals("\n", VaultTemplate.stripIndent("  \n  \n"));
        assertEquals("", VaultTemplate.stripIndent(""));
    }

    @Test
    void indentationIsRemovedBeforeValuesAreFilledIn() throws Exception {
        JsonObject data = Json.parse("{\"pem\":\"-----BEGIN-----\\n  indented line\\n-----END-----\"}").asObject();
        assertEquals("key:\n-----BEGIN-----\n  indented line\n-----END-----\n",
                VaultTemplate.render("\n    key:\n    {{pem}}\n    ", data, "p"));
    }

    @Test
    void optionalLineIsDroppedFromIndentedTemplate() throws Exception {
        assertEquals("[vault]\nk = AK\n",
                render("\n    [vault]\n    k = {{access_key}}\n    t = {{?session_token}}\n    "));
    }

    @Test
    void errorNeverContainsValues() {
        VaultPluginException e = assertThrows(VaultPluginException.class,
                () -> render("{{access_key}} {{secret_key}} {{nope}}"));
        assertFalse(e.getMessage().contains("AK"));
        assertFalse(e.getMessage().contains("SK"));
    }
}
