"""Plays many matches at once, on as many servers as the computer has room for."""
import ctypes
import json
import os
import queue
import time
from concurrent.futures import ThreadPoolExecutor

from . import servers
from .ai_player import AIPlayer, LocalBrain, Notebook
from .live import Live
from .strategies import ScriptedPlayer


def room_for():
    """Servers to run at once: one per two processor threads, about 1.7 GB of free memory each, 3 GB left over."""
    free = 16.0
    if os.name == "nt":
        class Status(ctypes.Structure):
            _fields_ = [("size", ctypes.c_ulong), ("load", ctypes.c_ulong)] + [(n, ctypes.c_ulonglong) for n in "abcdefg"]
        s = Status(size=ctypes.sizeof(Status))
        ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(s))
        free = s.b / 1e9
    return max(1, min((os.cpu_count() or 4) // 2, int((free - 3) / 1.7), 10))


def make_player(strategy):
    # Asked only every 30 seconds of game time: all matches share one graphics card, so AI players take turns.
    return AIPlayer(LocalBrain(strategy.ai), every=30, quiet=True, notebook=Notebook(strategy.ai)) if strategy.ai else ScriptedPlayer(strategy)


def play_match(server, map_id, strategies, watcher=None, ai_learns=True, menus=None):
    players = [make_player(s) for s in strategies]
    result, log = server.play(map_id, players, watcher=watcher)
    for player in players:
        if menus is not None and isinstance(player, ScriptedPlayer):
            menus.update(tower_menu=player.tower_text, mob_menu=player.mob_menu, xp_costs=player.xp_costs)
    if ai_learns:
        for i, player in enumerate(players):
            if isinstance(player, AIPlayer):
                player.learn(result, i)
    return {"map": map_id, "strategies": [{**s.as_dict(), "weapon": p.weapon} if s.ai else s.as_dict() for s, p in zip(strategies, players)],
            "labels": [s.label() for s in strategies],
            "choices": [{"towers": list(p.mix), "mobs": list(p.mobs)} for p in players],
            "rejected": [dict(p.rejected) for p in players],
            "counters": [dict(getattr(p, "counters", {})) for p in players],
            "ai_turns": [getattr(p, "history", []) for p in players],
            "result": result, "log": log}


class Pool:
    def __init__(self, workers=0, max_match_minutes=45):
        self.workers = workers or room_for()
        self.max_minutes = max_match_minutes
        self.ai_learns = True  # whether AI players update their notebooks after a match
        self.running = []
        self.menus = {}  # the shop menus, as seen in the last match

    def start(self, tweak=None):
        """(Re)starts all servers. `tweak(server_dir)` changes their game files first."""
        self.stop()
        self.ready = queue.Queue()
        with ThreadPoolExecutor(self.workers) as threads:
            self.running = list(threads.map(lambda d: servers.Server(d, max_minutes=self.max_minutes),
                                            servers.prepare(self.workers, tweak)))
        self.live = Live(self.workers)
        for slot, server in enumerate(self.running):
            self.ready.put((slot, server))

    def stop(self):
        for server in self.running:
            server.kill()
        self.running = []

    def play(self, pairings, folder, minutes=None, resume=False, **extra):
        """Plays (map, player, player) matches and returns their records in order.

        Each is saved in `folder` with the `extra` fields. With `minutes`, no new match starts after that time.
        With `resume`, the folder holds part of these same matches, and only the missing ones are played.
        """
        folder.mkdir(parents=True, exist_ok=True)
        first = 1 if resume else len(list(folder.glob("match_*.json"))) + 1
        deadline = time.time() + minutes * 60 if minutes else None

        def one(job):
            n, (map_id, a, b) = job
            file = folder / f"match_{n:05d}.json"
            if resume and file.exists():
                try:
                    return json.loads(file.read_text(encoding="utf-8"))
                except ValueError:
                    pass  # stopped while it was being written: play it again
            if deadline and time.time() > deadline:
                return None
            slot, server = self.ready.get()
            try:
                record = {**play_match(server, map_id, [a, b], self.live.watcher(slot, map_id, [a, b]), self.ai_learns, self.menus), **extra}
            finally:
                self.ready.put((slot, server))
            file.write_text(json.dumps(record), encoding="utf-8")
            return record

        with ThreadPoolExecutor(self.workers) as threads:
            return [r for r in threads.map(one, enumerate(pairings, first)) if r]
