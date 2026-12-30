"""Turns a folder of finished matches into statistics: report.md plus one CSV per table."""
import csv
import json
import math
import statistics
from collections import defaultdict
from pathlib import Path

from .strategies import PARTS, PATHS, TOWERS

TARGET_MINUTES = 20


def load(folder):
    """Yields (record, log events) for every finished match."""
    for path in sorted(Path(folder).rglob("match_*.json")):
        record = json.loads(path.read_text(encoding="utf-8"))
        yield record, [json.loads(line) for line in record["log"].splitlines()]


def interval(wins, games, z=1.96):
    """95% Wilson interval for a win rate: where the true value plausibly lies."""
    if not games:
        return 0.0, 1.0
    p = wins / games
    centre = (p + z * z / (2 * games)) / (1 + z * z / games)
    half = z * math.sqrt(p * (1 - p) / games + z * z / (4 * games * games)) / (1 + z * z / games)
    return centre - half, centre + half


class Tally:
    """Wins and games per name."""

    def __init__(self):
        self.score = defaultdict(lambda: [0.0, 0])

    def add(self, name, won):
        self.score[name][0] += won
        self.score[name][1] += 1

    def rows(self, minimum=1):
        rows = []
        for name, (wins, games) in self.score.items():
            if games >= minimum:
                low, high = interval(wins, games)
                rows.append([name, games, pct(wins / games), f"{pct(low)}-{pct(high)}"])
        return sorted(rows, key=lambda r: -self.score[r[0]][0] / self.score[r[0]][1])


def pct(x):
    return f"{100 * x:.0f}%"


def table(header, rows):
    lines = ["| " + " | ".join(header) + " |", "|" + "---|" * len(header)]
    lines += ["| " + " | ".join(str(c) for c in row) + " |" for row in rows]
    return "\n".join(lines) + "\n"


def usage(events, player):
    """What one player bought and did in a match."""
    use = {"towers": defaultdict(lambda: defaultdict(int)), "mobs": defaultdict(lambda: defaultdict(int)),
           "spells": defaultdict(int), "upgrades": defaultdict(int)}
    for e in events:
        if e.get("player") != player:
            continue
        kind = e["event"]
        if kind in ("tower_place", "tower_upgrade", "tower_sell"):
            t = use["towers"][e["tower"]]
            t["placed"] += kind == "tower_place"
            t["upgrades"] += kind == "tower_upgrade"
            t["sold"] += kind == "tower_sell"
            t["gold"] += e.get("gold_cost", 0) - e.get("gold_refund", 0)
            if e.get("path") not in (None, "default"):
                p = use["towers"][f"{e['tower']}:{e['path']}"]
                p["placed"] += kind == "tower_upgrade" and e["level"] == 2
                p["upgrades"] += kind == "tower_upgrade" and e["level"] > 2
                p["gold"] += e.get("gold_cost", 0) - e.get("gold_refund", 0)
        elif kind == "mob_queue":
            for key in (e["mob"], f"{e['mob']} T{e['tier']}"):
                use["mobs"][key]["count"] += e["count"]
                use["mobs"][key]["gold"] += e["gold_cost"]
        elif kind == "spell_cast":
            use["spells"][e["spell"]] += 1
        elif kind == "player_upgrade":
            use["upgrades"][f"{e['upgrade']} level {e['level']}"] += 1
    return use


