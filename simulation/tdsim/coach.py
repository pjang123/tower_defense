"""A local model as the coach of a team of fast bots, its students.

    python run.py coach --from <a learn run>/players.json

Before a round the coach sees the game's menus, how the best bots play, and how its earlier students did. It then
designs new strategies. Each becomes a student: a normal bot that plays the strategy against the same opponents as
everyone else. The model only thinks between rounds, so matches run at full speed.
"""
import json
import random
import re
import statistics
import sys
from collections import Counter

from . import page, values
from .ai_player import LocalBrain, Notebook, box, menu_lines
from .learn import LIMITS, load_players, score
from .pool import Pool
from .report import interval, pct, table
from .strategies import AIMS, HABITS, HOLDERS, MOBS, PATHS, TOWERS, WEAPONS, Names, Strategy, coach_name, random_strategy

TOWER_CHOICES = [f"{t}:{p}" for t in TOWERS for p in PATHS.get(t, [])] + [t for t in TOWERS if t not in PATHS]
XP_ORDERS = ["gold_gen, weapon, tiers", "gold_gen, tiers, weapon", "tiers, gold_gen, weapon",
             "tiers, weapon, gold_gen", "weapon, gold_gen, tiers", "weapon, tiers, gold_gen"]

RULES = """You coach bots in a two-player tower defense game in Minecraft. You don't play: you design strategies, and \
your students, fast bots, play them.

How a match works:
- Each player builds towers beside their own lane and sends mobs down the other's. You win when the enemy castle \
reaches 0 health before yours does. Defending alone never wins.
- Gold pays for towers, mobs and spells. It comes in over time and from kills.
- XP, earned when mobs you sent are killed, pays for the gold generator (more gold per second), weapons and mob tiers.
- 25 minutes in, Armageddon starts: castles drop to 25% health and mobs get stronger.
- A bot handles the details itself: where to build, when to cast a freeze, and adding towers or mobs that counter \
what the enemy has.

You get your lessons from earlier runs (the game's numbers may have changed since), the opponents, how strong bots play and how they did, and how your earlier students did. \
Study why students won or lost. Then write lessons from these results and design the new strategies. Improve your best student in one, \
and try a clearly different idea in another. Never repeat a strategy that was already tested.

A lesson names a tower, mob or number and the results that show it, such as "Two students with Gatling lost 5 of 6 to \
silverfish". Don't write down guesses: with few results, a short list or an empty one is right. One or two matches can \
be luck. Repeat an earlier lesson only if these results support it."""

ROOM = 13000  # letters of history that fit in the model's memory next to the menus and its reply


def coach_format(students, most_lessons=8):
    def reply_format(limits=False):
        share = {"type": "integer", "minimum": 1, "maximum": 5, "description": "How much of the defence, compared with your other towers."}
        towers = {"type": "array", "minItems": 1, "maxItems": 5, "items": box({"tower": {"type": "string", "enum": TOWER_CHOICES}, "share": share})}
        def whole(low, high, about):
            return {"type": "integer", "minimum": low, "maximum": high, "description": about}
        strategy = box({
            "idea": {"type": "string", "maxLength": 200, "description": "Why this should win, in one sentence."},
            "towers": towers,
            "mobs": {"type": "array", "minItems": 1, "maxItems": 4, "items": {"type": "string", "enum": list(MOBS)}},
            "attack_percent": whole(10, 95, "Percent of all gold spent on sending mobs."),
            "upgrade_percent": whole(10, 100, "How much it prefers upgrading towers over building new ones."),
            "wave_seconds": whole(5, 150, "Seconds of income to save up for each wave: low is a steady stream, high is big waves."),
            "defend_first_seconds": whole(0, 240, "Seconds at the start with almost all gold for defence."),
            "xp_order": {"type": "string", "enum": XP_ORDERS},
            "time_tower": {"type": "string", "enum": ["none"] + [h for h in HOLDERS if h], "description": "One of these per 5 other towers, to win time."},
            "weapon": {"type": "string", "enum": WEAPONS},
            "sells_and_moves_towers": {"type": "boolean"},
            "targeting": {"type": "array", "maxItems": 4, "items": box({"tower": {"type": "string", "enum": TOWERS}, "mode": {"type": "string", "enum": AIMS}})}})
        return box({"lessons": {"type": "array", "maxItems": most_lessons, "items": {"type": "string", "maxLength": 220}},
                    "strategies": {"type": "array", "minItems": students, "maxItems": students, "items": strategy}})
    return reply_format


def to_player(plan, coach, names, seed):
    """Turns one of the coach's strategies into a bot."""
    def number(key, limit, scale=1):
        low, high = LIMITS[limit]
        return min(high, max(low, plan[key] / scale))
    mix = {t["tower"]: min(5, max(1, t["share"])) for t in plan["towers"]}
    tuned = {"mix": mix, "mobs": list(dict.fromkeys(plan["mobs"])), "idea": plan["idea"], "plan": {
        **HABITS, "share": number("attack_percent", "share", 100), "save": number("wave_seconds", "save"),
        "early_defence": number("defend_first_seconds", "early_defence"), "upgrades": number("upgrade_percent", "upgrades", 100),
        "xp": plan["xp_order"].split(", "), "holder": "" if plan["time_tower"] == "none" else plan["time_tower"],
        "aim": {t["tower"]: t["mode"] for t in plan["targeting"]}}}
    return Strategy("learned", "learned", "learned", plan["weapon"], "relocate" if plan["sells_and_moves_towers"] else "keep",
                    seed, names.new(tuned, f"{coach}'s student: "), tuned, coach=coach)


