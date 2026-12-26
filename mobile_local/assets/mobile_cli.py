"""Account CLIs in Termux. Only public answers, filtered questions, session IDs and fixed labels leave.

The caller opens interactive commands in a visible terminal. Do not capture that
terminal or add a login URL/device code to the workbench protocol.
"""
import json
import math
import os
from pathlib import Path
import re
import selectors
import signal
import subprocess
import time


_ID = re.compile(r'[0-9a-fA-F]{8}-(?:[0-9a-fA-F]{4}-){3}[0-9a-fA-F]{12}')
_QODER_ID = re.compile(r'[A-Za-z0-9][A-Za-z0-9_-]{0,127}')
_MODEL = re.compile(r'[A-Za-z0-9][A-Za-z0-9._:/+-]{0,159}')
_CLI = {
    'codex': {'login': ['login', '--device-auth'], 'open': [], 'status': ['login', 'status']},
    'claude': {'login': ['auth', 'login'], 'open': [], 'status': ['auth', 'status', '--text']},
    'qoder': {'login': ['login'], 'open': [], 'status': ['status']},
}
_GUEST_PATH = '/home/mw/.local/bin:/usr/local/bin:/usr/bin:/bin'
_MAX_LINE = 4 * 1024 * 1024
_MAX_TEXT = 131072


class _Problem(Exception):
    """Only fixed messages, never raw CLI errors."""


class _Cancelled(_Problem):
    pass


class _Timeout(_Problem):
    pass


def _bin_dirs(cwd):
    # A project file named "codex" must not become the authenticator.
    # Match PhoneBridge.open's preference even for non-interactive RUN_COMMAND.
    dirs = [str(Path.home() / '.local/bin')]
    if os.environ.get('PREFIX'):
        dirs.extend((os.path.join(os.environ['PREFIX'], 'bin'), '/system/bin'))
    dirs.extend(os.environ.get('PATH', '').split(os.pathsep))
    return [p for p in dict.fromkeys(dirs)
            if os.path.isabs(p) and not Path(p).resolve().is_relative_to(cwd)]


def _resolve(kind, cwd):
    if kind not in _CLI:
        raise _Problem('请选择 Codex、Claude Code 或 Qoder')
    root = Path(cwd).resolve()
    if not root.is_dir() or ':' in str(root):
        raise _Problem('请先打开有效的 Termux 项目目录')
    directories = _bin_dirs(root)
    # Never fall back to the international Qoder binary: the accounts and credits differ.
    binary = 'qoderclicn' if kind == 'qoder' else kind
    for name in (binary, 'proot-distro'):
        for directory in directories:
            exe = Path(directory) / name
            if not exe.is_file() or not os.access(exe, os.X_OK) or exe.resolve().is_relative_to(root):
                continue
            if name == binary:
                return [str(exe)]
            # Keep the guest command an argv of fixed/syntax-checked values.
            # PRoot-Distro runs that command through the guest's login shell.
            # Use a distinct working directory for CLI trust, history and project memory.
            guest = '/workspace/' + root.name
            return [str(exe), 'login', '--user', 'mw', '--isolated',
                    '--bind', str(root) + ':' + guest, '--work-dir', guest,
                    '--env', 'PATH=' + _GUEST_PATH, 'mw-cli', '--',
                    '/home/mw/.local/bin/' + binary]
    raise _Problem('未找到此 CLI，请先在 Termux 安装它或配置 mw-cli Ubuntu 环境')


def interactive(kind, action, cwd):
    """Return argv only. The terminal owner must set cwd and keep login fully interactive."""
    if kind not in _CLI or action not in _CLI[kind]:
        raise ValueError('不支持的 CLI 或终端操作')
    try:
        return _resolve(kind, cwd) + _CLI[kind][action]
    except _Problem as exc:
        raise ValueError(str(exc)) from None


