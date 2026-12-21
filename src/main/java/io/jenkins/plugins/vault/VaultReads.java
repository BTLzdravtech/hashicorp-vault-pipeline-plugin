package io.jenkins.plugins.vault;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.datapipe.jenkins.vault.VaultAccessor;
import com.datapipe.jenkins.vault.configuration.GlobalVaultConfiguration;
import com.datapipe.jenkins.vault.configuration.VaultConfiguration;
import com.datapipe.jenkins.vault.credentials.VaultCredential;
import com.datapipe.jenkins.vault.exception.VaultPluginException;
import hudson.EnvVars;
import hudson.Util;
import hudson.model.Run;
import hudson.model.TaskListener;
import io.github.jopenlibs.vault.VaultConfig;
import io.github.jopenlibs.vault.json.JsonObject;
import io.github.jopenlibs.vault.response.LogicalResponse;
import org.jenkinsci.plugins.workflow.steps.StepContext;

/** Reading a Vault path, shared by the steps that read ({@code vault}, {@code vaultFile}). */
final class VaultReads {

    private VaultReads() {
    }

    /**
     * Reads {@code path} (macros already expanded). Empty step settings fall back to the
     * global Vault configuration; macros in them are expanded from {@code environment}.
     *
     * @param defaultEngineVersion the engine version when the step gives none; null for
     *                             the global configuration's
     */
    static LogicalResponse read(StepContext context, EnvVars environment, String path, String credentialsId,
                                String vaultUrl, String engineVersion, Integer defaultEngineVersion)
            throws Exception {
        Run<?, ?> run = context.get(Run.class);
        TaskListener listener = context.get(TaskListener.class);
        VaultConfiguration configuration = GlobalVaultConfiguration.get().getConfiguration();

        String resolvedCredentialsId = isEmpty(credentialsId)
                ? configuration.getVaultCredentialId()
                : Util.replaceMacro(credentialsId, environment);
        String resolvedUrl = isEmpty(vaultUrl)
                ? configuration.getVaultUrl()
                : Util.replaceMacro(vaultUrl, environment);
        int resolvedEngineVersion;
        if (!isEmpty(engineVersion)) {
            resolvedEngineVersion = Integer.parseInt(Util.replaceMacro(engineVersion, environment));
        } else if (defaultEngineVersion != null) {
            resolvedEngineVersion = defaultEngineVersion;
        } else {
            // never null: the Vault plugin sets 2 when the global configuration has none
            resolvedEngineVersion = configuration.getEngineVersion();
        }

        listener.getLogger().println(String.format(
                "using vault credentials \"%s\" and url \"%s\"", resolvedCredentialsId, resolvedUrl));

        // No credential found: VaultAccessor.init() then uses the driver's own token
        // lookup (the VAULT_TOKEN environment variable of the Jenkins controller).
        VaultCredential credential = CredentialsProvider.findCredentialById(
                resolvedCredentialsId, VaultCredential.class, run);

        VaultConfig config = configuration.getVaultConfig();
        config.address(resolvedUrl);
        VaultAccessor accessor = new VaultAccessor(config, credential);
        accessor.init();
        LogicalResponse response = accessor.read(path, resolvedEngineVersion);
        // The driver throws on 5xx, but returns a 4xx (e.g. 403 permission denied,
        // 404 not found) as if it worked, with no data.
        int status = response.getRestResponse().getStatus();
        if (status < 200 || status > 299) {
            throw new VaultPluginException(String.format("could not read from vault: HTTP %d%s at path: %s",
                    status, VaultJson.vaultErrors(response.getRestResponse().getBody()), path));
        }
        return response;
    }

    /** The response's data; fails if there is none (e.g. a deleted KV v2 version: 200 with "data": null). */
    static JsonObject data(LogicalResponse response, String path) throws VaultPluginException {
        JsonObject data = response.getDataObject();
        if (data == null) {
            throw new VaultPluginException(String.format("No data at Vault path '%s'", path));
        }
        return data;
    }

    static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }
}
