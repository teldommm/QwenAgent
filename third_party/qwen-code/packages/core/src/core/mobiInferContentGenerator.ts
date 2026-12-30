// SPDX-License-Identifier: Apache-2.0
import type {
  EmbedContentResponse,
  GenerateContentParameters,
  GenerateContentResponse,
} from '@google/genai';
import type { ContentGenerator } from './contentGenerator.js';
import type { RequestContext } from './openaiContentGenerator/types.js';
import { OpenAIContentConverter as wire } from './openaiContentGenerator/converter.js';
import { StreamingToolCallParser } from './openaiContentGenerator/streamingToolCallParser.js';
import { TaggedThinkingParser } from './openaiContentGenerator/taggedThinkingParser.js';
import { getToolCallPreparations } from './tool-call-preparation.js';

interface LocalEndpoint {
  readonly baseUrl: string;
  readonly model: string;
  readonly context: number;
  readonly compact?: (tools: Awaited<ReturnType<typeof wire.convertLlmToolsToOpenAI>>) =>
    Awaited<ReturnType<typeof wire.convertLlmToolsToOpenAI>>;
  // Bound in the Node bootstrap. Only this transport can supply the bearer.
  readonly infer: typeof globalThis.fetch;
}

type Frame = Parameters<typeof wire.convertOpenAIChunkToLlm>[0];
type Completion = Parameters<typeof wire.convertOpenAIResponseToLlm>[0];

// SSE boundaries are independent of TCP reads and UTF-8 code points.
async function* events(response: Response): AsyncGenerator<string> {
  if (!response.body) throw new Error('Empty MobiInfer response');
  const reader = response.body.getReader();
  const decoder = new TextDecoder('utf-8', { fatal: true });
  let pending = '';
  let fields: string[] = [];
  let size = 0;
  try {
    while (true) {
      const { done, value } = await reader.read();
      if (done) throw new Error('MobiInfer stream ended before [DONE]');
      pending += decoder.decode(value, { stream: true });
      let end: number;
      while ((end = pending.indexOf('\n')) >= 0) {
        const line = pending.slice(0, end).replace(/\r$/, '');
        pending = pending.slice(end + 1);
        size += line.length + 1;
        if (size > 4194304) throw new Error('Oversized MobiInfer event');
        if (line === '') {
          if (fields.length) yield fields.join('\n');
          fields = [];
          size = 0;
        } else if (line.startsWith('data:')) {
          fields.push(line.slice(5).replace(/^ /, ''));
        } else if (line === 'event: error') {
          throw new Error('MobiInfer reported a stream error');
        }
      }
      if (pending.length > 4194304) throw new Error('Oversized MobiInfer line');
    }
  } finally {
    await reader.cancel().catch(() => undefined);
    reader.releaseLock();
  }
}

function validateCalls(calls: unknown): void {
  if (calls == null) return;
  if (!Array.isArray(calls)) throw new Error('Invalid function calls');
  const ids = new Set<string>();
  for (const call of calls) {
    if (typeof call?.id !== 'string' || !call.id || ids.has(call.id) ||
        !call.function?.name || typeof call.function.arguments !== 'string') {
      throw new Error('Invalid function identity');
    }
    ids.add(call.id);
    const args: unknown = JSON.parse(call.function.arguments);
    if (!args || typeof args !== 'object' || Array.isArray(args)) {
      throw new Error('Expected a JSON object for tool arguments');
    }
  }
}

export class MobiInferContentGenerator implements ContentGenerator {
  constructor(private readonly endpoint: LocalEndpoint) {}

