package io.jenkins.plugins.vault;

import com.cloudbees.plugins.credentials.CredentialsProvider;
import com.datapipe.jenkins.vault.VaultAccessor;
import com.datapipe.jenkins.vault.configuration.GlobalVaultConfiguration;
import com.datapipe.jenkins.vault.configuration.VaultConfiguration;
import com.datapipe.jenkins.vault.credentials.VaultCredential;
import com.datapipe.jenkins.vault.exception.VaultPluginException;
import hudson.EnvVars;
import hudson.Extension;
import hudson.Util;
import hudson.model.Run;
import hudson.model.TaskListener;
import io.github.jopenlibs.vault.VaultConfig;
import io.github.jopenlibs.vault.json.JsonObject;
import io.github.jopenlibs.vault.response.LogicalResponse;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.jenkinsci.plugins.workflow.steps.SynchronousNonBlockingStepExecution;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

import java.util.HashSet;
import java.util.Set;

/**
 * Reads a Vault path. With {@code key}, returns that field as a string:
 *
 * <pre>
 * def password = vault path: 'secret/myapp/db', key: 'password'
 * </pre>
 *
 * <p>Without {@code key}, returns all fields of the path as a map, the values
 * keeping their JSON types (strings, numbers, booleans, lists, maps); for KV v2
 * the secret's fields, without its metadata:
 *
 * <pre>
 * def db = vault path: 'secret/myapp/db'
 * </pre>
 *
 * <p>The returned values are not masked in the console log, so the pipeline
 * must not print them.
 */
public class VaultReadStep extends Step {
    private String path;
    private String key;
    private String credentialsId;
    private String vaultUrl;
    private String engineVersion;

    @DataBoundConstructor
    public VaultReadStep() {

    }

    @DataBoundSetter
    public void setPath(String path) {
        this.path = path;
    }

    /** Return only this field, as a string; without it, the whole path is returned as a map. */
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
        return new VaultStepExecution(this, stepContext);
    }

    /** Runs on a separate thread, so a slow Vault neither blocks the pipeline nor prevents an abort. */
    private static final class VaultStepExecution extends SynchronousNonBlockingStepExecution<Object> {
        private static final long serialVersionUID = 1L;
        private transient final VaultReadStep step;

        private VaultStepExecution(VaultReadStep step, StepContext context) {
            super(context);
            this.step = step;
        }

        @Override
        protected Object run() throws Exception {
            if (isEmpty(step.path)) {
                throw new IllegalArgumentException("vault: path is required");
            }
            // withEnv additions are in the context's EnvVars, not in run.getEnvironment().
            EnvVars environment = getContext().get(EnvVars.class);
            String path = Util.replaceMacro(step.path, environment);
            LogicalResponse response = read(path, environment);

            if (isEmpty(step.key)) {
                JsonObject data = response.getDataObject();
                if (data == null) {
                    // e.g. a deleted KV v2 version: Vault answers 200 with "data": null.
                    throw new VaultPluginException(String.format("No data at Vault path '%s'", path));
                }
                return VaultJson.toJava(data);
            }
            String key = Util.replaceMacro(step.key, environment);
            String value = response.getData().get(key);
            if (value == null) {
                throw new VaultPluginException(String.format("Key '%s' not found at Vault path '%s'", key, path));
            }
            return value;
        }

        /** Reads {@code path}; empty step settings fall back to the global Vault configuration. */
        private LogicalResponse read(String path, EnvVars environment) throws Exception {
            Run<?, ?> run = getContext().get(Run.class);
            TaskListener listener = getContext().get(TaskListener.class);
            VaultConfiguration configuration = GlobalVaultConfiguration.get().getConfiguration();

            String credentialsId = isEmpty(step.credentialsId)
                    ? configuration.getVaultCredentialId()
                    : Util.replaceMacro(step.credentialsId, environment);
            String vaultUrl = isEmpty(step.vaultUrl)
                    ? configuration.getVaultUrl()
                    : Util.replaceMacro(step.vaultUrl, environment);
            int engineVersion = isEmpty(step.engineVersion)
                    // never null: the Vault plugin sets 2 when the global configuration has none
                    ? configuration.getEngineVersion()
                    : Integer.parseInt(Util.replaceMacro(step.engineVersion, environment));

            listener.getLogger().println(String.format(
                    "using vault credentials \"%s\" and url \"%s\"", credentialsId, vaultUrl));

            // No credential found: VaultAccessor.init() then uses the driver's own token
            // lookup (the VAULT_TOKEN environment variable of the Jenkins controller).
            VaultCredential credential = CredentialsProvider.findCredentialById(
                    credentialsId, VaultCredential.class, run);

            VaultConfig config = configuration.getVaultConfig();
            config.address(vaultUrl);
            VaultAccessor accessor = new VaultAccessor(config, credential);
            accessor.init();
            LogicalResponse response = accessor.read(path, engineVersion);
            // The driver throws on 5xx, but returns a 4xx (e.g. 403 permission denied,
            // 404 not found) as if it worked, with no data.
            int status = response.getRestResponse().getStatus();
            if (status < 200 || status > 299) {
                throw new VaultPluginException(String.format("could not read from vault: HTTP %d%s at path: %s",
                        status, VaultJson.vaultErrors(response.getRestResponse().getBody()), path));
            }
            return response;
        }
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    @Extension
    public static final class DescriptorImpl extends StepDescriptor {
        @Override
        public Set<? extends Class<?>> getRequiredContext() {
            return new HashSet<Class<?>>() {{
                add(Run.class);
                add(TaskListener.class);
            }};
        }

        @Override
        public String getFunctionName() {
            return "vault";
        }
    }
}
