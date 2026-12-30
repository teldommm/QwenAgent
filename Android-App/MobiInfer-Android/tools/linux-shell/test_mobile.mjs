import test from 'node:test';
import assert from 'node:assert/strict';
import { compactTools, results, search, toolNames } from './runtime/mobile.mjs';

test('local schemas preserve constraints, without activating disabled tools', () => {
  const params = {type:'object', properties:{
    description:{type:'string', description:'a'.repeat(500)},
    jobs:{type:'array',items:{type:'string',enum:['a','b']}},
  }, required:['description'],additionalProperties:false};
  const source = ['run_shell_command','agent','web_fetch','web_search','read_file'].map(name =>
    ({type:'function',function:{name,parameters:params}}));
  const offline = compactTools(source,toolNames(false));
  assert.deepEqual(offline.map(t => t.function.name), ['run_shell_command','read_file']);
  assert.equal(compactTools(source,toolNames(true)).length,4);
  const schema = offline[0].function.parameters;
  assert.deepEqual(schema.properties.description,{type:'string'});
  assert.deepEqual(schema.properties.jobs,params.properties.jobs);
  assert.deepEqual(schema.required,params.required);
  assert.equal(schema.additionalProperties,false);
  assert.equal(params.properties.description.description.length,500);
});

const fixture = '<a class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.org%2Fdoc&amp;x=1">Docs &amp; <b>guide</b></a>';
test('search decodes public candidates without opening the links', async t => {
  const hits = [{url:'https://example.org/doc', title:'Docs & guide'}];
  assert.deepEqual(results(fixture.repeat(2)+'<a href="javascript:x" class="result__a">no</a>'),hits);
  const request = t.mock.method(globalThis,'fetch',async (url, opts) => {
    assert.equal(url.origin,'https://html.duckduckgo.com');
    assert.equal(url.searchParams.get('q'),'a & b');
    assert.equal(opts.redirect,'error');
    assert.equal(opts.credentials,'omit');
    assert.equal(opts.headers.Authorization,undefined);
    return new Response(fixture);
  });
  assert.deepEqual(await search('a & b',new AbortController().signal),hits);
  assert.equal(request.mock.callCount(),1);
});

test('blocked, malformed and oversized search responses fail closed', async t => {
  for (const reply of [new Response('',{status:403}), new Response('captcha'), new Response('x'.repeat(530000))]) {
    const mock = t.mock.method(globalThis,'fetch',async () => reply);
    await assert.rejects(search('query',new AbortController().signal));
    mock.mock.restore();
  }
});
