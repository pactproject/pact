BEGIN;
CREATE SCHEMA pact_store;
CREATE SEQUENCE pact_store.unit_revision AS bigint NO CYCLE;

CREATE TABLE pact_store.backend (
    instance_id text COLLATE "C" NOT NULL,
    backend_id text COLLATE "C" NOT NULL,
    backend_type text COLLATE "C" NOT NULL,
    scope_id text COLLATE "C" NOT NULL CHECK (scope_id <> ''),
    PRIMARY KEY (instance_id, backend_id),
    UNIQUE (instance_id, backend_type, scope_id)
);

CREATE TABLE pact_store.unit_state (
    instance_id text COLLATE "C" NOT NULL,
    backend_id text COLLATE "C" NOT NULL,
    unit_id text COLLATE "C" NOT NULL,
    backend_type text COLLATE "C" NOT NULL,
    format_version integer NOT NULL CHECK (format_version > 0),
    revision bigint NOT NULL DEFAULT nextval('pact_store.unit_revision') CHECK (revision > 0),
    state json NOT NULL,
    PRIMARY KEY (instance_id, backend_id, unit_id),
    FOREIGN KEY (instance_id, backend_id) REFERENCES pact_store.backend
);
COMMIT;
