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
const send = globalThis.fetch.bind(globalThis);
globalThis.fetch = async (input, init) => {
  const req = new Request(input, init);
  const url = new URL(req.url);
  if (url.origin !== endpoint.origin || !url.pathname.startsWith('/v1/'))
    throw new Error('Only local inference is enabled');
  req.headers.set('Authorization', 'Bearer ' + secret);
  return send(req, {redirect:'error'});
};
process.argv[1] = '/opt/qwen-code/cli-entry.js';
await import('./qwen-code/cli-entry.js');
