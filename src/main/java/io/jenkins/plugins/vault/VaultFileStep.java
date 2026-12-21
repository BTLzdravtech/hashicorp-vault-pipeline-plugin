package io.jenkins.plugins.vault;

import com.datapipe.jenkins.vault.exception.VaultPluginException;
import edu.umd.cs.findbugs.annotations.NonNull;
import hudson.EnvVars;
import hudson.Extension;
import hudson.FilePath;
import hudson.Util;
import hudson.model.Run;
import hudson.model.TaskListener;
import hudson.remoting.VirtualChannel;
import io.github.jopenlibs.vault.json.JsonObject;
import io.github.jopenlibs.vault.json.JsonValue;
import jenkins.MasterToSlaveFileCallable;
import org.jenkinsci.plugins.workflow.steps.Step;
import org.jenkinsci.plugins.workflow.steps.StepContext;
import org.jenkinsci.plugins.workflow.steps.StepDescriptor;
import org.jenkinsci.plugins.workflow.steps.StepExecution;
import org.jenkinsci.plugins.workflow.steps.SynchronousNonBlockingStepExecution;
import org.kohsuke.stapler.DataBoundConstructor;
import org.kohsuke.stapler.DataBoundSetter;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Base64;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Reads a Vault path and writes the secret straight to a file in the workspace,
 * so it never becomes a Groovy value (which the pipeline would keep in its saved
 * state), a step argument, or a log line:
 *
 * <pre>
 * vaultFile path: 'gcp/static-account/deploy/key', key: 'private_key_data',
 *           decode: 'base64', file: 'gcp-key.json'
 *
 * vaultFile path: 'aws/sts/deploy', file: 'aws-credentials', template: '''
 * [default]
 * aws_access_key_id = {{access_key}}
 * aws_secret_access_key = {{secret_key}}
 * aws_session_token = {{session_token|security_token}}
 * '''
 * </pre>
 *
 * <p>The file gets {@code mode} (default 600) on POSIX agents; it is written to a
 * temporary file in the same folder and moved over the target, so an existing
 * file's permissions or a symlink at the target are never reused. Deleting the
 * file is up to the pipeline.
 *
 * <p>Unlike {@code vault}, the engine version defaults to 1 (the path as given),
 * since secrets engines are the main use; pass 2 to read a KV v2 secret.
 */
public class VaultFileStep extends Step {
    private static final Pattern MODE = Pattern.compile("0?[0-7]{3}");

    private String path;
    private String file;
    private String key;
    private String template;
    private String decode;
    private String mode;
    private String credentialsId;
    private String vaultUrl;
    private String engineVersion;

    @DataBoundConstructor
    public VaultFileStep() {
    }

    @DataBoundSetter
    public void setPath(String path) {
        this.path = path;
    }

    /** The file to write, relative to the workspace or absolute. */
    @DataBoundSetter
    public void setFile(String file) {
        this.file = file;
    }

    /** Write only this field's value: a string as is, anything else as JSON. */
    @DataBoundSetter
    public void setKey(String key) {
        this.key = key;
    }

    /** Write this text, with {@code {{name}}} and {@code {{a|b}}} replaced by fields. */
    @DataBoundSetter
    public void setTemplate(String template) {
        this.template = template;
    }

    /** {@code base64}: decode the value of {@code key} before writing it. */
    @DataBoundSetter
    public void setDecode(String decode) {
        this.decode = decode;
    }