def _env(root):
    # Never forward API keys, provider overrides, OAuth tokens or bridge variables.
    allowed = ('HOME', 'PREFIX', 'TERM', 'TMPDIR', 'LANG', 'LC_ALL', 'SHELL', 'USER', 'LOGNAME',
               'ANDROID_ROOT', 'ANDROID_DATA', 'ANDROID_RUNTIME_ROOT', 'ANDROID_TZDATA_ROOT',
               'TERMUX_APP__PACKAGE_NAME', 'LD_LIBRARY_PATH', 'LD_PRELOAD',
               'SSL_CERT_FILE', 'SSL_CERT_DIR')
    env = {key: os.environ[key] for key in allowed if key in os.environ}
    env.update(PATH=os.pathsep.join(_bin_dirs(Path(root).resolve())), NO_COLOR='1', PWD=str(root))
    return env


def _check(deadline, cancelled):
    if cancelled():
        raise _Cancelled('已停止，执行过的操作不会自动撤销')
    if time.monotonic() >= deadline:
        raise _Timeout('CLI 等待超时，请检查终端和项目文件后再继续')


def _stop(proc):
    # Only this launch's new process group. No lookup/kill by binary name.
    for sig in (signal.SIGTERM, signal.SIGKILL):
        try:
            os.killpg(proc.pid, sig)
        except ProcessLookupError:
            break
        if sig == signal.SIGTERM:
            time.sleep(.15)
    proc.wait(timeout=3)


def _run(argv, cwd, data, deadline, cancelled, consume, *, codex_status=False, duplex=False):
    """Drain stdout while writing stdin, with bounded lines and no raw event log."""
    _check(deadline, cancelled)
    with selectors.DefaultSelector() as poll:
        proc = subprocess.Popen(argv, cwd=cwd, env=_env(cwd), start_new_session=True, bufsize=0,
                                stdin=subprocess.PIPE, stdout=subprocess.PIPE,
                                stderr=subprocess.STDOUT if codex_status else subprocess.DEVNULL)
        try:
            read, write = proc.stdout, proc.stdin
            os.set_blocking(read.fileno(), False)
            poll.register(read, selectors.EVENT_READ)
            if data:
                os.set_blocking(write.fileno(), False)
                poll.register(write, selectors.EVENT_WRITE)
            else:
                write.close()
            pending = memoryview(data)

            def receive(raw):
                nonlocal pending
                reply = consume(raw)
                if not duplex or write.closed:
                    return
                if reply:
                    if len(pending) + len(reply) > _MAX_LINE:
                        raise _Problem('CLI 回答过长，已停止发送')
                    if not pending:
                        poll.register(write, selectors.EVENT_WRITE)
                    pending = memoryview(bytes(pending) + reply)
                if consume.finished and not pending:
                    write.close()

            line = bytearray()
            while poll.get_map():
                _check(deadline, cancelled)
                for key, _ in poll.select(.08):
                    if key.fileobj is write:
                        try:
                            pending = pending[os.write(key.fd, pending[:65536]):]
                        except BrokenPipeError:
                            poll.unregister(write)
                            write.close()
                            continue
                        except BlockingIOError:
                            continue
                        if not pending:
                            poll.unregister(write)
                            if not duplex or consume.finished:
                                write.close()
                        continue
                    try:
                        chunk = os.read(key.fd, 65536)
                    except BlockingIOError:
                        continue
                    if not chunk:
                        poll.unregister(read)
                        if line:
                            receive(bytes(line))
                        if duplex and not pending:
                            write.close()
                        continue
                    parts = chunk.split(b'\n')
                    for i, part in enumerate(parts):
                        line.extend(part)
                        if len(line) > _MAX_LINE:
                            raise _Problem('CLI 返回的单条事件过大，已停止读取')
                        if i < len(parts) - 1:
                            receive(bytes(line))
                            line.clear()
            while proc.poll() is None:
                _check(deadline, cancelled)
                time.sleep(.04)
            _check(deadline, cancelled)
            if pending and proc.returncode == 0:
                raise _Problem('CLI 未完整接收输入，请在终端检查程序版本')
            return proc.returncode
        finally:
            proc.stdin.close()
            proc.stdout.close()
            # Do not reap the leader before signalling its group: an orphaned
            # CLI child can still hold stdout open after the leader has exited.
            if proc.returncode is None:
                _stop(proc)


