#!/usr/bin/env node
// Host transport for pi-agent-core. No model SDK, credential loader or local tools.
import { createInterface } from 'node:readline';
import { runAgentLoop } from '@earendil-works/pi-agent-core';
import { createAssistantMessageEventStream } from '@earendil-works/pi-ai';

const input = createInterface({input: process.stdin, crlfDelay: Infinity, terminal: false});
const lines = input[Symbol.asyncIterator]();
const object = v => v !== null && typeof v === 'object' && !Array.isArray(v);
class ProtocolError extends Error {}
function check(ok, message) { if (!ok) throw new ProtocolError(message); }
function emit(type, fields = {}) { process.stdout.write(JSON.stringify({type, ...fields}) + '\n'); }
async function read(type) {
  const {done, value} = await lines.next();
  check(!done, `expected ${type}, got EOF`);
  let packet;
  try { packet = JSON.parse(value); }
  catch { throw new ProtocolError('invalid JSON'); }
  check(object(packet) && packet.type === type, `expected ${type}`);
  return packet;
}
function textOf(packet) {
  check(packet.text == null || typeof packet.text === 'string', 'invalid text');
  return packet.text ?? '';
}

// These are proxies. Pi validates only the private, empty invocation envelope.
// The host already has the original arguments, schema and authorization policy.
const tools = new Map();
function proxy(name, description = '') {
  check(typeof name === 'string' && name.length, 'invalid tool name');
  if (!tools.has(name)) tools.set(name, {
    name, label: name, description, parameters: {type: 'object', properties: {}},
    async execute(id) {
      emit('tool', {id});
      const packet = await read('result');
      check(packet.id === id, 'result id mismatch');
      return {content: [{type: 'text', text: textOf(packet)}], details: {}};
    },
  });
}
const context = {messages: [], tools: []};
const model = {id: 'host', api: 'host', provider: 'host'};
async function hostStream() {
  emit('model');
  const reply = await read('reply');
  const text = textOf(reply);
  const calls = reply.calls === undefined ? [] : reply.calls;
  check(Array.isArray(calls), 'invalid calls');
  const ids = new Set();
  const content = text ? [{type: 'text', text}] : [];
  for (const call of calls) {
    check(object(call) && typeof call.id === 'string' && call.id.length && !ids.has(call.id), 'invalid or duplicate call id');
    ids.add(call.id);
    check(call.arguments === undefined || typeof call.arguments === 'string', 'invalid arguments field');
    // Unknown/late-bound tool names must reach the host as well.
    proxy(call.name);
    content.push({type: 'toolCall', id: call.id, name: call.name, arguments: {}});
  }
  context.tools.splice(0, context.tools.length, ...tools.values());
  const stopReason = calls.length ? 'toolUse' : 'stop';
  const stream = createAssistantMessageEventStream();
  const zero = {input: 0, output: 0, cacheRead: 0, cacheWrite: 0};
  const message = {role: 'assistant', content, stopReason, timestamp: Date.now(),
    api: model.api, provider: model.provider, model: model.id,
    usage: {...zero, totalTokens: 0, cost: {...zero, total: 0}}};
  stream.push({type: 'done', reason: stopReason, message});
  stream.end();
  return stream;
}

async function main() {
  const start = await read('start');
  check(Array.isArray(start.tools), 'invalid tools');
  for (const tool of start.tools) {
    check(object(tool) && (tool.description === undefined || typeof tool.description === 'string') &&
      (tool.parameters === undefined || object(tool.parameters)), 'invalid tool definition');
    proxy(tool.name, tool.description);
  }
  context.tools = [...tools.values()];
  const config = {
    model, toolExecution: 'sequential', convertToLlm: () => [],
    finishTurn({context, newMessages}) {
      // Pi holds only the active step, never an independent conversation history.
      context.messages.length = 0;
      newMessages.length = 0;
    },
  };
  await runAgentLoop([], context, config, async event => {
    // Pi converts execute() exceptions to tool failures. An IPC failure instead
    // must abort before Pi starts another tool or asks for another model reply.
    if (event.type === 'tool_execution_end' && event.isError) {
      throw new ProtocolError('tool exchange failed: expected matching result');
    }
  }, undefined, hostStream);
  emit('done');
}
try { await main(); }
catch (error) {
  emit('error', {message: error instanceof ProtocolError ? error.message : 'Pi core failed'});
  process.exitCode = 1;
} finally {
  input.close();
  process.stdin.destroy();
}
