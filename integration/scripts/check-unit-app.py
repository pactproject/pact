"""Run the packaged v14 CLI against a fresh local PostgreSQL cluster (no external services)."""
import argparse
import json
import os
from pathlib import Path
import secrets
import socket
import subprocess
import tempfile
import zipfile

ROOT = Path(__file__).resolve().parents[2]


def check_adoption(sql, run, java, jar, tmp, env, url):
    sql("postgres", "CREATE DATABASE inventory")
    sql("inventory", r"""
        CREATE SCHEMA sales;
        CREATE SCHEMA archive;
        CREATE TABLE sales.log_01(i int);
        CREATE TABLE sales.log_02(i int);
        CREATE TABLE sales.log_03(i int);
        CREATE TABLE sales.log_private(i int);
        CREATE TABLE sales.events_a(i int);
        CREATE TABLE sales.events_b(i int);
        CREATE TABLE sales.events_c(i int);
        GRANT SELECT ON sales.events_a, sales.events_b, sales.events_c TO analyst;
        CREATE TABLE sales."literal*?"(i int);
        GRANT SELECT ON sales.log_01, sales.log_02, sales.log_03, sales."literal*?" TO analyst;
        GRANT UPDATE(i) ON sales.log_private TO analyst;
        CREATE FUNCTION sales.f(integer) RETURNS int LANGUAGE sql AS 'SELECT $1';
        CREATE FUNCTION sales.f(text) RETURNS text LANGUAGE sql AS 'SELECT $1';
        REVOKE EXECUTE ON FUNCTION sales.f(text) FROM PUBLIC;
        CREATE SEQUENCE sales.s;
        GRANT USAGE ON SEQUENCE sales.s TO analyst;
        CREATE TABLE archive.a(i int);
        CREATE TABLE archive.b(i int);
        CREATE VIEW archive.c AS SELECT 1;
        GRANT SELECT ON ALL TABLES IN SCHEMA archive TO analyst;
        ALTER DEFAULT PRIVILEGES IN SCHEMA sales GRANT INSERT ON TABLES TO analyst;
        CREATE ROLE maker;
        CREATE ROLE auditor;
        GRANT SELECT ON sales.events_a, sales.events_b, sales.events_c TO auditor;
        GRANT UPDATE ON archive.a TO analyst;
        GRANT SELECT ON ALL TABLES IN SCHEMA archive TO PUBLIC;
        CREATE SCHEMA finance;
        ALTER DEFAULT PRIVILEGES FOR ROLE maker IN SCHEMA finance GRANT SELECT, UPDATE ON TABLES TO analyst;
        ALTER DEFAULT PRIVILEGES FOR ROLE maker IN SCHEMA finance GRANT SELECT ON TABLES TO auditor;
        ALTER DEFAULT PRIVILEGES FOR ROLE maker IN SCHEMA finance GRANT USAGE ON SEQUENCES TO auditor;
        ALTER DEFAULT PRIVILEGES FOR ROLE maker IN SCHEMA finance GRANT EXECUTE ON ROUTINES TO analyst;
        GRANT CREATE, USAGE ON SCHEMA finance TO maker;
        SET ROLE maker;
        CREATE TABLE finance.covered(i int);
        CREATE TABLE finance.partial(i int);
        REVOKE UPDATE ON finance.partial FROM analyst;
        CREATE SEQUENCE finance.s;
        CREATE FUNCTION finance.lookup(integer) RETURNS int LANGUAGE sql AS 'SELECT $1';
        CREATE PROCEDURE finance.refresh() LANGUAGE sql AS 'SELECT 1';
        RESET ROLE;
        CREATE TABLE finance.other_owner(i int);
        GRANT SELECT ON finance.other_owner TO analyst;
        ALTER DEFAULT PRIVILEGES IN SCHEMA archive GRANT USAGE ON SEQUENCES TO analyst WITH GRANT OPTION;
        ALTER DEFAULT PRIVILEGES IN SCHEMA archive GRANT USAGE ON SEQUENCES TO auditor;
        ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT USAGE ON SEQUENCES TO analyst;
        ALTER DEFAULT PRIVILEGES FOR ROLE auditor GRANT SELECT ON TABLES TO analyst;
    """)
    cmd = [java, "--enable-preview", "-jar", jar]
    env.update(PACT_PG_URL=url+"inventory", PACT_PG_USER="postgres", PACT_PG_PASSWORD=env["PGPASSWORD"])
    args = ["inventory", "east", "demo", "access"]
    run(*cmd, "other", *args[1:], "wrong", expect=1)
    assert not (tmp / "wrong").exists()
    run(*cmd, *args, "first")
    exact = (tmp / "first/exact.yaml").read_text(encoding="utf-8")
    patterns = (tmp / "first/patterns.yaml").read_text(encoding="utf-8")
    assert "log_??" in patterns and "log_*" not in patterns and "log_01" in exact
    assert "events_*" in patterns and "events_a" in exact
    assert 'table: "*"' in patterns and 'table: "*"' not in exact
    assert "PUBLIC" in exact and "defaultPrivileges" not in patterns
    snapshot = (tmp / "first/snapshot.json").read_text(encoding="utf-8")
    assert any(row["grant"]["role"] == "analyst" for row in json.loads(snapshot)["acl"])
    assert any(row["schema"] is None for row in json.loads(snapshot)["nativeDefaults"])
    defaults = (tmp / "first/defaults.yaml").read_text(encoding="utf-8")
    assert "covered" not in defaults and "partial" in defaults and "other_owner" in defaults
    assert 'creator: "maker"' in defaults and 'creator: "postgres"' not in defaults
    assert 'table: []' in defaults and 'schema: "public"' in defaults
    review = json.loads((tmp / "first/review.json").read_text(encoding="utf-8"))
    assert len(review["skippedGrantOptions"]) == 1
    assert review["skippedGrantOptions"][0]["schema"] == "archive"
    changes = review["recommended"]
    assert [(s["scope"]["schema"], s["role"], s["permissions"], s["objectCount"])
            for s in changes["newDefaultPrivileges"]] == [("archive", "analyst", ["SELECT"], 3)]
    statement = 'ALTER DEFAULT PRIVILEGES FOR ROLE "postgres" IN SCHEMA "archive" GRANT SELECT ON TABLES TO "analyst"'
    assert changes["sql"] == [statement]
    assert {(item["east"]["table"], tuple(item["access"][0]["users"]))
            for item in changes["wildcardsOnReconciliation"]} == {("events_*", ("auditor",))}
    recommended = (tmp / "first/recommended.yaml").read_text(encoding="utf-8")
    assert 'table: "a"' in recommended and 'table: []' in recommended
    assert "events_*" in recommended and "log_??" not in recommended
    assert env["PGPASSWORD"] not in exact + patterns + snapshot + recommended + json.dumps(review)
    sql("inventory", "CREATE TABLE archive.before_change(i int)")
    assert sql("inventory", "SELECT has_table_privilege('analyst','archive.before_change','SELECT')") == "f"
    sql("inventory", statement + "; CREATE TABLE archive.after_change(i int)")
    assert sql("inventory", "SELECT has_table_privilege('analyst','archive.after_change','SELECT')") == "t"
    run(*cmd, *args, "first", expect=1)
    sql("inventory", "CREATE TABLE sales.log_ab(i int)")
    run(*cmd, *args, "mixed")
    assert json.loads((tmp / "mixed/review.json").read_text())["recommended"]["sql"] == []
    assert "log_??" not in (tmp / "mixed/patterns.yaml").read_text(encoding="utf-8")
    sql("inventory", "GRANT SELECT ON sales.log_private TO analyst WITH GRANT OPTION")
    run(*cmd, *args, "blocked", expect=1)
    assert (tmp / "blocked/snapshot.json").exists() and not list((tmp / "blocked").glob("*.yaml"))
    assert sql("inventory", "SELECT has_table_privilege('analyst','sales.log_private','SELECT WITH GRANT OPTION')") == "t"
    sql("postgres", "CREATE DATABASE future")
    sql("future", """
        REVOKE ALL ON DATABASE future FROM PUBLIC;
        REVOKE ALL ON SCHEMA public FROM PUBLIC;
        ALTER DEFAULT PRIVILEGES IN SCHEMA public GRANT SELECT ON TABLES TO analyst, auditor;
    """)
    env["PACT_PG_URL"] = url+"future"
    run(*cmd, "future", *args[1:], "future-only")
    only = tmp / "future-only"
    assert not (only / "exact.yaml").exists() and not (only / "patterns.yaml").exists()
    text = (only / "defaults.yaml").read_text(encoding="utf-8")
    assert text == (only / "recommended.yaml").read_text(encoding="utf-8")
    assert text.count("defaultPrivileges:") == 1 and '"analyst"' in text and '"auditor"' in text
    print("PASS: read-only adoption, exact ACL, wildcard coverage, native defaults and grant option guard")


