-- Dual-track formal authentication (local controlled credentials + OIDC identity binding)
-- and store-scoped field-level access administration with immutable audit log.

CREATE TABLE auth_account (
    merchant_id uuid NOT NULL,
    subject_id uuid NOT NULL,
    username text NOT NULL CHECK (length(trim(username)) BETWEEN 2 AND 120 AND username = trim(username)),
    display_name text NOT NULL CHECK (length(trim(display_name)) BETWEEN 1 AND 120),
    password_hash text,
    oidc_issuer text,
    oidc_subject text,
    status text NOT NULL DEFAULT 'ACTIVE' CHECK (status IN ('ACTIVE', 'DISABLED')),
    token_version bigint NOT NULL DEFAULT 1 CHECK (token_version >= 1),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    updated_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, subject_id),
    CHECK ((oidc_issuer IS NULL) = (oidc_subject IS NULL)),
    CHECK (password_hash IS NOT NULL OR (oidc_issuer IS NOT NULL AND oidc_subject IS NOT NULL))
);

CREATE UNIQUE INDEX auth_account_username_unique
    ON auth_account (merchant_id, lower(username));

CREATE UNIQUE INDEX auth_account_oidc_unique
    ON auth_account (oidc_issuer, oidc_subject)
    WHERE oidc_issuer IS NOT NULL AND oidc_subject IS NOT NULL;

CREATE TABLE auth_session (
    session_id uuid PRIMARY KEY DEFAULT gen_random_uuid(),
    merchant_id uuid NOT NULL,
    subject_id uuid NOT NULL,
    token_hash text NOT NULL UNIQUE CHECK (token_hash ~ '^[0-9a-f]{64}$'),
    auth_method text NOT NULL CHECK (auth_method IN ('LOCAL', 'OIDC')),
    token_version bigint NOT NULL CHECK (token_version >= 1),
    expires_at timestamptz NOT NULL,
    revoked_at timestamptz,
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    FOREIGN KEY (merchant_id, subject_id) REFERENCES auth_account (merchant_id, subject_id)
);

CREATE INDEX auth_session_subject_idx ON auth_session (merchant_id, subject_id) WHERE revoked_at IS NULL;

-- Store-scoped access administration grant. Holding this grant NEVER implies business data access in object_access.
CREATE TABLE store_access_admin (
    merchant_id uuid NOT NULL,
    subject_id uuid NOT NULL,
    store_id uuid NOT NULL,
    granted_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, subject_id, store_id)
);

CREATE TABLE access_audit (
    merchant_id uuid NOT NULL,
    id bigint GENERATED ALWAYS AS IDENTITY,
    store_id uuid NOT NULL,
    actor_id uuid NOT NULL,
    target_subject_id uuid NOT NULL,
    workspace text NOT NULL CHECK (workspace IN ('PRODUCT', 'CASE')),
    object_id uuid NOT NULL,
    field_name text NOT NULL CHECK (field_name IN ('SUMMARY', 'ORIGINAL', 'ATTACHMENT')),
    operation text NOT NULL CHECK (operation IN ('READ', 'MODEL_INPUT', 'EXPORT', 'EDIT', 'REVIEW', 'READ_PUBLIC')),
    action text NOT NULL CHECK (action IN ('GRANT', 'REVOKE')),
    reason text NOT NULL CHECK (length(trim(reason)) BETWEEN 1 AND 300),
    created_at timestamptz NOT NULL DEFAULT clock_timestamp(),
    PRIMARY KEY (merchant_id, id)
);

-- Enable RLS on auth tables without FORCE so the migration owner can execute strictly scoped
-- SECURITY DEFINER lookup/session functions while the runtime role gets zero direct table grants.
ALTER TABLE auth_account ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_auth_account ON auth_account
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
       AND subject_id = nullif(current_setting('workbench.subject', true), '')::uuid);

ALTER TABLE auth_session ENABLE ROW LEVEL SECURITY;
CREATE POLICY own_auth_session ON auth_session
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
       AND subject_id = nullif(current_setting('workbench.subject', true), '')::uuid);