def _authenticated(kind, base, cwd, deadline, cancelled):
    # Codex writes the status to stderr. Claude's stdout is a single (possibly
    # pretty-printed) JSON object. Neither output may be emitted or persisted.
    captured = bytearray()

    def collect(line):
        if len(captured) + len(line) > 65536:
            raise _Problem('登录检测返回异常，请在 Termux 中检查 CLI')
        captured.extend(line + b'\n')

    codex = kind == 'codex'
    args = ['login', 'status'] if codex else ['auth', 'status', '--json']
    if kind == 'qoder':
        args = ['status', '-o', 'json']
    code = _run(base + args, cwd, b'', min(deadline, time.monotonic() + 25), cancelled,
                collect, codex_status=codex)
    if code in (126, 127):
        raise _Problem('无法启动 CLI，请检查 Termux 或 mw-cli Ubuntu 中的安装')
    if codex:
        # A Termux runtime warning can precede the one status line. Never
        # accept a generic "ChatGPT" mention, an API key notice or mixed status.
        lines = [s.strip() for s in captured.splitlines() if s.strip() and
                 not s.strip().lower().startswith(b'warning:')]
        if code == 0 and lines == [b'Logged in using ChatGPT']:
            return
        raise _Problem('未确认 ChatGPT 登录。请在 Termux 用 Codex 登录并查看状态，API Key 不可用于此入口')
    try:
        obj = json.loads(captured)
    except (ValueError, RecursionError):
        obj = None
    if kind == 'qoder':
        # Exit code 0 also means "not logged in". Do not persist the raw account response.
        if code == 0 and isinstance(obj, dict) and obj.get('logged_in') is True:
            return
        raise _Problem('未确认 Qoder 国内版登录，请在 Termux 登录并核对所用组织')
    if (code == 0 and isinstance(obj, dict) and obj.get('loggedIn') is True
            and obj.get('authMethod') == 'claude.ai' and obj.get('apiProvider', 'firstParty') == 'firstParty'
            and obj.get('apiKeySource') in (None, '', 'none') and not obj.get('apiKey')
            and obj.get('subscriptionType') in ('pro', 'max', 'team', 'enterprise')):
        return
    raise _Problem('未确认 Claude 订阅。请在 Termux 登录 Claude 订阅账号并查看状态，不要选择 Console 或 API Key')


def status(kind, cwd):
    """Check the CLI's own local login state, without exposing account details."""
    try:
        _authenticated(kind, _resolve(kind, cwd), cwd, time.monotonic() + 25, lambda: False)
        return {'ok': True}
    except _Problem as exc:
        return {'ok': False, 'error': str(exc)}
    except (OSError, subprocess.SubprocessError, TypeError, ValueError):
        return {'ok': False, 'error': '登录检查失败，请检查 CLI 安装和项目路径'}


def _args(kind, session, model):
    if kind == 'codex':
        # Stored ChatGPT credentials can coexist with a custom default API
        # provider. Select the built-in provider only for this invocation.
        args = ['exec', '--json', '--sandbox', 'workspace-write', '--skip-git-repo-check',
                '-c', 'model_provider=openai']
        if model:
            args += ['--model', model]
        if session:
            args += ['resume', session]
        return args + ['-']
    if kind == 'qoder':
        args = ['--print', '--output-format', 'stream-json', '--permission-mode', 'default',
                '--strict-mcp-config', '--model', model or 'auto']
        if session:
            args += ['--resume', session]
        return args
    args = ['-p', '--output-format', 'stream-json', '--verbose', '--permission-mode', 'default',
            '--setting-sources', 'user', '--strict-mcp-config']
    if model:
        args += ['--model', model]
    if session:
        args += ['--resume', session]
    return args


