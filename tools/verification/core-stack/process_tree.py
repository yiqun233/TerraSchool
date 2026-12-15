"""仅清理验证脚本自己启动的进程树，不按进程名批量终止。"""
import os
import signal
import subprocess

def stop_tree(process):
    if process.poll() is not None:
        return
    if os.name == 'nt':
        subprocess.run(['taskkill', '/PID', str(process.pid), '/T', '/F'], capture_output=True, timeout=10)
    else:
        try:
            os.killpg(process.pid, signal.SIGKILL)
        except ProcessLookupError:
            pass
    if process.poll() is None:
        process.kill()
    # kill 只发送信号；显式回收本次子进程，避免超时分支残留僵尸进程。
    process.wait(timeout=10)
