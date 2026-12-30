"""Measures what each tower really does: one tower, one group of mobs walking past it once.

    python run.py towers                 against zombies, which have no immunities or special abilities
    python run.py towers --mob breeze    against another mob

Win rates say which towers are too strong; this says why. Nobody fights, the mobs have far too much health to
die, and the castles take no damage, so all lost health is the tower's work. It counts everything the menus only
hint at: hitting several mobs at once, burning, poison, spikes. Time gained is how much later the mobs
arrive on average than without a tower, which is all that Ice, Prismarine and Chorus Towers do.
"""
import json
import queue
import re
from concurrent.futures import ThreadPoolExecutor

from . import page, servers
from . import values as game
from .strategies import PATHS, TOWERS, ScriptedPlayer, Strategy

TOUGH = 100      # times its normal health
GROUPS = (1, 10)
SKIP = {"redstone", "gold"}  # these help other towers or earn gold
MAP = "mp_map1_classic"


class Tester(ScriptedPlayer):
    """Builds one tower up to a level, then sends the group for the other player's tower."""

    def __init__(self, tower, path, level, group, mob):
        super().__init__(Strategy("gatling", "cavalry", "greedy", "sword"))
        self.tower, self.path, self.level, self.group, self.mob = tower, path, level, group, mob
        self.mate = None      # the other player
        self.ready = tower is None
        self.sent = None
        self.track = []       # (seconds, average position 0-1, total health) of the mobs in our lane

    def decide(self, view, results):
        if any("cannot place a 5x5 tower" in r["result"] for r in results):
            self.big.add(self.tower)
        self.danger = 0
        if view["mobs_attacking_me"]:
            m = view["mobs_attacking_me"][0]
            self.track.append((view["seconds"], m["average"], m["total_health"]))
        mine = list(view["my_towers"].items())
        if self.tower and not mine:
            return [{"do": "place", "plot": self.best_plot(self.tower, list(self.plots)), "tower": self.tower}]
        if self.tower and mine[0][1]["level"] < self.level:
            return [{"do": "upgrade", "plot": mine[0][0], **({"path": self.path} if self.path and mine[0][1]["level"] == 1 else {})}]
        self.ready = True
        if self.mate.ready and not self.sent and not view["build_phase"]:
            self.sent = view["seconds"]
            return [{"do": "queue", "mob": self.mob, "tier": 1, "count": self.group}, {"do": "send"}]
        return []

    def outcome(self):
        """(health removed, seconds until the mobs are at the castle on average)"""
        full = max(h for *_, h in self.track)
        walk = [t for t in self.track if t[1] < 0.95]
        arrived = next((s for s, far, _ in self.track if far >= 0.95), None)
        left = next((h for _, far, h in self.track if far >= 0.95), walk[-1][2])
        return full - left, (arrived or self.track[-1][0]) - self.mate.sent


def everything(tower_file):
    """[(tower, path, level, gold paid so far)] from the game's tower file."""
    levels, tower, path, level = {}, None, None, None
    for line in tower_file.read_text(encoding="utf-8").split("\n"):
        if m := re.match(r"(\w+):\s*$", line):
            tower, path = m[1], None
        elif re.match(r"  \w+:", line):
            path = None
        elif m := re.match(r"    ([a-z_]+):\s*$", line):
            path = m[1]
        elif m := re.match(r"\s+(\d):\s*$", line):
            level = int(m[1])
        elif m := re.match(r"\s+cost: (\d+)", line):
            levels[tower, path, level] = int(m[1])
    found = []
    for tower in (t for t in TOWERS if t not in SKIP):
        for path in PATHS.get(tower, [None]):
            paid = 0
            for level in range(1, 10):
                cost = levels.get((tower, path, level), levels.get((tower, None, level)) if level == 1 else None)
                if cost is None:
                    break
                paid += cost
                if level > 1 or path in (None, PATHS.get(tower, [None])[0]):  # level 1 is the same for all paths
                    found.append((tower, path, level, paid))
    return found


def measure(args, folder):
    folder.mkdir(parents=True)
    source = folder / "starting-numbers"
    game.copy_originals(source)
    now = json.loads(game.CURRENT.read_text(encoding="utf-8")) if game.CURRENT.exists() else {}
    numbers = {**game.ORIGINAL, **now, "sword_damage": 0.0, "bow_damage": 0.0, "mob_damage": 0.001, "mob_power": {args.mob: TOUGH}}

    def tweak(base):
        game.tweak(numbers, source)(base)
        config = base / "plugins" / "Tower_Defense" / "config.yml"
        config.write_text(game._set(config.read_text(encoding="utf-8"), "starting-gold", 1000000), encoding="utf-8")

    folders = servers.prepare(args.workers, tweak, name="lab")
    towers = [t for t in everything(folders[0] / "plugins" / "Tower_Defense" / "towers.yaml") if not args.only or t[0] in args.only]
    jobs = [(t, g) for g in GROUPS for t in [(None, None, 0, 0), *towers]]
    pairs = [jobs[i:i + 2] if i + 1 < len(jobs) else [jobs[i], jobs[i]] for i in range(0, len(jobs), 2)]
    ready, result = queue.Queue(), {}
    running = [servers.Server(f, max_minutes=args.max_match_minutes, interval_seconds=1) for f in folders]
    for s in running:
        ready.put(s)

    def one(pair):
        players = [Tester(*t[:3], pair[1 - i][1], args.mob) for i, (t, _) in enumerate(pair)]  # you send what the other one faces
        players[0].mate, players[1].mate = players[1], players[0]
        server = ready.get()
        try:
            server.play(MAP, players)
        finally:
            ready.put(server)
        for (t, group), player in zip(pair, players):
            result[t, group] = player.outcome()

    try:
        with ThreadPoolExecutor(args.workers) as threads:
            list(threads.map(one, pairs))
    finally:
        for s in running:
            s.kill()
    rows = []
    for t in towers:
        tower, path, level, paid = t
        damage, late = zip(*(result[t, g] for g in GROUPS))
        without = [result[(None, None, 0, 0), g][1] for g in GROUPS]
        rows.append({"tower": page.pretty(path or tower) if level > 1 or not path else page.pretty(tower), "level": level, "paid": paid,
                     "damage_one": round(damage[0]), "damage_ten": round(damage[1]), "per_1000_gold_one": round(1000 * damage[0] / paid),
                     "per_1000_gold_ten": round(1000 * damage[1] / paid), "seconds_one": late[0] - without[0], "seconds_ten": late[1] - without[1]})
    (folder / "towers.json").write_text(json.dumps(rows, indent=1), encoding="utf-8")
    print(f"One {args.mob} group walking past one tower. Without a tower: {without} seconds, "
          f"{[round(result[(None, None, 0, 0), g][0]) for g in GROUPS]} damage.\n")
    print(f"{'Tower':<16}{'Level':>5}{'Gold':>8} | {'Damage, 1 mob':>14}{'10 mobs':>9} | {'per 1000 gold':>14}{'10 mobs':>9} | {'Seconds gained':>15}{'10 mobs':>9}")
    for r in rows:
        print(f"{r['tower']:<16}{r['level']:>5}{r['paid']:>8} | {r['damage_one']:>14}{r['damage_ten']:>9} | {r['per_1000_gold_one']:>14}{r['per_1000_gold_ten']:>9} | {r['seconds_one']:>15}{r['seconds_ten']:>9}")