# Never show raw stderr, tool input/output, thinking blocks or authentication
# events. Also guard public text if a provider repeats login instructions there.
_PRIVATE = re.compile(
    r'(?i)<\s*/?\s*(?:think(?:ing)?|analysis|reasoning)\b|'
    r'\b(?:sk-[a-z0-9_-]{8,}|eyJ[a-z0-9_-]{10,}\.[a-z0-9_-]+\.|Bearer\s+\S+)|'
    r'(?:api[_ -]?key|password|token|authorization|client_secret)'
    r'["\x27]?\s*[:=]|(?:device|login|verification|one.time)[ _-]?code\b|'
    r'(?:设备码|登录码|验证码)\s*[：:]?\s*[a-z0-9-]{4,}|'
    r'https?://[^\s<>]{0,2048}(?:login|signin|sign-in|auth|account|device|verify|callback|localhost|'
    r'127\.0\.0\.1|token|[?&](?:code|key|state|session|sig)=|@)')


def _public(text):
    if not isinstance(text, str) or not text.strip():
        raise _Problem('CLI 未返回公开答复，请在 Termux 检查登录和会话状态')
    if _PRIVATE.search(text):
        raise _Problem('答复包含疑似登录信息或内部标记，已隐藏。请在 Termux 交互终端查看')
    return text.encode('utf-8', 'replace').decode('utf-8')


_CLAUDE_TOOLS = {
    'Read': '读取文件', 'Write': '写入文件', 'Edit': '编辑文件', 'MultiEdit': '编辑文件',
    'Bash': '执行命令', 'Glob': '查找文件', 'Grep': '搜索内容', 'WebSearch': '网页搜索',
    'WebFetch': '读取网页', 'Agent': '分派任务', 'Task': '分派任务',
}
_CODEX_ITEMS = {
    'command_execution': '执行命令', 'file_change': '修改文件', 'mcp_tool_call': '调用 MCP 工具',
    'web_search': '网页搜索', 'dynamic_tool_call': '调用工具', 'plan': '更新计划',
    'todo_list': '更新待办', 'image_view': '查看图片', 'image_generation': '生成图片',
}
_OUTCOMES = {'completed': '已完成', 'failed': '失败', 'errored': '失败', 'stopped': '已停止',
             'interrupted': '已停止', 'shutdown': '已停止', 'cancelled': '已停止'}


