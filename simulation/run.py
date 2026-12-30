"""Plays bot-versus-bot matches and writes a balance report.

    python run.py explore --minutes 10       random pairings; tests every tower, mob and strategy part
    python run.py tournament --from <folder> the best strategies from an earlier run, against each other
    python run.py balance --rounds 10         adjust the game after every 50 matches; see tdsim/balance.py
    python run.py compare --from <folder>    test single changes against the original numbers; see tdsim/compare.py
    python run.py apply <balance folder>     put a balance run's new numbers into the game
    python run.py restore                    put the original numbers back
    python run.py learn --generations 8      let the bots improve by playing; see tdsim/learn.py
    python run.py towers                     measure what every tower does at every level; see tdsim/lab.py
    python run.py report <folder>            rebuild a report
    python run.py ai --practice              an AI player against a bot; see tdsim/ai_player.py
    python run.py watch                      watch a match in Minecraft (join 127.0.0.1:25566)

Build the plugin first. See README.md.
"""
import argparse
import itertools
import json
import random
import time
from dataclasses import replace
from pathlib import Path

from tdsim import ai_player, balance, coach, compare, fair, lab, learn, page, report, servers, values
from tdsim.pool import Pool
from tdsim.strategies import MOBS, PARTS, ScriptedPlayer, Strategy, random_strategy

MAPS = ["mp_map1_classic", "mp_map2_classic2"]


def explore(seed):
    rng = random.Random(seed)
    while True:
        yield rng.choice(MAPS), random_strategy(rng), random_strategy(rng)


def best_strategies(folder, count):
    """Scores each part by its win rate and returns the complete strategies with the best sums."""
    tallies = {k: report.Tally() for k in PARTS}
    for record, _ in report.load(folder):
        a, b = record["result"]["castle_1"], record["result"]["castle_2"]
        score = [0.5, 0.5] if a == b else [float(a > b), float(b > a)]
        for s, won in zip(record["strategies"], score):
            for k, t in tallies.items():
                t.add(s.get(k, "keep"), won)
    value = {k: {n: (w + 2) / (g + 4) for n, (w, g) in t.score.items() if n != "random"} for k, t in tallies.items()}
    everything = [Strategy(*c) for c in itertools.product(*value.values())]
    everything.sort(key=lambda s: -sum(value[k][getattr(s, k)] for k in value))
    chosen = []
    for s in everything:  # keep the field varied: at most two entries per defence and per attack
        if sum(c.defence == s.defence for c in chosen) < 2 and sum(c.attack == s.attack for c in chosen) < 2:
            chosen.append(s)
        if len(chosen) == count:
            break
    return chosen


def tournament(field, seed):
    """Endless round robin; each pair plays both sides."""
    rng = random.Random(seed)
    while True:
        games = [(m, pair) for pair in itertools.permutations(field, 2) for m in MAPS]
        rng.shuffle(games)
        for map_id, pair in games:
            yield map_id, *(replace(s, seed=rng.randrange(1 << 30)) for s in pair)


def watch(args):
    """Plays matches one after another on a single server that a person can join and spectate."""
    if args.match:
        record = json.loads(args.match.read_text(encoding="utf-8"))
        pairings = itertools.repeat((record["map"], *(Strategy(**s) for s in record["strategies"])))
    else:
        pairings = explore(args.seed if args.seed is not None else time.time_ns())
    print("Starting the server...", flush=True)
    # Its own folder, so watching works while a batch is running.
    server = servers.Server(servers.prepare(1, name="watch")[0], tick_rate=round(20 * args.speed), watch_port=args.port)
    try:
        for map_id, *strategies in pairings:
            print(f"\nBlue: {strategies[0].label()}\nRed:  {strategies[1].label()}")
            print(f"Join 127.0.0.1:{args.port} in Minecraft. The match starts once you are in. Ctrl+C stops.", flush=True)
            result, _ = server.play(map_id, [ScriptedPlayer(s) for s in strategies])
            print(f"Finished after {result['ticks'] / 1200:.1f} minutes. Castles: blue {result['castle_1']}, red {result['castle_2']}", flush=True)
    except KeyboardInterrupt:
        print("Stopping.")
    finally:
        server.kill()


