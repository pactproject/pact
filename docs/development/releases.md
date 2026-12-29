# Release an image

Build the image from the repository root so the Docker build can access the
multi-module Maven project:

```shell
docker build -t pact:local .
```

The image includes the application and the currently implemented state
providers and backends as plugins. Mount a PACT YAML configuration file at
`/etc/pact/config.yaml`; the default command uses that file and
`/opt/pact/plugins`. Supply backend credentials through the deployment's
secret mechanism rather than baking them into the image.

GitHub Actions builds the image for pull requests and publishes it to GHCR
when an image version tag is pushed. Publication runs independently of the
[integration workflows](integration-tests.md#what-runs-on-github-actions).
Review the checks for the exact commit before pushing the tag. Replace
`N` below with the next release number.

```shell
python integration/scripts/check-release.py N
git tag image-vN
git push origin image-vN
docker pull ghcr.io/pactproject/pact:N
```

Check GHCR package visibility before promising anonymous pulls.

## Versioning

PACT releases use one increasing positive integer, starting with `8` after
the historical image `1.0.7`: `8`, `9`, `10`, and so on. This is a release
sequence, not a semantic-version compatibility promise. Existing published tags
remain unchanged.

The root Maven version identifies the PACT API, core, and application. Each
backend/state-provider plugin has its own version in that module's `pom.xml`;
plugin versions may advance without changing the root application version. The
plugins still depend on the API version declared by `pact.api.version` in the
root POM.

The container image uses the same release number as the root Maven/application
and `pact.api.version`. Git tag `image-vN` publishes image tag `N` (plus a
commit-SHA tag). Each image contains the plugin JARs built from that source
revision. Updating a plugin
therefore requires advancing the PACT release number. Plugin JARs are not published
independently.

The Helm chart package version in `charts/pact/Chart.yaml` tracks the chart
itself. Its `appVersion` and the default `image.tag` in
`charts/pact/values.yaml` should identify the image version the chart deploys.
Keep these image values quoted so numeric release tags stay YAML strings. The
chart package version remains independent SemVer, as required by Helm.
Run `python integration/scripts/check-release.py N` before creating `image-vN`;
the publishing workflow rejects non-integer or inconsistent release versions.
