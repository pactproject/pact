-- One database per transaction. Rules include one row per permission and matching leaf path.
-- A NULL selector is unconstrained. Identifiers use bytewise comparison, including LIKE.
WITH rules AS (
    SELECT * FROM unnest(?::text[], ?::text[], ?::text[], ?::text[], ?::text[],
                         ?::text[], ?::text[], ?::text[], ?::text[], ?::text[], ?::text[])
        AS r(leaf, target, schema_like, table_like, name_like, exact_name, owner_name, principal, priv, source, args)
), owner_changes AS (
    SELECT * FROM unnest(?::text[], ?::oid[], ?::text[]) AS c(kind,id,next_owner)
), db AS (
    SELECT * FROM pg_catalog.pg_database WHERE datname = current_database() AND NOT datistemplate
), ns AS (
    SELECT * FROM pg_catalog.pg_namespace WHERE nspname NOT LIKE 'pg!_%' ESCAPE '!' AND nspname <> 'information_schema'
), relations AS (
    SELECT c.*, n.nspname FROM pg_catalog.pg_class c JOIN ns n ON n.oid = c.relnamespace
    WHERE c.relkind IN ('r','p','v','m','f','S')
), catalog(kind, id, sub, nsid, schema_name, obj_name, detail, owner_id, acl) AS (
    SELECT 'DATABASE', oid, 0, NULL::oid, NULL::text, datname::text, NULL::text, datdba,
           coalesce(datacl, acldefault('d',datdba)) FROM db
    UNION ALL
    SELECT 'SCHEMA', oid, 0, oid, nspname, nspname, NULL, nspowner,
           coalesce(nspacl, acldefault('n',nspowner)) FROM ns
    UNION ALL
    SELECT CASE WHEN relkind='S' THEN 'SEQUENCE' ELSE 'TABLE' END,
           oid, 0, relnamespace, nspname, relname, NULL, relowner,
           coalesce(relacl, CASE WHEN relkind='S' THEN acldefault('s',relowner)
                                 ELSE acldefault('r',relowner) END)
    FROM relations
    UNION ALL
    SELECT 'COLUMN', c.oid, a.attnum, c.relnamespace, c.nspname, a.attname, c.relname, c.relowner, a.attacl
    FROM relations c JOIN pg_catalog.pg_attribute a ON a.attrelid=c.oid
    WHERE c.relkind<>'S' AND a.attnum>0 AND NOT a.attisdropped
      AND (a.attacl IS NOT NULL OR EXISTS (SELECT FROM rules WHERE leaf='COLUMN'))
    UNION ALL
    SELECT CASE WHEN p.prokind='p' THEN 'PROCEDURE' ELSE 'FUNCTION' END,
           p.oid, 0, n.oid, n.nspname, p.proname, oidvectortypes(p.proargtypes), p.proowner,
           coalesce(p.proacl, acldefault('f',p.proowner))
    FROM pg_catalog.pg_proc p JOIN ns n ON n.oid=p.pronamespace WHERE p.prokind IN ('p','f','a','w')
    UNION ALL
    SELECT 'FOREIGN_DATA_WRAPPER', oid, 0, NULL, NULL, fdwname, NULL, fdwowner,
           coalesce(fdwacl, acldefault('F',fdwowner)) FROM pg_catalog.pg_foreign_data_wrapper
    UNION ALL
    SELECT 'FOREIGN_SERVER', oid, 0, NULL, NULL, srvname, NULL, srvowner,
           coalesce(srvacl, acldefault('S',srvowner)) FROM pg_catalog.pg_foreign_server
), objects AS (
    SELECT o.*, c.next_owner
    FROM catalog o LEFT JOIN owner_changes c
      ON c.kind=CASE WHEN o.kind='COLUMN' THEN 'TABLE' ELSE o.kind END AND c.id=o.id
), candidates AS (
    SELECT o.*, r.* FROM objects o JOIN rules r ON o.kind=r.leaf AND o.obj_name COLLATE "C"=r.exact_name
    UNION ALL
    SELECT o.*, r.* FROM objects o JOIN rules r ON o.kind=r.leaf AND r.exact_name IS NULL
        AND o.obj_name COLLATE "C" LIKE r.name_like ESCAPE '!'
), matched AS (
    -- Resolve ancestors only after the entire leaf path and owner filter match.
    SELECT target AS kind,
           CASE target WHEN 'DATABASE' THEN (SELECT oid FROM db)
                       WHEN 'SCHEMA' THEN nsid ELSE id END AS id,
           CASE WHEN target='COLUMN' THEN sub ELSE 0 END AS sub,
           principal COLLATE "C" AS principal, priv, source
    FROM candidates
    WHERE (schema_like IS NULL OR schema_name COLLATE "C" LIKE schema_like ESCAPE '!')
      AND (table_like IS NULL OR detail COLLATE "C" LIKE table_like ESCAPE '!')
      AND (owner_name IS NULL OR coalesce(next_owner,pg_get_userbyid(owner_id)::text) COLLATE "C"=owner_name)
      AND (args IS NULL OR id=to_regprocedure(quote_ident(schema_name)||'.'||quote_ident(obj_name)||'('||args||')')::oid)
), desired AS (
    SELECT kind,id,sub,principal,priv FROM matched m
    WHERE (source IN ('allow','exact') AND priv IS NOT NULL) OR (source='default' AND NOT EXISTS (
        SELECT FROM matched e WHERE e.source='exact'
          AND (e.kind,e.id,e.sub,e.principal)=(m.kind,m.id,m.sub,m.principal)))
    EXCEPT
    SELECT kind,id,sub,principal,priv FROM matched WHERE source='deny'
), actual AS (
    SELECT o.kind,o.id,o.sub, a.privilege_type AS priv,
           (CASE WHEN a.grantee=0 THEN 'PUBLIC'
                 WHEN a.grantee=o.owner_id THEN coalesce(o.next_owner,g.rolname::text)
                 ELSE g.rolname::text END) COLLATE "C" AS principal,
           CASE WHEN a.grantor=o.owner_id THEN coalesce(o.next_owner,b.rolname::text)
                ELSE b.rolname::text END COLLATE "C" AS grantor,
           a.grantor=o.owner_id AS by_owner, a.grantee=o.owner_id AS is_owner,
           a.is_grantable, o.next_owner IS NOT NULL AND
                (a.grantor<>o.owner_id OR g.rolname::text COLLATE "C"=o.next_owner) AS uncertain
    FROM objects o CROSS JOIN LATERAL aclexplode(o.acl) a
    LEFT JOIN pg_catalog.pg_roles g ON g.oid=a.grantee
    LEFT JOIN pg_catalog.pg_roles b ON b.oid=a.grantor
), owners AS (
    -- Preserve AclPolicy.authoritativeGrants, including table ownership for column requests.
    SELECT DISTINCT kind,id,sub,principal FROM actual WHERE is_owner
), missing AS (
    SELECT kind,id,sub,principal,priv FROM desired
    EXCEPT
    SELECT kind,id,sub,principal,priv FROM actual WHERE NOT is_owner
), delta AS (
    SELECT m.*, NULL::text COLLATE "C" AS grantor, false AS by_owner, false AS is_grantable, 'grant' AS action
    FROM missing m WHERE NOT EXISTS (
        SELECT FROM owners w WHERE w.id=m.id AND w.principal=m.principal AND w.sub=0
          AND w.kind=CASE WHEN m.kind='COLUMN' THEN 'TABLE' ELSE m.kind END)
    UNION ALL
    SELECT a.kind,a.id,a.sub,a.principal,a.priv,a.grantor,a.by_owner,a.is_grantable,
           CASE WHEN a.grantor IS NULL OR a.principal IS NULL THEN 'invalid'
                WHEN d.priv IS NULL THEN 'revoke' ELSE 'option' END
    FROM actual a LEFT JOIN desired d USING (kind,id,sub,principal,priv)
    WHERE a.grantor IS NULL OR a.principal IS NULL
       OR (NOT a.is_owner AND (d.priv IS NULL OR a.is_grantable))
)
SELECT d.action,o.kind,o.schema_name,o.detail,o.obj_name,d.principal,d.priv,d.grantor,d.by_owner,d.is_grantable
FROM delta d JOIN objects o USING (kind,id,sub)
UNION ALL
-- Do not forecast a cascade or a grantor rewrite that requires native execution.
SELECT 'uncertain',NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL
WHERE EXISTS (SELECT FROM actual WHERE uncertain)
   OR EXISTS (SELECT FROM delta WHERE action IN ('option','revoke') AND NOT by_owner)
   OR EXISTS (
       SELECT FROM delta d JOIN actual a ON a.id=d.id AND a.priv=d.priv
       WHERE d.action IN ('option','revoke') AND (
           (d.kind='TABLE' AND a.kind='COLUMN' AND a.principal=d.principal)
           OR (d.is_grantable AND a.grantor=d.principal AND
              ((a.kind=d.kind AND a.sub=d.sub) OR (d.kind='TABLE' AND a.kind='COLUMN')))))
   OR (EXISTS (SELECT FROM owner_changes WHERE kind IN ('DATABASE','SCHEMA'))
       AND EXISTS (SELECT FROM delta WHERE action IN ('option','revoke')
                   AND kind NOT IN ('DATABASE','SCHEMA','FOREIGN_SERVER','FOREIGN_DATA_WRAPPER')))
UNION ALL
SELECT 'unsupported',NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL,NULL
WHERE current_setting('server_version_num')::integer < 170000
  AND EXISTS (SELECT FROM matched WHERE priv='MAINTAIN')
