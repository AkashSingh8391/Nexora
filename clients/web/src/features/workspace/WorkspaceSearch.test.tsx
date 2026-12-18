import { cleanup, fireEvent, render, screen } from '@testing-library/react';
import { MemoryRouter, useLocation } from 'react-router-dom';
import { afterEach, expect, it, vi } from 'vitest';
import WorkspaceSearch from './WorkspaceSearch';

const search = vi.hoisted(() => vi.fn());
vi.mock('../../lib/api/capture', () => ({captureApi: {search}}));
function Path() {
  const location = useLocation();
  return <output>{location.pathname + location.search}</output>;
}
function setup() {
  render(<MemoryRouter><WorkspaceSearch preview={false} initial="" /><Path /></MemoryRouter>);
  const input = screen.getByRole('combobox');
  fireEvent.focus(input);
  fireEvent.change(input, {target: {value: 'vat'}});
  return input;
}
afterEach(() => { cleanup(); search.mockReset(); });
it('opens the selected document in its client file', async () => {
  search.mockResolvedValue([{documentId:'doc', clientFileId:'file', originalName:'VAT.pdf', clientName:'Sample'}]);
  const input = setup();
  await screen.findByRole('option');
  expect(search).toHaveBeenCalledWith({q:'vat',limit:5});
  fireEvent.keyDown(input, {key:'ArrowDown'});
  expect(screen.getByRole('option').getAttribute('aria-selected')).toBe('true');
  fireEvent.submit(screen.getByRole('search'));
  expect(screen.getByText('/files/file?document=doc')).toBeTruthy();
});
it('dismisses empty suggestions and keeps full search available', async () => {
  search.mockResolvedValue([]);
  const input = setup();
  await screen.findByText('No matching documents');
  fireEvent.keyDown(input, {key:'Escape'});
  expect(screen.queryByRole('listbox')).toBeNull();
  fireEvent.submit(screen.getByRole('search'));
  expect(screen.getByText('/staff/search?q=vat')).toBeTruthy();
});
