CREATE ROLE analyst LOGIN;
CREATE SCHEMA reports;
CREATE TABLE reports.sales (region text PRIMARY KEY, total integer NOT NULL);
INSERT INTO reports.sales VALUES ('north', 42);
