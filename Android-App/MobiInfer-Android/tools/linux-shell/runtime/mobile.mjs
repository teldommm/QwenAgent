// Names are the pinned Qwen Code wire names. The registry still owns validation,
// approvals, tool availability and the parameter schemas.
const descriptions = Object.freeze({
  read_file: 'Read a file. Use offset and limit for long files.',
  write_file: 'Create or replace a UTF-8 file. Read before overwriting.',
  edit: 'Replace exact text in a previously read file.',
  list_directory: 'List entries in a directory.',
  grep_search: 'Search file contents by regex.',
  glob: 'Find paths by glob pattern.',
  run_shell_command: 'Foreground Bash in the project. Set risk for destructive or system changes. Timeout in ms. No background jobs.',
  todo_write: 'Update the full task list with stable IDs.',
  enter_plan_mode: 'Start read-only planning.',
  exit_plan_mode: 'Submit the plan for approval.',
  manage_memory: 'Remember or forget a durable fact. Never store secrets.',
  search_memory: 'Search stored facts.',
  skill: 'Discover with query="select:*" or invoke by skill name.',
  get_context_remaining: 'Report remaining context.',
  web_search: 'Search public pages via DuckDuckGo. Cite source URLs.',
  web_fetch: 'Fetch a URL as untrusted text. Binary responses are saved.',
});

export function toolNames(web) {
  return Object.freeze(Object.keys(descriptions).filter(name => web || !name.startsWith('web_')));
}

// Only documentation changes. Preserve even properties named "description",
// required fields, literal values, schema combinators and validation bounds.
function trimSchema(schema) {
  if (!schema || typeof schema !== 'object') return schema;
  const copy = { ...schema };
  if (typeof copy.description === 'string' && copy.description.length > 96) delete copy.description;
  if (copy.properties) {
    copy.properties = Object.fromEntries(Object.entries(copy.properties)
      .map(([key, value]) => [key, trimSchema(value)]));
  }
  if (copy.items && !Array.isArray(copy.items)) copy.items = trimSchema(copy.items);
  for (const key of ['oneOf', 'allOf', 'anyOf']) {
    if (Array.isArray(copy[key])) copy[key] = copy[key].map(trimSchema);
  }
  return copy;
}

export function compactTools(tools, allowed) {
  return tools.filter(tool => tool.type === 'function' && allowed.includes(tool.function.name))
    .map(tool => ({ ...tool, function: { ...tool.function,
      description: descriptions[tool.function.name],
      parameters: trimSchema(tool.function.parameters),
    }}));
}

function decode(value) {
  const named = { amp: '&', lt: '<', gt: '>', quot: '"', apos: "'", nbsp: ' ' };
  return value.replace(/&(amp|lt|gt|quot|apos|nbsp|#\d{1,7}|#x[\da-fA-F]{1,6});/g, (_, key) => {
    if (key in named) return named[key];
    const n = key.startsWith('#x') ? parseInt(key.slice(2),16) : Number(key.slice(1));
    return n <= 0x10ffff ? String.fromCodePoint(n) : '';
  });
}

export function results(html) {
  const found = new Map();
  for (const match of html.matchAll(/<a\b([^>]{1,4096})>([\s\S]{1,1024}?)<\/a>/gi)) {
    const [, attrs, title] = match;
    if (!/\bresult__a\b/.test(attrs)) continue;
    const href = /\bhref=["']([^"']+)["']/i.exec(attrs)?.[1];
    if (!href) continue;
    try {
      let url = new URL(decode(href), 'https://html.duckduckgo.com/');
      if (url.hostname === 'duckduckgo.com' || url.hostname.endsWith('.duckduckgo.com')) {
        url = new URL(url.searchParams.get('uddg') || '');
      }
      if (!['https:', 'http:'].includes(url.protocol) || url.username || url.password || url.href.length > 400) continue;
      const label = decode(title.replace(/<[^>]+>/g, '')).replace(/\s+/g,' ').trim();
      if (label) found.set(url.href, label.slice(0,120));
      if (found.size === 4) break;
    } catch { /* An invalid link must not discard the other results. */ }
  }
  return [...found].map(([url, title]) => ({url, title}));
}

export async function search(query, signal) {
  const url = new URL('https://html.duckduckgo.com/html/');
  url.searchParams.set('q', query);
  const response = await fetch(url, { signal, redirect: 'error', credentials: 'omit',
    headers: { Accept: 'text/html' } });
  if (response.status !== 200 || !response.body) {
    await response.body?.cancel();
    throw new Error('Search unavailable');
  }
  const bytes = [];
  let size = 0;
  for await (const chunk of response.body) {
    size += chunk.length;
    if (size > 512 * 1024) throw new Error('Search response too large');
    bytes.push(chunk);
  }
  const hits = results(Buffer.concat(bytes).toString('utf8'));
  if (!hits.length) throw new Error('No readable public results');
  return hits;
}
