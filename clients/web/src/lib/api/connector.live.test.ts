// @vitest-environment node
import { expect, it } from 'vitest';
import axios from 'axios';
import JSZip from 'jszip';

const port = process.env.TEST_CONNECTOR_PORT;
it.skipIf(!port)('uses the web API client against the isolated Spring connector server', async () => {
  expect(port).toMatch(/^\d+$/);
  axios.defaults.baseURL = 'http://127.0.0.1:' + port;
  axios.defaults.proxy = false;
  const { useAuthStore } = await import('../../features/auth/store');
  useAuthStore.setState({accessToken:process.env.TEST_CONNECTOR_TOKEN});
  const {connectorApi: api} = await import('./connector');
  const destination = process.env.TEST_CLIENT_FILE!;
  expect((await api.supported()).captureAllowed).toBe(true);
  await api.connect({sourceType:'local_folder',scope:{root:'invoices'}});
  const sources = await api.sources('local_folder');
  expect(sources).toEqual([{path:'invoices',count:1}]);
  const fill = await api.backfill('local_folder',destination,['invoices']);
  expect(fill.report.captured).toBe(1);
  const data = await new JSZip().file('tax/year.pdf','receipt').generateAsync({type:'arraybuffer'});
  const file = new File([data],'archive.zip',{type:'application/zip'});
  const run = await api.importZip(file,destination);
  expect((await api.report(run.importId)).captured).toBe(1);
  expect((await api.importZip(file,destination)).report.skipped).toBe(1);
  expect((await api.disconnect('local_folder')).disconnected).toBe(true);
},30000);
