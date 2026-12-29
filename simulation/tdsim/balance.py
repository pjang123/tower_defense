"""Plays rounds of 50 matches and adjusts the game's numbers after each one.

Every round has three kinds of matches:
  ranking   any two players, to keep the skill ranking honest
  target    two players of the target skill, as they are; these decide whether matches are too short or long
  fair      two players of the target skill with towers and mobs dealt at random; chance decides who gets
            what, so these show which towers and mobs are too strong or too weak

What moves which number:
  matches too short   castle health and tower damage up, mob health and mob damage down, all by the same share
  matches too long    the other way round
  tower or mob wins too often   its price goes up, and its damage (tower) or health (mob) down
  one player alone kills a typical mob too fast or too slowly   sword damage, bow damage, each on its own
  being ahead on gold halfway decides too many matches   less late income, more gold for kills; and vice versa
"""
import json
import math
import random
import shutil
import statistics
import time
from collections import defaultdict
from dataclasses import replace

from . import page, values as game
from .learn import as_player, child, score
from .pool import Pool
from .report import TARGET_MINUTES
from .strategies import MOBS, PATHS, TOWERS, Strategy, ai_strategy, random_strategy

MATCHES = {"ranking": 10, "target": 20, "fair": 20}
SKILL = 0.75            # balance around players better than this share of all players
SKILL_BAND = 0.15       # ... give or take this much
STEP = 0.05             # how much a price, damage or health moves at a time, apart from match length
LENGTH_STEP = 0.25      # the most that match length may move things in one round
EVIDENCE = 2.5          # standard errors from 50% before a tower or mob changes; lower reacts faster but chases luck
KILL_SECONDS = (8, 20)  # how long one player alone should need for a typical mob
FEWEST_HITS = 3         # the best weapon may never kill the weakest mob in fewer hits than this (except the Vex: 12 health by design)
WEAPON_STEP = 0.15
# Measured in matches: (damage per second, damage per hit) at each level.
WEAPONS = {"sword": [(6.4, 4), (8, 5), (9.6, 6), (11.2, 7), (12.8, 8)], "bow": [(14, 10.5), (30, 15), (50, 20)]}
GOLD_LEAD_WINS = (0.55, 0.70)  # how often the player who is ahead on gold halfway should win
LIMITS = {"castle_health": (500, 3000), "tower_damage": (0.6, 1.8), "mob_health": (0.5, 1.6), "mob_damage": (0.4, 2),
          "sword_damage": (0.5, 4), "bow_damage": (0.4, 2.5), "late_income": (0.5, 1.6), "kill_gold": (10, 50)}
ITEM_LIMITS = (0.6, 1.6)
NAMES = {"castle_health": "Castle health", "tower_damage": "Tower damage", "mob_health": "Mob health", "mob_damage": "Mob damage",
         "sword_damage": "Sword damage", "bow_damage": "Bow damage", "late_income": "Late income", "kill_gold": "Kill gold"}
BEGINNERS = 8           # players that never improve, so "better than 75%" keeps meaning something


def dealt(player, rng):
    """The same player with random towers and mobs."""
    mix = {t + (":" + rng.choice(PATHS[t]) if t in PATHS else ""): rng.randint(1, 3) for t in rng.sample(TOWERS, 3)}
    return replace(player, defence="random", attack="random", name=player.name + " (dealt)",
                   tuned={**player.tuned, "mix": mix, "mobs": rng.sample(MOBS, 2)})


def band(field, rating):
    ranked = sorted(field, key=lambda p: rating[p.name])
    low, high = (round(q * (len(ranked) - 1)) for q in (SKILL - SKILL_BAND, min(1, SKILL + SKILL_BAND)))
    return ranked[low:high + 1]


def update_ratings(rating, records):
    """Elo, as in chess."""
    for r in records:
        a, b = r["labels"]
        expected = 1 / (1 + 10 ** ((rating[b] - rating[a]) / 400))
        change = 32 * (score(r) - expected)
        rating[a] += change
        rating[b] -= change


