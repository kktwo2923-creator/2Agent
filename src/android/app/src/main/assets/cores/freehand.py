#!/usr/bin/env python3
"""Stdio-only host adapter for FreeHand 0.1.6 runtime (upstream main e8dfbed). See FREEHAND-LICENSE.

The unmodified Agent.run_turn is the scheduler. This entry point never starts
FreeHand's filesystem session, built-in model transport, or shell executor.
"""
import json
import sys
import threading
from pathlib import Path

sys.dont_write_bytecode = True
from runtime.agent import Agent, Cancelled
from runtime.providers import Chat


class ProtocolError(Cancelled):
    # Agent treats ordinary tool exceptions as recoverable tool results. A broken
    # channel must instead abort the batch before another call can be claimed.
    pass


def emit(kind, **fields):
    print(json.dumps(dict(type=kind, **fields), separators=(',', ':')), flush=True)


def invalid_constant(_):
    raise ProtocolError('invalid JSON')


def read(kind):
    raw = sys.stdin.buffer.readline()
    if not raw:
        raise ProtocolError(f'expected {kind}, got EOF')
    try:
        packet = json.loads(raw.decode('utf-8'), parse_constant=invalid_constant)
    except (ValueError, RecursionError):
        raise ProtocolError('invalid JSON') from None
    if not isinstance(packet, dict) or packet.get('type') != kind:
        raise ProtocolError(f'expected {kind}')
    return packet


def text_of(packet):
    text = packet.get('text')
    if text is not None and not isinstance(text, str):
        raise ProtocolError('invalid text')
    return text or ''


def name_of(tool):
    if not isinstance(tool, dict) or not isinstance(tool.get('name'), str) or not tool['name']:
        raise ProtocolError('invalid tool name')
    return tool['name']


class HostChat(Chat):
    def digest(self, response, keep_reasoning=True):
        items, calls, reply = super().digest(response, keep_reasoning)
        self.ids = [call['call_id'] for call in calls]
        # FreeHand dispatches one private action, named bash. Map ALL actions,
        # including bash, to this slot. No host argument enters a shell.
        for call in calls:
            call.update(name='bash', arguments='{"command":""}')
        # An empty final is valid on this wire. Suppress FreeHand's empty-answer
        # retries with a private completion marker; leave the actual item intact.
        return items, calls, reply if calls or reply.strip() else '[host completed]'


class HostAgent(Agent):
    def __init__(self, tools):
        # In-memory state only. Do not construct a session or load local config.
        self.cfg = {'status_line': False, 'progress_updates': False}
        # Newer runtime image capture reads h/cfg.workdir only when a transcript
        # contains a local image; this host never sends one, but keep the field
        # defined so the unmodified Agent.run_turn stays on the in-memory path.
        self.h = Path.cwd()
        self.provider = HostChat()
        self.prompt = ''
        self.transcript_sha, self.saved_len, self.saved_bytes = '', 0, 0
        self.edited_pending, self.context_est, self.state_loaded = False, None, False
        self.meta = {'turn': 0, 'tool_calls': 0, 'cost_usd': 0.0, 'cost_known': True,
                     'last_context_tokens': 0, 'throttle_waits': 0, 'throttle_wait_s': 0.0,
                     'bash_calls': 0, 'model_calls': 0}
        self.items, self.notes, self._inbox = [], [], []
        self._inbox_lock, self._cancel = threading.Lock(), threading.Event()
        self.observer = None
        self._tools = []
        if not isinstance(tools, list):
            raise ProtocolError('invalid tools')
        for tool in tools:
            name = name_of(tool)
            description, parameters = tool.get('description', ''), tool.get('parameters', {})
            if not isinstance(description, str) or not isinstance(parameters, dict):
                raise ProtocolError('invalid tool definition')
            self._tools.append(dict(type='function', name=name, description=description, parameters=parameters))

    @property
    def tools(self):
        return self._tools

    def call_model(self):
        emit('model')
        packet = read('reply')
        output = dict(role='assistant', content=text_of(packet), tool_calls=[])
        calls = packet.get('calls', [])
        if not isinstance(calls, list):
            raise ProtocolError('invalid calls')
        seen = set()
        for call in calls:
            name = name_of(call)
            cid = call.get('id')
            if not isinstance(cid, str) or not cid or cid in seen:
                raise ProtocolError('invalid or duplicate call id')
            seen.add(cid)
            arguments = call.get('arguments', '{}')
            if not isinstance(arguments, str):
                raise ProtocolError('invalid arguments field')
            output['tool_calls'].append(dict(id=cid, type='function', function=dict(name=name, arguments=arguments)))
        return dict(status='completed', output=output)

    def tool_bash(self, args, k):
        try:
            cid = self.provider.ids[k - 1]
            emit('tool', id=cid)
            packet = read('result')
            if packet.get('id') != cid:
                raise ProtocolError('result id mismatch')
            return text_of(packet)
        except ProtocolError:
            raise
        except Exception:
            raise ProtocolError('tool exchange failed') from None

    def save_transcript(self, good=True):
        self.items.clear()  # the next model request uses only the host's history

    def _unused(self, *args, **kwargs):
        pass

    load_transcript_if_edited = save_meta = log = journal = account = _unused
    compact_context = out_path = _unused

    def status_line(self):
        return ''


def main():
    status, _ = HostAgent(read('start').get('tools')).run_turn()
    if status != 'done':
        raise ProtocolError('FreeHand stopped: ' + status)
    emit('done')


if __name__ == '__main__':
    try:
        main()
    except ProtocolError as exc:
        emit('error', message=str(exc))
        sys.exit(1)
    except Exception:
        emit('error', message='FreeHand core failed')
        sys.exit(1)
