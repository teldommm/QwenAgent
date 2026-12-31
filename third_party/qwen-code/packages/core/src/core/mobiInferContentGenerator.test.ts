// SPDX-License-Identifier: Apache-2.0
import assert from 'node:assert/strict';
import { it } from 'vitest';
import type { GenerateContentResponse } from '@google/genai';
import { MobiInferContentGenerator } from './mobiInferContentGenerator.js';
import { getToolCallPreparations } from './tool-call-preparation.js';

const input = { model: 'ignored', contents: 'test' };

function frame(tool_calls: unknown[], finish_reason: string | null = null) {
  return { choices: [{ index: 0, delta: { tool_calls }, finish_reason }] };
}

function fragment(index: number, args: string, id?: string, name?: string) {
  return { index, id, type: 'function', function: { name, arguments: args } };
}

function stream(frames: unknown[], done = true) {
  const events = frames.map((f) => 'data: ' + JSON.stringify(f) + '\r\n\r\n');
  if (done) events.push('data: [DONE]\n\n');
  const bytes = new TextEncoder().encode(events.join(''));
  return new Response(new ReadableStream({
    start(controller) {
      // Split even multi-byte characters and CR/LF boundaries.
      for (const byte of bytes) controller.enqueue(Uint8Array.of(byte));
      controller.close();
    },
  }));
}

function agent(response: Response, requests: string[] = []) {
  return new MobiInferContentGenerator({
    baseUrl: 'http://127.0.0.1:8080/v1',
    model: 'Qwen3-Coder-30B-A3B',
    context: 8192,
    maxOutputTokens: 4097,
    infer: async (_, init) => {
      requests.push(String(init?.body));
      return response;
    },
  });
}

it('assembles two calls in index order and withholds preparations until DONE', async () => {
  const requests: string[] = [];
  const response = stream([
    { choices: [{ delta: { reasoning_content: 'мысль' }, finish_reason: null }] },
    frame([fragment(1, '{"path":"', 'b', 'glob'), fragment(0, '{"path":', 'a', 'read_')]),
    frame([fragment(0, '"тест"}', undefined, 'file'), fragment(1, 'js"}')]),
    frame([], 'tool_calls'),
    { choices: [], usage: { prompt_tokens: 144, completion_tokens: 20, total_tokens: 164 } },
  ]);
  const result: GenerateContentResponse[] = [];
  for await (const chunk of await agent(response, requests).generateContentStream(input)) result.push(chunk);
  const terminal = result.pop();
  assert.ok(result.some(r => r.candidates?.[0]?.content?.parts?.some(p => p.thought)));
  assert.ok(result.every(r => !r.functionCalls?.length && !getToolCallPreparations(r).length));
  assert.deepEqual(terminal?.functionCalls?.map(c => [c.id, c.name, c.args]), [
    ['a', 'read_file', { path: 'тест' }], ['b', 'glob', { path: 'js' }],
  ]);
  assert.equal(terminal?.usageMetadata?.promptTokenCount, 144);
  assert.equal(JSON.parse(requests[0]).max_tokens, 4097);
});

it('rejects broken calls, missing DONE, conflicting and duplicate IDs without releasing tools', async () => {
  const call = fragment(0, '{}', 'a', 'edit');
  for (const response of [
    stream([frame([fragment(0, '{"path":', 'a', 'edit')], 'tool_calls')]),
    stream([frame([call], 'length')]),
    stream([frame([call], 'tool_calls')], false),
    stream([frame([call]), frame([fragment(0, '', 'b')], 'tool_calls')]),
    stream([frame([call, fragment(1, '{}', 'a', 'edit')], 'tool_calls')]),
    stream([frame([fragment(1, '{}', 'b', 'edit')], 'tool_calls')]),
    stream([frame([], 'tool_calls')]),
  ]) {
    const emitted: GenerateContentResponse[] = [];
    await assert.rejects(async () => {
      for await (const chunk of await agent(response).generateContentStream(input)) emitted.push(chunk);
    });
    assert.ok(emitted.every(r => !r.functionCalls?.length && !getToolCallPreparations(r).length));
  }
});

it('cancels a pending tool call before handing it to the agent', async () => {
  const stop = new AbortController();
  const client = agent(stream([frame([fragment(0, '{}', 'a', 'edit')], 'tool_calls')]));
  const output = await client.generateContentStream({ ...input, config: { abortSignal: stop.signal } });
  stop.abort();
  await assert.rejects(output.next(), { name: 'AbortError' });
});

it('keeps restored tool IDs and isolates an unrelated prompt', async () => {
  const requests: string[] = [];
  const history = [
    { role: 'user', parts: [{ text: 'old task' }] },
    { role: 'model', parts: ['a','b'].map(id => ({ functionCall: { name: 'glob', id, args: {} } })) },
    { role: 'user', parts: ['b','a'].map(id => ({ functionResponse: { name: 'glob', id, response: { output: id } } })) },
  ];
  const reply = () => Response.json({ choices: [{ message: { role: 'assistant', content: 'ok' }, finish_reason: 'stop' }] });
  await agent(reply(), requests).generateContent({ ...input, contents: history });
  const messages = JSON.parse(requests[0]).messages;
  assert.deepEqual(messages[1].tool_calls.map((c: { id: string }) => c.id), ['a','b']);
  assert.deepEqual(messages.slice(2).map((m: { tool_call_id: string }) => m.tool_call_id).sort(), ['a','b']);
  await agent(reply(), requests).generateContent({ ...input, config: { maxOutputTokens: 256 } });
  assert.equal(JSON.parse(requests[1]).max_tokens, 256);
  assert.ok(!requests[1].includes('old task') && !requests[1].includes('tool_call_id'));
  await assert.rejects(agent(reply(), requests).generateContent({
    ...input, contents: [history[0], history[1], history[2], history[2]],
  }), /Unmatched tool result/);
  assert.equal(requests.length, 2);
});
