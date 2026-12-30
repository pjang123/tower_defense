"""Builds the bridge plugin, prepares isolated test servers and plays matches on them.

Nothing here touches the real server: it is only copied from. The copies live in WORK_DIR.
"""
import itertools
import json
import os
import re
import shutil
import socket
import subprocess
import threading
import time
from pathlib import Path

SIM_DIR = Path(__file__).resolve().parent.parent
REPO = SIM_DIR.parent
SOURCE_SERVER = Path(os.environ.get("TD_SERVER", Path.home() / "td-server"))
WORK_DIR = Path(os.environ.get("TD_SIM_DIR", Path.home() / "td-sim"))
JAVA_HOME = Path(os.environ.get("TD_JAVA_HOME", r"C:\Program Files\Eclipse Adoptium\jdk-25.0.3.9-hotspot"))


def _java(tool):
    return str(JAVA_HOME / "bin" / (tool + (".exe" if os.name == "nt" else "")))


def _replace(path, pattern, new):
    text = path.read_text(encoding="utf-8")
    text, count = re.subn(pattern, new, text, count=1, flags=re.M)
    if count == 0:
        raise RuntimeError(f"{path.name}: could not find {pattern!r}")
    path.write_text(text, encoding="utf-8")


def build(server_dir, plugin_jar):
    """Compiles the bridge against this server's own libraries."""
    classes = server_dir / "bridge-classes"
    shutil.rmtree(classes, ignore_errors=True)
    classes.mkdir(parents=True)
    jars = [*server_dir.glob("libraries/**/*.jar"), *server_dir.glob("versions/*/*.jar"), plugin_jar]
    args = server_dir / "classpath.txt"
    args.write_text('-cp "' + os.pathsep.join(map(str, jars)).replace("\\", "\\\\") + '"', encoding="utf-8")
    sources = [str(p) for p in (SIM_DIR / "bridge").glob("*.java")]
    subprocess.run([_java("javac"), "-nowarn", f"@{args}", "-d", str(classes), *sources], check=True,
                   stderr=subprocess.DEVNULL if os.environ.get("TD_QUIET") else None)
    shutil.copy(SIM_DIR / "bridge" / "plugin.yml", classes)
    jar = server_dir / "sim-bridge.jar"
    subprocess.run([_java("jar"), "cf", str(jar), "-C", str(classes), "."], check=True)
    return jar


def offline(data):
    """Matches run on this server instead of in Docker."""
    _replace(data / "config.yml", r"^(  armageddon-automatic:) false", r"\1 true")  # bots don't vote; without it, stuck matches never end
    _replace(data / "config.yml", r"^(  armageddon-minutes:) .*", r"\1 25")  # as in all earlier bot matches, so results stay comparable
    _replace(data / "config.yml", r"^(orchestration:\n(?:\s*#.*\n)*  enabled:) true", r"\1 false")


def prepare(count, tweak=None, name="server"):
    """Creates `count` fresh servers with the latest plugin build. `tweak(server_dir)` may edit configs."""
    WORK_DIR.mkdir(parents=True, exist_ok=True)
    built = [p for p in (REPO / "target").glob("tower-defense-*.jar")]
    if not built:
        raise RuntimeError("Build the plugin first: there is no jar in target/")
    plugin_jar = max(built, key=lambda p: p.stat().st_mtime)
    base = WORK_DIR / f"{name}-base"
    shutil.rmtree(base, ignore_errors=True)
    shutil.copytree(SOURCE_SERVER, base, ignore=shutil.ignore_patterns("logs", "session.lock", "match-logs", "match_*", ".paper-remapped"))
    shutil.copy(plugin_jar, base / "plugins" / "tower-defense.jar")
    data = base / "plugins" / "Tower_Defense"
    resources = REPO / "src" / "main" / "resources"
    # Balance numbers always come from the repo, so results describe the code being tested.
    for config in ("towers.yaml", "waves.yml", "config.yml"):
        shutil.copy(resources / config, data / config)
    shutil.copy(REPO / "docker" / "match-server" / "mob_upgrades_polymorphic.csv", base)
    offline(data)
    _replace(base / "server.properties", r"^online-mode=.*", "online-mode=false")
    _replace(base / "config" / "paper-global.yml", r"^(  early-warning-delay:) .*", r"\1 100000000")
    # A server waiting for its next match or a slow-thinking player is not frozen.
    _replace(base / "config" / "paper-global.yml", r"^(  timeout-seconds:) .*", r"\1 1000000")
    shutil.copy(build(base, plugin_jar), base / "plugins" / "sim-bridge.jar")
    if tweak:
        tweak(base)
    servers = []
    for i in range(count):
        target = WORK_DIR / f"{name}{i}"
        shutil.rmtree(target, ignore_errors=True)
        shutil.copytree(base, target)
        servers.append(target)
    return servers


