CREATE DATABASE pact_it;
CREATE ROLE pact_it_user LOGIN PASSWORD 'pact-local-user';
CREATE DATABASE pact_checkpoints;
\connect pact_checkpoints
\i /tmp/checkpoints.sql
