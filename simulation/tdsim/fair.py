"""Which towers and mobs are too strong or too weak?

    python run.py fair --from <folders of learn or coach runs> --matches 300

Good players get three random towers and two random mobs each, so chance decides who gets what. A tower that wins much
more or less than half of these matches is too strong or too weak; 40-60% is fine.
"""
import json
import random
from collections import defaultdict

from . import page, values as game
from .balance import dealt
from .compare import better_half
from .learn import score
from .pool import Pool
from .report import interval, pct, table


def rates(records):
    """{"tower" or "mob": {name: [points, matches]}}. "turret" covers all its paths, "turret:gatling" just one."""
    found = {"tower": defaultdict(lambda: [0, 0]), "mob": defaultdict(lambda: [0, 0])}
    for r in records:
        for s, won in zip(r["strategies"], (score(r), 1 - score(r))):
            for kind, names in (("tower", {n for t in s["tuned"]["mix"] for n in (t, t.split(":")[0])}), ("mob", s["tuned"]["mobs"])):
                for name in names:
                    found[kind][name][0] += won
                    found[kind][name][1] += 1
    return found


def used(records):
    """{"tower" or "mob": {name: matches in which the player who was given it really built or sent it}}."""
    found = {"tower": defaultdict(int), "mob": defaultdict(int)}
    for r in records:
        events = [json.loads(x) for x in r["log"].splitlines() if any(k in x for k in ('"match_start"', '"tower_place"', '"tower_upgrade"', '"mob_queue"'))]
        ids = [p["player"] for p in sorted(events[0]["players"], key=lambda p: p["arena"])]
        for s, player in zip(r["strategies"], ids):
            mine = [e for e in events if e.get("player") == player]
            did = {"mob": {e["mob"] for e in mine if e["event"] == "mob_queue"},
                   "tower": {e["tower"] for e in mine if e["event"] == "tower_place"}
                   | {f"{e['tower']}:{e.get('path')}" for e in mine if e["event"] == "tower_upgrade"}}
            given = {"tower": {n for t in s["tuned"]["mix"] for n in (t, t.split(":")[0])}, "mob": set(s["tuned"]["mobs"])}
            for kind in found:
                for name in given[kind] & did[kind]:
                    found[kind][name] += 1
    return found


def verdict(points, games):
    low, high = interval(points, games)
    share = points / games
    if 0.4 <= share <= 0.6:
        return "fine"
    sure = low > 0.5 or high < 0.5
    return ("too strong" if share > 0.6 else "too weak") + ("" if sure else "?")


def fair(args, folder, maps):
    rng = random.Random(args.seed)
    source = folder / "starting-numbers"
    if args.resume:
        values = json.loads((folder / "values.json").read_text(encoding="utf-8"))
    else:
        folder.mkdir(parents=True)
        game.copy_originals(source)
        values = game.now(args.values)
        (folder / "values.json").write_text(json.dumps(values, indent=1), encoding="utf-8")
    halves = [better_half(f)[0] for f in args.source]
    jobs = []
    for i in range(args.matches):
        a, b = rng.choice(halves[i % len(halves)]), rng.choice(halves[i // 2 % len(halves)])
        jobs.append((maps[i % len(maps)], dealt(a, rng), dealt(b, rng)))
    pool = Pool(args.workers, args.max_match_minutes)
    try:
        pool.start(game.tweak(values, source))
        records = pool.play(jobs, folder / "matches", resume=bool(args.resume), kind="fair")
    finally:
        pool.stop()
    text = f"# Fair test: {len(records)} matches\n"
    built = used(records)
    for kind, items in rates(records).items():
        rows = [[page.pretty(n), g, pct(built[kind][n] / g), pct(w / g), "{}-{}".format(*map(pct, interval(w, g))), verdict(w, g)]
                for n, (w, g) in sorted(items.items(), key=lambda x: -x[1][0] / x[1][1])]
        text += f"\n## {kind.capitalize()}s\n\n" + table([kind.capitalize(), "Matches", "Really used", "Win rate", "95% range", "Verdict"], rows)
    (folder / "fair.md").write_text(text, encoding="utf-8")
    page.write(folder, "Finished")
    print(text)