ALTER TABLE store_access_admin ENABLE ROW LEVEL SECURITY;
ALTER TABLE store_access_admin FORCE ROW LEVEL SECURITY;
CREATE POLICY own_store_access_admin ON store_access_admin
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
       AND subject_id = nullif(current_setting('workbench.subject', true), '')::uuid);

ALTER TABLE access_audit ENABLE ROW LEVEL SECURITY;
ALTER TABLE access_audit FORCE ROW LEVEL SECURITY;
CREATE POLICY store_admin_read_audit ON access_audit FOR SELECT
    USING (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
       AND EXISTS (SELECT 1 FROM store_access_admin a
                   WHERE a.merchant_id = access_audit.merchant_id
                     AND a.store_id = access_audit.store_id
                     AND a.subject_id = nullif(current_setting('workbench.subject', true), '')::uuid));
CREATE POLICY store_admin_insert_audit ON access_audit FOR INSERT
    WITH CHECK (merchant_id = nullif(current_setting('workbench.merchant', true), '')::uuid
            AND actor_id = nullif(current_setting('workbench.subject', true), '')::uuid
            AND EXISTS (SELECT 1 FROM store_access_admin a
                        WHERE a.merchant_id = access_audit.merchant_id
                          AND a.store_id = access_audit.store_id
                          AND a.subject_id = access_audit.actor_id));

-- Scoped authentication functions (never return bulk rows; never accept client-forged tenant overrides).
CREATE FUNCTION auth_lookup_local_account(p_merchant uuid, p_username text)
RETURNS TABLE (
    merchant_id uuid,
    subject_id uuid,
    display_name text,
    password_hash text,
    status text,
    token_version bigint
)
LANGUAGE sql STRICT SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    SELECT a.merchant_id, a.subject_id, a.display_name, a.password_hash, a.status, a.token_version
      FROM public.auth_account a
     WHERE a.merchant_id = p_merchant
       AND lower(a.username) = lower(trim(p_username))
     LIMIT 1;
$$;

CREATE FUNCTION auth_lookup_oidc_account(p_issuer text, p_subject text)
RETURNS TABLE (
    merchant_id uuid,
    subject_id uuid,
    display_name text,
    status text,
    token_version bigint
)
LANGUAGE sql STRICT SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    SELECT a.merchant_id, a.subject_id, a.display_name, a.status, a.token_version
      FROM public.auth_account a
     WHERE a.oidc_issuer = p_issuer
       AND a.oidc_subject = p_subject
     LIMIT 1;
$$;

CREATE FUNCTION auth_issue_session(
    p_merchant uuid,
    p_subject uuid,
    p_token_hash text,
    p_auth_method text,
    p_token_version bigint,
    p_expires_at timestamptz
)
RETURNS uuid
LANGUAGE plpgsql STRICT SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    issued_id uuid;
BEGIN
    IF NOT EXISTS (
        SELECT 1 FROM public.auth_account a
         WHERE a.merchant_id = p_merchant
           AND a.subject_id = p_subject
           AND a.status = 'ACTIVE'
           AND a.token_version = p_token_version
    ) THEN
        RAISE EXCEPTION 'Account unavailable';
    END IF;
    INSERT INTO public.auth_session (merchant_id, subject_id, token_hash, auth_method, token_version, expires_at)
    VALUES (p_merchant, p_subject, p_token_hash, p_auth_method, p_token_version, p_expires_at)
    RETURNING session_id INTO issued_id;
    RETURN issued_id;
END;
$$;

CREATE FUNCTION auth_resolve_session(p_token_hash text)
RETURNS TABLE (
    session_id uuid,
    merchant_id uuid,
    subject_id uuid,
    display_name text,
    auth_method text,
    expires_at timestamptz
)
LANGUAGE sql STRICT SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
    SELECT s.session_id, s.merchant_id, s.subject_id, a.display_name, s.auth_method, s.expires_at
      FROM public.auth_session s
      JOIN public.auth_account a
        ON a.merchant_id = s.merchant_id
       AND a.subject_id = s.subject_id
     WHERE s.token_hash = p_token_hash
       AND s.revoked_at IS NULL
       AND s.expires_at > clock_timestamp()
       AND a.status = 'ACTIVE'
       AND a.token_version = s.token_version
     LIMIT 1;
$$;