    /** Octal POSIX permissions of the file, default {@code 600}. */
    @DataBoundSetter
    public void setMode(String mode) {
        this.mode = mode;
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
    private static final class Execution extends SynchronousNonBlockingStepExecution<Void> {
        private static final long serialVersionUID = 1L;
        private transient final VaultFileStep step;

        private Execution(VaultFileStep step, StepContext context) {
            super(context);
            this.step = step;
        }

        @Override
        protected Void run() throws Exception {
            int fileMode = validate(step);
            EnvVars environment = getContext().get(EnvVars.class);
            String path = Util.replaceMacro(step.path, environment);
            FilePath target = getContext().get(FilePath.class).child(Util.replaceMacro(step.file, environment));

            JsonObject data = VaultReads.data(VaultReads.read(getContext(), environment, path,
                    step.credentialsId, step.vaultUrl, step.engineVersion, 1), path);
            byte[] content = content(step, data, path, environment);

            target.act(new WriteFile(content, fileMode));
            getContext().get(TaskListener.class).getLogger().println(String.format(
                    "vaultFile: wrote Vault path \"%s\" to \"%s\"", path, target.getRemote()));
            return null;
        }
    }

    /** Checks the parameters; returns the file mode. */
    static int validate(VaultFileStep step) {
        if (VaultReads.isEmpty(step.path)) {
            throw new IllegalArgumentException("vaultFile: path is required");
        }
        if (VaultReads.isEmpty(step.file)) {
            throw new IllegalArgumentException("vaultFile: file is required");
        }
        if (!VaultReads.isEmpty(step.key) && step.template != null) {
            throw new IllegalArgumentException("vaultFile: give key or template, not both");
        }
        if (!VaultReads.isEmpty(step.decode)) {
            if (!"base64".equals(step.decode)) {
                throw new IllegalArgumentException("vaultFile: decode must be 'base64'");
            }
            if (VaultReads.isEmpty(step.key)) {
                throw new IllegalArgumentException("vaultFile: decode needs key");
            }
        }
        String m = VaultReads.isEmpty(step.mode) ? "600" : step.mode;
        if (!MODE.matcher(m).matches()) {
            throw new IllegalArgumentException("vaultFile: mode must be octal permissions such as '600'");
        }
        return Integer.parseInt(m, 8);
    }

    /** What to write: the field, the rendered template, or the whole data as JSON. Never logs a value. */
    static byte[] content(VaultFileStep step, JsonObject data, String path, EnvVars environment)
            throws VaultPluginException {
        if (step.template != null) {
            return VaultTemplate.render(step.template, data, path).getBytes(StandardCharsets.UTF_8);
        }
        if (VaultReads.isEmpty(step.key)) {
            return data.toString().getBytes(StandardCharsets.UTF_8);
        }
        String key = Util.replaceMacro(step.key, environment);
        JsonValue value = data.get(key);
        String text = VaultTemplate.text(value);
        if (text == null) {
            throw new VaultPluginException(String.format("Key '%s' not found at Vault path '%s'", key, path));
        }
        if (VaultReads.isEmpty(step.decode)) {
            return text.getBytes(StandardCharsets.UTF_8);
        }
        try {
            return Base64.getDecoder().decode(text.replaceAll("\\s", ""));
        } catch (IllegalArgumentException e) {
            // The JDK's message quotes the offending character: do not pass it on.
            throw new VaultPluginException(String.format(
                    "Key '%s' at Vault path '%s' is not valid base64", key, path));
        }
    }

    /**
     * Writes the content on the agent: into a new temporary file in the target's
     * folder, created owner-only, then given the final mode, then moved over the
     * target. The move replaces an existing file or symlink instead of reusing its
     * permissions or following it.
     */
    static final class WriteFile extends MasterToSlaveFileCallable<Void> {
        private static final long serialVersionUID = 1L;
        private final byte[] content;
        private final int mode;

        WriteFile(byte[] content, int mode) {
            this.content = content.clone();
            this.mode = mode;
        }

        @Override
        public Void invoke(File f, VirtualChannel channel) throws IOException {
            Path target = f.toPath().toAbsolutePath();
            Path dir = target.getParent();
            Path name = target.getFileName();
            if (dir == null || name == null) {
                throw new IOException("vaultFile: " + target + " is not a file path");
            }
            Files.createDirectories(dir);
            if (Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS)) {
                throw new IOException("vaultFile: " + target + " is a directory");
            }
            boolean posix = dir.getFileSystem().supportedFileAttributeViews().contains("posix");
            String prefix = "." + name + ".";
            Path tmp = posix
                    ? Files.createTempFile(dir, prefix, ".tmp", PosixFilePermissions.asFileAttribute(
                            EnumSet.of(PosixFilePermission.OWNER_READ, PosixFilePermission.OWNER_WRITE)))
                    : Files.createTempFile(dir, prefix, ".tmp");
            try {
                Files.write(tmp, content);
                if (posix) {
                    Files.setPosixFilePermissions(tmp, permissions(mode));
                }
                try {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
                } catch (AtomicMoveNotSupportedException e) {
                    Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
                }
            } finally {
                Files.deleteIfExists(tmp);
            }
            return null;
        }
    }

    /** Octal mode bits to permissions: 0400 is OWNER_READ ... 0001 is OTHERS_EXECUTE. */
    static Set<PosixFilePermission> permissions(int mode) {
        Set<PosixFilePermission> permissions = EnumSet.noneOf(PosixFilePermission.class);
        for (PosixFilePermission p : PosixFilePermission.values()) {
            if ((mode & (0400 >> p.ordinal())) != 0) {
                permissions.add(p);
            }
        }
        return permissions;
    }

    @Extension
    public static final class DescriptorImpl extends StepDescriptor {
        @Override
        public Set<? extends Class<?>> getRequiredContext() {
            Set<Class<?>> context = new HashSet<>();
            context.add(Run.class);
            context.add(TaskListener.class);
            context.add(FilePath.class);
            return context;
        }

        @Override
        public String getFunctionName() {
            return "vaultFile";
        }

        @NonNull
        @Override
        public String getDisplayName() {
            return "Write a Vault secret to a file";
        }
    }
}
