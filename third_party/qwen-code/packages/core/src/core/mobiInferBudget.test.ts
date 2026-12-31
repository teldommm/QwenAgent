// SPDX-License-Identifier: Apache-2.0
import { it, expect, vi } from 'vitest';

it('keeps space for a mobile completion and respects a lower user limit', async () => {
  vi.stubGlobal('__localAgentAndroid', { context: 8192 });
  vi.resetModules();
  try {
    const { ESTIMATE_CLAMP_OVERHEAD_PAD: pad } = await import('./llm-chat-window-budget.js');
    const { clampOutputTokensToWindow: clamp } = await import('./tokenLimits.js');
    expect(pad).toEqual(1228);
    expect(clamp(5000, 8192, pad + 1000)).toEqual(5000);
    expect(clamp(1759, 4096, 1800)).toEqual(1759);
    expect(clamp(5000, 4096, 3896)).toEqual(200);
  } finally {
    vi.unstubAllGlobals();
    vi.resetModules();
  }
}, 60000);