def ai(args):
    """Matches between an AI player (Blue) and scripted bots (Red)."""
    if args.practice:
        brain, name = ai_player.PracticeBrain(), "practice rules"
    elif args.local:
        name = args.local
        try:
            brain = ai_player.LocalBrain(args.local, args.think)
            print(f"Loading {args.local}...", flush=True)
            brain.load()
        except RuntimeError as e:
            raise SystemExit(str(e))
    else:
        name = args.model
        try:
            brain = ai_player.ClaudeBrain(args.model, args.budget, args.effort)
        except ImportError:
            raise SystemExit("Install Claude's library first: python -m pip install anthropic\nOr try it for free: python run.py ai --practice")
        except Exception as e:
            raise SystemExit(f"Can't reach Claude: {e}\nCheck your API sign-in, or try it for free: python run.py ai --practice")
    notebook = None if args.practice or args.notebook == "off" else ai_player.Notebook(name)
    print(f"{name} against scripted bots. Starting the server...", flush=True)
    # Its own folder, so this works while a batch is running.
    server = servers.Server(servers.prepare(1, name="ai")[0], max_minutes=args.max_match_minutes)
    folder = servers.WORK_DIR / "ai-matches"
    folder.mkdir(parents=True, exist_ok=True)
    wins = 0
    try:
        for seed in range(args.seed, args.seed + args.matches):  # each seed is another opponent
            opponent = random_strategy(random.Random(seed))
            player = ai_player.AIPlayer(brain, args.every, quiet=args.matches > 1, notebook=notebook)
            print(f"\nMatch {seed}, against {opponent.label()}", flush=True)
            file = folder / time.strftime("%Y%m%d-%H%M%S.json")
            try:
                result, _ = server.play(MAPS[seed % len(MAPS)], [player, ScriptedPlayer(opponent)])
            finally:
                file.write_text(json.dumps({"menus": getattr(player, "menus", ""), "turns": player.history}, indent=1), encoding="utf-8")
            blue, red = result["castle_1"], result["castle_2"]
            wins += blue > red
            print(f"{'Nobody' if blue == red else 'The AI player' if blue > red else 'The bot'} won after "
                  f"{result['ticks'] / 1200:.1f} minutes. Castles: AI {blue}, bot {red}. Every question and reply: {file}", flush=True)
            if notebook and args.notebook == "learn":
                for lesson in player.learn(result, 0) or ["No usable lessons this time; the old ones stay."]:
                    print("  lesson:", lesson, flush=True)
    finally:
        server.kill()
    print(f"\nThe AI won {wins} of {args.matches}. Estimated cost: ${brain.cost:.2f}")
    if notebook:
        print("Its notebook:", notebook.file)


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True)
    for name in ("explore", "tournament"):
        c = commands.add_parser(name)
        c.add_argument("--minutes", type=float, default=10, help="how long to keep starting matches")
        c.add_argument("--workers", type=int, default=0, help="matches at once; 0 picks what the computer has room for")
        c.add_argument("--max-match-minutes", type=float, default=38)
        c.add_argument("--seed", type=int, default=1)
        if name == "tournament":
            c.add_argument("--from", dest="source", required=True, type=Path)
            c.add_argument("--field", type=int, default=10, help="number of strategies")
    c = commands.add_parser("learn")
    c.add_argument("--generations", type=int, default=8)
    c.add_argument("--population", type=int, default=20, help="players per generation")
    c.add_argument("--opponents", type=int, default=3, help="opponents each player meets, once on each side")
    c.add_argument("--check", type=int, default=60, help="matches in each of the two final checks")
    c.add_argument("--workers", type=int, default=0)
    c.add_argument("--max-match-minutes", type=float, default=38)
    c.add_argument("--seed", type=int, default=1)
    c.add_argument("--from", dest="source", type=Path, help="continue from the players.json of an earlier learn run")
    c.add_argument("--include", nargs="*", default=[], metavar="TOWER", help="with --from: add players built around these towers")
    c.add_argument("--ai", default="", metavar="MODEL", help="add matches against a local model, such as gemma4:12b; slower")
    c.add_argument("--ai-matches", type=int, default=4, help="how many of those in every generation")
    c.add_argument("--values", type=Path, help="JSON file with changes to the numbers to play with, on top of the current ones")
    c = commands.add_parser("fair")
    c.add_argument("--from", dest="source", required=True, type=Path, nargs="+", help="folders of learn and coach runs; their players are used")
    c.add_argument("--matches", type=int, default=300)
    c.add_argument("--workers", type=int, default=0)
    c.add_argument("--max-match-minutes", type=float, default=38)
    c.add_argument("--seed", type=int, default=1)
    c.add_argument("--values", type=Path, help="JSON file with changes to the numbers to play with, on top of the current ones")
    c.add_argument("--resume", type=Path, metavar="FOLDER", help="finish a run that was stopped; give the same options as then")
    c = commands.add_parser("coach")
    c.add_argument("--from", dest="source", required=True, type=Path, help="players.json of a learn run: the bots to study and to beat")
    c.add_argument("--ai", default="gemma4:12b", metavar="MODEL", help="the local model that coaches")
    c.add_argument("--think", action="store_true", help="let it think before answering: slower, often better")
    c.add_argument("--rounds", type=int, default=6)
    c.add_argument("--students", type=int, default=3, help="new students per round")
    c.add_argument("--check", type=int, default=20, help="matches in each of the three final checks")
    c.add_argument("--values", type=Path, help="JSON file with changes to the numbers to play with, on top of the current ones")
    c.add_argument("--workers", type=int, default=0)
    c.add_argument("--max-match-minutes", type=float, default=38)
    c.add_argument("--seed", type=int, default=1)
    c = commands.add_parser("balance")
    c.add_argument("--rounds", type=int, default=10, help="rounds of 50 matches")
    c.add_argument("--players", type=int, default=24)
    c.add_argument("--check", type=int, default=50, help="matches per side of the final before-and-after check")
    c.add_argument("--from", dest="source", type=Path, help="players.json from a learn or balance run")
    c.add_argument("--ai", default="", metavar="MODEL", help="add a local model to the players, such as gemma4:12b; slower")
    c.add_argument("--values", type=Path, help="continue from the values.json of an earlier balance run")
    c.add_argument("--workers", type=int, default=0)
    c.add_argument("--max-match-minutes", type=float, default=38)
    c.add_argument("--seed", type=int, default=1)
    c = commands.add_parser("compare")
    c.add_argument("--from", dest="source", required=True, type=Path, nargs="+", help="folders of learn and coach runs, or of one balance run; their players are used")
    c.add_argument("--matches", type=int, default=48, help="matches for each set of numbers")
    c.add_argument("--ai", default="", metavar="MODEL", help="add matches with a local model, such as gemma4:12b")
    c.add_argument("--ai-matches", type=int, default=8, help="how many of those, for each set of numbers")
    c.add_argument("--only", nargs="*", help="names of the changes to test; all if left out")
    c.add_argument("--changes", type=Path, help='your own changes in a JSON file, such as {"Strong towers": {"tower_damage": 1.5}}; '
                                                "they come on top of the current numbers")
    c.add_argument("--workers", type=int, default=0)
    c.add_argument("--max-match-minutes", type=float, default=38)
    c.add_argument("--seed", type=int, default=1)
    c = commands.add_parser("towers")
    c.add_argument("--only", nargs="*", help="names of the towers to measure; all if left out")
    c.add_argument("--mob", default="zombie", choices=MOBS, help="the mob that walks past them")
    c.add_argument("--workers", type=int, default=2)
    c.add_argument("--max-match-minutes", type=float, default=6)
    c = commands.add_parser("watch")
    c.add_argument("--speed", type=float, default=1, help="1 is normal speed; up to about 5 stays watchable")
    c.add_argument("--match", type=Path, help="play the matchup in this match_*.json file, over and over")
    c.add_argument("--port", type=int, default=25566)
    c.add_argument("--seed", type=int)
    c = commands.add_parser("ai")
    c.add_argument("--practice", action="store_true", help="free: simple rules stand in for the AI")
    c.add_argument("--local", metavar="MODEL", help="free: a model on this computer, through Ollama, such as gemma4:12b")
    c.add_argument("--think", action="store_true", help="let a local model think before answering: slower, often better")
    c.add_argument("--model", default="claude-opus-5-6", help="which Claude model")
    c.add_argument("--effort", default="medium", choices=["low", "medium", "high"], help="how hard the AI thinks each time")
    c.add_argument("--matches", type=int, default=1, help="how many matches, each against another opponent")
    c.add_argument("--notebook", choices=["learn", "read", "off"], default="learn",
                   help="learn: use its lessons and update them after each match; read: use them only; off: play without them")
    c.add_argument("--every", type=int, default=15, help="seconds of game time between questions to the AI")
    c.add_argument("--budget", type=float, default=2, help="dollars; the AI stops playing once this is spent")
    c.add_argument("--max-match-minutes", type=float, default=38)
    c.add_argument("--seed", type=int, default=1, help="picks the map and the first opponent")
    commands.add_parser("apply").add_argument("folder", type=Path)
    commands.add_parser("restore").add_argument("folder", type=Path, nargs="?", default=values.FIRST_COPY,
                                                help="a folder in backups/; the original numbers if left out")
    commands.add_parser("report").add_argument("folder", type=Path)
    args = parser.parse_args()
    if args.command in ("balance", "compare") and args.ai:
        try:
            brain = ai_player.LocalBrain(args.ai)  # stop now if Ollama or the model is missing
        except RuntimeError as e:
            raise SystemExit(str(e))
        print(f"Loading {args.ai}...", flush=True)
        brain.load()
    if args.command == "watch":
        return watch(args)
    if args.command == "ai":
        return ai(args)
    if args.command in ("apply", "restore"):
        backup = values.install(args.folder / "proposed" if args.command == "apply" else args.folder)
        print(f"Done. The numbers from before are saved in {backup}\nRebuild the plugin and update your server to use the change.")
        return
    if args.command == "learn":
        folder = servers.WORK_DIR / "results" / time.strftime("%Y%m%d-%H%M%S-learn")
        return learn.learn(args, folder, MAPS)
    if args.command == "fair":
        return fair.fair(args, args.resume or servers.WORK_DIR / "results" / time.strftime("%Y%m%d-%H%M%S-fair"), MAPS)
    if args.command == "coach":
        return coach.coach(args, servers.WORK_DIR / "results" / time.strftime("%Y%m%d-%H%M%S-coach"), MAPS)
    if args.command == "balance":
        return balance.balance(args, servers.WORK_DIR / "results" / time.strftime("%Y%m%d-%H%M%S-balance"), MAPS)
    if args.command == "towers":
        return lab.measure(args, servers.WORK_DIR / "results" / time.strftime("%Y%m%d-%H%M%S-towers"))
    if args.command == "compare":
        return compare.compare(args, servers.WORK_DIR / "results" / time.strftime("%Y%m%d-%H%M%S-compare"))
    if args.command == "report":
        folder = args.folder
    else:
        pairings = explore(args.seed) if args.command == "explore" else tournament(best_strategies(args.source, args.field), args.seed)
        folder = servers.WORK_DIR / "results" / time.strftime(f"%Y%m%d-%H%M%S-{args.command}")
        pool = Pool(args.workers, args.max_match_minutes)
        try:
            pool.start()
            # Far more matches than fit in the time; play() stops starting them when it runs out.
            pool.play(itertools.islice(pairings, 5000), folder, minutes=args.minutes)
        finally:
            pool.stop()
    page.write(folder, "Finished")
    print("Results page:", page.LATEST)


if __name__ == "__main__":
    main()
