#!/usr/bin/env python3
"""Rehearse the six-DataAccess PACT 12 upgrade on an isolated Docker network."""

import argparse
import json
import re
import subprocess
import tempfile
import time
from pathlib import Path

V12 = "ghcr.io/pactproject/pact@sha256:7758dad93bb6f2d7cc2261d1613cc154f8e2befad6a19e6bbef1c07ee69a92fb"
GROUP = "dad.consultant.ru"
V12_FINALIZER = f"{GROUP}/data-access"
ADMIN = "pact-fixture-password"
CASES = (
    ("app-1", "password", "product", "app_db_1", "public", {}, "postgres", {"function": ["EXECUTE"], "procedure": ["EXECUTE"]}),
    ("app-2", "DB_PASSWORD", "product", "app_db_2", "public", {"database": ["CONNECT"], "schema": ["CREATE", "USAGE"]}, "postgres", {"table": ["SELECT", "INSERT", "UPDATE", "DELETE"]}),
    ("app-3", "dbPassword", "product", "app_db_3", "public", {}, "postgres", {"function": ["EXECUTE"], "procedure": ["EXECUTE"]}),
    ("user-1", "password", "odn", "shared_db_1", "public", {"database": ["CONNECT"], "schema": ["USAGE"]}, "creator_service_1", {"table": ["SELECT"]}),
    ("user-2", "password", "odn", "shared_db_1", "public", {"database": ["CONNECT"], "schema": ["USAGE"]}, "creator_service_1", {"table": ["SELECT"]}),
    ("user-3", "password", "product", "shared_db_2", "schema_1", {"database": ["CONNECT"], "schema": ["USAGE"]}, None, {}),
)
CATALOG = """
SELECT 'database', datname, datdba::regrole, datacl FROM pg_database WHERE datname=current_database();
SELECT 'schema', nspname, nspowner::regrole, nspacl FROM pg_namespace WHERE nspname IN ('public', 'schema_1') ORDER BY nspname;
SELECT 'relation', c.oid::regclass, c.relowner::regrole, c.relacl FROM pg_class c JOIN pg_namespace n ON n.oid=c.relnamespace WHERE n.nspname IN ('public','schema_1') ORDER BY 2;
SELECT 'routine', p.oid::regprocedure, p.proowner::regrole, p.proacl FROM pg_proc p JOIN pg_namespace n ON n.oid=p.pronamespace WHERE n.nspname='public' ORDER BY 2;
SELECT 'default', defaclrole::regrole, defaclnamespace::regnamespace, defaclobjtype, defaclacl FROM pg_default_acl ORDER BY 2,3,4;
"""


def docker(*args, data=None, check=True):
    return subprocess.run(
        ["docker", *args], input=data, text=True, capture_output=True, check=check
    ).stdout


def wait_for(description, action):
    deadline = time.monotonic() + 180
    while time.monotonic() < deadline:
        try:
            result = action()
            if result:
                return result
        except subprocess.CalledProcessError:
            pass
        time.sleep(2)
    raise RuntimeError(f"Timed out waiting for {description}")


