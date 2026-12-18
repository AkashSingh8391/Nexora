-- Re-arm legacy failures only while the file is still in the tray,
-- the automatic match agrees with the intent and no review owns it.
UPDATE tenant_common.document_filing df
SET attempts = 0
WHERE df.status = 'EXCEPTION' AND df.method = 'AUTO'
  AND df.last_error LIKE 'financial year not determinable (no extraction, no correction)%destination undeterminable%'
  AND EXISTS (
    SELECT 1 FROM tenant_common.files f
    JOIN tenant_common.document_confidence c ON c.document_id = f.id
      AND c.tenant_id = f.tenant_id AND c.firm_id = f.firm_id
    JOIN tenant_common.document_classification m ON m.document_id = f.id
      AND m.tenant_id = f.tenant_id AND m.firm_id = f.firm_id
    WHERE f.id = df.document_id AND f.tenant_id = df.tenant_id AND f.firm_id = df.firm_id
      AND f.deleted_at IS NULL AND f.client_file_id IS NULL AND f.folder_id IS NULL
      AND c.decision = 'AUTO_PROCESS' AND m.matched_client_id = df.client_id
  )
  AND NOT EXISTS (
    SELECT 1 FROM tenant_common.document_review_queue q
    WHERE q.document_id = df.document_id AND q.tenant_id = df.tenant_id AND q.firm_id = df.firm_id
  );
