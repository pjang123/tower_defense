"""Lets scripted players improve: play, keep the winners, change them slightly, repeat."""
import json
import random
import statistics
from dataclasses import replace

from . import page, values
from .ai_player import LocalBrain
from .pool import Pool
from .report import interval, pct, table
from .strategies import AIMS, HOLDERS, MOBS, PATHS, SELLING, TOWERS, WEAPONS, Names, ScriptedPlayer, Strategy, ai_strategy, random_strategy

# The numbers learning may change, and how far.
LIMITS = {"share": (0.1, 0.95), "save": (5, 150), "early_defence": (0, 240), "upgrades": (0.1, 1),
          "spell_danger": (0.3, 1), "spell_spare": (200, 2000), "panic": (0.4, 1.01), "opening_wave": (37, 300)}


def as_player(strategy, names, start=""):
    """Writes out a table-based strategy as a player with its own numbers."""
    p = ScriptedPlayer(strategy)
    tuned = {"mix": dict(p.mix), "mobs": list(p.mobs), "plan": dict(p.plan)}
    return Strategy("learned", "learned", "learned", strategy.weapon, strategy.selling, strategy.seed, names.new(tuned, start), tuned)


def load_players(file):
    """Players saved by an earlier run. They keep their names, unless those are from before names said anything."""
    players = [Strategy(**s) for s in json.loads(file.read_text(encoding="utf-8"))]
    names = Names(p.name for p in players)
    for i, p in enumerate(players):
        p.tuned["plan"].setdefault("holder", HOLDERS[i % len(HOLDERS)])  # players from before this existed
        p.tuned["plan"].setdefault("aim", {})
    return [p if "#" in p.name else replace(p, name=names.new(p.tuned)) for p in players]


def child(a, b, names, rng):
    """Takes each part from one parent or the other, then changes a few things."""
    mix = dict(rng.choice([a, b]).tuned["mix"])
    mobs = list(rng.choice([a, b]).tuned["mobs"])
    plan = {k: rng.choice([a, b]).tuned["plan"][k] for k in a.tuned["plan"]}
    for k, (low, high) in LIMITS.items():
        if rng.random() < 0.35:
            plan[k] = round(min(high, max(low, plan[k] + rng.gauss(0, 0.15) * (high - low))), 2)
    if rng.random() < 0.15:
        plan["xp"] = rng.sample(plan["xp"], 3)
    if rng.random() < 0.15:
        plan["holder"] = rng.choice(HOLDERS)
    if rng.random() < 0.35:
        plan["aim"] = {**plan["aim"], rng.choice(list(mix)).split(":")[0]: rng.choice(AIMS)}
    if rng.random() < 0.5:
        tower = rng.choice(list(mix))
        change = rng.choice(["add", "drop", "weight"])
        if change == "add":
            new = rng.choice([t for t in TOWERS if t not in {m.split(":")[0] for m in mix}])
            mix[new + (":" + rng.choice(PATHS[new]) if new in PATHS else "")] = rng.randint(1, 3)
        elif change == "drop" and len(mix) > 1:
            del mix[tower]
        else:
            mix[tower] = rng.randint(1, 5)
    if rng.random() < 0.35:
        if len(mobs) > 1 and rng.random() < 0.5:
            mobs.remove(rng.choice(mobs))
        else:
            mobs.append(rng.choice([m for m in MOBS if m not in mobs]))
    weapon, selling = rng.choice([a, b]).weapon, rng.choice([a, b]).selling
    return Strategy("learned", "learned", "learned",
                    rng.choice(WEAPONS) if rng.random() < 0.15 else weapon,
                    rng.choice(SELLING) if rng.random() < 0.15 else selling,
                    rng.randrange(1 << 30), names.new({"mix": mix, "mobs": mobs}), {"mix": mix, "mobs": mobs, "plan": plan})


def built_around(player, tower, names):
    """The same player, but mostly building this tower."""
    tuned = {**player.tuned, "mix": {**player.tuned["mix"], tower: 1 + max(player.tuned["mix"].values())}}
    return replace(player, name=names.new(tuned), tuned=tuned)


def score(record):
    """Points for the first player: 1 for a win, half for a draw."""
    end = record["result"]
    if end["timeout"] or end["castle_1"] == end["castle_2"]:
        return 0.5
    return float(end["castle_1"] > end["castle_2"])


def median_minutes(records):
    return statistics.median(r["result"]["ticks"] / 1200 for r in records)