def check(dist, pg, tmp, adopt_jar=None):
    legacy = {"io/github/pactproject/" + name + ".class" for name in (
        "api/Backend", "api/BackendTransaction", "api/ManagedStateProvider", "api/StateReconciler",
        "spi/PlanReport", "spi/ExecutionResult", "api/BackendFactory$SqlStatement",
        "api/PreviewBackend", "core/PactCore", "kubernetes/controller/LegacyDataAccessController",
        "artifactkeeper/ArtifactKeeperBackend", "elasticsearch/sync/LegacyElasticsearchSync",
    )}
    for folder in ("lib", "plugins"):
        for jar in (dist / folder).glob("*.jar"):
            with zipfile.ZipFile(jar) as archive:
                found = legacy.intersection(archive.namelist())
                if found or jar.name.endswith("-tests.jar"):
                    raise AssertionError(f"Legacy test fixtures packaged in {jar.name}: {sorted(found)}")

    with socket.socket() as sock:
        sock.bind(("127.0.0.1", 0))
        port = str(sock.getsockname()[1])
    password = secrets.token_hex(24)
    env = dict(os.environ, PGPASSWORD=password, PGHOST="127.0.0.1", PGPORT=port, PGUSER="postgres")
    java = str(Path(env["JAVA_HOME"]) / "bin/java") if "JAVA_HOME" in env else "java"
    data = tmp / "data"
    pw = tmp / "pw"
    pw.write_text(password + "\n", encoding="ascii")

    def run(*cmd, stdin=None, expect=0):
        print(Path(cmd[0]).name, *([cmd[-1]] if cmd[0] == pg / "pg_ctl" else []), flush=True)
        result = subprocess.run(cmd, env=env, cwd=tmp, input=stdin, capture_output=True,
                                encoding="utf-8", errors="replace", timeout=120)
        if password in result.stdout + result.stderr:
            raise RuntimeError("Credential leaked in subprocess output")
        if result.returncode != expect:
            raise RuntimeError(f"{cmd[0]} returned {result.returncode}: {result.stderr[-1800:]}")
        return result.stdout.strip()

    def sql(database, statement):
        return run(pg / "psql", "-XAtq", "-v", "ON_ERROR_STOP=1", "-d", database, stdin=statement)

    def app(preview=False, expect=0):
        args = ["config.yaml", dist / "plugins"]
        if preview:
            args = ["pact-preview", *args, "east"]
        output = run(java, "--enable-preview", "-cp", dist / "lib/*", "io.github.pactproject.app.Main",
                     *args, expect=expect)
        if preview and not expect:
            return output

    run(pg / "initdb", "-D", data, "-U", "postgres", "--pwfile", pw, "-A", "scram-sha-256",
        "--locale=C", "-E", "UTF8")
    # A Windows server can inherit pipe handles and keep communicate() waiting.
    subprocess.run([pg / "pg_ctl", "-D", data, "-l", tmp / "server.log", "-o",
                    f"-h 127.0.0.1 -p {port}", "-w", "start"], cwd=tmp, env=env, check=True,
                   stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        sql("postgres", "CREATE DATABASE checkpoints; CREATE DATABASE warehouse; CREATE ROLE analyst;")
        sql("warehouse", "CREATE SCHEMA sales; CREATE TABLE sales.orders(id int);")
        url = f"jdbc:postgresql://127.0.0.1:{port}/"
        if adopt_jar:
            check_adoption(sql, run, java, adopt_jar.resolve(), tmp, env, url)
        config = dict(stateProvider=dict(type="filesystem", config=dict(path="input.yaml")),
                      stateStore=dict(installationId="local", jdbcUrl=url+"checkpoints",
                                      username="writer", password="$"+"{PGPASSWORD}"),
                      backends=[dict(id="east", type="postgresql", config={
                          "jdbc-url": url+"postgres", "username": "postgres", "password": "$"+"{PGPASSWORD}"})])
        state = tmp / "input.yaml"
        state.write_text("accesses: []\n", encoding="utf-8")
        without_store = {k: v for k, v in config.items() if k != "stateStore"}
        (tmp / "config.yaml").write_text(json.dumps(without_store), encoding="utf-8")
        app(expect=1)
        app(preview=True, expect=1)
        (tmp / "config.yaml").write_text(json.dumps(config), encoding="utf-8")
        grant = dict(principal="analyst", resource=dict(backendId="east", target=dict(
            database="warehouse", schema="sales")), attributes=dict(defaultPrivileges=dict(
                permissions=dict(table=["SELECT"]))))
        state.write_text(json.dumps(dict(accesses=[grant])), encoding="utf-8")
        app(expect=1)
        sql("checkpoints", (ROOT / "pact-store/src/main/resources/io/github/pactproject/store/schema.sql").read_text()
            + "\n\\getenv local_password PGPASSWORD\nCREATE ROLE writer LOGIN PASSWORD :'local_password';\n"
            "GRANT USAGE ON SCHEMA pact_store TO writer; GRANT USAGE ON SEQUENCE pact_store.unit_revision TO writer;"
            "GRANT SELECT, INSERT ON pact_store.backend TO writer;"
            "GRANT SELECT, INSERT, UPDATE, DELETE ON pact_store.unit_state TO writer;")
        privilege = "SELECT has_table_privilege('analyst','sales.orders','SELECT')"
        count = "SELECT count(*) FROM pact_store.unit_state"
        # A first-pass conflict must fail before either claimant adopts the database.
        bindings = "SELECT count(*) FROM pact_store.backend"
        alias = dict(config["backends"][0], id="alpha")
        config["backends"].append(alias)
        other = dict(grant, resource=dict(grant["resource"], backendId="alpha"))
        state.write_text(json.dumps(dict(accesses=[grant, other])), encoding="utf-8")
        (tmp / "config.yaml").write_text(json.dumps(config), encoding="utf-8")
        app(expect=1)
        assert sql("warehouse", privilege) == "f" and sql("checkpoints", bindings) == "0"
        state.write_text(json.dumps(dict(accesses=[grant])), encoding="utf-8")
        plan = app(preview=True)
        assert sql("checkpoints", bindings) == "0"
        assert "=== east / database/warehouse ===" in plan
        assert "ALTER DEFAULT PRIVILEGES" in plan
        assert sql("warehouse", privilege) == "f" and sql("checkpoints", count) == "0"
        app()
        assert sql("warehouse", privilege) == "t"
        assert sql("checkpoints", count + " WHERE instance_id='local' AND backend_id='east' "
                   "AND unit_id='database/warehouse' AND state IS NOT NULL") == "1"
        # Reproduces the old east -> alpha last-reference cleanup regression.
        state.write_text(json.dumps(dict(accesses=[other])), encoding="utf-8")
        app(preview=True, expect=1)
        app(expect=1)
        assert sql("warehouse", privilege) == "t"
        assert sql("checkpoints", "SELECT backend_id FROM pact_store.unit_state") == "east"
        state.write_text(json.dumps(dict(accesses=[grant])), encoding="utf-8")
        assert app(preview=True).strip().endswith("No changes.")
        sql("warehouse", "REVOKE SELECT ON sales.orders FROM analyst")
        app()
        assert sql("warehouse", privilege) == "t"
        state.write_text("accesses: []\n", encoding="utf-8")
        plan = app(preview=True)
        assert "REVOKE SELECT" in plan
        assert sql("warehouse", privilege) == "t" and sql("checkpoints", count) == "1"
        app()
        assert sql("checkpoints", count) == "0" and sql("warehouse", privilege) == "f"
        assert sql("checkpoints", bindings) == "1"
        state.write_text(json.dumps(dict(accesses=[other])), encoding="utf-8")
        app(expect=1)
        assert sql("warehouse", privilege) == "f"
        sql("warehouse", "CREATE TABLE sales.later(id int)")
        assert sql("warehouse", privilege.replace("orders", "later")) == "f"
        grant["resource"]["target"] = dict(database="checkpoints", schema="pact_store")
        state.write_text(json.dumps(dict(accesses=[grant])), encoding="utf-8")
        app(expect=1)
        assert sql("checkpoints", count) == "0"
        print("PASS: scope conflict on startup and transfer, packaged preview, durable apply, restart repair, final cleanup, store protection")
    finally:
        run(pg / "pg_ctl", "-D", data, "-m", "fast", "-w", "stop")


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("dist", type=Path)
    parser.add_argument("pg_bin", type=Path)
    parser.add_argument("--adopt-jar", type=Path, help="Also test the standalone PostgreSQL adoption tool")
    args = parser.parse_args()
    with tempfile.TemporaryDirectory(prefix="pact-cli-") as directory:
        check(args.dist.resolve(), args.pg_bin.resolve(), Path(directory), args.adopt_jar)
