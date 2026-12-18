-- Week 4 security hardening: tenant_id alone is not enough when a tenant
-- contains more than one firm. These RESTRICTIVE policies AND with the
-- existing table policies, so an app connection must match both verified
-- session GUCs even when it has a client_file grant.
DO $$
DECLARE
    table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY[
        'clients',
        'client_files',
        'folders',
        'files',
        'document_captures',
        'document_categories',
        'document_processing_jobs',
        'document_processing_job_attempts',
        'document_metadata',
        'document_classification',
        'extraction_results',
        'document_confidence',
        'document_review_queue',
        'document_corrections',
        'document_filing'
    ] LOOP
        IF to_regclass(format('tenant_common.%I', table_name)) IS NOT NULL THEN
            EXECUTE format('DROP POLICY IF EXISTS %I ON tenant_common.%I', table_name || '_firm_scope', table_name);
            EXECUTE format(
                'CREATE POLICY %I ON tenant_common.%I AS RESTRICTIVE FOR ALL
                 USING (firm_id::text = current_setting(''app.current_firm'', true))
                 WITH CHECK (firm_id::text = current_setting(''app.current_firm'', true))',
                table_name || '_firm_scope', table_name
            );
        END IF;
    END LOOP;
END $$;

-- The recursion-safe folder view is a SECURITY DEFINER-style bypass of the
-- base table RLS, so its explicit predicate must also include the firm GUC.
CREATE OR REPLACE VIEW tenant_common.folders_tenant_v AS
    SELECT * FROM tenant_common.folders
    WHERE tenant_id::text = current_setting('app.current_tenant', true)
      AND firm_id::text = current_setting('app.current_firm', true);
GRANT SELECT ON tenant_common.folders_tenant_v TO haawks_app;
