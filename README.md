# Hashicorp Vault Pipeline Plugin

Enables the use of vault from within a pipeline.

### Development

All build and test commands run inside Docker — no local Maven/JDK required.

```bash
make build    # build the test image (Jenkins 2.555.1 + JDK 21)
make test     # run the JUnit 5 test suite inside the image
make plugin   # produce target/hashicorp-vault-pipeline.hpi
make clean    # remove target/
```

The image caches Maven dependencies in its layer; the test run mounts
`~/.m2` so subsequent runs skip downloads. Override the image tag or
Maven cache location via env:

```bash
make build IMAGE=my-vault-test:dev
make test  M2=/tmp/m2
```

#### Integration smoke test (Jenkins + real Vault)

After `make plugin`, bring up Jenkins + HashiCorp Vault:

```bash
docker compose up --build
```

- Vault dev server: http://localhost:8200 (root token: `root`)
- Jenkins: http://localhost:8080 (`admin` / `admin`)
- Job `vault-smoke-test` is auto-created; it exercises `vault()` in
  `environment{}`, inline `script{}`, and `withEnv` macro expansion
  against a live Vault seeded with KV v1 and KV v2 secrets.

### Dependencies

- [hashicorp-vault-plugin](https://github.com/jenkinsci/hashicorp-vault-plugin)
- [credentials-plugin](https://github.com/jenkinsci/credentials-plugin)

### Examples

##### Using global vault configuration

```
pipeline {
    agent any
    environment {
        SECRET = vault path: 'secrets', key: 'username'
    }
    stages {
        stage("read vault key") {
            steps {
                echo "${SECRET}"
            }
        }
    }
}
```

##### Using pipeline specific configuration

```
pipeline {
    agent any
    environment {
        SECRET = vault path: 'secrets', key: 'username', vaultUrl: 'https://my-vault.com:8200', credentialsId: 'my-creds', engineVersion: "2"
    }
    stages {
        stage("read vault key") {
            steps {
                echo "${SECRET}"
            }
        }
    }
}
```

If no Jenkins credential matches `credentialsId` (or the global one), the
steps fall back to the `VAULT_TOKEN` environment variable of the Jenkins
controller, and send it to the step's `vaultUrl`.

##### Reading a whole path

Without `key`, `vault` returns all fields of the path as a map instead of one
value. The other parameters and their defaults are the same:

```
def db = vault path: 'secret/myapp/db', engineVersion: '2'
withEnv(["DB_USER=${db.username}", "DB_PASS=${db.password}"]) {
    sh 'connect --user "$DB_USER" --password "$DB_PASS"'
}
```

Values keep their JSON types (strings, numbers, booleans, lists, maps). For
KV v2 the secret's fields are returned without its metadata. The step fails if
the path does not exist or holds no data (for example a deleted KV v2 version).
The values are not logged, but they are not masked either: do not print them.
A map is meant for scripted use; in `environment {}` use `key`, which returns
a string.

##### Writing a secret to a file: `vaultFile`

`vaultFile` reads a Vault path and writes the secret straight to a file, for
tools that take a credentials file. The secret never becomes a Groovy value
(which Jenkins would keep in the build's saved pipeline state), a step
argument, or a log line. It needs a workspace, so use it inside `node`.

```
// Google: one field, base64-decoded
vaultFile path: 'gcp/static-account/deploy/key', key: 'private_key_data',
          decode: 'base64', file: 'gcp-key.json'

// AWS: several fields of one read, rendered into a file
vaultFile path: 'aws/sts/deploy', file: 'aws-credentials', template: '''
    [default]
    aws_access_key_id = {{access_key}}
    aws_secret_access_key = {{secret_key}}
    aws_session_token = {{?session_token|security_token}}
    '''
```

| Parameter | Required | Meaning |
|---|---|---|
| `path` | yes | Vault path |
| `file` | yes | File to write, relative to the workspace or absolute. Missing folders are created |
| `key` | no | Write only this field: a string as is, anything else as JSON |
| `template` | no | Write this text with `{{name}}` replaced by the field `name`; `{{a\|b}}` takes the first of `a` and `b` that exists; with `{{?name}}` the field is optional, and the line is left out if it is missing |
| `decode` | no | `base64`: decode the value of `key` before writing it |
| `mode` | no | Octal file permissions, default `600` (POSIX agents only) |
| `credentialsId`, `vaultUrl` | no | As for `vault` |
| `engineVersion` | no | Default: the global setting, as for `vault`. `1`: the path is used as given, as for secrets engines. `2`: read a KV v2 secret |

Without `key` and `template`, the whole read is written as JSON. `key` and
`template` cannot be combined, and `decode` needs `key`. A missing field fails
the step, naming the field but never a value, unless it is optional
(`{{?name}}`, also `{{?a|b}}`): then the whole line it is on is left out, for
example `aws_session_token = {{?session_token|security_token}}` for an IAM user,
which has no session token. Templates are plain text substitution, not Groovy.

A template can be indented like the rest of the Jenkinsfile. Before the fields
are filled in, the line break right after the opening `'''` and the indentation
all lines share are removed, as Groovy's `stripIndent()` does. Lines with only
spaces don't count and become empty. Relative indentation (as in YAML) and the
final line break are kept.

The file is written to a new temporary file with owner-only permissions, given
its final `mode`, and moved over the target, so an existing file's permissions
or a symlink at the target are never reused. On Windows the file gets the
folder's permissions. The step returns nothing and does not delete the file:
remove it when you no longer need it.

##### Writing to a path: `vaultWrite`

`vaultWrite` sends a write (POST) to a Vault path and returns the response
data. Use it for secrets engines that issue a credential on write, for example
a GitHub App token limited to some repositories with the
[GitHub secrets engine](https://github.com/martinbaillie/vault-plugin-secrets-github):

```
def token = vaultWrite path: 'github/token', key: 'token',
                       data: [org_name    : 'my-org',
                              repositories: ['repo-a', 'repo-b'],
                              permissions : 'contents=read']
```

| Parameter | Required | Meaning |
|---|---|---|
| `path` | yes | Vault path, without `/v1/` |
| `data` | no | Map of the fields to send. Values may be strings, numbers, booleans, lists and maps; they are sent as JSON |
| `key` | no | Return only this field of the response data. Without it, the whole response data is returned as a map |
| `credentialsId`, `vaultUrl` | no | As for `vault`; the global configuration is used when omitted |
| `engineVersion` | no | Default: the global setting, as for `vault`. `1`: the path is used exactly as given. `2`: write a KV v2 secret (`data/` is inserted into the path and the fields are wrapped in `data`) |

Vault policies compare `allowed_parameters` values as strings only. A map
such as `permissions: [contents: 'read']` is sent as a JSON object and never
matches a policy value such as `"contents=read"`, so the request is denied. Send
values that a policy restricts as strings; the GitHub secrets engine reads
`'contents=read'` (comma-separated for more) the same way as the map.

All steps default to the global engine version. If it is 2, pass
`engineVersion: '1'` for secrets engine paths: with engine version 2, an
endpoint such as `github/token` would become `github/data/token`.

Only the path, the credentials ID and the Vault URL are logged, never the data
or the response. The returned value is not masked: do not print it, and pass it
on only in masked form (for example `httpRequest` with
`customHeaders: [[name: '...', value: token, maskValue: true]]`) or through
the Mask Passwords plugin (below).

##### Masking secrets in console output
By default, the plugin does not hide any accidental printing of secret to console. This becomes an issue because `set -x` is set by default in pipeline, so each command with the secrets being passed in will be printed.

[Masked Password Plugin is Required](https://wiki.jenkins.io/display/JENKINS/Mask+Passwords+Plugin)

```
pipeline {
    agent any
    environment {
        SECRET1    = vault path: 'secrets', key: 'password1', vaultUrl: 'https://my-vault.com:8200', credentialsId: 'my-creds', engineVersion: "2"
        SECRET2    = vault path: 'secrets', key: 'password2', vaultUrl: 'https://my-vault.com:8200', credentialsId: 'my-creds', engineVersion: "2"
        NOT_SECRET = vault path: 'secrets', key: 'username', vaultUrl: 'https://my-vault.com:8200', credentialsId: 'my-creds', engineVersion: "2"
    }
    stages {
        stage("read vault key") {
            steps {
              wrap([$class: 'MaskPasswordsBuildWrapper', varPasswordPairs: [[password: env['SECRET1'], var: 'SECRET'], [password: env['SECRET2'], var: 'SECRET']]]) {
                echo "These secrets will be masked: ${SECRET1} and ${SECRET2}"
                echo "This secret will be printed in clear text: ${NOT_SECRET}"
              }
            }
        }
    }
}
```