_ports = itertools.cycle(range(30000, 40000))  # Windows hands out ports above 49152 itself, so no one else takes these
_port_lock = threading.Lock()


def free_port():
    """Never the same one twice in a row: servers that start together used to pick the same port now and then."""
    with _port_lock:
        for port in _ports:
            with socket.socket() as s:
                try:
                    s.bind(("127.0.0.1", port))
                    return port
                except OSError:
                    continue


class Server:
    """One running game server, playing one match at a time."""

    def __init__(self, directory, max_minutes=45, interval_seconds=5, tick_rate=10000, watch_port=None):
        self.dir = directory
        listener = socket.socket()
        listener.bind(("127.0.0.1", 0))
        listener.listen(1)
        listener.settimeout(120)
        game_port = free_port()
        self.console = open(directory / "console.txt", "w", encoding="utf-8")
        self.process = subprocess.Popen(
            [_java("java"), "-Xms1G", "-Xmx2G", "-XX:+UseParallelGC", "-XX:ParallelGCThreads=2",
             f"-Dsim.port={listener.getsockname()[1]}", f"-Dsim.interval={int(interval_seconds * 20)}",
             f"-Dsim.rate={tick_rate}", f"-Dsim.maxticks={int(max_minutes * 1200)}",
             f"-Dsim.watch={str(watch_port is not None).lower()}",
             "-jar", "paper.jar", "--nogui", "--host", "127.0.0.1", "--port", str(watch_port or game_port)],
            cwd=directory, stdin=subprocess.DEVNULL, stdout=self.console, stderr=subprocess.STDOUT,
            # Bulk servers give way to whatever else the computer is doing (Windows only).
            creationflags=0 if watch_port else getattr(subprocess, "BELOW_NORMAL_PRIORITY_CLASS", 0))
        try:
            connection, _ = listener.accept()
        except socket.timeout:
            self.kill()
            raise RuntimeError(f"Server did not start; see {directory / 'console.txt'}")
        finally:
            listener.close()
        connection.settimeout(None if watch_port else 900)
        self.stream = connection.makefile("rw", encoding="utf-8", newline="\n")
        self._expect("ready")

    def _read(self):
        line = self.stream.readline()
        if not line:
            raise RuntimeError(f"Server stopped unexpectedly; see {self.dir / 'console.txt'}")
        message = json.loads(line)
        if message["type"] == "error":
            raise RuntimeError(f"{message['error']}; see {self.dir / 'console.txt'}")
        return message

    def _expect(self, kind):
        message = self._read()
        if message["type"] != kind:
            raise RuntimeError(f"expected {kind}, got {message['type']}")
        return message

    def _send(self, message):
        self.stream.write(json.dumps(message) + "\n")
        self.stream.flush()

    def play(self, map_id, players, think=None, watcher=None):
        """Plays one match between two players and returns (result, match log text).

        `watcher(drawing, turn)` is shown every turn, for the live page.
        """
        self._send({"map": map_id, "players": ["BotBlue", "BotRed"]})
        start = self._expect("match_start")
        drawing = start.pop("drawing", None)
        for i, player in enumerate(players):
            player.start(start, i)
        self._send({})
        while (message := self._read())["type"] == "turn":
            if watcher:
                watcher(drawing, message)

            def decide(i):
                results = message["results"][i] if message["results"] else []
                view = {**message["players"][i], "seconds": message["seconds"], "build_phase": message["build_phase"]}
                return players[i].decide(view, results)
            actions = list(think.map(decide, (0, 1))) if think else [decide(0), decide(1)]
            self._send({"actions": actions})
        self._send({})
        self._expect("ready")
        folder, name = self.dir / "plugins/Tower_Defense/match-logs", f"*_{message['match_id'][:8]}.jsonl"
        for _ in range(600):  # the game saves the log in the background, so its last line can come a little later
            text = "".join(f.read_text(encoding="utf-8") for f in folder.glob(name))
            if text.endswith("\n") and json.loads(text.splitlines()[-1])["event"] in ("match_end", "match_aborted"):
                break
            time.sleep(0.1)
        return message, text

    def close(self):
        try:
            self._send({"quit": True})
            self.process.wait(60)
        except (OSError, ValueError, subprocess.TimeoutExpired):
            pass
        self.kill()

    def kill(self):
        if self.process.poll() is None:
            self.process.kill()
            self.process.wait()
        self.console.close()