def to_plan(player):
    """The other way round: how a bot plays, in the words the coach uses."""
    p = player.tuned["plan"]
    return {"towers": [{"tower": t, "share": s} for t, s in player.tuned["mix"].items()], "mobs": player.tuned["mobs"],
            "attack_percent": round(100 * p["share"]), "upgrade_percent": round(100 * p["upgrades"]), "wave_seconds": round(p["save"]),
            "defend_first_seconds": round(p["early_defence"]), "xp_order": ", ".join(p["xp"]), "time_tower": p.get("holder") or "none",
            "weapon": player.weapon, "sells_and_moves_towers": player.selling == "relocate",
            "targeting": [{"tower": t, "mode": m} for t, m in p.get("aim", {}).items()]}


def results(player, records, details=True):
    """How one player did: points, and per opponent what happened. Only things a player could have seen."""
    points, against = 0, {}
    for r in records:
        i = r["labels"].index(player.label())
        won = score(r) if i == 0 else 1 - score(r)
        points += won
        hurt = Counter()
        for line in r["log"].splitlines():
            if '"castle_damage"' in line:
                e = json.loads(line)
                if e["arena"] == str(i + 1) and e.get("mob"):
                    hurt[e["mob"]] += e["amount"]
        worst = ", ".join(f"{m} {round(d)}" for m, d in hurt.most_common(2))
        against.setdefault(r["labels"][1 - i], []).append(
            f"{ {1: 'won', 0: 'lost'}.get(won, 'draw') } after {r['result']['ticks'] / 1200:.0f} min with castles {round(r['result'][f'castle_{i + 1}'])}"
            f" to {round(r['result'][f'castle_{2 - i}'])}" + (f", hurt by {worst}" if worst else ""))
    found = {"won": f"{points:g} of {len(records)}"}
    if details:
        found["matches"] = {name: "; ".join(m) for name, m in against.items()}
    return points, found


