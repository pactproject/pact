# PACT documentation

Start with the [local quickstart](../examples/quickstart/README.md) for
a working system or [read how reconciliation works](getting-started/concepts.md)
before introducing PACT to an existing service.

## Review and operate

- [Review an access change](operations/access-review.md) · [Instructions for an AI agent](operations/access-review.md#delegate-a-review)
- [Installation and configuration](operations/installation.md) · [Helm chart](../charts/pact/README.md)
- [Kubernetes events, status and health](../pact-kubernetes/README.md) · [Checkpoint database](../pact-store/README.md)
- [Troubleshooting and recovery](operations/recovery.md) · [Upgrades](operations/upgrades.md) · [Changelog](../CHANGELOG.md)

## Declare access

| Task | Guide |
| --- | --- |
| Grant access through Kubernetes | [Write a DataAccess](user-guide/declarations.md) · [Field reference](reference/data-access.md) |
| Provision an account or rotate a password | [Identities and Secrets](user-guide/identities.md) |
| Check a change before applying it | [Preview CLI](user-guide/preview.md) · [HTTP API](reference/preview-api.md) |
| Run a complete YAML snapshot | [Filesystem provider](../pact-filesystem/README.md) |

## Find a service

The module README owns the service contract. Start there for configuration,
supported targets, privileges, account behavior and final cleanup.

| Service | Further reading |
| --- | --- |
| [PostgreSQL](../pact-postgresql/README.md) | [Adopt existing ACLs](../tools/postgresql/README.md) · [Defaults and selectors](../pact-postgresql/README.md#schema-defaults) · [dblink](../pact-postgresql/docs/dblink.md) |
| [Elasticsearch](../pact-elasticsearch/README.md) | [Recipes for native users](../pact-elasticsearch/docs/recipes.md) |
| [Apache Ranger](../pact-ranger/README.md) | [ServiceDef mapping](../pact-ranger/README.md#access-mapping) |
| [Grafana](../pact-grafana/README.md) | [Service account](../pact-grafana/README.md#provisioning-the-permission-manager-service-account) |
| [Artifact Keeper](../pact-artifact-keeper/README.md) | [Target names and IDs](../pact-artifact-keeper/README.md#names-and-explicit-ids) |

## Develop and test

- [Contribute](../CONTRIBUTING.md) · [Architecture](development/architecture.md) · [Reconciliation engine](../pact-core/README.md)
- [Write a plugin](development/backend-development.md) · [Diagnostics contract](development/diagnostics.md)
- [Test inventory and gaps](development/testing.md) · [Live tests](development/integration-tests.md) · [Release process](development/releases.md)