  private async request(input: GenerateContentParameters, stream: boolean) {
    const cfg = input.config;
    const signal = AbortSignal.any([
      AbortSignal.timeout(600_000),
      ...(cfg?.abortSignal ? [cfg.abortSignal] : []),
    ]);
    signal.throwIfAborted();
    const context: RequestContext = {
      model: this.endpoint.model, modalities: {}, startTime: Date.now(),
      toolResultContentFormat: 'string', splitToolMedia: true,
      responseParsingOptions: { taggedThinkingTags: true },
      maxOutputTokens: Math.min(cfg?.maxOutputTokens ?? 1536, this.endpoint.context - 1),
      ...(stream ? { toolCallParser: new StreamingToolCallParser(),
        taggedThinkingParser: new TaggedThinkingParser() } : {}),
    };
    const declarations = cfg?.tools?.length ? await wire.convertLlmToolsToOpenAI(cfg.tools) : [];
    const tools = this.endpoint.compact?.(declarations) ?? declarations;
    const mode = cfg?.toolConfig?.functionCallingConfig?.mode;
    const body = {
      model: context.model, stream,
      messages: wire.convertLlmRequestToOpenAI(input, context),
      max_tokens: context.maxOutputTokens,
      temperature: cfg?.temperature, top_p: cfg?.topP, stop: cfg?.stopSequences,
      ...(stream ? { stream_options: { include_usage: true } } : {}),
      ...(tools.length && mode !== 'NONE' ? {
        tools, tool_choice: mode === 'ANY' ? 'required' : 'auto',
      } : {}),
      ...(cfg?.responseMimeType === 'application/json'
        ? { response_format: { type: 'json_object' } } : {}),
    };
    const response = await this.endpoint.infer(this.endpoint.baseUrl + '/chat/completions', {
      method: 'POST', signal, redirect: 'error',
      headers: { 'Content-Type': 'application/json', Accept: stream ? 'text/event-stream' : 'application/json' },
      body: JSON.stringify(body),
    });
    if (!response.ok) {
      await response.body?.cancel().catch(() => undefined);
      throw new Error('MobiInfer HTTP ' + response.status);
    }
    return { response, context, signal };
  }

  async generateContent(input: GenerateContentParameters): Promise<GenerateContentResponse> {
    const { response, context, signal } = await this.request(input, false);
    const data = (await response.json()) as Completion;
    signal.throwIfAborted();
    const choice = data.choices?.[0];
    if (!choice?.message || !choice.finish_reason || 'error' in data) {
      throw new Error('Incomplete MobiInfer completion');
    }
    validateCalls(choice.message.tool_calls);
    if (choice.message.tool_calls?.length && choice.finish_reason === 'length') {
      throw new Error('Truncated MobiInfer tool call');
    }
    return wire.convertOpenAIResponseToLlm(data, context);
  }

  async generateContentStream(input: GenerateContentParameters): Promise<AsyncGenerator<GenerateContentResponse>> {
    const { response, context, signal } = await this.request(input, true);
    return this.consume(response, context, signal);
  }

  private async *consume(response: Response, context: RequestContext, signal: AbortSignal) {
    let terminal: GenerateContentResponse | undefined;
    const calls = new Map<number, { id: string; function: { name: string; arguments: string } }>();
    for await (const event of events(response)) {
      signal.throwIfAborted();
      if (event.trim() === '[DONE]') {
        if (!terminal) throw new Error('Missing MobiInfer finish reason');
        yield terminal;
        return;
      }
      const frame = JSON.parse(event) as Frame;
      if ('error' in frame || !Array.isArray(frame.choices) || frame.choices.length > 1) {
        throw new Error('Invalid MobiInfer event');
      }
      const choice = frame.choices[0];
      if (terminal && choice) throw new Error('Unexpected data after MobiInfer finish');
      for (const delta of choice?.delta?.tool_calls ?? []) {
        if (!Number.isInteger(delta.index) || delta.index < 0 || delta.index >= 128)
          throw new Error('Invalid tool index');
        const call = calls.get(delta.index) ?? { id: '', function: { name: '', arguments: '' } };
        if (delta.id && call.id && delta.id !== call.id) throw new Error('Conflicting tool IDs');
        if (delta.id) call.id = delta.id;
        call.function.name += delta.function?.name ?? '';
        call.function.arguments += delta.function?.arguments ?? '';
        calls.set(delta.index, call);
      }
      if (choice?.finish_reason && calls.size) {
        if (choice.finish_reason === 'length') throw new Error('Truncated MobiInfer tool call');
        validateCalls([...calls.values()]);
      }
      const result = wire.convertOpenAIChunkToLlm(frame, context);
      if (choice?.finish_reason) {
        terminal = result;
      } else if (terminal) {
        if (result.usageMetadata) terminal.usageMetadata = result.usageMetadata;
      } else if (result.candidates?.[0]?.content?.parts?.length ||
                 result.usageMetadata || getToolCallPreparations(result).length) {
        yield result;
      }
    }
  }

  async embedContent(): Promise<EmbedContentResponse> {
    throw new Error('Embedding models are disabled in the Android profile');
  }
}
