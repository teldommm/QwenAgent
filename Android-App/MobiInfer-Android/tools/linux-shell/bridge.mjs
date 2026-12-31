import { compactTools, search, toolNames } from './runtime/mobile.mjs';
// The first 32 bytes arrive before ACP. Don't put the bearer in argv or process.env.
import { readSync } from 'node:fs';
const buf = Buffer.alloc(32);
for (let offset = 0; offset < buf.length;) {
  const count = readSync(0, buf, offset, buf.length - offset, null);
  if (!count) throw new Error('Missing local credential');
  offset += count;
}
const secret = buf.toString('ascii');
buf.fill(0);
if (!/^[a-zA-Z0-9_-]{32}$/.test(secret)) throw new Error('Invalid local credential');
const endpoint = new URL(process.env.OPENAI_BASE_URL);
if (endpoint.hostname !== '127.0.0.1' || endpoint.protocol !== 'http:') throw new Error('Local endpoint required');
if (endpoint.pathname !== '/v1' || !endpoint.port || endpoint.username || endpoint.password ||
    endpoint.search || endpoint.hash) throw new Error('Invalid inference endpoint');

const send = globalThis.fetch.bind(globalThis);
const web = process.env.LOCAL_AGENT_WEB === '1';
const tools = toolNames(web);
// Only the inference adapter receives this function. Ordinary web tools never
// acquire the model credential, even when a page redirects to localhost.
const infer = async (input, init) => {
  const request = new Request(input, init);
  const url = new URL(request.url);
  if (url.origin !== endpoint.origin || url.pathname !== '/v1/chat/completions' ||
      request.method !== 'POST') throw new Error('Only local chat completions are enabled');
  request.headers.set('Authorization', 'Bearer ' + secret);
  const temperature = Number(process.env.LOCAL_AGENT_TEMPERATURE);
  if (!Number.isFinite(temperature) || temperature < 0 || temperature > 1.5)
    return send(request, {redirect:'error'});
  const body = await request.json();
  body.temperature = temperature;
  const headers = new Headers(request.headers);
  headers.delete('content-length');
  return send(url, {method:'POST', headers, signal:request.signal,
    body:JSON.stringify(body), redirect:'error'});
};
Object.defineProperty(globalThis, '__localAgentAndroid', {
  value: Object.freeze({baseUrl:endpoint.href, model:'Qwen4-35B-A3B',
    context:4096, tools, infer,
    compact: declarations => compactTools(declarations,tools),
    search: web ? search : undefined}),
});
if (!web) globalThis.fetch = async () => { throw new Error('Web access disabled'); };
process.argv[1] = '/opt/qwen-code/cli-entry.js';
await import('./qwen-code/cli-entry.js');
