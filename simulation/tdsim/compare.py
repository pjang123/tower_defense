"""Tests single changes to the game: the same matchups are played on the original numbers and on each change.

    python run.py compare --from <balance folder>

Half the matchups come from pairs that got stuck in that run, half from its best players at the end.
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

# Every mob that gives much less health for its price than spiders and zombies do.
WEAK_FOR_PRICE = ["creeper", "blaze", "hoglin", "enderman", "breeze", "evoker", "ravager", "slime", "giant", "warden"]
CHANGES = {
    "Weaker Gatling": {"tower_power": {"turret:gatling": 0.75}},
    "Tougher big mobs": {"mob_power": dict.fromkeys(WEAK_FOR_PRICE, 1.5)},
    "Stronger weapons": {"sword_damage": 2.0, "bow_damage": 1.3},
    "Growing Armageddon": {"armageddon_growth": 25},
}
CHANGES["All four"] = {k: v for change in CHANGES.values() for k, v in change.items()}

if game.CURRENT.exists():
    CHANGES["New balance"] = json.loads(game.CURRENT.read_text(encoding="utf-8"))


def matchups(folder, count, rng, ai="", ai_count=0):
    """(group, map, player, player). The seeds are fixed, so every set of numbers meets identical players."""
    records = [json.loads(f.read_text(encoding="utf-8")) for f in sorted((folder / "matches").glob("match_*.json"))]
    stuck = [r for r in records if r["result"]["timeout"]]
    last = max(r["round"] for r in records)
    best = [r for r in records if r["round"] >= last - 1 and not any("(dealt)" in name or "beginner" in name for name in r["labels"])]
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
    try:
        for name, change in {"Original numbers": {}, **CHANGES}.items():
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
