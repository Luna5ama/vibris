"""Exercise native startup admission over real MCP stdio and Windows process/port observation."""

import contextlib
import ctypes
from ctypes import wintypes
import json
import os
import queue
from pathlib import Path
import shutil
import socket
import struct
import subprocess
import sys
import tempfile
import threading
import time


class Mcp:
    def __init__(self, exe, address, manifest=None):
        args = [exe, "--server-address", address]
        if manifest is not None:
            args += ["--startup-config", manifest]
        self.proc = subprocess.Popen(
            args, stdin=subprocess.PIPE, stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL, text=True, encoding="utf-8",
        )
        self.frames = queue.Queue()
        self.reader = threading.Thread(target=self.read_frames)
        self.reader.start()
        self.next_id = 0
        self.send("initialize", {"protocolVersion": "2024-11-05", "capabilities": {}, "clientInfo": {}})
        assert "result" in self.receive()
        self.send("notifications/initialized")

    def read_frames(self):
        try:
            for line in self.proc.stdout:
                self.frames.put(json.loads(line))
        finally:
            self.frames.put(None)

    def send(self, method, params=None):
        request = {"jsonrpc": "2.0", "method": method}
        if not method.startswith("notifications/"):
            self.next_id += 1
            request["id"] = self.next_id
        if params is not None:
            request["params"] = params
        self.proc.stdin.write(json.dumps(request) + "\n")
        self.proc.stdin.flush()
        return request.get("id")

    def receive(self, request_id=None):
        response = self.frames.get(timeout=20)
        assert response is not None, "MCP closed before replying"
        if request_id is not None:
            assert response["id"] == request_id, response
        return response

    def tool(self, workspace, name="vibris_ensure_runtime", **args):
        return self.send("tools/call", {
            "name": name, "arguments": {"worktree_root": str(workspace), **args},
        })

    def close(self):
        if not self.proc.stdin.closed:
            self.proc.stdin.close()
        try:
            self.proc.wait(timeout=10)
        except subprocess.TimeoutExpired:
            self.proc.kill()
            self.proc.wait(timeout=10)
            raise
        finally:
            self.reader.join(timeout=10)
            self.proc.stdout.close()
        assert self.proc.returncode == 0, self.proc.returncode


def payload(response):
    return response["result"]["structuredContent"]


def assert_success(response):
    result = payload(response)
    assert result["success"], result
    return result["result"]


def assert_error(response, code, phase=None):
    result = payload(response)
    assert not result["success"] and result["error"]["code"] == code, result
    if phase is not None:
        assert result["error"]["details"]["phase"] == phase, result


def await_condition(predicate, description):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        if predicate():
            return
        time.sleep(0.025)
    raise AssertionError(description)


def creation_time(process):
    get_times = ctypes.WinDLL("kernel32", use_last_error=True).GetProcessTimes
    get_times.argtypes = [wintypes.HANDLE] + [ctypes.POINTER(wintypes.FILETIME)] * 4
    get_times.restype = wintypes.BOOL
    created, exited, kernel, user = (wintypes.FILETIME() for _ in range(4))
    if not get_times(process._handle, ctypes.byref(created), ctypes.byref(exited),
                     ctypes.byref(kernel), ctypes.byref(user)):
        raise ctypes.WinError(ctypes.get_last_error())
    return (created.dwHighDateTime << 32) | created.dwLowDateTime


def desktop_windows(pid):
    user = ctypes.WinDLL('user32', use_last_error=True)
    callback_type = ctypes.WINFUNCTYPE(wintypes.BOOL, wintypes.HWND, wintypes.LPARAM)
    user.EnumWindows.argtypes = [callback_type, wintypes.LPARAM]
    user.GetWindowThreadProcessId.argtypes = [wintypes.HWND, ctypes.POINTER(wintypes.DWORD)]
    found = []

    @callback_type
    def collect(window, _):
        owner = wintypes.DWORD()
        user.GetWindowThreadProcessId(window, ctypes.byref(owner))
        if owner.value == pid:
            found.append(window)
        return True

    assert user.EnumWindows(collect, 0)
    return found


