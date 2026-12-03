"""Cache the backup host's terminal receipt for the private device dashboard."""
import fcntl
import json
import os
import sys
import time
from pathlib import Path
from tempfile import NamedTemporaryFile

STATUS = Path(os.environ.get("DESKDIARY_BACKUP_STATUS", "backup-status.json"))
PROBLEMS = {'空间不足', '连接异常', '导出失败', '任务异常'}


def read_status(path=STATUS):
    try:
        return json.loads(path.read_text(encoding='utf-8'))
    except (OSError, ValueError):
        return None


def accept(report, path=STATUS):
    status = report['status']
    finished = report['finishedAt']
    if status not in ('completed', 'failed') or type(finished) is not int or not 0 < finished <= time.time() + 300:
        raise ValueError('Invalid backup receipt')
    result = {'status': status, 'finishedAt': finished}
    if status == 'failed':
        problem = report['problem']
        if problem not in PROBLEMS:
            raise ValueError('Unknown failure category')
        result['problem'] = problem
        last_success = report.get('lastSuccessAt')
        if last_success is not None:
            if type(last_success) is not int or not 0 < last_success <= finished:
                raise ValueError('Invalid previous backup time')
            result['lastSuccessAt'] = last_success

    with path.with_suffix('.lock').open('a') as lock:
        fcntl.flock(lock, fcntl.LOCK_EX)
        previous = read_status(path)
        if previous and (previous['finishedAt'] > finished or previous == result):
            return
        if previous and previous['finishedAt'] == finished and previous['status'] == 'failed':
            return
        with NamedTemporaryFile(mode='w', encoding='utf-8', dir=path.parent, delete=False) as output:
            temporary = Path(output.name)
            try:
                json.dump(result, output, ensure_ascii=False)
                output.flush()
                temporary.replace(path)
            finally:
                temporary.unlink(missing_ok=True)


if __name__ == '__main__':
    try:
        payload = sys.stdin.buffer.read(1025)
        if len(payload) > 1024:
            raise ValueError('Oversized receipt')
        accept(json.loads(payload))
    except (KeyError, TypeError, ValueError, OSError):
        print('Rejected backup receipt', file=sys.stderr)
        sys.exit(1)
