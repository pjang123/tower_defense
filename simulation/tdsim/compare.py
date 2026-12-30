"""Tests single changes to the game: the same matchups are played on the original numbers and on each change.

    python run.py compare --from <folder of a balance or learn run>

After a balance run, half the matchups come from pairs that got stuck and half from its best players at the end.
After a learn run, they are pairs from the better half of its last two generations.
"""
import json
import random
import statistics
from collections import Counter

from . import page
from . import values as game
from .learn import score
from .pool import Pool
from .report import TARGET_MINUTES
from .strategies import Strategy, ai_strategy

# What the game uses now. The changes below come on top of this.
NOW = json.loads(game.CURRENT.read_text(encoding="utf-8")) if game.CURRENT.exists() else {}
CHANGES = {
    "Dearer spiders": {"mob_price": {"spider": 1.5}},
    "Weaker spiders and breezes": {"mob_power": {"spider": 0.7, "breeze": 0.8}},
    "Dearer unlocks": {"unlock_cost": 1.75},
}
CHANGES["All together"] = {k: v for change in CHANGES.values() for k, v in change.items()}
CHANGES["Half-health spiders"] = {"mob_power": {"spider": 0.5}}
CHANGES = {"Current numbers": NOW, **{name: {**NOW, **change} for name, change in CHANGES.items()}}