class _Children:
    """Dispatch IDs stay in memory. Never copy child text, labels, arguments or outputs."""
    def __init__(self):
        self.groups = {}
        self.aliases = {}

    def _group(self, key, create=False):
        if not isinstance(key, str) or not 0 < len(key) <= 160:
            return None
        if _ID.fullmatch(key):
            key = key.lower()
        if create and key not in self.groups and len(self.groups) < 24:
            self.groups[key] = dict(name=f'子代理 {len(self.groups)+1}', status='已派工', steps=[])
        return self.groups.get(key)

    @staticmethod
    def _step(group, label):
        if not group or not label:
            return
        if group['status'] == '已派工':
            group['status'] = '有活动'
        steps = group['steps']
        if len(steps) < 24:
            steps.append(label)
        else:
            steps[-1] = '更多活动已省略'

    def claude(self, event):
        parent = event.get('parent_tool_use_id')
        agent = event.get('agent_id')
        if isinstance(agent, str) and 0 < len(agent) <= 160:
            if not parent:
                parent = self.aliases.get(('agent', agent), agent)
            elif self._group(parent, create=True) and len(self.aliases) < 48:
                self.aliases['agent', agent] = parent
        tag = event.get('type')
        if tag == 'system' and event.get('subtype') in ('task_started', 'task_progress', 'task_notification'):
            # A background shell job is not necessarily a child. Require an Agent/Task link.
            task = event.get('task_id')
            if not isinstance(task, str) or not 0 < len(task) <= 160:
                return
            dispatch = self.aliases.get(('task', task), event.get('tool_use_id'))
            group = self._group(dispatch)
            if group:
                if event.get('subtype') == 'task_started' and len(self.aliases) < 48:
                    self.aliases['task', task] = dispatch
                if event.get('subtype') == 'task_notification':
                    status = event.get('status')
                    if isinstance(status, str) and status in _OUTCOMES:
                        group['status'] = _OUTCOMES[status]
                else:
                    self._step(group, '后台任务启动' if event.get('subtype') == 'task_started' else '后台任务更新')
            return
        if tag == 'result':
            group = self._group(parent)
            if group:
                group['status'] = '已完成' if event.get('subtype') == 'success' and not event.get('is_error') else '失败'
            return
        message = event.get('message')
        blocks = message.get('content') if isinstance(message, dict) else None
        if tag not in ('assistant', 'user') or not isinstance(blocks, list):
            return
        for block in blocks:
            if not isinstance(block, dict):
                continue
            if tag == 'assistant' and block.get('type') == 'tool_use':
                name = block.get('name')
                if name in ('Agent', 'Task'):
                    self._group(block.get('id'), create=True)
                if parent and isinstance(name, str):
                    self._step(self._group(parent, create=True), _CLAUDE_TOOLS.get(name, '调用工具'))
            elif parent and tag == 'assistant' and block.get('type') == 'text':
                self._step(self._group(parent, create=True), '提交进展')
            elif tag == 'user' and block.get('type') == 'tool_result':
                group = self._group(block.get('tool_use_id'))
                if group and group['status'] in ('已派工', '有活动'):
                    # Background tasks may return a handle before their actual completion.
                    group['status'] = '失败' if block.get('is_error') else '已返回'

    def codex(self, event, session):
        """Return True for non-root events, even if the thread is unknown or over the limit."""
        tag = event.get('type')
        item = event.get('item') if isinstance(event.get('item'), dict) else {}
        if event.get('thread_id') and item.get('thread_id') and event['thread_id'] != item['thread_id']:
            return True
        thread = event.get('thread_id') or item.get('thread_id')
        if isinstance(thread, str) and _ID.fullmatch(thread):
            thread = thread.lower()
        parent = event.get('parent_thread_id') or item.get('parent_thread_id')
        if thread and thread != session:
            group = self._group(thread, create=parent == session or bool(self._group(parent)))
            if not group:
                # Preserve the session mismatch check for a second, unrelated thread.started.
                return tag != 'thread.started' or bool(parent)
            if tag == 'turn.completed':
                group['status'] = '已完成'
            elif tag == 'turn.failed':
                group['status'] = '失败'
            elif tag == 'item.completed':
                kind = item.get('type')
                if kind == 'agent_message' and item.get('phase') in (None, 'commentary', 'final_answer'):
                    self._step(group, '提交进展' if item.get('phase') == 'commentary' else '提交答复')
                elif isinstance(kind, str):
                    self._step(group, _CODEX_ITEMS.get(kind))
            return True
        if parent or event.get('agent_id') or item.get('agent_id'):
            return True
        if tag != 'item.completed':
            return False
        if item.get('type') in ('collab_tool_call', 'collab_agent_tool_call'):
            ids = item.get('receiver_thread_ids')
            if item.get('tool') == 'spawn_agent' and isinstance(ids, list):
                for child in ids[:24]:
                    if child != session:
                        self._group(child, create=True)
            states = item.get('agents_states')
            if isinstance(states, dict):
                for key, group in self.groups.items():
                    state = states.get(key)
                    status = state.get('status') if isinstance(state, dict) else state
                    if isinstance(status, str) and status in _OUTCOMES:
                        group['status'] = _OUTCOMES[status]
        elif item.get('type') == 'sub_agent_activity':
            activity = item.get('kind')
            group = self._group(item.get('agent_thread_id'), create=activity == 'started')
            if group and isinstance(activity, str) and activity in _OUTCOMES:
                group['status'] = _OUTCOMES[activity]
        return False


def _frame(message):
    return (json.dumps(message, ensure_ascii=False, allow_nan=False) + '\n').encode('utf-8')


