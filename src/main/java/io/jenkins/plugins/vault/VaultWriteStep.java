package io.jenkins.plugins.vault;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.datapipe.jenkins.vault.configuration.GlobalVaultConfiguration;
import com.datapipe.jenkins.vault.configuration.VaultConfiguration;
import com.datapipe.jenkins.vault.credentials.VaultCredential;
import com.datapipe.jenkins.vault.exception.VaultPluginException;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.EnvVars;
import hudson.Extension;
import hudson.Util;
import hudson.model.Run;
import hudson.model.TaskListener;
import io.github.jopenlibs.vault.Vault;
import io.github.jopenlibs.vault.VaultConfig;
import io.github.jopenlibs.vault.VaultException;
import io.github.jopenlibs.vault.json.JsonObject;
import io.github.jopenlibs.vault.json.JsonValue;
import io.github.jopenlibs.vault.response.LogicalResponse;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.jenkinsci.plugins.workflow.steps.SynchronousNonBlockingStepExecution;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Writes to a Vault path and returns the response data, for example to have a
 * secrets engine issue a credential:
 *
 * <pre>
 * def token = vaultWrite path: 'github/token', key: 'token',
 *                        data: [repositories: ['repo-a', 'repo-b'], permissions: 'contents=read']
 * </pre>
 *
 * <p>Only the path, the credentials ID and the Vault URL are logged; neither the
 * data sent nor the response. The returned value is not masked in the console
 * log, so the pipeline must not print it.
 *
 * <p>As for {@code vault}, the engine version defaults to the global setting.
 * Engine version 1 uses the path exactly as given; 2 is for writing KV v2 secrets: the driver
 * then inserts {@code data/} into the path and wraps the data, which would turn
 * a secrets engine endpoint such as {@code github/token} into a wrong path.
 */
public class VaultWriteStep extends Step {
    private String path;
    private Object data;
    private String key;
    private String credentialsId;
    private String vaultUrl;
    private String engineVersion;

    @DataBoundConstructor
    public VaultWriteStep() {
    }

    @DataBoundSetter
    public void setPath(String path) {
        this.path = path;
    }

    /** A map of the fields to send; values may be strings, numbers, booleans, lists or maps. */
    @DataBoundSetter
    public void setData(Object data) {
        this.data = data;
    }

    /** Return only this field of the response data instead of the whole data map. */
    @DataBoundSetter
    public void setKey(String key) {
        this.key = key;
    }

    @DataBoundSetter
    public void setCredentialsId(String credentialsId) {
        this.credentialsId = credentialsId;
    }

    @DataBoundSetter
    public void setVaultUrl(String vaultUrl) {
        this.vaultUrl = vaultUrl;
    }

    @DataBoundSetter
    public void setEngineVersion(String engineVersion) {
        this.engineVersion = engineVersion;
    }

    @Override
    public StepExecution start(StepContext stepContext) throws Exception {
        return new Execution(this, stepContext);
    }

    /** Runs on a separate thread, so a slow Vault neither blocks the pipeline nor prevents an abort. */
    private static final class Execution extends SynchronousNonBlockingStepExecution<Object> {
        private static final long serialVersionUID = 1L;
        private transient final VaultWriteStep step;

        private Execution(VaultWriteStep step, StepContext context) {
            super(context);
            this.step = step;
        }

        @Override
        protected Object run() throws Exception {
            if (step.path == null || step.path.isEmpty()) {
                throw new IllegalArgumentException("vaultWrite: path is required");
            }
            if (step.data != null && !(step.data instanceof Map)) {
                throw new IllegalArgumentException("vaultWrite: data must be a map");
            }
            // withEnv additions are in the context's EnvVars, not in run.getEnvironment().
            EnvVars environment = getContext().get(EnvVars.class);
            Run<?, ?> run = getContext().get(Run.class);
            TaskListener listener = getContext().get(TaskListener.class);
            VaultConfiguration configuration = GlobalVaultConfiguration.get().getConfiguration();

            String path = Util.replaceMacro(step.path, environment);
            String credentialsId = isEmpty(step.credentialsId)
                    ? configuration.getVaultCredentialId()
                    : Util.replaceMacro(step.credentialsId, environment);
            String vaultUrl = isEmpty(step.vaultUrl)
                    ? configuration.getVaultUrl()
                    : Util.replaceMacro(step.vaultUrl, environment);
            int engineVersion = isEmpty(step.engineVersion)
                    // as for vault: the global setting (the Vault plugin sets 2 if it has none)
                    ? configuration.getEngineVersion()
                    : Integer.parseInt(Util.replaceMacro(step.engineVersion, environment));

            listener.getLogger().println(String.format(
                    "vaultWrite to \"%s\" using vault credentials \"%s\" and url \"%s\"",
                    path, credentialsId, vaultUrl));

            VaultCredential credential = CredentialsProvider.findCredentialById(
                    credentialsId, VaultCredential.class, run);

            LogicalResponse response;
            try {
                VaultConfig config = configuration.getVaultConfig();
                config.address(vaultUrl);
                config.engineVersion(engineVersion);
                config.build();
                // No credential found: as for reads, use the driver's own token lookup
                // (the VAULT_TOKEN environment variable of the Jenkins controller).
                Vault vault = credential == null
                        ? Vault.create(config)
                        : credential.authorizeWithVault(config, null);
                response = vault.logical().write(path, toRequest(step.data));
            } catch (VaultException e) {
                if (e.getHttpStatusCode() > 0) {
                    // The driver's message contains the whole response body; report
                    // only the status, and do not chain it (the log would print it).
                    throw new VaultPluginException(String.format(
                            "could not write to vault: HTTP %d at path: %s", e.getHttpStatusCode(), path));
                }
                throw new VaultPluginException(
                        "could not write to vault: " + e.getMessage() + " at path: " + path, e);
            }
            // The driver does not throw on an error status for writes (e.g. 403
            // permission denied); it returns the error response as if it worked.
            int status = response.getRestResponse().getStatus();
            if (status < 200 || status > 299) {
                throw new VaultPluginException(String.format(
                        "could not write to vault: HTTP %d%s at path: %s",
                        status, VaultJson.vaultErrors(response.getRestResponse().getBody()), path));
            }

            JsonObject responseData = response.getDataObject();
            if (isEmpty(step.key)) {
                return responseData == null ? new LinkedHashMap<String, Object>() : VaultJson.toJava(responseData);
            }
            JsonValue value = responseData == null ? null : responseData.get(step.key);
            if (value == null || value.isNull()) {
                throw new VaultPluginException(String.format(
                        "Key '%s' not found in the response from Vault path '%s'", step.key, path));
            }
            return value.isString() ? value.asString() : VaultJson.toJava(value);
        }
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    /**
     * The driver sends every value that is not a string, number, boolean or
     * JsonValue as {@code String.valueOf(value)}, so a list would reach Vault as
     * the string "[a, b]". Convert the whole map to JSON values first.
     */
    static Map<String, Object> toRequest(Object data) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (data != null) {
            for (Map.Entry<?, ?> e : ((Map<?, ?>) data).entrySet()) {
                out.put(String.valueOf(e.getKey()), VaultJson.toJson(e.getValue()));
            }
        }
        return out;
    }

    @Extension
    public static final class DescriptorImpl extends StepDescriptor {
        @Override
        public Set<? extends Class<?>> getRequiredContext() {
            Set<Class<?>> context = new HashSet<>();
            context.add(Run.class);
            context.add(TaskListener.class);
            return context;
        }

        @Override
        public String getFunctionName() {
            return "vaultWrite";
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "Write to a Vault path";
        }
    }
}