def wait_for_process_exit(pid):
    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
    kernel.OpenProcess.restype = wintypes.HANDLE
    kernel.WaitForSingleObject.argtypes = [wintypes.HANDLE, wintypes.DWORD]
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    process = kernel.OpenProcess(0x00100000, False, pid)
    if not process:
        assert ctypes.get_last_error() == 87
        return
    try:
        assert kernel.WaitForSingleObject(process, 10000) == 0, f'Private supervisor {pid} still running'
    finally:
        kernel.CloseHandle(process)


@contextlib.contextmanager
def non_breakaway_job():
    kernel = ctypes.WinDLL('kernel32', use_last_error=True)
    kernel.CreateJobObjectW.argtypes = [wintypes.LPVOID, wintypes.LPCWSTR]
    kernel.CreateJobObjectW.restype = wintypes.HANDLE
    kernel.CloseHandle.argtypes = [wintypes.HANDLE]
    kernel.AssignProcessToJobObject.argtypes = [wintypes.HANDLE, wintypes.HANDLE]
    kernel.OpenProcess.argtypes = [wintypes.DWORD, wintypes.BOOL, wintypes.DWORD]
    kernel.OpenProcess.restype = wintypes.HANDLE
    kernel.IsProcessInJob.argtypes = [wintypes.HANDLE, wintypes.HANDLE, ctypes.POINTER(wintypes.BOOL)]
    job = kernel.CreateJobObjectW(None, None)
    if not job:
        raise ctypes.WinError(ctypes.get_last_error())

    def assign(client):
        if not kernel.AssignProcessToJobObject(job, int(client.proc._handle)):
            raise ctypes.WinError(ctypes.get_last_error())

    def contains(pid):
        process = kernel.OpenProcess(0x1000, False, pid)
        if not process:
            raise ctypes.WinError(ctypes.get_last_error())
        try:
            member = wintypes.BOOL()
            if not kernel.IsProcessInJob(process, job, ctypes.byref(member)):
                raise ctypes.WinError(ctypes.get_last_error())
            return bool(member.value)
        finally:
            kernel.CloseHandle(process)

    try:
        yield assign, contains
    finally:
        kernel.CloseHandle(job)