def _claude_input(prompt):
    init = {'type': 'control_request', 'request_id': 'mw-init', 'request': {'subtype': 'initialize'}}
    user = {'type': 'user', 'message': {'role': 'user', 'content': prompt}, 'parent_tool_use_id': None,
            'session_id': ''}
    return _frame(init) + _frame(user)


def _question_text(value, limit):
    if not isinstance(value, str) or len(value) > limit or '\0' in value or _PRIVATE.search(value):
        raise _Problem('提问含有敏感信息或格式不受支持，已隐藏')
    return _public(value) if value.strip() else ''


def _question_paths(item, cwd=None):
    files = item.get('attachments', [])
    refs = list(files[:12]) if isinstance(files, list) else []
    if isinstance(item.get('preview'), str) and re.fullmatch(r'[^\n<>]{1,1000}\.[a-zA-Z0-9]{1,10}', item['preview']):
        refs.append(item['preview'])
    paths = []
    for ref in refs:
        path = ref.get('path') if isinstance(ref, dict) else ref
        if not isinstance(path, str):
            continue
        if cwd and path.startswith('/'):
            root = Path(cwd)
            for base in (root, Path('/workspace') / root.name):
                if Path(path).is_relative_to(base):
                    path = Path(path).relative_to(base).as_posix()
                    break
        path = path.removeprefix('./')
        if (path and len(path) <= 1000 and not path.startswith('/') and not re.search(r'[\x00-\x1f:\\]', path)
                and not _PRIVATE.search(path) and not any(part.startswith('.') or not part for part in path.split('/'))
                and path not in paths):
            paths.append(path)
    return paths[:12]


def _claude_cards(payload, cwd=None):
    # Only approved display fields can cross into the phone UI. Do not pass
    # through tool IDs, metadata, native responses, credentials or JSON blobs.
    rows = payload.get('questions')
    if not isinstance(rows, list) or not 1 <= len(rows) <= 4:
        raise _Problem('Claude Code 提问格式无效')
    cards = {}
    for item in rows:
        if (not isinstance(item, dict) or item.get('isSecret') or item.get('is_secret')
                or any(type(item[k]) is not bool for k in ('multiSelect', 'required', 'allowCustom') if k in item)):
            raise _Problem('无法在普通提问卡中输入秘密信息或显示未知题型')
        title = _question_text(item.get('question'), 4000)
        header = _question_text(item.get('header', ''), 120)
        options = item.get('options', [])
        if not title or title in cards or not isinstance(options, list) or len(options) > 4:
            raise _Problem('Claude Code 题干缺失、重复或选项无效')
        labels, details = [], []
        for option in options:
            if not isinstance(option, dict):
                raise _Problem('Claude Code 选项格式无效')
            label = _question_text(option.get('label'), 2000)
            if not label or label in labels or label != label.strip():
                raise _Problem('Claude Code 选项缺失、重复或格式无效')
            labels.append(label)
            detail = {'description': _question_text(option.get('description', ''), 2000),
                      'preview': _question_text(option.get('preview', ''), 8000)}
            paths = _question_paths(option, cwd)
            if paths:
                detail['attachments'] = paths
            details.append(detail)
        cards[title] = {'question': f'{header} · {title}' if header else title, 'options': labels,
                        'multi_select': bool(labels and item.get('multiSelect')),
                        'allow_custom': not labels or item.get('allowCustom', True),
                        'required': item.get('required', True),
                        'attachments': _question_paths(item, cwd), 'option_details': details}
    return cards


