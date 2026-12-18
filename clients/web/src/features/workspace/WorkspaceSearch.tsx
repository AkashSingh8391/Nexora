import { useEffect, useId, useState } from 'react';
import { useNavigate } from 'react-router-dom';
import { captureApi, type DocumentSearchHit } from '../../lib/api/capture';
import { docDisplayName } from '../files/components/shared';
import { Art } from '../onboarding/Onboarding';
import './workspace-search.css';

export default function WorkspaceSearch({initial, preview}: {initial: string; preview: boolean}) {
  const navigate = useNavigate();
  const id = useId();
  const [value, setValue] = useState(initial);
  const [focused, setFocused] = useState(false);
  const [active, setActive] = useState(-1);
  const [hits, setHits] = useState<DocumentSearchHit[]>([]);
  const [status, setStatus] = useState('');
  const q = value.trim();
  const open = focused && !preview && q.length >= 2;
  function reset(show: boolean) {
    setFocused(show);
    setActive(-1);
    setHits([]);
    setStatus('Searching...');
  }

  useEffect(() => {
    if (!open) return;
    let stale = false;
    const timer = setTimeout(async () => {
      try {
        const rows = await captureApi.search({q, limit: 5});
        if (stale) return;
        setHits(rows.slice(0, 5));
        setStatus(rows.length ? '' : 'No matching documents');
      } catch {
        if (!stale) setStatus('Suggestions unavailable. Press Enter to search.');
      }
    }, 250);
    return () => { stale = true; clearTimeout(timer); };
  }, [open, q]);

  function select(hit?: DocumentSearchHit) {
    reset(false);
    if (hit?.clientFileId) {
      navigate('/files/' + encodeURIComponent(hit.clientFileId) + '?document=' + encodeURIComponent(hit.documentId));
    } else {
      navigate((preview ? '/designs/staff-search' : '/staff/search') + '?q=' + encodeURIComponent(hit?.originalName || q));
    }
  }

  return <form className="ws-bar-search" role="search" onSubmit={e => {
    e.preventDefault();
    select(hits[active]);
  }}>
    <input type="search" name="q" aria-label="Search workspace" placeholder="Search documents"
      autoComplete="off" role="combobox" aria-autocomplete="list" aria-expanded={open}
      aria-controls={open ? id : undefined} aria-activedescendant={active >= 0 ? id + '-' + active : undefined}
      value={value} onFocus={() => setFocused(true)} onBlur={() => reset(false)}
      onChange={e => {
        if (q !== e.target.value.trim()) reset(true);
        setValue(e.target.value);
      }}
      onKeyDown={e => {
        if (e.key === 'Escape' && open) { e.preventDefault(); reset(false); }
        if (hits.length && (e.key === 'ArrowDown' || e.key === 'ArrowUp')) {
          e.preventDefault();
          setActive(e.key === 'ArrowDown' ? (active + 1) % hits.length : active <= 0 ? hits.length - 1 : active - 1);
        }
      }} />
    <button type="submit" aria-label="Run workspace search"><Art name="search.svg" /></button>
    {open && <div className="ws-suggestions" onMouseDown={e => e.preventDefault()}>
      <div id={id} role="listbox" aria-label="Matching documents">
        {hits.map((hit, i) => <div key={hit.documentId} role="option" id={id + '-' + i}
          aria-selected={i === active} onClick={() => select(hit)}>
          <strong>{docDisplayName(hit.originalName) || 'Document'}</strong>
          <small>{hit.clientName || hit.documentType}</small>
        </div>)}
      </div>
      {status && <div role="status">{status}</div>}
    </div>}
  </form>;
}