def better_half(folder):
    """The players of a learn run's last two generations, or of a coach run, that scored above the middle; and the maps."""
    groups = sorted(folder.glob("gen[0-9][0-9]"))[-2:] or sorted(folder.glob("round[0-9][0-9]"))
    records = [json.loads(f.read_text(encoding="utf-8")) for g in groups for f in sorted(g.glob("match_*.json"))]
    points, players = {}, {}
    for r in records:
        for s, won in zip(r["strategies"], (score(r), 1 - score(r))):
            if s["name"]:
                points.setdefault(s["name"], []).append(won)
                players[s["name"]] = Strategy(**s)
    ranked = sorted(players, key=lambda n: -statistics.mean(points[n]))
    return [players[n] for n in ranked[:len(ranked) // 2]], [r["map"] for r in records]


def matchups(folders, count, rng, ai="", ai_count=0):
    """(group, map, player, player). The seeds are fixed, so every set of numbers meets identical players."""
    folder = folders[0]
    if not (folder / "matches").exists():
        halves = [better_half(f) for f in folders]
        maps = [m for _, played in halves for m in played]
        # Take turns between the runs, so that each supplies as many players. No matchup is played twice.
        jobs, used = [], set()
        while len(jobs) < count:
            (a, _), (b, _) = halves[len(jobs) % len(halves)], halves[(len(jobs) // 2) % len(halves)]
            map_id, one, two = rng.choice(maps), rng.choice(a), rng.choice(b)
            if one.name != two.name and (key := (map_id, frozenset((one.name, two.name)))) not in used:
                used.add(key)
                jobs.append(("Best players", map_id, one, two))
        return jobs
    records = [json.loads(f.read_text(encoding="utf-8")) for f in sorted((folder / "matches").glob("match_*.json"))]
    if "round" not in records[0]:  # a fair test: replay the matches that reached Armageddon, to test its rules
        late = [r for r in records if r["result"]["armageddon"]]
        return [("Reached Armageddon", r["map"], *(Strategy(**s) for s in r["strategies"])) for r in rng.sample(late, min(count, len(late)))]
    stuck = [r for r in records if r["result"]["timeout"]]
    last = max(r["round"] for r in records)
    best = [r for r in records if r["round"] >= last - 1 and not any("(dealt)" in name or "beginner" in name.lower() for name in r["labels"])]
    jobs = []
    for group, source in (("Stuck before", stuck), ("Best players", best)):
        for r in rng.sample(source, min(count // 2, len(source))):
            jobs.append((group, r["map"], *(Strategy(**s) for s in r["strategies"])))
    # An AI reads the menus, so unlike the bots it can react to changed numbers.
    rivals = list({s["name"]: Strategy(**s) for r in best for s in r["strategies"]}.values()) if ai else []
    for i, rival in enumerate(rng.sample(rivals, min(ai_count, len(rivals)))):
        pair = [ai_strategy(ai), rival]
        jobs.append(("AI against best players", rng.choice(best)["map"], *(pair if i % 2 else pair[::-1])))
    return jobs


def damage_by_mob(records):
    total = Counter()
    for r in records:
        for line in r["log"].splitlines():
            if '"castle_damage"' in line:
                e = json.loads(line)
                total[e.get("mob") or e.get("source") or "?"] += e.get("damage", e.get("amount", 0))
    return total


def summary(name, records, original):
    minutes = [r["result"]["ticks"] / 1200 for r in records]
    late = [r for r in records if r["result"]["armageddon"]]
    mobs = damage_by_mob(records)
    return {
        "name": name, "matches": len(records), "median": round(statistics.median(minutes), 1),
        "middle_half": [round(q, 1) for q in statistics.quantiles(minutes, n=4)[::2]],
        "near_target": sum(abs(m - TARGET_MINUTES) <= 5 for m in minutes),
        "armageddon": len(late), "never_finished": sum(r["result"]["timeout"] for r in records),
        "same_winner": sum(score(a) == score(b) for a, b in zip(original, records)),
        "ai_wins": sum(score(r) == (1 if r["strategies"][0].get("ai") else 0) for r in records if any(s.get("ai") for s in r["strategies"])),
        "castle_damage_share": {m: round(d / max(1, sum(mobs.values())), 2) for m, d in mobs.most_common(4)},
    }


def compare(args, folder):
    folder.mkdir(parents=True)
    source = folder / "starting-numbers"
    game.copy_originals(source)
    jobs = matchups(args.source, args.matches, random.Random(args.seed), args.ai, args.ai_matches)
    groups = [g for g, *_ in jobs]
    pool = Pool(args.workers, args.max_match_minutes)
    pool.ai_learns = False  # an AI that improved along the way would make the later changes look better
    print(f"{len(jobs)} matchups, {pool.workers} matches at a time", flush=True)
    results, original, table = [], None, []
    changes = CHANGES
    if args.changes:
        changes = {name: {**NOW, **change} for name, change in json.loads(args.changes.read_text(encoding="utf-8")).items()}
        unknown = {k for change in changes.values() for k in change} - set(game.ORIGINAL)
        if unknown:
            raise SystemExit(f"These settings don't exist: {', '.join(sorted(unknown))}")
    (folder / "changes.json").write_text(json.dumps(changes, indent=1), encoding="utf-8")
    try:
        for name, change in (changes if args.changes else {"Original numbers": {}, **changes}).items():
            if original and args.only and name not in args.only:
                continue
            pool.start(game.tweak({**game.ORIGINAL, **change}, source))
            records = pool.play([j[1:] for j in jobs], folder / name.lower().replace(" ", "-"), numbers=name)
            original = original or records
            row = {"all": summary(name, records, original)}
            for group in dict.fromkeys(groups):
                chosen = [i for i, g in enumerate(groups) if g == group]
                row[group] = summary(name, [records[i] for i in chosen], [original[i] for i in chosen])
            results.append(row)
            (folder / "compare.json").write_text(json.dumps(results, indent=1), encoding="utf-8")
            s = row["all"]
            table.append([name, s["matches"], f"{s['median']}", "{}-{}".format(*s["middle_half"]),
                          f"{s['near_target'] / s['matches']:.0%}", f"{s['armageddon'] / s['matches']:.0%}"])
            page.write(folder, f"Comparing changes: {name} done", check=table)
            print(name, json.dumps({g: {k: v for k, v in s.items() if k != "name"} for g, s in row.items()}), flush=True)
        page.write(folder, "Finished", check=table)
    finally:
        pool.stop()
    print("Results page:", page.LATEST)