def _claude_answer(card, reply):
    if reply is None:
        raise _Cancelled('已取消回答，本次 CLI 任务已停止')
    if not isinstance(reply, dict) or reply.get('ok') is False:
        raise _Problem('提问回答格式无效')
    labels = reply.get('selections', [])
    custom = _question_text(reply.get('custom', ''), 20000).strip()
    skip = reply.get('skipped', False)
    if (not isinstance(labels, list) or any(not isinstance(x, str) or x not in card['options'] for x in labels)
            or len(set(labels)) != len(labels) or type(skip) is not bool
            or (custom and not card['allow_custom']) or (len(labels) + bool(custom) > 1 and not card['multi_select'])):
        raise _Problem('回答与当前提问的选项不符')
    if not labels and not custom and not skip:
        value = _question_text(reply.get('answer', ''), 20000).strip()
        if value not in card['options'] and not card['allow_custom']:
            raise _Problem('此题只能选择已有选项')
    else:
        value = ', '.join(labels + ([custom] if custom else []))
    if (skip and (card['required'] or value)) or (not skip and not value) or len(value) > 20000:
        raise _Problem('请核对必答项和回答长度')
    return value


class _Events:
    def __init__(self, kind, session, emit, ask=None, cwd=None):
        self.kind, self.emit = kind, emit
        self.cwd = cwd
        self.ask, self.handled = ask, set()
        self.session = session if kind == 'qoder' else session.lower()
        self.credits = None
        self.seen = self.finished = self.truncated = False
        self.output = ''
        self.remaining = _MAX_TEXT
        self.children = _Children()

    def _control(self, event):
        key, request = event.get('request_id'), event.get('request')
        if not isinstance(key, str) or not 1 <= len(key) <= 256 or not isinstance(request, dict):
            raise _Problem('Claude Code 请求格式无效')
        if key in self.handled:
            return
        self.handled.add(key)
        if self.seen:
            for source in (event, request):
                if source.get('session_id'):
                    self._bind(source['session_id'])
        result = {'behavior': 'deny', 'message': '手机工作台不批准额外工具权限。'}
        if (self.seen and request.get('subtype') == 'can_use_tool' and request.get('tool_name') == 'AskUserQuestion'
                and not any(o.get(k) for o in (event, request) for k in ('parent_tool_use_id', 'agent_id'))):
            payload = request.get('input')
            if not isinstance(payload, dict):
                raise _Problem('Claude Code 提问格式无效')
            cards = _claude_cards(payload, self.cwd)
            answers = {title: _claude_answer(card, self.ask(card)) for title, card in cards.items()}
            result = {'behavior': 'allow', 'updatedInput': {'questions': payload['questions'], 'answers': answers}}
        return _frame({'type': 'control_response', 'response': {
            'subtype': 'success', 'request_id': key, 'response': result}})

    def _bind(self, identity):
        pattern = _QODER_ID if self.kind == 'qoder' else _ID
        if not isinstance(identity, str) or not pattern.fullmatch(identity) or _PRIVATE.search(identity):
            raise _Problem('CLI 未提供有效会话编号，请在终端检查版本')
        value = identity if self.kind == 'qoder' else identity.lower()
        if self.session and value != self.session:
            raise _Problem('CLI 返回了其他会话，已停止。请在终端检查原会话')
        self.session, self.seen = value, True

    def _message(self, value):
        text = _public(value)
        self.output = text[:_MAX_TEXT]
        self.truncated = len(text) > _MAX_TEXT
        if self.remaining > 0:
            public = (text + '\n')[:self.remaining]
            for i in range(0, len(public), 8192):
                self.emit(public[i:i+8192])
            self.remaining -= len(public)

    def __call__(self, line):
        try:
            event = json.loads(line)
        except (ValueError, RecursionError):
            return  # wrappers and login shells may print non-JSON banners
        if not isinstance(event, dict) or self.finished:
            return
        tag = event.get('type')
        if tag == 'control_request' and self.kind == 'claude' and self.ask is not None:
            return self._control(event)
        if self.kind == 'codex':
            if self.seen and self.children.codex(event, self.session):
                return
            if not self.seen and (event.get('parent_thread_id') or event.get('agent_id')):
                return
            if tag == 'thread.started':
                self._bind(event.get('thread_id'))
            elif tag == 'item.completed' and self.seen:
                item = event.get('item')
                if (isinstance(item, dict) and item.get('type') == 'agent_message'
                        and item.get('phase') in (None, 'commentary', 'final_answer')):
                    self._message(item.get('text'))
                    if item.get('phase') == 'commentary':
                        self.output = ''  # a progress update is not a finished answer
            elif tag == 'turn.failed':
                raise _Problem('Codex 本轮失败，请在 Termux 检查登录、权限和模型设置')
            elif tag == 'turn.completed':
                self.finished = True
        else:
            if self.seen:
                self.children.claude(event)
            if event.get('parent_tool_use_id') or event.get('agent_id'):
                return
            if tag == 'system' and event.get('subtype') == 'init':
                self._bind(event.get('session_id'))
            elif tag == 'result':
                if event.get('subtype') != 'success' or event.get('is_error'):
                    name = 'Qoder' if self.kind == 'qoder' else 'Claude Code'
                    raise _Problem(name + ' 本轮失败，请在 Termux 检查登录、权限和模型设置')
                self._bind(event.get('session_id'))
                self._message(event.get('result'))
                credits = event.get('total_credits')
                if self.kind == 'qoder' and type(credits) in (int, float) and 0 <= credits < 1e12:
                    self.credits = credits
                self.finished = True