def analyse(folder):
    folder = Path(folder)
    minutes, natural, sides, maps = [], [], Tally(), defaultdict(list)
    parts = {k: Tally() for k in PARTS}
    combos, combo_minutes, plays = Tally(), defaultdict(list), {}
    used = {k: Tally() for k in ("towers", "mobs", "spells", "upgrades")}
    unused = {k: Tally() for k in used}
    totals = {k: defaultdict(lambda: defaultdict(float)) for k in ("towers", "mobs")}
    chosen = {"towers": Tally(), "mobs": Tally()}  # random mixes only: assigned by chance, so a fair comparison
    income = Tally()
    everything = {k: set() for k in used}
    games = []
    draws = timeouts = 0

    team = {}  # student -> (coach, idea)
    for record, events in load(folder):
        if record.get("kind") == "final check":
            continue
        end = record["result"]
        length = end["ticks"] / 1200
        minutes.append(length)
        maps[record["map"]].append(length)
        natural.append(not end["armageddon"] and not end["timeout"])
        timeouts += end["timeout"]
        final = events[-1]
        ids = [p["player"] for p in sorted(events[0]["players"], key=lambda p: p["arena"])]
        castles = [end["castle_1"], end["castle_2"]]
        if end["timeout"] or castles[0] == castles[1]:
            draws += 1
            score = [0.5, 0.5]
        else:
            score = [1.0, 0.0] if castles[0] > castles[1] else [0.0, 1.0]
        uses = [usage(events, i) for i in ids]
        for u in uses:
            for k in used:
                everything[k].update(u[k])
        games.append((score, uses))
        damage = defaultdict(int)
        for e in events:
            if e["event"] == "castle_damage" and e.get("mob"):
                damage[e["mob"].replace("_", " "), "2" if e["arena"] == "1" else "1"] += e["amount"]
        stats = {p["player"]: p for p in final.get("players", [])}
        if len(stats) == 2:
            earned = [stats[i]["gold_earned"] for i in ids]
            if earned[0] != earned[1]:
                income.add("earned more gold", score[0 if earned[0] > earned[1] else 1])
        for i, strategy in enumerate(record["strategies"]):
            won = score[i]
            sides.add("Blue (first)" if i == 0 else "Red (second)", won)
            if not strategy.get("tuned") and not strategy.get("ai"):
                for k, tally in parts.items():
                    if k in strategy:
                        tally.add(strategy[k], won)
            if "random" not in (strategy["defence"], strategy["attack"]):
                name = record["labels"][i]
                combos.add(name, won)
                combo_minutes[name].append(length)
                mine = record["choices"][i]
                if strategy.get("coach"):
                    team[name] = strategy["coach"], strategy["tuned"].get("idea", "")
                plays[name] = ", ".join(mine["towers"]) + " / sends " + ", ".join(mine["mobs"])
            for kind, part in (("towers", "defence"), ("mobs", "attack")):
                if strategy[part] == "random":
                    for item in record["choices"][i][kind]:
                        chosen[kind].add(item, won)
            for k in ("towers", "mobs"):
                for name, numbers in uses[i][k].items():
                    for field, value in numbers.items():
                        totals[k][name][field] += value
            for (mob, sender), amount in damage.items():
                if sender == str(i + 1):
                    totals["mobs"][mob]["damage"] += amount

    if not minutes:
        raise SystemExit(f"No finished matches in {folder}")
    for score, uses in games:
        for i, u in enumerate(uses):
            for k in used:
                for name in everything[k]:
                    (used if name in u[k] else unused)[k].add(name, score[i])

    def rate(tally, name):
        wins, n = tally.score.get(name, (0, 0))
        return pct(wins / n) if n else "-"

    def item_rows(kind, extra):
        rows = []
        for name, games_used, rate_used, ci in used[kind].rows():
            rows.append([name, games_used, rate_used, ci, rate(unused[kind], name), *extra(name)])
        if kind == "towers":  # show the ones nobody built too, or they seem to be forgotten
            every = TOWERS + [f"{t}:{path}" for t, paths in PATHS.items() for path in paths]
            rows += [[name, 0, "-", "-", "-", *extra(name)] for name in every if name not in everything[kind]]
        return rows

    def tower_extra(name):
        t = totals["towers"][name]
        wins = used["towers"].score[name][0]
        return [int(t["placed"]), f"{100 * wins / t['placed']:.1f}" if t["placed"] else "-",
                int(t["upgrades"]), int(t["gold"]), rate(chosen["towers"], name),
                chosen["towers"].score.get(name, (0, 0))[1]]

    def mob_extra(name):
        m = totals["mobs"][name]
        base = " T" not in name
        return [int(m["count"]), int(m["gold"]), int(m["damage"]) if base else "-",
                f"{1000 * m['damage'] / m['gold']:.1f}" if base and m["gold"] else "-",
                rate(chosen["mobs"], name), chosen["mobs"].score.get(name, (0, 0))[1]]

    def line(name):
        row = next(r for r in combos.rows() if r[0] == name)
        return [*row, f"{statistics.median(combo_minutes[name]):.1f}", plays[name]]

    # A coach takes the place of its best student, with its students right below it.
    ranking = sorted(combos.score, key=lambda name: -interval(*combos.score[name])[0])
    strategies, students = [], []
    for name in ranking:
        if name not in team:
            strategies.append(line(name))
            continue
        who = team[name][0]
        mine = [s for s in ranking if s in team and team[s][0] == who]
        if name != mine[0]:
            continue
        wins, n = (sum(combos.score[s][k] for s in mine) for k in (0, 1))
        low, high = interval(wins, n)
        best = "its student" if len(mine) == 1 else f"its {len(mine)} students" if len(mine) <= 3 else f"its {len(mine)} students, best 3 below"
        total = [f"Coach {who} ({best})", n, pct(wins / n), f"{pct(low)}-{pct(high)}",
                 f"{statistics.median(m for s in mine for m in combo_minutes[s]):.1f}", "Designs the strategies its students play"]
        strategies += [total] + [["\u21b3 " + s, *line(s)[1:]] for s in mine[:3]]
        students += [[f"Coach {who} (all its students)", *total[1:]]] + [["\u21b3 " + s, *line(s)[1:5], f"{team[s][1]} ({plays[s]})"] for s in mine]

    quart = statistics.quantiles(minutes, n=4) if len(minutes) > 1 else [minutes[0]] * 3
    on_target = sum(abs(m - TARGET_MINUTES) <= 5 for m in minutes) / len(minutes)
    bins = defaultdict(int)
    for m in minutes:
        bins[int(m // 5) * 5] += 1
    tables = {
        "match_length": (["Minutes", "Matches", "Share"],
                         [[f"{b}-{b + 5}", bins[b], pct(bins[b] / len(minutes))] for b in range(0, max(bins) + 5, 5)]),
        "strategies": (["Strategy", "Matches", "Win rate", "95% range", "Median minutes", "Towers and mobs"],
                       strategies),
        "coach": (["Coach and students", "Matches", "Win rate", "95% range", "Median minutes", "Why"], students),
        **{k: ([k.capitalize(), "Matches", "Win rate", "95% range"], t.rows()) for k, t in parts.items()},
        "towers": (["Tower", "Used in", "Win rate used", "95% range", "Win rate not used", "Placed",
                    "Wins per 100 placed", "Upgrades", "Gold spent", "Win rate when assigned at random", "Assigned"],
                   item_rows("towers", tower_extra)),
        "mobs": (["Mob", "Used in", "Win rate used", "95% range", "Win rate not used", "Sent", "Gold spent",
                  "Castle damage", "Castle damage per 1000 gold", "Win rate when assigned at random", "Assigned"],
                 item_rows("mobs", mob_extra)),
        "spells": (["Spell", "Used in", "Win rate used", "95% range", "Win rate not used"], item_rows("spells", lambda n: [])),
        "upgrades": (["Upgrade", "Used in", "Win rate used", "95% range", "Win rate not used"], item_rows("upgrades", lambda n: [])),
        "sides": (["Side", "Matches", "Win rate", "95% range"], sides.rows()),
        "maps": (["Map", "Matches", "Median minutes"], [[m, len(v), f"{statistics.median(v):.1f}"] for m, v in sorted(maps.items())]),
    }
    for name, (header, rows) in tables.items():
        with open(folder / f"{name}.csv", "w", newline="", encoding="utf-8") as f:
            csv.writer(f).writerows([header, *rows])

    def section(title, name, note="", limit=None):
        header, rows = tables[name]
        more = f"\nShowing {limit} of {len(rows)}; the rest are in `{name}.csv`.\n" if limit and len(rows) > limit else ""
        return f"## {title}\n\n{note + chr(10) + chr(10) if note else ''}{table(header, rows[:limit])}{more}\n"

    gold = income.score.get("earned more gold", (0, 0))
    report = f"""# Balance report

{len(minutes)} matches. Median length **{quart[1]:.1f} minutes** (middle half: {quart[0]:.1f} to {quart[2]:.1f}); the target is {TARGET_MINUTES}.

- Within 5 minutes of the target: **{pct(on_target)}**
- Reached Armageddon or the time limit: **{pct(1 - sum(natural) / len(natural))}** ({timeouts} hit the time limit)
- Draws: {draws}
- The player who earned more gold won **{pct(gold[0] / gold[1]) if gold[1] else '-'}** of the time

"""
    report += section("Match length", "match_length")
    report += section("Strategy ranking", "strategies", "Named strategies only. Ordered by the low end of the 95% range, so a few lucky wins don't reach the top.", 25)
    if students:
        report += section("Coach and students", "coach")
    report += section("Defence", "defence") + section("Attack", "attack") + section("Economy", "economy") + section("Weapon", "weapon") + section("Selling towers", "selling")
    report += section("Towers", "towers", "\"Win rate used\" is skewed: whoever is winning can afford more towers. \"Win rate when assigned at random\" is the fairer measure, because chance decided who got the tower.")
    report += section("Mobs", "mobs", "Same caution as for towers. T1 to T5 are the tiers.")
    report += section("Spells", "spells") + section("Player upgrades", "upgrades") + section("Sides", "sides") + section("Maps", "maps")
    (folder / "report.md").write_text(report, encoding="utf-8")
    summary = {"matches": len(minutes), "median": quart[1], "low": quart[0], "high": quart[2], "on_target": on_target,
               "armageddon": 1 - sum(natural) / len(natural), "richer_won": gold[0] / gold[1] if gold[1] else None}
    return summary, tables
