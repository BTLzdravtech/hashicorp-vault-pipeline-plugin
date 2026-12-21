package io.jenkins.plugins.vault;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.datapipe.jenkins.vault.configuration.GlobalVaultConfiguration;
import com.datapipe.jenkins.vault.configuration.VaultConfiguration;
import com.datapipe.jenkins.vault.credentials.VaultTokenCredential;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import hudson.FilePath;
import hudson.model.Result;
import hudson.util.Secret;
import org.jenkinsci.plugins.workflow.actions.ArgumentsAction;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.graphanalysis.DepthFirstScanner;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.*;

@WithJenkins
class VaultFileStepTest {

    private static final String CREDENTIALS_ID = "test-vault-token";
    private static final String VAULT_TOKEN = "test-token";
    private static final String AWS = "{\"data\":{\"access_key\":\"AKIA-SECRET\",\"secret_key\":\"sk-SECRET\","
            + "\"security_token\":\"tok-SECRET\",\"ttl\":3600,\"tags\":[\"a\"]}}";

    @RegisterExtension
    static WireMockExtension vault = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    // Request the JenkinsRule once (see VaultReadStepTest).
    private JenkinsRule jenkins;

    @BeforeEach
    void setup(JenkinsRule jenkins) {
        this.jenkins = jenkins;
        VaultConfiguration config = new VaultConfiguration();
        config.setVaultUrl("http://localhost:" + vault.getPort());
        config.setVaultCredentialId(CREDENTIALS_ID);
        config.setEngineVersion(1);
        GlobalVaultConfiguration.get().setConfiguration(config);
        SystemCredentialsProvider.getInstance().getCredentials().add(new VaultTokenCredential(
                CredentialsScope.GLOBAL, CREDENTIALS_ID, "Test Token", Secret.fromString(VAULT_TOKEN)));
    }

    // ---------- what is written ----------