def learn(args, folder, maps):
    rng = random.Random(args.seed)
    folder.mkdir(parents=True)
    pool = Pool(args.workers, args.max_match_minutes)

    def play(pairings, name):
        return pool.play(pairings, folder / name)

    def with_ai(pairings, players, name):
        """Plays the pairings, plus matches of some players against the local model. Returns both sets of records.

        The model's matches don't count towards the ranking, because only some players meet it.
        """
        count = min(args.ai_matches, len(players)) if args.ai else 0
        try:
            if count:
                LocalBrain(args.ai)
        except (OSError, RuntimeError) as e:
            print(f"This generation plays without the local model: {e}", flush=True)
            count = 0
        jobs, places, gap = list(pairings), [], len(pairings) // max(count, 1) + 1
        for i, player in enumerate(random.Random(f"{args.seed} {name}").sample(players, count)):
            sides = (ai_strategy(args.ai), player) if i % 2 == 0 else (player, ai_strategy(args.ai))
            places.append(i * gap)  # spread out, because they share one graphics card
            jobs.insert(places[-1], (maps[i // 2 % len(maps)], *sides))
        records = play(jobs, name)
        return [r for i, r in enumerate(records) if i not in places], [records[i] for i in places]

    def both_sides(players, opponents):
        """Every player against every opponent on both sides. Returns pairings; use points() on the records."""
        return [(maps[(i + side) % len(maps)], *((p, o) if side == 0 else (o, p)))
                for p in players for i, o in enumerate(opponents) for side in (0, 1)]

    def points(records):
        return [score(r) if n % 2 == 0 else 1 - score(r) for n, r in enumerate(records)]

    beginners = [random_strategy(rng) for _ in range(5)]  # the same for every generation; only for measuring
    if args.source:
        kept = load_players(args.source)
        names = Names(p.name for p in kept)
        kept += [built_around(rng.choice(kept), tower, names) for tower in args.include for _ in range(3)]
        population = kept + [child(*rng.choices(kept, k=2), names, rng) for _ in range(args.population - len(kept))]
    else:
        names = Names()
        population = [as_player(random_strategy(rng), names) for _ in range(args.population)]
    champions, rows = [], []
    try:
        source = folder / "starting-numbers"
        values.copy_originals(source)
        numbers = values.now(args.values)
        (folder / "values.json").write_text(json.dumps(numbers, indent=1), encoding="utf-8")
        pool.start(values.tweak(numbers, source))
        for generation in range(1, args.generations + 1):
            # One beginner, then earlier champions, so players can't get by on beating only their own kind.
            opponents = [random_strategy(rng)]
            opponents += rng.sample(champions, min(len(champions), args.opponents - 1))
            opponents += [random_strategy(rng) for _ in range(args.opponents - len(opponents))]
            each = 2 * len(opponents)
            records, ai_records = with_ai(both_sides(population, opponents), population, f"gen{generation:02d}")
            won = points(records)
            total = {p.name: sum(won[i * each:(i + 1) * each]) for i, p in enumerate(population)}
            rng.shuffle(population)  # so that ties are broken by chance
            population.sort(key=lambda p: -total[p.name])
            survivors = population[:max(2, args.population // 4)]
            best = survivors[0]
            champions.append(best)
            (folder / "players.json").write_text(json.dumps([p.as_dict() for p in survivors], indent=1), encoding="utf-8")
            measure = play(both_sides([best], beginners), f"gen{generation:02d}-measure")
            rows.append([generation, best.name, f"{total[best.name]:g} of {each}",
                         pct(sum(points(measure)) / len(measure)), f"{median_minutes(records):.1f}"])
            print(f"Generation {generation}: best {best.name}, beats fixed beginners {rows[-1][3]}, "
                  f"median match {rows[-1][4]} min", flush=True)
            if ai_records:
                print(f"  {args.ai} won {sum(points(ai_records)):g} of {len(ai_records)} matches", flush=True)
            page.write(folder, f"Learning: generation {generation} of {args.generations} done. Balancing has not started")
            population = survivors + [child(*rng.sample(survivors, 2), names, rng)
                                      for _ in range(args.population - len(survivors))]

        top = survivors[:5]
        fresh = [random_strategy(rng) for _ in range(max(1, args.check // 2))]
        final = [pair for i, o in enumerate(fresh) for pair in both_sides([top[i % len(top)]], [o])]
        against = play(final, "check-beginners")
        mirror = [(rng.choice(maps), *rng.sample(top, 2)) for _ in range(args.check)]
        among = play(mirror, "check-learned")
        same = play([(rng.choice(maps), random_strategy(rng), random_strategy(rng)) for _ in range(args.check)], "check-only-beginners")
    finally:
        pool.stop()

    wins, games = sum(points(against)), len(against)
    low, high = interval(wins, games)

    def length(name, records):
        armageddon = sum(bool(r["result"]["armageddon"] or r["result"]["timeout"]) for r in records) / len(records)
        return [name, len(records), f"{median_minutes(records):.1f}", pct(armageddon)]

    text = f"""# Learning report

Learned players beat beginners they had never met in **{pct(wins / games)}** of {games} matches (95% range {pct(low)}-{pct(high)}).

## Does skill change match length?

{table(["Players", "Matches", "Median minutes", "Reached Armageddon"], [
    length("Beginner against beginner", same), length("Learned against beginner", against), length("Learned against learned", among)])}
## Progress

{table(["Generation", "Best player", "Points", "Win rate against fixed beginners", "Median minutes"], rows)}
## The best players

"""
    for p in top:
        text += f"**{p.name}** ({p.weapon}, {p.selling})\n\n- Towers: {p.tuned['mix']}\n- Mobs: {', '.join(p.tuned['mobs'])}\n- Numbers: {p.tuned['plan']}\n\n"
    (folder / "learn.md").write_text(text, encoding="utf-8")
    print("\n" + text.split("## The best players")[0] + f"Full report: {folder / 'learn.md'}")