CREATE FUNCTION auth_revoke_session(p_token_hash text)
RETURNS boolean
LANGUAGE plpgsql STRICT SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    affected integer;
BEGIN
    UPDATE public.auth_session
       SET revoked_at = clock_timestamp()
     WHERE token_hash = p_token_hash
       AND revoked_at IS NULL;
    GET DIAGNOSTICS affected = ROW_COUNT;
    RETURN affected > 0;
END;
$$;

CREATE FUNCTION auth_revoke_all_my_sessions()
RETURNS bigint
LANGUAGE plpgsql SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    caller_merchant uuid := nullif(current_setting('workbench.merchant', true), '')::uuid;
    caller_subject uuid := nullif(current_setting('workbench.subject', true), '')::uuid;
    next_version bigint;
BEGIN
    IF caller_merchant IS NULL OR caller_subject IS NULL THEN
        RAISE EXCEPTION 'Unauthenticated';
    END IF;
    UPDATE public.auth_account
       SET token_version = token_version + 1,
           updated_at = clock_timestamp()
     WHERE merchant_id = caller_merchant
       AND subject_id = caller_subject
    RETURNING token_version INTO next_version;
    IF next_version IS NULL THEN
        RAISE EXCEPTION 'Account unavailable';
    END IF;
    UPDATE public.auth_session
       SET revoked_at = clock_timestamp()
     WHERE merchant_id = caller_merchant
       AND subject_id = caller_subject
       AND revoked_at IS NULL;
    RETURN next_version;
END;
$$;

-- Store-scoped field-level grant/revoke functions. Caller identity is taken strictly from
-- transaction-local workbench.merchant / workbench.subject bound by AccessControl.
CREATE FUNCTION admin_mutate_object_access(
    p_store uuid,
    p_target_subject uuid,
    p_workspace text,
    p_object uuid,
    p_field text,
    p_operation text,
    p_action text,
    p_reason text
)
RETURNS boolean
LANGUAGE plpgsql STRICT SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    caller_merchant uuid := nullif(current_setting('workbench.merchant', true), '')::uuid;
    caller_subject uuid := nullif(current_setting('workbench.subject', true), '')::uuid;
    changed integer := 0;
BEGIN
    IF caller_merchant IS NULL OR caller_subject IS NULL THEN
        RAISE EXCEPTION 'Access denied';
    END IF;
    IF p_action NOT IN ('GRANT', 'REVOKE') OR length(trim(p_reason)) NOT BETWEEN 1 AND 300 THEN
        RAISE EXCEPTION 'Invalid access mutation request';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.store_access_admin a
         WHERE a.merchant_id = caller_merchant
           AND a.subject_id = caller_subject
           AND a.store_id = p_store
    ) THEN
        RAISE EXCEPTION 'Access denied';
    END IF;
    IF p_action = 'GRANT' AND p_target_subject = caller_subject THEN
        RAISE EXCEPTION 'Self-grant forbidden';
    END IF;
    IF p_action = 'GRANT' AND NOT EXISTS (
        SELECT 1 FROM public.auth_account t
         WHERE t.merchant_id = caller_merchant
           AND t.subject_id = p_target_subject
           AND t.status = 'ACTIVE'
    ) THEN
        RAISE EXCEPTION 'Target subject unavailable in merchant';
    END IF;

    -- object_access enforces FORCE RLS on workbench.subject; switch transaction-locally and restore.
    BEGIN
        PERFORM set_config('workbench.subject', p_target_subject::text, true);
        IF p_action = 'GRANT' THEN
            INSERT INTO public.object_access (merchant_id, subject_id, store_id, workspace, object_id, field_name, operation)
            VALUES (caller_merchant, p_target_subject, p_store, p_workspace, p_object, p_field, p_operation)
            ON CONFLICT DO NOTHING;
            GET DIAGNOSTICS changed = ROW_COUNT;
        ELSE
            DELETE FROM public.object_access
             WHERE merchant_id = caller_merchant
               AND subject_id = p_target_subject
               AND store_id = p_store
               AND workspace = p_workspace
               AND object_id = p_object
               AND field_name = p_field
               AND operation = p_operation;
            GET DIAGNOSTICS changed = ROW_COUNT;
        END IF;
        PERFORM set_config('workbench.subject', caller_subject::text, true);
    EXCEPTION WHEN OTHERS THEN
        PERFORM set_config('workbench.subject', caller_subject::text, true);
        RAISE;
    END;

    INSERT INTO public.access_audit (
        merchant_id, store_id, actor_id, target_subject_id,
        workspace, object_id, field_name, operation, action, reason
    ) VALUES (
        caller_merchant, p_store, caller_subject, p_target_subject,
        p_workspace, p_object, p_field, p_operation, p_action, trim(p_reason)
    );
    RETURN changed > 0;