def show(key, value):
    return str(value) if key == "castle_health" else f"{value:g}%" if key == "kill_gold" else f"{value:.0%}"


def snapshots(record):
    return [e for e in map(json.loads, record["log"].splitlines()) if e["event"] == "snapshot"]


def kill_times(records, values, health):
    """Seconds one player would need, alone, for each mob sent at them, with the weapon level they had by then."""
    times = {"sword": [], "bow": []}
    for r in records:
        events = [json.loads(line) for line in r["log"].splitlines()]
        ids = [p["player"] for p in sorted(events[0]["players"], key=lambda p: p["arena"])]
        weapon = {i: s["weapon"] for i, s in zip(ids, r["strategies"])}
        level = dict.fromkeys(ids, 1)
        for e in events:
            if e["event"] == "player_upgrade" and e["upgrade"] == weapon[e["player"]]:
                level[e["player"]] = e["level"]
            elif e["event"] == "mob_send":
                defender = ids[1 - ids.index(e["player"])]
                w = weapon[defender]
                per_second = WEAPONS[w][level[defender] - 1][0] * values[w + "_damage"]
                for m in e["mobs"]:
                    times[w] += [health[m["mob"], m["tier"]] / per_second] * m["count"]
    return times


def kill_table(values, health):
    """For the results page: every mob against the first and the best weapon."""
    rows = []
    for (mob, tier), hp in sorted(health.items(), key=lambda x: (x[0][1], x[1])):
        if tier in (1, 5) and mob != "endermite":
            rows.append([f"{page.pretty(mob)} T{tier}", round(hp)] +
                        [f"{hp / WEAPONS[w][i][0] / values[w + '_damage']:.0f}" for w in ("sword", "bow") for i in (0, -1)])
    return {"header": ["Mob", "Health", "First sword", "Best sword", "First bow", "Best bow"], "rows": rows}