def cr(case, legacy):
    name, key, server, database, schema, permissions, creator, defaults = case
    backend = "dad-odn1" if server == "odn" else "dad-product"
    subject = name.replace("-", "_")
    target = {"database": database, "schema": schema}
    rule = {"users": [subject]}
    if permissions:
        rule["permissions"] = permissions
    else:
        rule["ownership"] = ["database", "schema"]
    resources = [{backend: target, "access": [rule]}]
    if defaults:
        if legacy:
            rule["defaultPrivileges"] = {"creator": creator, "permissions": defaults}
        else:
            resources.extend(
                {backend: {**target, level: "*", "owner": creator},
                 "access": [{"users": [subject], "permissions": {level: grants}}]}
                for level, grants in defaults.items()
            )
    return {
        "apiVersion": f"{GROUP}/v1", "kind": "DataAccess",
        "metadata": {"name": f"access-{name}", "namespace": f"ns-{name}"},
        "spec": {
            "identities": [{"backend": backend, "name": subject, "ensure": True,
                            "passwordSecretRef": {"name": f"secret-{name}", "key": key}}],
            "resources": resources,
        },
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--project", required=True, help="Unique disposable Docker name prefix")
    parser.add_argument("--vnext-image", required=True, help="Locally built vNext controller image")
    parser.add_argument("--recreate", action="store_true", help="Replace the six resources after stopping PACT 12")
    parser.add_argument("--evidence", required=True, type=Path, help="New directory for rehearsal results")
    args = parser.parse_args()
    if not re.fullmatch(r"pact-upgrade-[a-z0-9-]+", args.project):
        parser.error("--project must start with pact-upgrade- and use lowercase letters, digits or hyphens")
    args.evidence.mkdir(parents=True)
    project = args.project
    containers = []
    k3s = f"{project}-k3s"

    def kubectl(*args, data=None):
        return docker("exec", "-i", k3s, "kubectl", *args, data=data)

    def apply(document):
        kubectl("apply", "-f", "-", data=json.dumps(document))

    def launch(name, *options, image, command=(), start=True):
        container = f"{project}-{name}"
        docker("create", "--name", container, "--network", project, *options, image, *command)
        containers.append(container)
        if start:
            docker("start", container)
        return container

    def psql(server, database, sql, user="postgres", password=ADMIN):
        return docker(
            "exec", "-e", f"PGPASSWORD={password}", f"{project}-{server}", "psql",
            "-XAt", "-h", server, "-U", user, "-d", database,
            "-v", "ON_ERROR_STOP=1", "-c", sql,
        ).strip()

    def resources():
        return sorted(
            json.loads(kubectl("get", f"dataaccesses.{GROUP}", "-A", "-o", "json"))["items"],
            key=lambda item: item["metadata"]["name"],
        )

    def evidence(name, value):
        rendered = json.dumps(value, ensure_ascii=False, indent=2)
        assert all(f"fixture-login-{case[0]}" not in rendered for case in CASES), name
        (args.evidence / f"{name}.json").write_text(rendered + "\n", encoding="utf-8")

    def resource_args(item):
        metadata = item["metadata"]
        return ("-n", metadata["namespace"], f"dataaccesses.{GROUP}", metadata["name"])

    def stopped(container):
        assert docker("inspect", "--format", "{{.State.Status}}", container).strip() == "exited"

    def delete_resources(current):
        for item in current:
            kubectl("delete", *resource_args(item), "--wait=false")

    def state():
        return {
            f"{server}/{db}": psql(server, db, CATALOG).splitlines()
            for server, db in dict.fromkeys((case[2], case[3]) for case in CASES)
        }

    def assert_access():
        results = {}
        for name, _, server, db, *_ in CASES:
            role = name.replace("-", "_")
            password = f"fixture-login-{name}"
            assert psql(server, db, "SELECT current_user", role, password) == role
            verified = ["password login"]
            if name in ("app-1", "app-3"):
                assert psql(server, db, "SELECT public.fixture_read()", role, password) == "7"
                psql(server, db, "CALL public.fixture_call()", role, password)
                verified.extend(["SELECT function", "CALL procedure"])
            elif name == "app-2":
                psql(server, db, "BEGIN; CREATE TABLE public.app_probe(id int); "
                     "INSERT INTO public.fixture_table VALUES (1); SELECT id FROM public.fixture_table; "
                     "UPDATE public.fixture_table SET id=2; DELETE FROM public.fixture_table; ROLLBACK",
                     role, password)
                verified.extend(["CREATE table in public", "INSERT", "SELECT", "UPDATE", "DELETE"])
            elif name in ("user-1", "user-2"):
                psql(server, db, "SELECT * FROM public.fixture_table", role, password)
                verified.append("SELECT table")
            else:
                try:
                    psql(server, db, "SELECT * FROM schema_1.fixture_table", role, password)
                except subprocess.CalledProcessError as error:
                    assert "permission denied for table fixture_table" in error.stderr
                else:
                    raise AssertionError(f"{role} could select the restricted table")
                verified.append("SELECT table denied")
            results[role] = verified
        return results

    def run_controller(stage, image, files):
        container = launch(stage, "-e", "KUBECONFIG=/tmp/kubeconfig.yaml", image=image,
                           command=("/tmp/config.yaml", "/opt/pact/plugins"), start=False)
        for file in files.iterdir():
            docker("cp", str(file), f"{container}:/tmp/{file.name}")
        docker("start", container)
        return container

    def public_grants():
        # Use the ACL catalogs to check direct PUBLIC privileges independently
        # of the requested principals' effective permissions.
        probes = (
            ("product", "app_db_1", "pg_proc", "proacl",
             "acldefault('f', proowner)", "oid = 'public.fixture_read()'::regprocedure", "EXECUTE"),
            ("product", "app_db_3", "pg_proc", "proacl",
             "acldefault('f', proowner)", "oid = 'public.fixture_call()'::regprocedure", "EXECUTE"),
            ("odn", "shared_db_1", "pg_database", "datacl",
             "acldefault('d', datdba)", "datname = current_database()", "CONNECT"),
        )
        results = []
        for server, db, catalog, acl, default_acl, predicate, privilege in probes:
            present = psql(server, db, f"SELECT EXISTS (SELECT FROM {catalog} "
                           f"CROSS JOIN LATERAL aclexplode(COALESCE({acl}, {default_acl})) AS a "
                           f"WHERE {predicate} AND a.grantee = 0 AND a.privilege_type = '{privilege}')")
            results.append({"database": db, "catalog": catalog,
                            "privilege": privilege, "publicGrant": present == "t"})
        return results

    def assert_recreated_access(baseline):
        final = state()
        evidence("vnext-catalog", final)
        for target, lines in final.items():
            assert [line for line in lines if line.startswith("default|")] == [
                line for line in baseline[target] if line.startswith("default|")
            ], target
        evidence("vnext-access", assert_access())
        grants = public_grants()
        evidence("vnext-public-revocations", grants)
        assert all(not probe["publicGrant"] for probe in grants), grants
        for db in ("app_db_1", "app_db_3"):
            role = db.replace("_db", "")
            assert any(line.startswith(f"database|{db}|{role}|") for line in final[f"product/{db}"])
            assert any(line.startswith(f"schema|public|{role}|") for line in final[f"product/{db}"])
        return final

    def recreate(before, baseline, v12, files):
        stopped(v12)
        assert len(before) == 6 and all(
            item["metadata"].get("finalizers") == [V12_FINALIZER] for item in before
        )
        delete_resources(before)
        terminating = resources()
        for old, item in zip(before, terminating, strict=True):
            metadata = item["metadata"]
            assert old["metadata"]["uid"] == metadata["uid"]
            assert metadata.get("deletionTimestamp")
            assert V12_FINALIZER in metadata["finalizers"]
        evidence("v12-terminating-dataaccess", terminating)
        assert state() == baseline
        for item in terminating:
            metadata = item["metadata"]
            finalizer_index = metadata["finalizers"].index(V12_FINALIZER)
            path = f"/metadata/finalizers/{finalizer_index}"
            kubectl("patch", *resource_args(item), "--type=json", "-p", json.dumps([
                {"op": "test", "path": "/metadata/uid", "value": metadata["uid"]},
                {"op": "test", "path": "/metadata/resourceVersion", "value": metadata["resourceVersion"]},
                {"op": "test", "path": "/metadata/deletionTimestamp", "value": metadata["deletionTimestamp"]},
                {"op": "test", "path": path, "value": V12_FINALIZER},
                {"op": "remove", "path": path},
            ]))
        wait_for("the six old DataAccess resources to disappear", lambda: not resources())
        evidence("writer-gap-dataaccess", resources())
        for case in CASES:
            apply(cr(case, legacy=False))
        fresh = resources()
        old_uids = {item["metadata"]["uid"] for item in before}
        assert len(fresh) == 6 and all(
            item["metadata"]["uid"] not in old_uids
            and item["metadata"]["generation"] == 1
            and not item.get("status")
            and not item["metadata"].get("finalizers")
            for item in fresh
        )
        evidence("vnext-before-start-dataaccess", fresh)
        stopped(v12)
        gap = state()
        evidence("writer-gap-catalog", gap)
        assert gap == baseline
        vnext = run_controller("vnext", args.vnext_image, files)

        def all_ready():
            current = resources()
            return current if len(current) == 6 and all(
                item.get("status", {}).get("phase") == "Ready"
                and item["status"].get("observedGeneration") == item["metadata"]["generation"]
                and item["status"].get("lastAppliedSpec") == item["spec"]
                for item in current
            ) else None

        after = wait_for("six recreated vNext DataAccess snapshots", all_ready)
        for new, item in zip(fresh, after, strict=True):
            assert new["metadata"]["uid"] == item["metadata"]["uid"]
            assert not item["metadata"].get("finalizers")
        evidence("vnext-dataaccess", after)
        final = assert_recreated_access(baseline)
        docker("stop", vnext)
        stopped(vnext)
        delete_resources(after)
        wait_for("deletion of all six vNext DataAccess resources", lambda: not resources())
        evidence("vnext-after-stopped-deletion", resources())
        assert state() == final
        print("Recreated six DataAccess resources from empty history, verified vNext access, "
              "and deleted them with the vNext writer stopped.")

    docker("network", "create", project)
    try:
        launch("k3s", "--network-alias", "kubernetes", "--privileged", "--tmpfs", "/run",
               "--tmpfs", "/var/run", image="rancher/k3s:v1.34.1-k3s1",
               command=("server", "--disable", "traefik,servicelb,metrics-server",
                        "--tls-san", "kubernetes", "--write-kubeconfig-mode", "644"))
        for server in ("product", "odn"):
            launch(server, "--network-alias", server, "--tmpfs", "/var/lib/postgresql",
                   "-e", f"POSTGRES_PASSWORD={ADMIN}", "-e", "POSTGRES_INITDB_ARGS=--auth-host=scram-sha-256",
                   image="postgres:18-alpine")
            wait_for(f"{server} PostgreSQL", lambda: psql(server, "postgres", "SELECT 1") == "1")
        wait_for("k3s", lambda: kubectl("get", "--raw=/readyz").strip() == "ok")
        evidence("runtime", {
            "mode": "recreate" if args.recreate else "preserve-status",
            "releasedImage": V12,
            "vnextImage": docker("image", "inspect", args.vnext_image, "--format", "{{.Id}}").strip(),
            "postgresql": {server: psql(server, "postgres", "SHOW server_version") for server in ("product", "odn")},
            "kubernetes": json.loads(kubectl("version", "-o", "json"))["serverVersion"]["gitVersion"],
        })
        apply({
            "apiVersion": "apiextensions.k8s.io/v1", "kind": "CustomResourceDefinition",
            "metadata": {"name": f"dataaccesses.{GROUP}"},
            "spec": {"group": GROUP, "scope": "Namespaced",
                     "names": {"plural": "dataaccesses", "singular": "dataaccess", "kind": "DataAccess"},
                     "versions": [{"name": "v1", "served": True, "storage": True, "subresources": {"status": {}},
                                   "schema": {"openAPIV3Schema": {"type": "object", "properties": {
                                       field: {"type": "object", "x-kubernetes-preserve-unknown-fields": True}
                                       for field in ("spec", "status")
                                   }}}}]},
        })
        kubectl("wait", "--for=condition=Established", f"crd/dataaccesses.{GROUP}", "--timeout=45s")
        psql("odn", "postgres", "CREATE ROLE creator_service_1")
        for server, db in dict.fromkeys((case[2], case[3]) for case in CASES):
            psql(server, "postgres", f"CREATE DATABASE {db}")
        for db in ("app_db_1", "app_db_3"):
            psql("product", db, "CREATE FUNCTION public.fixture_read() RETURNS int LANGUAGE sql AS 'SELECT 7'; "
                 "CREATE PROCEDURE public.fixture_call() LANGUAGE sql AS 'SELECT 7'")
        psql("product", "app_db_2", "CREATE TABLE public.fixture_table(id int)")
        psql("odn", "shared_db_1", "CREATE TABLE public.fixture_table(id int); "
             "ALTER TABLE public.fixture_table OWNER TO creator_service_1")
        psql("product", "shared_db_2", "CREATE SCHEMA schema_1; CREATE TABLE schema_1.fixture_table(id int)")
        for case in CASES:
            name, key, *_ = case
            kubectl("create", "namespace", f"ns-{name}")
            kubectl("-n", f"ns-{name}", "create", "secret", "generic", f"secret-{name}",
                    f"--from-literal={key}=fixture-login-{name}")
            apply(cr(case, legacy=True))

        with tempfile.TemporaryDirectory() as temporary:
            files = Path(temporary)
            kubeconfig = docker("exec", k3s, "cat", "/etc/rancher/k3s/k3s.yaml")
            (files / "kubeconfig.yaml").write_text(kubeconfig.replace("127.0.0.1:6443", "kubernetes:6443"))
            # JSON is valid YAML; config values stay strings for both releases.
            (files / "config.yaml").write_text(json.dumps({
                "backends": [
                    {"id": backend, "type": "postgresql", "config": {
                        "jdbc-url": f"jdbc:postgresql://{db}:5432/postgres",
                        "username": "postgres", "password": ADMIN,
                    }}
                    for backend, db in (("dad-product", "product"), ("dad-odn1", "odn"))
                ],
                "stateProvider": {"type": "kubernetes", "config": {"group": GROUP}},
            }))
            v12 = run_controller("v12", V12, files)
            def v12_ready():
                current = resources()
                return current if len(current) == 6 and all(
                    item.get("status", {}).get("phase") == "Ready"
                    and item["status"].get("lastAppliedSpec") == item["spec"] for item in current
                ) else None
            before = wait_for("six released PACT 12 snapshots", v12_ready)
            assert sum("defaultPrivileges" in json.dumps(item["status"]["lastAppliedSpec"]) for item in before) == 5
            evidence("v12-dataaccess", before)
            evidence("v12-access", assert_access())
            if args.recreate:
                # Simulate known ACL drift while the old installation is still
                # up, before taking the catalog baseline for the writer gap.
                psql("product", "app_db_1", "GRANT EXECUTE ON FUNCTION public.fixture_read() TO PUBLIC")
                psql("product", "app_db_3", "GRANT EXECUTE ON PROCEDURE public.fixture_call() TO PUBLIC")
                psql("odn", "shared_db_1", "GRANT CONNECT ON DATABASE shared_db_1 TO PUBLIC")
            baseline = state()
            assert sum(any(line.startswith("default|") for line in lines) for lines in baseline.values()) == 4
            evidence("v12-catalog", baseline)
            if args.recreate:
                grants = public_grants()
                evidence("v12-public-grants", grants)
                assert all(probe["publicGrant"] for probe in grants), grants
            docker("stop", v12)
            if args.recreate:
                recreate(before, baseline, v12, files)
                return
            for case in CASES:
                apply(cr(case, legacy=False))
            run_controller("vnext", args.vnext_image, files)

            def vnext_blocked():
                current = resources()
                affected = [item for item in current if "access-user-3" != item["metadata"]["name"]]
                return current if len(current) == 6 and all(
                    item.get("status", {}).get("phase") == "Error" for item in affected
                ) else None

            after = wait_for("vNext migration errors", vnext_blocked)
            evidence("vnext-dataaccess", after)
            for v12_item, vnext_item in zip(before, after, strict=True):
                assert v12_item["metadata"]["uid"] == vnext_item["metadata"]["uid"]
                old_status, new_status = v12_item["status"], vnext_item["status"]
                for field in ("lastAppliedSpec", "lastAppliedStateFormats", "lastAppliedIdentityVersions"):
                    assert old_status.get(field) == new_status.get(field), field
                assert new_status["observedGeneration"] == vnext_item["metadata"]["generation"]
                if "defaultPrivileges" in json.dumps(old_status["lastAppliedSpec"]):
                    assert "require an approved ACL migration baseline" in new_status["lastError"]
                elif vnext_item["metadata"]["name"] == "access-user-3":
                    assert new_status["phase"] == "Pending"
                    assert new_status.get("lastError")
                    assert new_status["observedGeneration"] == vnext_item["metadata"]["generation"]
                else:
                    assert new_status["phase"] == "Ready"
                    assert new_status["observedGeneration"] == old_status["observedGeneration"] == 1
            vnext_logs = subprocess.run(
                ["docker", "logs", f"{project}-vnext"], text=True, capture_output=True, check=True
            )
            reconciliation = vnext_logs.stdout + vnext_logs.stderr
            for backend in ("dad-product", "dad-odn1"):
                assert f"backend={backend} phase=skip result=deferred" in reconciliation
            assert "phase=apply result=started" not in reconciliation
            evidence("vnext-access", assert_access())
            final = state()
            evidence("vnext-catalog", final)
            assert baseline == final
            print("Six persisted V12 snapshots verified. vNext blocked the upgrade and preserved measured PostgreSQL state.")
    finally:
        try:
            for container in containers:
                if container in (f"{project}-v12", f"{project}-vnext"):
                    logs = subprocess.run(["docker", "logs", container], text=True, capture_output=True)
                    evidence(f"{container}-log", (logs.stdout + logs.stderr).splitlines())
        finally:
            for container in reversed(containers):
                docker("rm", "-f", "-v", container, check=False)
            docker("network", "rm", project, check=False)


if __name__ == "__main__":
    try:
        main()
    except subprocess.CalledProcessError as error:
        raise SystemExit(error.stderr.strip()) from None
