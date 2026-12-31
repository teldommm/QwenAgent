import test from 'node:test';
import assert from 'node:assert/strict';
import {mkdtempSync, mkdirSync, writeFileSync, copyFileSync, rmSync} from 'node:fs';
import {spawnSync} from 'node:child_process';
import {tmpdir} from 'node:os';
import {join} from 'node:path';

function run(env) {
  const dir = mkdtempSync(join(tmpdir(), 'mobile-bridge-'));
  try {
    mkdirSync(join(dir,'qwen-code'));
    mkdirSync(join(dir,'runtime'));
    for (const file of ['bridge.mjs','runtime/mobile.mjs'])
      copyFileSync(new URL(file,import.meta.url),join(dir,file));
    writeFileSync(join(dir,'qwen-code/cli-entry.js'), `
      const config = globalThis.__localAgentAndroid;
      config.infer(config.baseUrl + '/chat/completions', {
        method:'POST', body:JSON.stringify({model:config.model,max_tokens:600})
      }).then(body => console.log(JSON.stringify({body,context:config.context,compact:config.compactAt})));
    `);
    writeFileSync(join(dir,'mock.mjs'), `
      globalThis.fetch = async (_,init) => JSON.parse(init.body);
      await import('./bridge.mjs');
    `);
    return spawnSync(process.execPath,['mock.mjs'],{
      cwd:dir, input:'x'.repeat(32), encoding:'utf8',
      env:{OPENAI_BASE_URL:'http://127.0.0.1:8000/v1', LOCAL_AGENT_TEMPERATURE:'0.3', ...env}
    });
  } finally { rmSync(dir,{recursive:true,force:true}); }
}
test('selected model, actual context, compression and sampler settings reach the adapter', () => {
  const out = run({OPENAI_MODEL:'Qwen3.5-9B', LOCAL_AGENT_CONTEXT:'8192', LOCAL_AGENT_COMPACT:'70',
    LOCAL_AGENT_SAMPLING:'{"top_p":0.95,"top_k":20,"min_p":0.05,"repeat_penalty":1.1,"max_tokens":512}'});
  assert.equal(out.status,0,out.stderr);
  assert.deepEqual(JSON.parse(out.stdout),{context:8192,compact:0.7,
    body:{model:'Qwen3.5-9B',max_tokens:512,temperature:0.3,top_p:0.95,top_k:20,min_p:0.05,repeat_penalty:1.1}});
});
test('Auto leaves sampling alone and does not increase an agent output limit', () => {
  const out = run({OPENAI_MODEL:'Qwen4-35B-A3B', LOCAL_AGENT_CONTEXT:'16384',
    LOCAL_AGENT_SAMPLING:'{"max_tokens":4096}'});
  assert.equal(out.status,0,out.stderr);
  assert.deepEqual(JSON.parse(out.stdout),{context:16384,
    body:{model:'Qwen4-35B-A3B',max_tokens:600,temperature:0.3}});
});
test('missing or malformed model options are rejected', () => {
  for (const env of [{},{OPENAI_MODEL:'--bad',LOCAL_AGENT_CONTEXT:'8192'},
      {OPENAI_MODEL:'Qwen3',LOCAL_AGENT_CONTEXT:'0'}]) {
    const out=run(env);
    assert.notEqual(out.status,0);
    assert.match(out.stderr,/Invalid local model configuration/);
  }
});
