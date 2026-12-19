package io.jenkins.plugins.vault;

import com.cloudbees.plugins.credentials.CredentialsScope;
import com.cloudbees.plugins.credentials.SystemCredentialsProvider;
import com.datapipe.jenkins.vault.configuration.GlobalVaultConfiguration;
import com.datapipe.jenkins.vault.configuration.VaultConfiguration;
import com.datapipe.jenkins.vault.credentials.VaultTokenCredential;
import com.github.tomakehurst.wiremock.junit5.WireMockExtension;
import hudson.model.Result;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.util.Secret;
import org.jenkinsci.plugins.workflow.cps.CpsFlowDefinition;
import org.jenkinsci.plugins.workflow.job.WorkflowJob;
import org.jenkinsci.plugins.workflow.job.WorkflowRun;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.jvnet.hudson.test.JenkinsRule;
import org.jvnet.hudson.test.junit.jupiter.WithJenkins;

import java.util.Set;

import static com.github.tomakehurst.wiremock.client.WireMock.*;
import static com.github.tomakehurst.wiremock.core.WireMockConfiguration.wireMockConfig;
import static org.junit.jupiter.api.Assertions.*;

@WithJenkins
class VaultReadStepTest {

    private static final String CREDENTIALS_ID = "test-vault-token";
    private static final String VAULT_TOKEN = "test-token";

    @RegisterExtension
    static WireMockExtension vault = WireMockExtension.newInstance()
            .options(wireMockConfig().dynamicPort())
            .build();

    // JenkinsExtension.resolveParameter calls before() on every call, so request the
    // JenkinsRule exactly once (in @BeforeEach) and reuse it via this field.
    private JenkinsRule jenkins;

    @BeforeEach
    void setup(JenkinsRule jenkins) {
        this.jenkins = jenkins;

        // Production code always calls GlobalVaultConfiguration.get().getConfiguration()
        // even when step provides its own URL, so we must seed it.
        VaultConfiguration config = new VaultConfiguration();
        config.setVaultUrl("http://localhost:" + vault.getPort());
        GlobalVaultConfiguration.get().setConfiguration(config);

        VaultTokenCredential credential = new VaultTokenCredential(
                CredentialsScope.GLOBAL, CREDENTIALS_ID, "Test Token",
                Secret.fromString(VAULT_TOKEN));
        SystemCredentialsProvider.getInstance().getCredentials().add(credential);
    }

    // ---------- tests ----------

    @Test
    void descriptorFunctionNameIsVault() {
        assertEquals("vault", new VaultReadStep.DescriptorImpl().getFunctionName());
    }

    @Test
    void descriptorRequiresRunAndTaskListener() {
        Set<? extends Class<?>> context = new VaultReadStep.DescriptorImpl().getRequiredContext();
        assertTrue(context.contains(Run.class));
        assertTrue(context.contains(TaskListener.class));
        assertEquals(2, context.size());
    }

    @Test
    void readsSecretFromVaultKV1() throws Exception {
        stubKv1("secret/myapp", "password", "s3cr3t");

        WorkflowRun run = runPipeline("test-kv1",
                assignToDescription(vaultStep("secret/myapp", "password", "1")));

        assertEquals("s3cr3t", run.getDescription());
    }

    @Test
    void readsSecretFromVaultKV2() throws Exception {
        stubKv2("secret/myapp", "password", "s3cr3t");

        WorkflowRun run = runPipeline("test-kv2",
                assignToDescription(vaultStep("secret/myapp", "password", "2")));

        assertEquals("s3cr3t", run.getDescription());
    }

    @Test
    void usesGlobalVaultUrlWhenStepUrlOmitted() throws Exception {
        stubKv1("secret/global", "token", "globalval");

        WorkflowRun run = runPipeline("test-global",
                assignToDescription(vaultStepNoUrl("secret/global", "token", "1")));

        assertEquals("globalval", run.getDescription());
    }

    @Test
    void expandsMacrosInPath() throws Exception {
        stubKv1("myapp/config", "key", "macrovalue");

        WorkflowRun run = runPipeline("test-macros",
                "withEnv(['APP=myapp']) {\n"
                        + "  " + assignToDescription(vaultStep("${APP}/config", "key", "1")) + "\n"
                        + "}");

        assertEquals("macrovalue", run.getDescription());
    }

