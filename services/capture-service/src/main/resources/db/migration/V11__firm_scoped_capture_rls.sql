-- Firm-level second isolation layer for capture data. The verified firm
-- claim is carried by app.current_firm; missing context denies all rows.
DO $$
DECLARE
    table_name TEXT;
BEGIN
    FOREACH table_name IN ARRAY ARRAY[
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