def run_private(exe, fixture, root, restricted=False):
    import msvcrt

    game = root / 'private fixture game'
    config = game / 'config' / 'vibris'
    config.mkdir(parents=True)
    state = root / 'private fixture state'
    state.mkdir()
    (state / 'bind').touch()
    git_env = {name: value for name, value in os.environ.items() if not name.upper().startswith('GIT_')}
    workspaces = [root / ('consumer ' + name) for name in ('a', 'b')]
    for workspace in workspaces:
        subprocess.run(['git', 'init', '--quiet', workspace], check=True, env=git_env)
    java = root / 'java.exe'
    shutil.copyfile(fixture, java)
    with socket.socket() as port_reservation:
        port_reservation.bind(('127.0.0.1', 0))
        port = port_reservation.getsockname()[1]
    address = f'127.0.0.1:{port}'
    script = root / 'private fixture launcher.bat'
    script.write_text(
        f'@echo off\n"%~dp0java.exe" --port {port} --work-root "%~dp0{state.name}" --gameDir "%~dp0{game.name}"\npause\n',
        encoding='ascii',
    )
    manifest = root / 'private.json'
    manifest.write_text(json.dumps(dict(game_directory=str(game), legacy_restart_entry=str(script),
                                        use_configured_restart_entry=True, private_desktop=True)), encoding='utf-8')
    (config / 'server.json').write_text(json.dumps(dict(restart_executable=str(script))), encoding='utf-8')
    activity = config / 'mcp-activity.lock'
    def run_action(client, workspace, execution='sync'):
        return client.tool(workspace, 'vibris_run_actions', preset_id='default', execution=execution,
                           actions=[dict(type='inspect_shader')])

    def launch_count():
        log = state / 'launches'
        return len(log.read_text().splitlines()) if log.exists() else 0

    window = state / 'private-window.txt'
    stopped = state / 'stopped'
    stop = state / 'exit'
    with contextlib.ExitStack() as stack:
        if restricted:
            assign_to_host, host_contains = stack.enter_context(non_breakaway_job())
        a, b = (Mcp(exe, address, manifest) for _ in workspaces)
        stack.callback(a.close)
        stack.callback(b.close)
        if restricted:
            for client in (a, b):
                assign_to_host(client)
        try:
            for client, workspace in zip((a, b), workspaces):
                assert_error(client.receive(client.tool(workspace, 'vibris_get_status')), 'SERVER_OFFLINE')
            discovery = a.send('tools/list')
            assert a.receive(discovery)['result']['tools']
            assert launch_count() == 0 and not activity.exists()
            activity.touch()
            with activity.open('r+b', buffering=0) as exit_lock:
                msvcrt.locking(exit_lock.fileno(), msvcrt.LK_NBLCK, 1)
                requests = [run_action(client, workspace) for client, workspace in zip((a, b), workspaces)]
                for client in a, b:
                    assert client.frames.empty()
                assert launch_count() == 0
                msvcrt.locking(exit_lock.fileno(), msvcrt.LK_UNLCK, 1)
            for client, request in zip((a, b), requests):
                assert_success(client.receive(request))
            assert launch_count() == 1
            first = assert_success(b.receive(b.tool(workspaces[1], timeout_ms=1000)))['process_id']
            if restricted:
                helper = json.loads((config / 'mcp-private-launch.json').read_bytes())['helper'][0]
                assert host_contains(helper) and host_contains(first)
            assert window.read_text().splitlines()[0] == str(first)
            assert window.read_text().splitlines()[1].startswith('Vibris-')
            assert not desktop_windows(first), 'private game window appeared on the caller desktop'
            hold = state / 'hold-submit'
            hold.touch()
            durable = assert_success(b.receive(run_action(b, workspaces[1], 'async')))['job_id']
            await_condition((state / 'submit-blocked').exists, 'durable job did not enter the fixture gate')
            with activity.open('r+b', buffering=0) as exit_lock:
                try:
                    msvcrt.locking(exit_lock.fileno(), msvcrt.LK_NBLCK, 1)
                except OSError:
                    pass
                else:
                    raise AssertionError('The async job did not retain the activity gate')
            a.close()
            hold.unlink()
            completed = b.tool(workspaces[1], 'vibris_job', job_id=durable, operation='wait', timeout_ms=5000)
            assert assert_success(b.receive(completed))['workflow_state'] == 'completed'
            assert launch_count() == 1
            if restricted:
                b.close()
                b = Mcp(exe, address, manifest)
                stack.callback(b.close)
                assign_to_host(b)
                assert assert_success(b.receive(b.tool(workspaces[1], timeout_ms=1000)))['process_id'] == first
            stop.touch()
            await_condition(stopped.exists, 'private fixture did not exit after the caller left')
            result = b.tool(workspaces[1], 'vibris_job', job_id=durable, operation='result')
            assert assert_success(b.receive(result))['workflow_state'] == 'completed'
            assert launch_count() == 1
            stop.unlink()
            assert_success(b.receive(run_action(b, workspaces[1])))
            second = assert_success(b.receive(b.tool(workspaces[1], timeout_ms=1000)))['process_id']
            assert second != first and launch_count() == 2
            print(f'Private desktop automatic work reused PID {first}, and relaunched as {second}.')
        finally:
            stop.touch()
            if launch_count() > 0:
                await_condition(lambda: stopped.exists() and len(stopped.read_text().splitlines()) >= launch_count(),
                                'private fixture did not stop')
            launch = config / 'mcp-private-launch.json'
            if launch.exists():
                wait_for_process_exit(json.loads(launch.read_bytes())['helper'][0])