END;
$$;

CREATE FUNCTION admin_list_store_grants(p_store uuid, p_target_subject uuid)
RETURNS TABLE (
    store_id uuid,
    subject_id uuid,
    workspace text,
    object_id uuid,
    field_name text,
    operation text,
    created_at timestamptz
)
LANGUAGE plpgsql STRICT SECURITY DEFINER
SET search_path = pg_catalog, public
AS $$
DECLARE
    caller_merchant uuid := nullif(current_setting('workbench.merchant', true), '')::uuid;
    caller_subject uuid := nullif(current_setting('workbench.subject', true), '')::uuid;
BEGIN
    IF caller_merchant IS NULL OR caller_subject IS NULL THEN
        RAISE EXCEPTION 'Access denied';
    END IF;
    IF NOT EXISTS (
        SELECT 1 FROM public.store_access_admin a
         WHERE a.merchant_id = caller_merchant
           AND a.subject_id = caller_subject
           AND a.store_id = p_store
    ) THEN
        RAISE EXCEPTION 'Access denied';
    END IF;
    BEGIN
        PERFORM set_config('workbench.subject', p_target_subject::text, true);
        RETURN QUERY
            SELECT g.store_id, g.subject_id, g.workspace, g.object_id, g.field_name, g.operation, g.created_at
              FROM public.object_access g
             WHERE g.merchant_id = caller_merchant
               AND g.subject_id = p_target_subject
               AND g.store_id = p_store
             ORDER BY g.workspace, g.object_id, g.field_name, g.operation;
        PERFORM set_config('workbench.subject', caller_subject::text, true);
    EXCEPTION WHEN OTHERS THEN
        PERFORM set_config('workbench.subject', caller_subject::text, true);
        RAISE;
    END;
END;
$$;

REVOKE ALL ON FUNCTION auth_lookup_local_account(uuid, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION auth_lookup_oidc_account(text, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION auth_issue_session(uuid, uuid, text, text, bigint, timestamptz) FROM PUBLIC;
REVOKE ALL ON FUNCTION auth_resolve_session(text) FROM PUBLIC;
REVOKE ALL ON FUNCTION auth_revoke_session(text) FROM PUBLIC;
REVOKE ALL ON FUNCTION auth_revoke_all_my_sessions() FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_mutate_object_access(uuid, uuid, text, uuid, text, text, text, text) FROM PUBLIC;
REVOKE ALL ON FUNCTION admin_list_store_grants(uuid, uuid) FROM PUBLIC;

GRANT EXECUTE ON FUNCTION auth_lookup_local_account(uuid, text) TO "${runtimeRole}";
GRANT EXECUTE ON FUNCTION auth_lookup_oidc_account(text, text) TO "${runtimeRole}";
GRANT EXECUTE ON FUNCTION auth_issue_session(uuid, uuid, text, text, bigint, timestamptz) TO "${runtimeRole}";
GRANT EXECUTE ON FUNCTION auth_resolve_session(text) TO "${runtimeRole}";
GRANT EXECUTE ON FUNCTION auth_revoke_session(text) TO "${runtimeRole}";
GRANT EXECUTE ON FUNCTION auth_revoke_all_my_sessions() TO "${runtimeRole}";
GRANT EXECUTE ON FUNCTION admin_mutate_object_access(uuid, uuid, text, uuid, text, text, text, text) TO "${runtimeRole}";
GRANT EXECUTE ON FUNCTION admin_list_store_grants(uuid, uuid) TO "${runtimeRole}";

GRANT SELECT ON store_access_admin, access_audit TO "${runtimeRole}";