def gold_leader_result(record):
    """1 if the player who had earned more gold halfway won, 0 if not, None if neither led or won."""
    shots = snapshots(record)
    if not shots or score(record) == 0.5:
        return None
    first, second = (p["gold_earned"] for p in shots[len(shots) // 2]["players"])
    return None if first == second else float((first > second) == (score(record) == 1))


def adjust(values, target, fair, evidence, leads, health):
    """Returns the new values and a list of (what, from, to, why)."""
    new = json.loads(json.dumps(values))
    changes = []

    def move(key, factor, why):
        low, high = LIMITS[key]
        value = min(high, max(low, values[key] * factor))
        value = 10 * round(value / 10) if key == "castle_health" else round(value, 1 if key == "kill_gold" else 3)
        if value != values[key]:
            new[key] = value
            changes.append([NAMES[key], show(key, values[key]), show(key, value), why])

    minutes = statistics.median(r["result"]["ticks"] / 1200 for r in target)
    gap = math.log(TARGET_MINUTES / minutes)
    if abs(gap) > 0.1:
        # Half of what the gap suggests, because 20 matches are a rough measurement; shared between four numbers.
        each = math.exp(max(-LENGTH_STEP, min(LENGTH_STEP, 0.5 * gap)) / 3)
        why = f"typical match {minutes:.1f} min, target {TARGET_MINUTES}"
        for key, factor in (("castle_health", each), ("tower_damage", each), ("mob_health", 1 / each), ("mob_damage", 1 / each)):
            move(key, factor, why)

    for weapon, times in kill_times(target, values, health).items():
        if len(times) < 30:
            continue
        typical = statistics.median(times)
        low, high = KILL_SECONDS
        if not low <= typical <= high:
            aim = typical / math.sqrt(low * high)
            factor = min(1 + WEAPON_STEP, max(1 - WEAPON_STEP, aim))
            strongest = min(hp for (mob, _), hp in health.items() if mob != "vex") / FEWEST_HITS / WEAPONS[weapon][-1][1]
            move(f"{weapon}_damage", min(factor, max(1, strongest / values[f"{weapon}_damage"])),
                 f"a typical mob took one player {typical:.0f}s to kill alone, goal {low}-{high}s")

    leads += [x for x in map(gold_leader_result, target) if x is not None]
    if len(leads) >= 40:  # two to three rounds
        won = sum(leads) / len(leads)
        if not GOLD_LEAD_WINS[0] <= won <= GOLD_LEAD_WINS[1]:
            sign = 1 if won > GOLD_LEAD_WINS[1] else -1
            why = f"the player ahead on gold halfway won {won:.0%} of {len(leads)} matches"
            move("late_income", 1 - sign * STEP, why)
            move("kill_gold", 1 + sign * STEP, why)
        leads.clear()

    for r in fair:
        first = score(r)
        for choice, won in zip(r["choices"], (first, 1 - first)):
            for kind in ("tower", "mob"):
                for name in choice[kind + "s"]:
                    e = evidence[kind, name]
                    e[0] += won
                    e[1] += 1
    for (kind, name), (won, games) in list(evidence.items()):
        z = (won - games / 2) / math.sqrt(games / 4)
        if games < 12 or abs(z) < EVIDENCE:
            continue
        why = f"won {won / games:.0%} of {games} fair matches"
        for what, label, sign in ((f"{kind}_price", "price", 1), (f"{kind}_power", "damage" if kind == "tower" else "health", -1)):
            old = values[what].get(name, 1)
            value = round(min(ITEM_LIMITS[1], max(ITEM_LIMITS[0], old * (1 + sign * math.copysign(STEP, z)))), 3)
            if value != old:
                new[what][name] = value
                changes.append([f"{page.pretty(name)} {label}", f"{old:.0%}", f"{value:.0%}", why])
        del evidence[kind, name]  # measure again with the new numbers
    return new, changes


def balance(args, folder, maps):
    rng = random.Random(args.seed)
    folder.mkdir(parents=True)
    # Prices are multiples of the numbers this run started from, so keep those with the run. Continuing an
    # earlier run uses its starting numbers, even if its result has been applied to the game since.
    game.keep_first_copy()
    source = folder / "starting-numbers"
    if args.values:
        shutil.copytree(args.values.parent / "starting-numbers", source)
    else:
        game.copy_originals(source)
    field = [as_player(random_strategy(rng), f"beginner-{n + 1}") for n in range(BEGINNERS)]
    learned = [Strategy(**s) for s in json.loads(args.source.read_text(encoding="utf-8"))] if args.source else []
    learned = [replace(p, name=f"learned-{n + 1}") for n, p in enumerate(learned)]
    seeds = learned or [as_player(random_strategy(rng), f"start-{n + 1}") for n in range(4)]
    field += learned + [child(*rng.sample(seeds, 2), f"new-{n + 1}", rng) for n in range(args.players - BEGINNERS - len(learned))]
    if args.ai:
        field.append(ai_strategy(args.ai))
    rating = defaultdict(lambda: 1000.0)
    evidence, leads = defaultdict(lambda: [0.0, 0]), []
    values = json.loads(args.values.read_text(encoding="utf-8")) if args.values else json.loads(json.dumps(game.ORIGINAL))
    pool = Pool(args.workers, args.max_match_minutes)
    print(f"{pool.workers} matches at a time", flush=True)
    history, matches, check, seen = [], folder / "matches", None, None

    def pair(players):
        return (rng.choice(maps), *rng.sample(players, 2))

    def save(status):
        numbers = [[NAMES[k], show(k, game.ORIGINAL[k]), show(k, values[k])] for k in NAMES]
        labels = {"tower_price": "price", "tower_power": "damage", "mob_price": "price", "mob_power": "health"}
        numbers += [[f"{page.pretty(n)} {label}", "100%", f"{v:.0%}"] for k, label in labels.items() for n, v in values[k].items()]
        page.write(folder, status, history, numbers, check, kill_table(values, game.mob_health(values, source)))

    try:
        for n in range(1, args.rounds + 1):
            if values != seen:
                pool.start(game.tweak(values, source))
                seen = values
            if n == 1:  # find out who is good before balancing around the good ones
                everyone = field[:]
                rng.shuffle(everyone)
                jobs = [(maps[i % len(maps)], a, everyone[(i + d) % len(everyone)]) for d in (1, 2, 3) for i, a in enumerate(everyone)]
                update_ratings(rating, pool.play(jobs, matches, round=0, kind="ranking"))
            target = band(field, rating)
            started = time.time()
            jobs = [("ranking", pair(field)) for _ in range(MATCHES["ranking"])]
            jobs += [("target", pair(target)) for _ in range(MATCHES["target"])]
            for _ in range(MATCHES["fair"]):
                map_id, a, b = pair([p for p in target if not p.ai])  # an AI chooses its own towers
                jobs.append(("fair", (map_id, dealt(a, rng), dealt(b, rng))))
            records = pool.play([j for _, j in jobs], matches, round=n)
            kinds = defaultdict(list)
            for (kind, _), record in zip(jobs, records):
                kinds[kind].append(record)
            update_ratings(rating, kinds["ranking"] + kinds["target"])
            lengths = [r["result"]["ticks"] / 1200 for r in kinds["target"]]
            minutes = statistics.median(lengths)
            late = sum(bool(r["result"]["armageddon"] or r["result"]["timeout"]) for r in kinds["target"]) / len(lengths)
            health = game.mob_health(values, source)
            times = {w: statistics.median(t) if t else None for w, t in kill_times(kinds["target"], values, health).items()}
            changed, changes = adjust(values, kinds["target"], kinds["fair"], evidence, leads, health)
            history.append({"round": n, "minutes": minutes, "armageddon": late, "castle_health": values["castle_health"],
                            "kill_seconds": times, "changes": changes})
            values = changed
            (folder / "values.json").write_text(json.dumps(values, indent=1), encoding="utf-8")
            (folder / "history.json").write_text(json.dumps(history, indent=1), encoding="utf-8")
            # The weakest improvable players make way for variations of the best, so players adapt to the new numbers.
            ranked = sorted((p for p in field if not p.name.startswith("beginner") and not p.ai), key=lambda p: rating[p.name])
            for old in ranked[:3]:
                a, b = rng.sample(ranked[-5:], 2)
                fresh = child(a, b, f"round{n}-{len(rating)}", rng)
                rating[fresh.name] = (rating[a.name] + rating[b.name]) / 2 - 50
                field[field.index(old)] = fresh
            (folder / "players.json").write_text(json.dumps([p.as_dict() for p in ranked[-5:]], indent=1), encoding="utf-8")
            save(f"Round {n} of {args.rounds} done")
            print(f"Round {n}: median {minutes:.1f} min, {late:.0%} reached Armageddon, {len(changes)} changes, "
                  f"{time.time() - started:.0f}s", flush=True)

        # Did it help? The same matchups on the original and on the new numbers.
        target = band(field, rating)
        jobs = [pair(target) for _ in range(args.check)]
        check = []
        for name, v in (("Original numbers", game.ORIGINAL), ("New numbers", values)):
            pool.start(game.tweak(v, source))
            records = pool.play(jobs, folder / "check" / name.split()[0].lower())
            lengths = sorted(r["result"]["ticks"] / 1200 for r in records)
            q = statistics.quantiles(lengths, n=4)
            check.append([name, len(records), f"{q[1]:.1f}", f"{q[0]:.1f}-{q[2]:.1f}",
                          f"{sum(abs(m - TARGET_MINUTES) <= 5 for m in lengths) / len(lengths):.0%}",
                          f"{sum(bool(r['result']['armageddon'] or r['result']['timeout']) for r in records) / len(records):.0%}"])
            print(check[-1], flush=True)
        (folder / "check.json").write_text(json.dumps(check), encoding="utf-8")
        proposed = folder / "proposed"
        proposed.mkdir()
        game.write(values, source, [proposed / f.name for f in game.GAME_FILES])
        save("Finished")
    finally:
        pool.stop()
    print("Results page:", page.LATEST)