def launch(kind, prompt, session, model, cwd, timeout, emit, cancelled, *, ask=None):
    """Do not retry or silently switch accounts if authentication or resume fails."""
    started = time.monotonic()
    result = dict(ok=False, output='', session='', exitCode=-1, cancelled=False,
                  timedOut=False, truncated=False)
    events = None
    try:
        if not isinstance(prompt, str) or not prompt.strip():
            raise _Problem('请输入任务')
        pattern = _QODER_ID if kind == 'qoder' else _ID
        if not isinstance(session, str) or (session and not pattern.fullmatch(session)):
            raise _Problem('会话编号无效，请新建会话')
        if not isinstance(model, str) or (model and not _MODEL.fullmatch(model)):
            raise _Problem('模型名无效，请使用 CLI 支持的名称或留空')
        if not isinstance(timeout, (int, float)) or not math.isfinite(timeout) or timeout <= 0:
            raise _Problem('超时时间应为正数')
        deadline = started + timeout
        result['session'] = session
        base = _resolve(kind, cwd)
        _authenticated(kind, base, cwd, deadline, cancelled)
        argv = base + _args(kind, session, model)
        if kind == 'claude' and callable(ask):
            def checked_ask(card):
                _check(deadline, cancelled)
                try:
                    answer = ask(card)
                except Exception:
                    _check(deadline, cancelled)
                    raise _Problem('手机问答连接已断开，请核对原会话') from None
                _check(deadline, cancelled)
                return answer

            argv += ['--input-format', 'stream-json', '--permission-prompts', 'host',
                     '--permission-prompt-tool', 'stdio']
            events = _Events(kind, session, emit, checked_ask, cwd=cwd)
            result['exitCode'] = _run(argv, cwd, _claude_input(prompt), deadline, cancelled, events, duplex=True)
        else:
            events = _Events(kind, session, emit)
            result['exitCode'] = _run(argv, cwd, prompt.encode('utf-8'), deadline, cancelled, events)
        if result['exitCode'] != 0 or not events.finished or not events.seen or not events.output:
            raise _Problem('CLI 未完整结束。请在终端核对会话、登录和项目权限，避免重复执行')
        result.update(ok=True, output=events.output, truncated=events.truncated)
        if events.credits is not None:
            result['sessionCredits'] = events.credits
    except _Problem as exc:
        result.update(error=str(exc), cancelled=isinstance(exc, _Cancelled), timedOut=isinstance(exc, _Timeout))
    except (TypeError, ValueError, OverflowError, OSError, subprocess.SubprocessError):
        result['error'] = '无法执行 CLI，请检查 Termux 安装、登录和项目目录'
    if events and events.seen:
        result['session'] = events.session
        if events.children.groups:
            result['children'] = list(events.children.groups.values())
    result['durationMs'] = int((time.monotonic() - started) * 1000)
    return result