def coach(args, folder, maps):
    sys.stdout.reconfigure(errors="replace")  # the model may write symbols that this window can't show
    rng = random.Random(args.seed)
    name = coach_name(args.ai)
    brain = LocalBrain(args.ai, think=args.think)
    notebook = Notebook(args.ai + "-coach")
    # Shown its own lessons every round, the model just copies them. So it writes them fresh from this run's results.
    lessons = earlier = notebook.read()["lessons"]
    best = load_players(args.source)[:5]
    beginners = [random_strategy(rng) for _ in range(2)]
    names = Names(p.name for p in best)
    rivals = best[:4] + beginners  # the same for everyone, so win rates can be compared
    pool = Pool(args.workers, args.max_match_minutes)
    folder.mkdir(parents=True)

    def both_sides(player, opponents):
        return [(maps[(i + side) % len(maps)], *((player, o) if side == 0 else (o, player))) for i, o in enumerate(opponents) for side in (0, 1)]

    def play_all(players, opponents, where, **extra):
        """Each player against the opponents, on both sides. Returns [(player, records)]."""
        jobs = [(p, job) for p in players for job in both_sides(p, [o for o in opponents if o is not p])]
        records = pool.play([job for _, job in jobs], folder / where, **extra)
        return [(p, [r for (q, _), r in zip(jobs, records) if q is p]) for p in players]

    students, rows, seed = [], [], args.seed * 1000
    try:
        source = folder / "starting-numbers"
        values.copy_originals(source)
        numbers = values.now(args.values)
        (folder / "values.json").write_text(json.dumps(numbers, indent=1), encoding="utf-8")
        pool.start(values.tweak(numbers, source))
        print(f"The strong bots play each other first, so {name} can study them.", flush=True)
        bots = [(p, *results(p, records, False), len(records)) for p, records in play_all(best, rivals, "round00")]
        menus = "\n".join(menu_lines(pool.menus))
        page.write(folder, f"{name} is studying the best bots")
        examples = [{"name": p.name, "result": found["won"], "strategy": to_plan(p)} for p, _, found, _ in bots]
        for n in range(1, args.rounds + 1):
            ranked = sorted(students, key=lambda s: -s["points"])
            shown = ranked[:3] + [s for s in students if s["round"] == n - 1 and s not in ranked[:3]]
            def make_question(shown):
                return {
                    "design_this_many_strategies": args.students, "lessons_from_earlier_runs": earlier,
                    "opponents": {p.label(): f"builds {', '.join(p.tuned['mix'])}; sends {', '.join(p.tuned['mobs'])}" if p.tuned else "a beginner" for p in rivals},
                    "strong_bots": examples,
                    "your_students_in_detail": [{"name": s["player"].name, "strategy": to_plan(s["player"]), **s["found"]} for s in shown],
                    "your_other_students": {s["player"].name: f"won {s['found']['won']}: {s['player'].tuned['idea']}" for s in students if s not in shown}}
            question = make_question(shown)
            while len(json.dumps(question)) > ROOM and shown:
                shown.pop()
                question = make_question(shown)
            reply = None
            for _ in range(3):
                reply = reply or brain.reply(RULES, question, coach_format(args.students, min(8, 2 * len(students))), menus, longest=3000)
            if not reply:
                print(f"Round {n}: {name} gave no usable reply, so there are no new students.", flush=True)
                continue
            (folder / f"coach-round{n:02d}.json").write_text(json.dumps({"question": question, "reply": reply}, indent=1, ensure_ascii=False), encoding="utf-8")
            lessons = notebook.write_lessons(reply["lessons"])
            team, tested = [], [to_plan(s["player"]) for s in students]
            for attempt in range(3):
                for plan in reply["strategies"][:args.students - len(team)]:
                    seed += 1
                    player = to_player(plan, name, names, seed)
                    if to_plan(player) in tested:  # it doesn't always listen
                        print(f"Round {n}: {player.name} is the same as an earlier student, so it doesn't play.", flush=True)
                        continue
                    tested.append(to_plan(player))
                    team.append(player)
                missing = args.students - len(team)
                if not missing or attempt == 2:
                    break
                # Without this it hands in its old favourites round after round.
                again = {"design_this_many_strategies": missing,
                         "important": "You handed in strategies that were already tested. Design new ones: each needs different towers and different mobs from all of these.",
                         "already_tested": [{"towers": [t["tower"] for t in p["towers"]], "mobs": p["mobs"]} for p in tested],
                         "opponents": question["opponents"], "your_results": {s["player"].name: s["found"]["won"] for s in students}}
                reply = brain.reply(RULES, again, coach_format(missing, 0), menus, longest=3000)
                if not reply:
                    break
            for player, records in play_all(team, rivals, f"round{n:02d}"):
                points, found = results(player, records)
                students.append({"player": player, "round": n, "points": points, "found": found, "games": len(records)})
                rows.append([n, player.name, found["won"], player.tuned["idea"]])
                print(f"Round {n}: {player.name} won {found['won']}. {player.tuned['idea']}", flush=True)
            top = sorted(students, key=lambda s: -s["points"])[:5]
            (folder / "players.json").write_text(json.dumps([s["player"].as_dict() for s in top], indent=1), encoding="utf-8")
            page.write(folder, f"{name} is coaching: round {n} of {args.rounds} done")
        if not students:
            raise SystemExit(f"{name} designed no students.")

        # Fresh matches: whoever came out on top may just have been lucky. These don't count in the rankings.
        star = max(students, key=lambda s: s["points"])["player"]
        bot = max(bots, key=lambda b: b[1] / b[3])[0]
        fresh = [random_strategy(rng) for _ in range(max(1, args.check // 2))]
        tests = [(p, "beginners", records) for p, records in play_all([star, bot], fresh, "final-check", kind="final check")]
        # Bots play a repeated match almost the same way again, so every pairing is played only once on each map.
        top = [s["player"] for s in sorted(students, key=lambda s: -s["points"])[:5]]
        duels = [(m, a, b) for m in maps for a in top for b in best]
        duels = [(m, a, b) if i % 2 == 0 else (m, b, a) for i, (m, a, b) in enumerate(rng.sample(duels, min(2 * args.check, len(duels))))]
        against = pool.play(duels, folder / "final-check", kind="final check")
        team_points = sum(score(r) if a.coach else 1 - score(r) for (_, a, _), r in zip(duels, against))
    finally:
        pool.stop()

    checks = []
    for player, opponent, records in tests:
        points = results(player, records, False)[0]
        low, high = interval(points, len(records))
        checks.append([player.name, opponent, len(records), pct(points / len(records)), f"{pct(low)}-{pct(high)}",
                       f"{statistics.median(r['result']['ticks'] / 1200 for r in records):.1f}"])
    low, high = interval(team_points, len(against))
    checks.append([f"{name}'s best {len(top)} students", f"best {len(best)} bots", len(against), pct(team_points / len(against)),
                   f"{pct(low)}-{pct(high)}", f"{statistics.median(r['result']['ticks'] / 1200 for r in against):.1f}"])
    text = f"# Coach {name}\n\n## Final check, in new matches\n\n" + table(["Player", "Against", "Matches", "Win rate", "95% range", "Median minutes"], checks)
    text += "\n## Students\n\n" + table(["Round", "Student", "Won", "Idea"], rows)
    text += "\n## What it learned\n\n" + "\n".join(f"- {x}" for x in lessons) + "\n"
    (folder / "coach.md").write_text(text, encoding="utf-8")
    page.write(folder, "Finished")
    print("\n" + text + f"\nFull report: {folder / 'coach.md'}")
