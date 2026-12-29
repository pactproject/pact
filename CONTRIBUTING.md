# Contribute to PACT

Pick a module from the [documentation index](docs/README.md). Its README
describes supported inputs and the permissions a change could affect.
For a first contribution, reproduce an issue with one small declaration
and a regression test. Use synthetic account names and sanitized output.

## Build locally

Use a JDK 21 installation for `JAVA_HOME`, Maven and Python 3. Maven enables
Java preview features. From the repository root, choose the smallest relevant
check. The policy module runs without a database or Docker.

```sh
mvn -B -pl pact-postgresql-policy test
mvn -B -pl pact-grafana -am test
```

For shared changes run the full unit suite. After adding or renaming tests,
update the [coverage map](docs/development/testing.md) and check its references.

```sh
mvn -B test
python integration/scripts/check-test-contract.py
python integration/scripts/check-module-isolation.py
python integration/scripts/check-docs.py
```

Use [live tests](docs/development/integration-tests.md) only against
disposable services. The fixtures can remove permissions and create accounts.
A passing client test alone cannot establish what an application user can do.

## Choose a development path

- For a new integration, try an [external plugin](docs/development/backend-development.md#build-an-external-plugin).
  You can test and distribute it independently.
- For a bundled backend, follow the declaration from its provider through
  [the engine](pact-core/README.md) to the plugin and the service. Test the
  first grant, repeat, invalid input, lost response and final removal.
- For documentation, keep each backend's contract and examples in its module.
  Link new pages from an existing guide and use paths relative to that file.
  Place shared tasks in [docs](docs/README.md). Run shell examples from the
  stated directory. Keep command output free of real credentials.

## Open a pull request

Describe the problem, the previous behavior and the new behavior. State which
permissions can change, what happens on removal or retry, and whether operators
need to migrate configuration or checkpoints. Include commands run, results
and remaining gaps. Flag unverified server behavior explicitly.

Do not post credentials, live policy exports or sensitive incident details
in a public issue or pull request. Coordinate sensitive reports privately
with the maintainers before sharing a reproduction.