    @Test
    void writesOneKeyAsIs() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);

        Path file = runAndGetFile("key", "vaultFile(path: 'aws/sts/deploy', key: 'secret_key', file: 'out')", "out");

        assertEquals("sk-SECRET", read(file));
    }

    @Test
    void writesNonStringKeyAsJson() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);

        Path file = runAndGetFile("json-key", "vaultFile(path: 'aws/sts/deploy', key: 'tags', file: 'out')", "out");

        assertEquals("[\"a\"]", read(file));
    }

    @Test
    void decodesBase64Key() throws Exception {
        byte[] binary = {0, 1, 2, (byte) 0xff, '{', '\n'};
        String encoded = Base64.getMimeEncoder().encodeToString(binary);  // with line breaks, as Vault may send
        stub("/v1/gcp/static-account/deploy/key", "{\"data\":{\"private_key_data\":\"" + encoded.replace("\r\n", "\\n") + "\"}}");

        Path file = runAndGetFile("base64", "vaultFile(path: 'gcp/static-account/deploy/key',"
                + " key: 'private_key_data', decode: 'base64', file: 'key.json')", "key.json");

        assertArrayEquals(binary, Files.readAllBytes(file));
    }

    @Test
    void rendersTemplateWithAlternatives() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);

        Path file = runAndGetFile("template", "vaultFile(path: 'aws/sts/deploy', file: 'creds', template: '''"
                + "[default]\n"
                + "aws_access_key_id = {{access_key}}\n"
                + "aws_secret_access_key = {{ secret_key }}\n"
                + "aws_session_token = {{session_token|security_token}}\n"
                + "ttl = {{ttl}}\n''')", "creds");

        assertEquals("[default]\naws_access_key_id = AKIA-SECRET\naws_secret_access_key = sk-SECRET\n"
                + "aws_session_token = tok-SECRET\nttl = 3600\n", read(file));
    }

    @Test
    void optionalTemplateLineIsLeftOutForIamUserWithoutToken() throws Exception {
        stub("/v1/aws/creds/iam-user", "{\"data\":{\"access_key\":\"AKIA-SECRET\",\"secret_key\":\"sk-SECRET\"}}");

        Path file = runAndGetFile("template-optional", "vaultFile(path: 'aws/creds/iam-user', file: 'creds', template: '''"
                + "[default]\n"
                + "aws_access_key_id = {{access_key}}\n"
                + "aws_secret_access_key = {{secret_key}}\n"
                + "aws_session_token = {{?session_token|security_token}}\n''')", "creds");

        assertEquals("[default]\naws_access_key_id = AKIA-SECRET\naws_secret_access_key = sk-SECRET\n", read(file));
    }

    @Test
    void indentedGroovyTemplateIsWrittenWithoutIndentation() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);

        // A Jenkinsfile with the template indented inside node {}, as people write it.
        Path file = runAndGetFile("template-indented", String.join("\n",
                "    vaultFile path: 'aws/sts/deploy', file: 'creds', template: '''",
                "        [vault]",
                "        aws_access_key_id = {{access_key}}",
                "        aws_session_token = {{?session_token|security_token}}",
                "        '''"), "creds");

        assertEquals("[vault]\naws_access_key_id = AKIA-SECRET\naws_session_token = tok-SECRET\n", read(file));
    }

    @Test
    void writesWholeReadAsJsonWithoutKeyOrTemplate() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);

        Path file = runAndGetFile("whole", "vaultFile(path: 'aws/sts/deploy', file: 'all.json')", "all.json");

        assertEquals("{\"access_key\":\"AKIA-SECRET\",\"secret_key\":\"sk-SECRET\",\"security_token\":\"tok-SECRET\","
                + "\"ttl\":3600,\"tags\":[\"a\"]}", read(file));
    }

    @Test
    void readsKv2SecretWithEngineVersion2() throws Exception {
        stub("/v1/secret/data/app", "{\"data\":{\"data\":{\"password\":\"p-SECRET\"},\"metadata\":{}}}");

        Path file = runAndGetFile("kv2",
                "vaultFile(path: 'secret/app', key: 'password', engineVersion: '2', file: 'pw')", "pw");

        assertEquals("p-SECRET", read(file));
    }

    // ---------- the file ----------

    @Test
    void createsFileOwnerOnlyByDefault() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);

        Path file = runAndGetFile("mode-default", "vaultFile(path: 'aws/sts/deploy', key: 'secret_key', file: 'out')", "out");

        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    }

    @Test
    void appliesGivenMode() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);

        Path file = runAndGetFile("mode-640",
                "vaultFile(path: 'aws/sts/deploy', key: 'secret_key', file: 'out', mode: '0640')", "out");

        assertEquals("rw-r-----", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    }

    @Test
    void replacesExistingFileAndItsPermissions() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);
        WorkflowJob job = job("existing", "vaultFile(path: 'aws/sts/deploy', key: 'secret_key', file: 'out')");
        Path file = workspace(job).resolve("out");
        Files.createDirectories(file.getParent());
        Files.writeString(file, "old content that is longer than the secret");
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-rw-rw-"));

        jenkins.buildAndAssertSuccess(job);

        assertEquals("sk-SECRET", read(file));
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
    }

    @Test
    void replacesSymlinkInsteadOfFollowingIt() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);
        WorkflowJob job = job("symlink", "vaultFile(path: 'aws/sts/deploy', key: 'secret_key', file: 'out')");
        Path ws = workspace(job);
        Files.createDirectories(ws);
        Path elsewhere = Files.writeString(ws.resolveSibling("elsewhere"), "untouched");
        Files.createSymbolicLink(ws.resolve("out"), elsewhere);

        jenkins.buildAndAssertSuccess(job);

        assertFalse(Files.isSymbolicLink(ws.resolve("out")));
        assertEquals("sk-SECRET", read(ws.resolve("out")));
        assertEquals("untouched", read(elsewhere));
    }

    @Test
    void createsMissingFoldersAndLeavesNoTemporaryFile() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);

        Path file = runAndGetFile("folders",
                "vaultFile(path: 'aws/sts/deploy', key: 'secret_key', file: 'a/b/out')", "a/b/out");

        assertEquals("sk-SECRET", read(file));
        try (var listing = Files.list(file.getParent())) {
            assertEquals(1, listing.count(), "only the target file should remain");
        }
    }

    @Test
    void writesToAbsolutePath(@org.junit.jupiter.api.io.TempDir Path dir) throws Exception {
        stub("/v1/aws/sts/deploy", AWS);
        Path file = dir.resolve("abs-out");

        WorkflowRun run = jenkins.buildAndAssertSuccess(job("absolute",
                "vaultFile(path: 'aws/sts/deploy', key: 'secret_key', file: '" + file + "')"));

        assertEquals("sk-SECRET", read(file));
        jenkins.assertLogContains("vaultFile: wrote Vault path \"aws/sts/deploy\" to \"" + file + "\"", run);
    }

    @Test
    void expandsMacrosInPathAndFile() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);

        Path file = runAndGetFile("macros", "withEnv(['ROLE=deploy', 'OUT=x.txt']) {\n"
                + "  vaultFile(path: 'aws/sts/${ROLE}', key: 'secret_key', file: '${OUT}')\n}", "x.txt");

        assertEquals("sk-SECRET", read(file));
    }

    // ---------- failures ----------

    @Test
    void missingKeyFailsWithoutValues() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);

        WorkflowRun run = runFailing("missing-key", "vaultFile(path: 'aws/sts/deploy', key: 'nope', file: 'out')");

        jenkins.assertLogContains("Key 'nope' not found at Vault path 'aws/sts/deploy'", run);
        assertNoSecretIn(run);
    }

    @Test
    void missingTemplateFieldsFailNamingAllOfThem() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);

        WorkflowRun run = runFailing("missing-field", "vaultFile(path: 'aws/sts/deploy', file: 'out',"
                + " template: '{{access_key}} {{nope}} {{a|b}}')");

        jenkins.assertLogContains("Template field(s) [nope, a|b] not found at Vault path 'aws/sts/deploy'", run);
        assertNoSecretIn(run);
        assertFalse(Files.exists(workspace(jenkins.jenkins.getItemByFullName("missing-field", WorkflowJob.class)).resolve("out")));
    }

    @Test
    void invalidBase64FailsWithoutValues() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);

        WorkflowRun run = runFailing("bad-base64",
                "vaultFile(path: 'aws/sts/deploy', key: 'access_key', decode: 'base64', file: 'out')");

        jenkins.assertLogContains("Key 'access_key' at Vault path 'aws/sts/deploy' is not valid base64", run);
        assertNoSecretIn(run);
    }

    @Test
    void vaultErrorIsReported() throws Exception {
        vault.stubFor(get(anyUrl()).willReturn(aResponse().withStatus(403)
                .withBody("{\"errors\":[\"permission denied\"]}")));

        WorkflowRun run = runFailing("denied", "vaultFile(path: 'aws/sts/deploy', key: 'k', file: 'out')");

        jenkins.assertLogContains("HTTP 403 (permission denied) at path: aws/sts/deploy", run);
    }

    @Test
    void rejectsInvalidParameters() throws Exception {
        assertInvalid("no-path", "vaultFile(file: 'out')", "vaultFile: path is required");
        assertInvalid("no-file", "vaultFile(path: 'p')", "vaultFile: file is required");
        assertInvalid("both", "vaultFile(path: 'p', file: 'out', key: 'k', template: 't')",
                "vaultFile: give key or template, not both");
        assertInvalid("decode-no-key", "vaultFile(path: 'p', file: 'out', decode: 'base64')",
                "vaultFile: decode needs key");
        assertInvalid("bad-decode", "vaultFile(path: 'p', file: 'out', key: 'k', decode: 'hex')",
                "vaultFile: decode must be 'base64'");
        assertInvalid("bad-mode", "vaultFile(path: 'p', file: 'out', mode: '999')",
                "vaultFile: mode must be octal permissions such as '600'");
        vault.verify(0, getRequestedFor(anyUrl()));
    }

    // ---------- secrecy ----------

    @Test
    void valuesAppearNeitherInLogNorInStepArguments() throws Exception {
        stub("/v1/aws/sts/deploy", AWS);

        WorkflowRun run = jenkins.buildAndAssertSuccess(job("secrecy",
                "vaultFile(path: 'aws/sts/deploy', file: 'creds', template: 'k={{access_key}} s={{secret_key}}')"));

        assertNoSecretIn(run);
    }

    @Test
    void followsGlobalEngineVersion() throws Exception {
        GlobalVaultConfiguration.get().getConfiguration().setEngineVersion(2);
        stub("/v1/secret/data/app", "{\"data\":{\"data\":{\"password\":\"p-SECRET\"},\"metadata\":{}}}");

        Path file = runAndGetFile("engine-global", "vaultFile(path: 'secret/app', key: 'password', file: 'pw')", "pw");

        assertEquals("p-SECRET", read(file));
    }

    @Test
    void engineVersion1ReadsPathAsGivenWhenGlobalIs2() throws Exception {
        GlobalVaultConfiguration.get().getConfiguration().setEngineVersion(2);
        stub("/v1/aws/sts/deploy", AWS);

        runAndGetFile("engine-1", "vaultFile(path: 'aws/sts/deploy', key: 'secret_key', engineVersion: '1', file: 'out')", "out");

        vault.verify(getRequestedFor(urlEqualTo("/v1/aws/sts/deploy")));
    }

    // ---------- helpers ----------

    private void stub(String url, String body) {
        vault.stubFor(get(urlEqualTo(url)).withHeader("X-Vault-Token", equalTo(VAULT_TOKEN)).willReturn(okJson(body)));
    }

    private WorkflowJob job(String name, String steps) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, name);
        job.setDefinition(new CpsFlowDefinition("node {\n" + steps + "\n}", true));
        return job;
    }

    private Path workspace(WorkflowJob job) {
        FilePath ws = jenkins.jenkins.getWorkspaceFor(job);
        return Path.of(ws.getRemote());
    }

    private Path runAndGetFile(String name, String steps, String relative) throws Exception {
        WorkflowJob job = job(name, steps);
        jenkins.buildAndAssertSuccess(job);
        return workspace(job).resolve(relative);
    }

    private WorkflowRun runFailing(String name, String steps) throws Exception {
        return jenkins.assertBuildStatus(Result.FAILURE, job(name, steps).scheduleBuild2(0));
    }

    private void assertInvalid(String name, String steps, String message) throws Exception {
        jenkins.assertLogContains(message, runFailing(name, steps));
    }

    private static String read(Path file) throws Exception {
        return Files.readString(file, StandardCharsets.UTF_8);
    }

    /** No secret value in the console log or in any step's recorded arguments. */
    private void assertNoSecretIn(WorkflowRun run) throws Exception {
        String log = run.getLog();
        StringBuilder arguments = new StringBuilder();
        for (FlowNode node : new DepthFirstScanner().allNodes(run.getExecution())) {
            ArgumentsAction action = node.getAction(ArgumentsAction.class);
            if (action != null) {
                arguments.append(action.getArguments()).append('\n');
            }
        }
        for (String secret : new String[] {"AKIA-SECRET", "sk-SECRET", "tok-SECRET"}) {
            assertFalse(log.contains(secret), "log contains " + secret);
            assertFalse(arguments.toString().contains(secret), "step arguments contain " + secret);
        }
        assertTrue(arguments.toString().contains("aws/sts/deploy"), "arguments were recorded: " + arguments);
    }
}