def run(exe, fixture, root):
    workspace_a = root / "worktree A"
    workspace_b = root / "worktree B"
    git_env = {name: value for name, value in os.environ.items() if not name.upper().startswith("GIT_")}
    for workspace in (workspace_a, workspace_b):
        subprocess.run(["git", "init", "--quiet", workspace], check=True, env=git_env)
    game = root / "Dedicated fixture game"
    game_config = game / "config" / "vibris"
    game_config.mkdir(parents=True)
    launch_guard = game_config / "mcp-start.guard"
    state = root / "fixture state with spaces"
    state.mkdir()
    game_exe = root / "java.exe"
    shutil.copyfile(fixture, game_exe)
    with socket.socket() as port_reservation:
        port_reservation.bind(("127.0.0.1", 0))
        port = port_reservation.getsockname()[1]
    address = f"127.0.0.1:{port}"
    manifest = root / "startup.json"
    arguments = ["--port", str(port), "--work-root", str(state), "--gameDir", str(game)]
    manifest.write_text(json.dumps({
        "game_directory": str(game), "launcher_executable": str(game_exe), "launcher_arguments": arguments,
    }), encoding="utf-8")
    batch = root / "configured restart entry.bat"
    pre_java_gate = root / "before-java"
    post_java_gate = root / "after-java"
    batch.write_text(
        '@echo off\n'
        f'if defined VIBRIS_FIXTURE_BATCH_GATES (\n  echo ready>"%~dp0{pre_java_gate.name}"\n'
        '  set /p fixture=\n)\n'
        f'"%~dp0java.exe" --port {port} --work-root "%~dp0{state.name}" --gameDir "%~dp0{game.name}"\n'
        f'if defined VIBRIS_FIXTURE_BATCH_GATES (\n  echo ready>"%~dp0{post_java_gate.name}"\n'
        '  set /p fixture=\n)\n',
        encoding="ascii",
    )
    server_config = game_config / "server.json"
    batch_manifest = root / "startup-using-restart.json"
    batch_manifest.write_text(json.dumps({
        "game_directory": str(game), "legacy_restart_entry": str(batch), "use_configured_restart_entry": True,
    }), encoding="utf-8")
    launches = state / "launches"
    bind = state / "bind"
    restart = state / "restart"
    stop = state / "exit"
    stopped = state / "stopped"

    def launch_count():
        return len(launches.read_text().splitlines()) if launches.exists() else 0

    def stop_count():
        return len(stopped.read_text().splitlines()) if stopped.exists() else 0

    def online():
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.1):
                return True
        except OSError:
            return False

    with contextlib.ExitStack() as stack:
        def client(config=manifest):
            mcp = Mcp(exe, address, config)
            stack.callback(mcp.close)
            return mcp

        try:
            a = client(batch_manifest)
            b = client(batch_manifest)
            server_config.write_text(json.dumps({"restart_executable": str(game_exe)}), encoding="utf-8")
            mismatch = a.tool(workspace_a, timeout_ms=0)
            assert_error(a.receive(mismatch), "STARTUP_NOT_CONFIGURED")
            assert not launch_guard.exists()
            server_config.write_text(json.dumps({"restart_executable": str(batch)}), encoding="utf-8")
            disabled = client(None)
            missing = disabled.tool(workspace_a, timeout_ms=0)
            assert_error(disabled.receive(missing), "STARTUP_NOT_CONFIGURED")
            tools = a.send("tools/list")
            tool = next(item for item in a.receive(tools)["result"]["tools"]
                        if item["name"] == "vibris_ensure_runtime")
            assert set(tool["inputSchema"]["properties"]) == {"worktree_root", "timeout_ms"}, tool
            invalid = a.tool(workspace_a, timeout_ms=0, launcher_executable=str(game_exe))
            assert a.receive(invalid)["error"]["code"] == -32602

            status_id = a.tool(workspace_a, "vibris_get_status")
            assert_error(a.receive(status_id), "SERVER_OFFLINE")
            assert launch_count() == 0 and not launch_guard.exists()

            with socket.socket() as foreign:
                foreign.bind(("127.0.0.1", port))
                foreign.listen()
                unknown = a.tool(workspace_a, timeout_ms=0)
                assert_error(a.receive(unknown), "STARTUP_IDENTITY_UNKNOWN")
                assert launch_count() == 0

            observation_only = root / "observe.json"
            observation_only.write_text(json.dumps({"game_directory": str(game)}), encoding="utf-8")
            observer = client(observation_only)
            observe = observer.tool(workspace_a, timeout_ms=0)
            assert_error(observer.receive(observe), "STARTUP_LAUNCH_NOT_CONFIGURED")

            bad_launcher = root / "bad-launcher.exe"
            bad_launcher.write_bytes(b"not a Windows executable")
            invalid_manifest = root / "bad-launch.json"
            invalid_manifest.write_text(json.dumps({
                "game_directory": str(game), "launcher_executable": str(bad_launcher),
            }), encoding="utf-8")
            broken = client(invalid_manifest)
            bad_launch = broken.tool(workspace_a, timeout_ms=0)
            assert_error(broken.receive(bad_launch), "STARTUP_LAUNCH_FAILED")
            assert launch_guard.read_bytes() == bytes(8)

            first = a.tool(workspace_a, timeout_ms=1_500)
            second = b.tool(workspace_b, timeout_ms=1_500)
            await_condition(lambda: launch_count() == 1, "launcher did not start exactly once")
            assert_error(a.receive(first), "STARTUP_PENDING")
            assert_error(b.receive(second), "STARTUP_PENDING")

            abandoned = client(batch_manifest)
            abandoned.tool(workspace_b, timeout_ms=180_000)
            abandoned.close()
            assert launch_count() == 1

            retry = b.tool(workspace_b, timeout_ms=10_000)
            a_follow = a.tool(workspace_a, timeout_ms=10_000)
            # tools/list completes while the instance is gated, on the same stdio connection.
            discovery = a.send("tools/list")
            assert "tools" in a.receive(discovery)["result"]
            bind.touch()
            first_online = assert_success(a.receive(a_follow))
            second_online = assert_success(b.receive(retry))
            assert first_online["process_id"] == second_online["process_id"]
            assert not first_online["launched_by_this_call"] and not second_online["launched_by_this_call"]
            assert first_online["status"]["operational"] and launch_count() == 1
            assert launch_guard.read_bytes() == bytes(8)

            # The same client reported SERVER_OFFLINE before the cold start.
            status_id = a.tool(workspace_a, "vibris_get_status")
            assert assert_success(a.receive(status_id))["operational"]
            status_id = b.tool(workspace_b, "vibris_get_status")
            status = assert_success(b.receive(status_id))
            assert status["operational"] and status["workspace_id"] == second_online["workspace_id"]
            assert first_online["workspace_id"] != second_online["workspace_id"]

            restart.touch()
            planned = a.tool(workspace_a, timeout_ms=0)
            assert_error(a.receive(planned), "STARTUP_PENDING", "planned_restart")
            stop.touch()
            await_condition(lambda: stop_count() == 1, "planned runtime did not stop")
            still_pending = b.tool(workspace_b, timeout_ms=0)
            assert_error(b.receive(still_pending), "STARTUP_PENDING")
            assert launch_count() == 1
            restart.unlink()
            stop.unlink()
            replacement = subprocess.Popen([game_exe, *arguments], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
            stack.callback(lambda: replacement.terminate() if replacement.poll() is None else None)
            await_condition(online, "replacement runtime did not bind")
            reconnected = a.tool(workspace_a, timeout_ms=5_000)
            state_after = assert_success(a.receive(reconnected))
            assert state_after["process_id"] == replacement.pid
            assert state_after["process_id"] != first_online["process_id"] and launch_count() == 2
            assert state_after["status"]["operational"] and not state_after["launched_by_this_call"]

            stop.touch()
            replacement.wait(timeout=10)
            stop.unlink()
            native = client()
            cold_again = native.tool(workspace_a, timeout_ms=10_000)
            later = assert_success(native.receive(cold_again))
            assert later["launched_by_this_call"] and later["status"]["operational"] and launch_count() == 3
            stop.touch()
            await_condition(lambda: stop_count() == 3 and not online(), "second cold start did not stop")
            launch_guard.write_bytes(struct.pack("<Q", int(time.time()) - 3600))
            expired = a.tool(workspace_a, timeout_ms=0)
            assert_error(a.receive(expired), "STARTUP_UNCONFIRMED")
            assert launch_count() == 3

            # A childless external cmd may still be before Java. Once its target has
            # handshaken, an equally childless cmd stuck in a post-game read is retired.
            stop.unlink()
            external = subprocess.Popen(
                f'"{os.environ["ComSpec"]}" /d /v:off /s /c ""{batch}""',
                stdin=subprocess.PIPE, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                env=dict(os.environ, VIBRIS_FIXTURE_BATCH_GATES="1"), creationflags=subprocess.CREATE_NO_WINDOW,
            )
            stack.callback(lambda: external.terminate() if external.poll() is None else None)
            await_condition(pre_java_gate.exists, "external launcher did not reach its pre-Java gate")
            pre_java = b.tool(workspace_b, timeout_ms=0)
            assert_error(b.receive(pre_java), "STARTUP_PENDING", "waiting_for_launcher")
            assert launch_count() == 3
            external.stdin.write(b"continue\r\n")
            external.stdin.flush()
            connected = assert_success(a.receive(a.tool(workspace_a, timeout_ms=10_000)))
            assert connected["status"]["operational"] and not connected["launched_by_this_call"]
            stop.touch()
            await_condition(post_java_gate.exists, "external launcher did not remain at its post-Java gate")
            stop.unlink()
            assert external.poll() is None and launch_count() == 4

            # A fresh MCP reads the completion proof. At most one caller starts the replacement.
            cold_client = client(batch_manifest)
            cold = cold_client.tool(workspace_b, timeout_ms=10_000)
            follow = b.tool(workspace_a, timeout_ms=10_000)
            started = [assert_success(cold_client.receive(cold)), assert_success(b.receive(follow))]
            assert sum(state["launched_by_this_call"] for state in started) == 1
            assert started[0]["process_id"] == started[1]["process_id"] and launch_count() == 5
            assert external.poll() is None
            stop.touch()
            await_condition(lambda: stop_count() == 5 and not online(), "replacement runtime did not stop")
            stop.unlink()

            # Simulate upgrading a deployment with an already verified legacy startup.
            (game_config / "mcp-start.completed.json").unlink()
            prior_receipt = int(time.time()) - 3600
            launch_guard.write_bytes(struct.pack("<Q", prior_receipt))
            legacy = json.loads(batch_manifest.read_text(encoding="utf-8"))
            legacy["verified_legacy_startup"] = {
                "resolved_receipt": prior_receipt,
                "completed_batches": [[external.pid, creation_time(external) - 1]],
            }
            legacy_manifest = root / "upgrade.json"
            legacy_manifest.write_text(json.dumps(legacy), encoding="utf-8")
            upgrading = client(legacy_manifest)
            assert_error(upgrading.receive(upgrading.tool(workspace_a, timeout_ms=0)),
                         "STARTUP_PENDING", "waiting_for_launcher")
            assert launch_guard.read_bytes() == struct.pack("<Q", prior_receipt) and launch_count() == 5
            legacy["verified_legacy_startup"]["completed_batches"][0][1] = creation_time(external)
            legacy_manifest.write_text(json.dumps(legacy), encoding="utf-8")
            upgraded = assert_success(upgrading.receive(upgrading.tool(workspace_a, timeout_ms=10_000)))
            assert upgraded["launched_by_this_call"] and launch_count() == 6 and external.poll() is None
            stop.touch()
            await_condition(lambda: stop_count() == 6, "upgrade fixture runtime did not stop")
            external.stdin.write(b"continue\r\n")
            external.stdin.close()
            external.wait(timeout=10)
            print("Verified the deployed restart batch match, concurrent batch startup, timeout/EOF retry, "
                  "cross-worktree handshake, planned replacement, native launch, unresolved receipt, "
                  "childless pre-Java and completed batch gates, and verified legacy receipt reconciliation.")
        finally:
            if launch_count() > stop_count():
                stop.touch()
                bind.touch()
                await_condition(lambda: stop_count() >= launch_count(), "fixture runtime did not stop")


if __name__ == "__main__":
    with tempfile.TemporaryDirectory(prefix="vibris-start-") as directory:
        paths = Path(sys.argv[1]), Path(sys.argv[2]), Path(directory)
        if '--private' in sys.argv[3:]:
            run_private(*paths, restricted='--host-job' in sys.argv[3:])
        else:
            run(*paths)