    @Test
    void failsWhenVaultReturns403() throws Exception {
        vault.stubFor(any(anyUrl())
                .willReturn(aResponse().withStatus(403)
                        .withBody("{\"errors\":[\"permission denied\"]}")));

        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "test-403");
        job.setDefinition(new CpsFlowDefinition(
                vaultStep("secret/forbidden", "key", "1"), true));

        WorkflowRun run = jenkins.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0));
        jenkins.assertLogContains("HTTP 403 (permission denied) at path: secret/forbidden", run);
    }

    @Test
    void failsWithStatusWhenPathNotFound() throws Exception {
        vault.stubFor(any(anyUrl()).willReturn(aResponse().withStatus(404).withBody("{\"errors\":[]}")));

        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "test-404");
        job.setDefinition(new CpsFlowDefinition(vaultStep("secret/missing", "key", "1"), true));

        WorkflowRun run = jenkins.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0));
        jenkins.assertLogContains("HTTP 404 at path: secret/missing", run);
    }

    @Test
    void logLineEndsWithNewline() throws Exception {
        stubKv1("secret/myapp", "password", "s3cr3t");

        WorkflowRun run = runPipeline("test-log-newline",
                vaultStep("secret/myapp", "password", "1") + "\necho 'NEXT-LINE'");

        String expected = String.format(
                "using vault credentials \"%s\" and url \"http://localhost:%d\"",
                CREDENTIALS_ID, vault.getPort());
        assertTrue(run.getLog().lines().anyMatch(expected::equals),
                "log line should stand alone: " + run.getLog());
    }

    @Test
    void defaultsToKv2WhenGlobalEngineVersionUnset() throws Exception {
        stubKv2("secret/myapp", "password", "s3cr3t");

        WorkflowRun run = runPipeline("test-default-kv2", assignToDescription(String.format(
                "vault(path: 'secret/myapp', key: 'password', credentialsId: '%s')", CREDENTIALS_ID)));

        assertEquals("s3cr3t", run.getDescription());
    }

    @Test
    void usesGlobalEngineVersionWhenSet() throws Exception {
        GlobalVaultConfiguration.get().getConfiguration().setEngineVersion(1);
        stubKv1("secret/myapp", "password", "s3cr3t");

        WorkflowRun run = runPipeline("test-global-kv1", assignToDescription(String.format(
                "vault(path: 'secret/myapp', key: 'password', credentialsId: '%s')", CREDENTIALS_ID)));

        assertEquals("s3cr3t", run.getDescription());
    }

    @Test
    void readsWithoutJenkinsCredentialWhenCredentialsUnknown() throws Exception {
        stubKv1("secret/myapp", "password", "s3cr3t");

        WorkflowRun run = runPipeline("test-no-creds", assignToDescription(
                "vault(path: 'secret/myapp', key: 'password', engineVersion: '1', credentialsId: 'missing')"));

        // The driver's own token lookup (VAULT_TOKEN) is used instead of a Jenkins credential.
        assertEquals("s3cr3t", run.getDescription());
        vault.verify(0, getRequestedFor(anyUrl()).withHeader("X-Vault-Token", equalTo(VAULT_TOKEN)));
    }

    @Test
    void readsWithoutJenkinsCredentialFromExplicitGlobalUrl() throws Exception {
        stubKv1("secret/myapp", "password", "s3cr3t");

        WorkflowRun run = runPipeline("test-no-creds-global-url", assignToDescription(String.format(
                "vault(path: 'secret/myapp', key: 'password', engineVersion: '1', credentialsId: 'missing',"
                        + " vaultUrl: 'http://localhost:%d/')", vault.getPort())));

        assertEquals("s3cr3t", run.getDescription());
    }

    // ---------- whole path (no key) ----------

    @Test
    void returnsAllFieldsOfKv1PathWithTheirTypes() throws Exception {
        vault.stubFor(get(urlEqualTo("/v1/secret/myapp"))
                .withHeader("X-Vault-Token", equalTo(VAULT_TOKEN))
                .willReturn(okJson("{\"data\":{\"username\":\"admin\",\"password\":\"s3cr3t\","
                        + "\"port\":5432,\"tls\":true,\"tags\":[\"a\",\"b\"],\"opts\":{\"x\":\"y\"}}}")));

        WorkflowRun run = runPipeline("whole-kv1",
                "def m = " + wholePath("secret/myapp", "1") + "\n"
                        + "currentBuild.description = \"${m.size()}|${m.username}|${m.password}|"
                        + "${m.port + 1}|${m.tls == true}|${m.tags[1]}|${m.opts.x}\"");

        assertEquals("6|admin|s3cr3t|5433|true|b|y", run.getDescription());
    }

    @Test
    void returnsKv2SecretFieldsWithoutMetadata() throws Exception {
        vault.stubFor(get(urlEqualTo("/v1/secret/data/myapp"))
                .willReturn(okJson("{\"data\":{\"data\":{\"username\":\"admin\",\"password\":\"s3cr3t\"},"
                        + "\"metadata\":{\"version\":3}}}")));

        WorkflowRun run = runPipeline("whole-kv2",
                "def m = " + wholePath("secret/myapp", "2") + "\n"
                        + "currentBuild.description = \"${m.size()}|${m.username}|${m.password}|${m.containsKey('metadata')}\"");

        assertEquals("2|admin|s3cr3t|false", run.getDescription());
    }

    @Test
    void wholePathExpandsMacros() throws Exception {
        vault.stubFor(get(urlEqualTo("/v1/myapp/config")).willReturn(okJson("{\"data\":{\"k\":\"v\"}}")));

        WorkflowRun run = runPipeline("whole-macros",
                "withEnv(['APP=myapp', 'VER=1']) {\n"
                        + "  currentBuild.description = " + wholePath("${APP}/config", "${VER}") + ".k\n"
                        + "}");

        assertEquals("v", run.getDescription());
    }

    @Test
    void emptyKeyReturnsWholePath() throws Exception {
        vault.stubFor(get(urlEqualTo("/v1/secret/myapp")).willReturn(okJson("{\"data\":{\"k\":\"v\"}}")));

        WorkflowRun run = runPipeline("whole-empty-key", assignToDescription(
                vaultStep("secret/myapp", "", "1") + ".k"));

        assertEquals("v", run.getDescription());
    }

    @Test
    void returnsEmptyMapForPathWithNoFields() throws Exception {
        vault.stubFor(get(urlEqualTo("/v1/secret/empty")).willReturn(okJson("{\"data\":{}}")));

        WorkflowRun run = runPipeline("whole-no-fields",
                "currentBuild.description = \"${" + wholePath("secret/empty", "1") + ".isEmpty()}\"");

        assertEquals("true", run.getDescription());
    }

    @Test
    void wholePathFailsForDeletedKv2Version() throws Exception {
        vault.stubFor(get(urlEqualTo("/v1/secret/data/gone"))
                .willReturn(okJson("{\"data\":{\"data\":null,\"metadata\":{\"deletion_time\":\"2026-01-01T00:00:00Z\"}}}")));

        WorkflowRun run = runFailing("whole-deleted", wholePath("secret/gone", "2"));
        jenkins.assertLogContains("No data at Vault path 'secret/gone'", run);
    }

    @Test
    void wholePathFailsWithVaultError() throws Exception {
        vault.stubFor(get(anyUrl()).willReturn(aResponse().withStatus(403)
                .withBody("{\"errors\":[\"permission denied\"]}")));

        WorkflowRun run = runFailing("whole-denied", wholePath("secret/myapp", "1"));
        jenkins.assertLogContains("HTTP 403 (permission denied) at path: secret/myapp", run);
    }

    @Test
    void failsWithoutPath() throws Exception {
        WorkflowRun run = runFailing("no-path",
                "vault(engineVersion: '1', credentialsId: '" + CREDENTIALS_ID + "')");
        jenkins.assertLogContains("vault: path is required", run);
    }

    @Test
    void doesNotLogTheValues() throws Exception {
        vault.stubFor(get(urlEqualTo("/v1/secret/myapp"))
                .willReturn(okJson("{\"data\":{\"password\":\"s3cr3t-value\"}}")));

        WorkflowRun run = runPipeline("no-log", wholePath("secret/myapp", "1"));
        jenkins.assertLogNotContains("s3cr3t-value", run);
    }

    @Test
    void abortsPromptlyWhileVaultIsSlow() throws Exception {
        vault.stubFor(get(anyUrl()).willReturn(okJson("{\"data\":{\"k\":\"v\"}}").withFixedDelay(15_000)));

        WorkflowJob job = jenkins.createProject(WorkflowJob.class, "slow");
        job.setDefinition(new CpsFlowDefinition(wholePath("secret/slow", "1"), true));
        WorkflowRun run = job.scheduleBuild2(0).waitForStart();
        jenkins.waitForMessage("using vault credentials", run);

        long start = System.nanoTime();
        run.doStop();
        jenkins.assertBuildStatus(Result.ABORTED, jenkins.waitForCompletion(run));
        long seconds = (System.nanoTime() - start) / 1_000_000_000L;
        assertTrue(seconds < 10, "abort took " + seconds + " s");
    }

    // ---------- helpers ----------

    /** A {@code vault(...)} call without key, which returns the whole path as a map. */
    private String wholePath(String path, String engineVersion) {
        return String.format("vault(path: '%s', engineVersion: '%s', credentialsId: '%s')",
                path, engineVersion, CREDENTIALS_ID);
    }

    private WorkflowRun runFailing(String jobName, String script) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, jobName);
        job.setDefinition(new CpsFlowDefinition(script, true));
        return jenkins.assertBuildStatus(Result.FAILURE, job.scheduleBuild2(0));
    }

    /** Stub a KV v1 Vault read: {@code GET /v1/<path>} returning {@code {key: value}}. */
    private void stubKv1(String path, String key, String value) {
        vault.stubFor(get(urlEqualTo("/v1/" + path))
                .willReturn(okJson(String.format(
                        "{\"request_id\":\"t\",\"data\":{\"%s\":\"%s\"}}",
                        key, value))));
    }

    /** Stub a KV v2 Vault read: {@code GET /v1/<mount>/data/<rest>} with nested data wrapper. */
    private void stubKv2(String path, String key, String value) {
        int sep = path.indexOf('/');
        String urlPath = "/v1/" + path.substring(0, sep) + "/data/" + path.substring(sep + 1);
        vault.stubFor(get(urlEqualTo(urlPath))
                .willReturn(okJson(String.format(
                        "{\"request_id\":\"t\",\"data\":{\"data\":{\"%s\":\"%s\"},\"metadata\":{}}}",
                        key, value))));
    }

    /** A {@code vault(...)} step call with the test vault URL + credentials. */
    private String vaultStep(String path, String key, String engineVersion) {
        return String.format(
                "vault(path: '%s', key: '%s',"
                        + " vaultUrl: 'http://localhost:%d',"
                        + " credentialsId: '%s', engineVersion: '%s')",
                path, key, vault.getPort(), CREDENTIALS_ID, engineVersion);
    }

    /** A {@code vault(...)} step call that omits vaultUrl (forces fallback to global config). */
    private String vaultStepNoUrl(String path, String key, String engineVersion) {
        return String.format(
                "vault(path: '%s', key: '%s',"
                        + " credentialsId: '%s', engineVersion: '%s')",
                path, key, CREDENTIALS_ID, engineVersion);
    }

    /** Create a pipeline job with the given script and run it, expecting success. */
    private WorkflowRun runPipeline(String jobName, String script) throws Exception {
        WorkflowJob job = jenkins.createProject(WorkflowJob.class, jobName);
        job.setDefinition(new CpsFlowDefinition(script, true));
        return jenkins.buildAndAssertSuccess(job);
    }

    /** Assignments to currentBuild.description bypass the console log filter — useful for
     *  asserting the exact value returned by vault() without fighting secret masking. */
    private String assignToDescription(String stepExpression) {
        return "currentBuild.description = " + stepExpression;
    }
}
