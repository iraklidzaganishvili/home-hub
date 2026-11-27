"""Build pc-agent's cbox fixtures (Windows paths) from web-app's, and regenerate the expected JSON
by running the Python reference implementation on the converted fixtures.

usage: python3 gen_fixtures.py <web-app backend dir> <pc-agent dir>
"""
import json
import re
import shutil
import sys
import tempfile
from pathlib import Path, PureWindowsPath

BACKEND, AGENT = Path(sys.argv[1]), Path(sys.argv[2])
sys.path.insert(0, str(BACKEND))

from the Python prototype.cbox import activity  # noqa: E402
from the Python prototype.cbox import transcript as tmod  # noqa: E402
from the Python prototype.cbox.tree import TreeInputs, build_tree  # noqa: E402

SRC = BACKEND / 'tests' / 'fixtures' / 'cbox'
DST = AGENT / 'tests' / 'fixtures' / 'cbox'
WIN_HOME = 'C:\\Users\\User'
HOMES = {'user': WIN_HOME}
PATH_RE = re.compile(r'/home/(user)([^\s"\'`\])>,;|]*)')
TERM = set(' \t\r\n"\'`])>,;|')


def winpath(s: str) -> str:
    return PATH_RE.sub(lambda m: HOMES[m[1]] + m[2].replace('/', '\\'), s)


def walk(v):
    if isinstance(v, str):
        return winpath(v)
    if isinstance(v, list):
        return [walk(x) for x in v]
    if isinstance(v, dict):
        return {k: walk(x) for k, x in v.items()}
    return v


def convert_jsonl(src: Path, dst: Path):
    out = []
    for line in src.read_text(encoding='utf-8').splitlines():
        if not line.strip():
            out.append(line)
            continue
        try:
            out.append(json.dumps(walk(json.loads(line)), ensure_ascii=False, separators=(',', ':')))
        except ValueError:
            out.append(winpath(line))
    dst.write_text('\n'.join(out) + '\n', encoding='utf-8')


def convert_tree(src: Path, dst: Path):
    for p in src.rglob('*'):
        q = dst / p.relative_to(src)
        if p.is_dir():
            q.mkdir(parents=True, exist_ok=True)
        elif p.suffix == '.jsonl':
            q.parent.mkdir(parents=True, exist_ok=True)
            convert_jsonl(p, q)
        elif p.suffix == '.json' and p.name != 'expected.json':
            q.parent.mkdir(parents=True, exist_ok=True)
            q.write_text(json.dumps(walk(json.loads(p.read_text())), indent=1, ensure_ascii=False) + '\n')


# Same rewrite the Rust test does: the Windows home inside raw jsonl text -> a real tmp home,
# with the path's separators made native (only so [[send:]] can find real files on Linux).
ESC_HOME = WIN_HOME.replace('\\', '\\\\')


def to_tmp(raw: str, home: str) -> str:
    out, i = [], 0
    while (j := raw.find(ESC_HOME, i)) >= 0:
        out.append(raw[i:j])
        out.append(home)
        k = j + len(ESC_HOME)
        while k < len(raw) and raw[k] not in TERM:
            if raw.startswith('\\\\', k):
                out.append('/')
                k += 2
            elif raw[k] == '\\':
                break
            else:
                out.append(raw[k])
                k += 1
        i = k
    out.append(raw[i:])
    return ''.join(out)


def from_tmp(s: str, home: str) -> str:
    """Map tmp-home paths in a plain (decoded) string back to the Windows home."""
    out, i = [], 0
    while (j := s.find(home, i)) >= 0:
        out.append(s[i:j])
        out.append(WIN_HOME)
        k = j + len(home)
        while k < len(s) and s[k] not in TERM:
            out.append('\\' if s[k] == '/' else s[k])
            k += 1
        i = k
    out.append(s[i:])
    return ''.join(out)


class FakeSendFiles:
    def __init__(self):
        self.calls = []

    def copy(self, path, chat_id):
        self.calls.append((path, chat_id))
        return {'id': f'f{len(self.calls)}', 'name': path.name, 'mime': 'application/pdf',
                'size': path.stat().st_size, 'kind': 'file'}


def unwalk(v, home):
    if isinstance(v, str):
        return from_tmp(v, home)
    if isinstance(v, list):
        return [unwalk(x, home) for x in v]
    if isinstance(v, dict):
        return {k: unwalk(x, home) for k, x in v.items()}
    return v


def main():
    if DST.exists():
        shutil.rmtree(DST)
    (DST / 'transcript').mkdir(parents=True)
    shutil.copytree(SRC / 'panes', DST / 'panes')
    convert_tree(SRC / 'tree', DST / 'tree')

    activity.Path = PureWindowsPath  # basename of C:\... paths, like the Rust port
    names = ['plain', 'tools_interrupt', 'slash', 'api_error', 'send', 'image']
    for name in names:
        convert_jsonl(SRC / 'transcript' / f'{name}.jsonl', DST / 'transcript' / f'{name}.jsonl')
        with tempfile.TemporaryDirectory() as tmp:
            tmp = Path(tmp)
            home = tmp / 'home'
            home.mkdir()
            files = None
            if name == 'send':
                files = FakeSendFiles()
                (home / 'proj').mkdir()
                (home / 'proj' / 'report.pdf').write_bytes(b'%PDF-1.4')
                (home / '.ssh').mkdir()
                (home / '.ssh' / 'id_ed25519').write_text('not a key')
                (home / 'proj' / '.env.local').write_text('X=1')
            dest = tmp / f'{name}.jsonl'
            dest.write_text(to_tmp((DST / 'transcript' / f'{name}.jsonl').read_text(encoding='utf-8'), str(home)),
                            encoding='utf-8')
            reader = tmod.TranscriptReader(dest, 'chat-1', files, home=home)
            reader.poll()
            got = {'title': reader.title, 'events': [e['kind'] for e in reader.events],
                   'messages': reader.messages()}
            got = unwalk(got, str(home))
            (DST / 'transcript' / f'{name}.expected.json').write_text(
                json.dumps(got, indent=1, ensure_ascii=False) + '\n', encoding='utf-8')

    for case_dir in sorted(p for p in (DST / 'tree').iterdir() if (p / 'case.json').exists()):
        case = json.loads((case_dir / 'case.json').read_text())
        hf = case_dir / 'hooks.jsonl'
        hooks = [json.loads(x) for x in hf.read_text().splitlines() if x.strip()] if hf.exists() else []
        inp = TreeInputs(session_dir=case_dir / 'project',
                         transcripts=[case_dir / 'project' / f'{sid}.jsonl' for sid in case['sids']],
                         sids=case['sids'], hook_events=hooks, ai_jobs_dir=case_dir / 'ai-jobs',
                         ledger_glob=str(case_dir / 'jobs' / '*' / 'ledger.jsonl'), live=case['live'])
        got = build_tree(inp, 0.0)
        (case_dir / 'expected.json').write_text(json.dumps(got, indent=1, sort_keys=True) + '\n')


main()
