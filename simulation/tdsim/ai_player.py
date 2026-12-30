"""A player whose decisions come from an AI: look, decide, act, repeat.

    python run.py ai --practice      free: a few simple rules stand in for the AI
    python run.py ai --local gemma4:12b   free: a model on your own computer, through Ollama
    python run.py ai                 Claude plays (needs an API sign-in; costs money)

The loop itself is `Server.play` in servers.py. Every 5 seconds of game time it calls `decide` with what the
player can see, carries out the actions it returns, and passes the game's answers back on the next call.

Between matches it learns through a notebook: after a match the AI reads what happened and rewrites its lessons, and
before the next match it gets them back. The model itself never changes.
"""
import json
import re
import threading
import urllib.error
import urllib.request
from collections import Counter

from . import servers
from .strategies import PATHS

RULES = """You are one of the two players in a tower defense match in Minecraft. You win when the enemy castle reaches 0 health \
before yours does.

How it works:
- Mobs walk down your lane to your castle. Towers on plots beside the lane attack them.
- Gold pays for towers, upgrades, mobs and spells. You earn it over time and from kills.
- XP pays for the gold generator, weapons and mob tiers. You earn it when mobs you sent are killed.
- Mobs you send walk down the enemy's lane.
- You also fight mobs yourself with your sword or bow. That happens automatically.
- 25 minutes in, Armageddon starts: castles drop to 25% health and mobs get stronger.

Each time, you get your last notes, what the game answered to your last actions, and what you can see now. The match \
is paused while you think. You remember nothing between turns except your notes, so write down your plan and anything \
you learned. Actions run in order, and you can return none. An action you can't afford is refused."""

# Every action the AI may use, and what it must say with it. This is its list of tools.
TEXT, NUMBER = {"type": "string"}, {"type": "integer"}
PLOT = {"type": "string", "description": "Only the short name, such as P5."}
ACTIONS = {
    "place": ("Build a tower on a free plot.", {"plot": PLOT, "tower": TEXT}),
    "upgrade": ("Upgrade a tower, or repair a withered one. `path` is only used when its menu offers paths; "
                "otherwise leave it empty.", {"plot": PLOT, "path": TEXT}),
    "sell": ("Sell a tower.", {"plot": PLOT}),
    "target": ("Choose which mob in range a tower shoots. Only for towers that show a mode.",
               {"plot": PLOT, "mode": {"type": "string", "enum": ["first", "last", "strong", "weak", "close"]}}),
    "queue": ("Buy mobs to send. They wait until you use send.", {"mob": TEXT, "tier": NUMBER, "count": NUMBER}),
    "send": ("Send the mobs you queued.", {}),
    "unlock": ("Unlock a mob tier with XP.", {"mob": TEXT, "tier": NUMBER}),
    "buy": ("Buy the next level with XP. gold_gen gives more gold per second. The menus show the costs.", {"name": {"type": "string", "enum": ["gold_gen", "sword", "bow"]}}),
    "spell": ("Cast with gold, each at most 3 times per match. On your lane: freeze 200, overcharge (faster towers) 250, damage_storm 300. "
              "On the enemy: slow_shield 150, haste_rush 200, tower_emp 250.",
              {"name": {"type": "string", "enum": ["freeze", "overcharge", "damage_storm", "slow_shield", "haste_rush", "tower_emp"]}}),
    "weapon": ("Choose the weapon you fight with.", {"name": {"type": "string", "enum": ["sword", "bow"]}}),
}


def box(fields):
    return {"type": "object", "properties": fields, "required": list(fields), "additionalProperties": False}


def reply_format(limits=False):
    """The exact shape every reply must have, so our code can always read it.

    `limits` caps the length, because small models can ramble. Claude's API doesn't accept those limits.
    """
    kinds = [{**box({"do": {"type": "string", "const": name}, **fields}), "description": about} for name, (about, fields) in ACTIONS.items()]
    return box({"notes": {"type": "string", "description": "Your plan and what you learned, in a few sentences.",
                          **({"maxLength": 600} if limits else {})},
                "actions": {"type": "array", "items": {"anyOf": kinds}, **({"maxItems": 10} if limits else {})}})


REVIEW = """You just finished a two-player tower defense match in Minecraft. Each player builds towers beside their own \
lane and sends mobs down the other's. You win when the enemy castle reaches 0 before yours does. Gold pays for towers, \
mobs and spells. XP, earned when mobs you sent are killed, pays for the gold generator, weapons and mob tiers.

You get your lessons so far and a record of the match. Rewrite the lessons for your next match, against a different \
opponent: keep the ones that still hold, fix or drop the ones this match proved wrong, and add at most two new ones. \
Each lesson is one sentence saying what to do, and names the tower, mob, amount or minute it is about. General advice \
such as "balance building and upgrading" helps nobody. Only write what the record supports. One match can be \
luck, so don't throw out a good plan after one loss. At most 10 lessons, the most important first."""


def lesson_format(limits=False):
    return box({"lessons": {"type": "array", "items": {"type": "string", **({"maxLength": 250} if limits else {})},
                            **({"maxItems": 10} if limits else {})}})


class Notebook:
    """What an AI player has learned from its matches, kept in a file you can read, edit or delete."""
    FOLDER = servers.WORK_DIR / "ai-notebooks"
    one_at_a_time = threading.Lock()  # two matches may end together

    def __init__(self, name, folder=None):
        self.file = (folder or self.FOLDER) / (re.sub(r"[^\w.-]", "-", name) + ".json")

    def read(self):
        if self.file.exists():
            return json.loads(self.file.read_text(encoding="utf-8"))
        return {"matches": 0, "wins": 0, "lessons": [], "earlier": []}

    def as_text(self):
        lessons = self.read()["lessons"]
        if not lessons:
            return ""
        return ("\n\nLESSONS you wrote after your earlier matches (prices and strengths can change; trust the menus over these)\n"
                + "\n".join(f"- {x}" for x in lessons))

    def learn(self, brain, record, won):
        """Asks the AI to rewrite its lessons after a match. Returns them, or None if it gave no usable reply."""
        with self.one_at_a_time:
            book = self.read()
            reply = brain.reply(REVIEW, {"your_lessons_so_far": book["lessons"], "match": record}, lesson_format)
            book["matches"] += 1
            book["wins"] += won
            if reply and reply["lessons"]:
                book["earlier"].append(book["lessons"])  # so a bad rewrite can be undone
                book["lessons"] = reply["lessons"]
            self.file.parent.mkdir(parents=True, exist_ok=True)
            new = self.file.with_suffix(".new")
            new.write_text(json.dumps(book, indent=1, ensure_ascii=False), encoding="utf-8")
            new.replace(self.file)
            return reply and reply["lessons"]

    def write_lessons(self, lessons):
        """Saves lessons that were already written, for a coach. Returns the lessons that count from now on."""
        with self.one_at_a_time:
            book = self.read()
            if lessons:
                book["earlier"].append(book["lessons"])
                book["lessons"] = lessons
            self.file.parent.mkdir(parents=True, exist_ok=True)
            self.file.write_text(json.dumps(book, indent=1, ensure_ascii=False), encoding="utf-8")
            return book["lessons"]


def menu_lines(info):
    """The shop menus, one line for each tower and mob tier."""
    def tidy(text):
        lines = [x.strip() for x in text.split("\n")]
        return "; ".join(x for x in lines if x and "Click" not in x and not re.match(r"(Shift\+)?(Left|Right) ", x))
    lines = ["TOWERS (name: menu text)"] + [f"{t}: {tidy(text)}" for t, text in info["tower_menu"].items()]
    lines += ["", "MOBS (name: menu text for each tier)"]
    lines += [f"{mob}: {tidy(text)}" for mob, tiers in info["mob_menu"].items() for text in tiers.values()]
    return lines + ["", "XP COST of each next level"] + [f"{name}: {', '.join(map(str, costs))}" for name, costs in info["xp_costs"].items()]


REFUSED = re.compile("cannot|Not enough|Invalid|cooldown|Slow down|already|Nothing|must")


class AIPlayer:
    def __init__(self, brain, every=15, quiet=False, notebook=None):
        self.notebook = notebook  # its lessons from earlier matches, if it may use them
        self.quiet = quiet
        self.weapon = "sword"
        self.brain = brain    # anything with ask(menus, situation) that returns {"notes": ..., "actions": [...]}
        self.every = every    # seconds of game time between questions
        self.history = []     # every question and reply, to read afterwards
        self.mix, self.mobs = {}, []  # the towers and mobs it ended up using, for the statistics
        self.rejected = Counter()     # moves the game refused, and questions without a usable answer

    def start(self, info, index):
        """Called once, before the match."""
        self.notes = "The match is just starting."
        self.answers = []
        self.next_question = 0
        self.tower_menus = {}
        # Real plot names look like 59ed4e28. The AI gets short ones: P1, P2 and so on.
        plots = info["plots"][index]
        best = sorted(plots, key=lambda p: -plots[p]["path_blocks_within"]["12"])
        chosen = [p for p in best if plots[p]["size"] < 5][:40] + [p for p in best if plots[p]["size"] >= 5][:12]
        chosen.sort(key=lambda p: plots[p]["lane_position"])
        self.short = {p: f"P{n}" for n, p in enumerate(chosen, 1)}
        self.real = {name: p for p, name in self.short.items()}
        self.menus = self.write_menus(info, plots) + (self.notebook.as_text() if self.notebook else "")

    def decide(self, view, results):
        """Called every 5 seconds of game time. Returns the actions to carry out."""
        # 1. Look: keep what the game answered, and collect what we can see now.
        self.tower_menus.update(view["new_tower_menus"])
        self.answers += [{"action": self.rename(r["action"], self.short), "answer": re.sub(r"\b[0-9a-f]{8}\b", lambda m: self.short.get(m[0], m[0]), r["result"])} for r in results]
        self.keep_score(view, results)
        if view["seconds"] < self.next_question:
            return []
        self.next_question = view["seconds"] + self.every
        situation = self.describe(view)

        # 2. Decide: ask the AI. No usable reply means no moves this time.
        reply = self.brain.ask(self.menus, situation)
        if not reply:
            self.rejected["no usable reply"] += 1
            reply = {"notes": self.notes, "actions": []}
        for action in reply["actions"]:
            if "plot" in action:  # small models sometimes copy the whole line: "P3: lane 0.03, size 5"
                action["plot"] = action["plot"].split(":")[0].strip()

        # 3. Remember: the AI forgets everything between questions, so we keep its notes for it.
        self.notes = reply["notes"]
        self.answers = []
        self.history.append({"situation": situation, "reply": reply})
        if not self.quiet:
            self.show(view, reply)

        # 4. Act: the match carries these out and tells us the answers on the next call.
        return [self.rename(a, self.real) for a in reply["actions"]]

    def record(self, mine, enemy, minutes):
        """A short account of the match, for the AI to learn from: about 12 moments and what was refused."""
        turns = self.history[::max(1, len(self.history) // 12)]
        refused = Counter(re.sub(r"\d+", "#", a["answer"]) for t in self.history for a in t["situation"]["answers_to_your_last_actions"]
                          if REFUSED.search(a["answer"]))
        moments = []
        for turn in turns:
            s = turn["situation"]
            towers = Counter(f"{t['tower']} level {t['level']}" for t in s["my_towers"].values())
            moments.append({"minute": round(s["seconds"] / 60, 1), "gold": s["gold"], "gold_per_second": s["income_per_second"],
                            "my_castle": s["my_castle"], "enemy_castle": s["enemy_castle"], "my_towers": towers,
                            "enemy_towers": s["enemy_towers"], "attacking_me": {m["mob"]: m["count"] for m in s["mobs_attacking_me"]},
                            "my_attack": {m["mob"]: m["count"] for m in s["mobs_attacking_enemy"]}, "my_notes": turn["reply"]["notes"]})
        return {"result": "you won" if mine > enemy else "you lost" if mine < enemy else "nobody won",
                "minutes": round(minutes, 1), "final_castles": {"mine": mine, "enemy": enemy},
                "moments": moments, "refused_actions": dict(refused.most_common(6))}

    def learn(self, result, index):
        """After a match: updates the notebook. `index` is 0 if this player was Blue, 1 if Red."""
        castles = result["castle_1"], result["castle_2"]
        mine, enemy = castles[index], castles[1 - index]
        return self.notebook.learn(self.brain, self.record(mine, enemy, result["ticks"] / 1200), mine > enemy)

    def show(self, view, reply):
        print(f"{view['seconds'] // 60}:{view['seconds'] % 60:02d}  castles {view['my_castle']} to {view['enemy_castle']}, "
              f"{view['gold']} gold. {reply['notes']}")
        for action in reply["actions"]:
            print("      ", " ".join(str(v) for v in action.values() if v != ""))

    def keep_score(self, view, results):
        """For the statistics only; the AI never sees this."""
        self.weapon = view["weapon"]
        for t in view["my_towers"].values():
            self.mix[t["tower"] + (f":{t['path']}" if t["tower"] in PATHS and t["path"] not in (None, "default") else "")] = 1
        for r in results:
            if r["action"]["do"] == "queue" and r["result"].startswith("Queued") and r["action"]["mob"] not in self.mobs:
                self.mobs.append(r["action"]["mob"])
            if REFUSED.search(r["result"]):
                self.rejected[r["action"]["do"] + " refused"] += 1

    def describe(self, view):
        """What a player could see at this moment."""
        mine = {self.short.get(p, p): t for p, t in view["my_towers"].items()}
        enemy = {}
        for t in view["enemy_towers"].values():
            name = f"{t['tower']} level {t['level']}"
            enemy[name] = enemy.get(name, 0) + 1
        keep = ("seconds", "build_phase", "gold", "xp", "income_per_second", "my_castle", "enemy_castle", "gold_gen_level",
                "weapon", "sword_level", "bow_level", "mobs_attacking_me", "mobs_attacking_enemy")
        return {
            "your_notes": self.notes,
            "answers_to_your_last_actions": self.answers,
            **{k: view[k] for k in keep},
            "mob_tiers_unlocked_above_1": {m: t for m, t in view["mob_tiers_unlocked"].items() if t > 1},
            "my_towers": mine,
            "my_tower_menus": {k: self.tower_menus[k] for k in sorted({f"{t['tower']}/{t['path'] or ''}/{t['level']}"
                               for t in mine.values()}) if k in self.tower_menus},
            "enemy_towers": enemy,
        }

    def write_menus(self, info, plots):
        """The shop menus and the building plots. These stay the same all match."""
        lines = menu_lines(info)
        lines += ["", "PLOTS (the best spots along your lane; lane 0 is where mobs enter and 1 is your castle; "
                      "road is how many blocks of lane are within 8, 12 and 16 blocks; some towers need size 5)"]
        for name, p in self.real.items():
            road = plots[p]["path_blocks_within"]
            lines.append(f"{name}: lane {plots[p]['lane_position']}, size {plots[p]['size']}, road {road['8']}/{road['12']}/{road['16']}")
        return "\n".join(lines)

    @staticmethod
    def rename(action, names):
        return {**action, "plot": names.get(action["plot"], action["plot"])} if "plot" in action else action


class PracticeBrain:
    """Stands in for the AI, for free, so you can watch and test the loop. Its rules are deliberately simple."""
    cost = 0.0

    def ask(self, menus, situation):
        gold, towers = situation["gold"], situation["my_towers"]
        plots = {name: int(road) for name, road in re.findall(r"^(P\d+): .*size 3, road \d+/(\d+)/", menus, re.M)}
        free = [p for p in sorted(plots, key=plots.get, reverse=True) if p not in towers]
        actions = []
        level = situation["gold_gen_level"]
        if level < 4 and situation["xp"] >= [100, 300, 600][level - 1]:
            actions.append({"do": "buy", "name": "gold_gen"})
        while gold >= 100 and free and len(towers) + len(actions) < 12:
            actions.append({"do": "place", "plot": free.pop(0), "tower": "archer"})
            gold -= 100
        if len(towers) >= 3 and gold >= 60 and not situation["build_phase"]:
            actions += [{"do": "queue", "mob": "spider", "tier": 1, "count": min(20, gold // 60)}, {"do": "send"}]
        return {"notes": f"Practice rules. I have {len(towers)} towers.", "actions": actions}


class LocalBrain:
    """Asks a model running on this computer, through the Ollama app. Free."""
    cost = 0.0
    MEMORY = 16384  # tokens the model can hold: the rules, the situation and its reply must all fit

    def __init__(self, model, think=False, address="http://127.0.0.1:11434"):
        self.model, self.think, self.address = model, think, address
        try:
            self.post("/api/show", {"model": model})
        except urllib.error.HTTPError as e:
            raise RuntimeError(f"Ollama doesn't have {model} yet. Download it with: ollama pull {model}" if e.code == 404 else str(e))
        except urllib.error.URLError:
            raise RuntimeError("Ollama isn't running. Open the Ollama app and try again.")

    def load(self):
        """Puts the model in memory now, which can take a minute or two, so the first question isn't slow."""
        self.post("/api/chat", {"model": self.model, "messages": [], "keep_alive": "15m", "options": {"num_ctx": self.MEMORY}})

    def post(self, path, body, tries=2):
        try:
            return self.post_once(path, body)
        except urllib.error.HTTPError as e:
            if e.code < 500 or tries < 2:
                raise
            return self.post(path, body, tries - 1)  # Ollama sometimes crashes while loading a model, then works

    def post_once(self, path, body):
        request = urllib.request.Request(self.address + path, json.dumps(body).encode(), {"Content-Type": "application/json"})
        with urllib.request.urlopen(request, timeout=600) as answer:
            return json.load(answer)

    def ask(self, menus, situation):
        return self.reply(RULES, situation, reply_format, menus)

    def reply(self, rules, question, format, menus="", longest=1500):
        shape = format(limits=True)
        # Small models follow the format better when they can also read it.
        rules += "\n\nReply in this JSON format:\n" + json.dumps(shape) + "\n\n" + menus
        try:
            answer = self.post("/api/chat", {
                "model": self.model,
                "messages": [{"role": "system", "content": rules}, {"role": "user", "content": json.dumps(question)}],
                "format": shape,
                "think": self.think,
                "stream": False,
                "keep_alive": "15m",  # stay loaded between questions
                "options": {"num_ctx": self.MEMORY, "num_predict": max(longest, 4000) if self.think else longest},  # num_predict: longest reply, in tokens
            })
            if answer["done_reason"] != "stop":
                print("The model's reply was cut off this turn.")
                return None
            return json.loads(answer["message"]["content"])
        except (OSError, ValueError) as e:
            print(f"No usable reply this turn ({e}).")
            return None


class ClaudeBrain:
    """Asks Claude. Stops asking once `budget` dollars are spent."""
    # Dollars per million tokens: (new input, saved to cache, read from cache, output)
    PRICES = {"claude-opus-5-6": (4, 5, 0.2, 20), "claude-sonnet-5-6": (2, 2.5, 0.1, 10), "claude-haiku-5-5": (0.1, 0.125, 0.01, 0.5)}

    def __init__(self, model="claude-opus-5-6", budget=2.0, effort="medium"):
        import anthropic  # here, so practice mode works without it
        self.api, self.model, self.budget, self.effort = anthropic, model, budget, effort
        self.client = anthropic.Anthropic()
        self.client.models.retrieve(model)  # free; fails now rather than mid-match if the sign-in is wrong
        self.cost = 0.0
        self.warned = False

    def ask(self, menus, situation):
        return self.reply(RULES, situation, reply_format, menus)

    def reply(self, rules, question, format, menus=""):
        if self.cost >= self.budget:
            if not self.warned:
                print(f"The ${self.budget:.2f} budget is used up. The AI makes no more moves this match.")
            self.warned = True
            return None
        # If a safety check declines a turn by mistake, another model answers it. Haiku has no such option.
        backup = {} if "haiku" in self.model else {"betas": ["server-side-fallback-2026-07-01"], "fallbacks": "default"}
        try:
            reply = self.client.beta.messages.create(
                model=self.model,
                max_tokens=16000,
                # The rules and menus never change, so they are cached: later turns pay far less to reread them.
                system=[{"type": "text", "text": rules + "\n\n" + menus, "cache_control": {"type": "ephemeral"}}],
                messages=[{"role": "user", "content": json.dumps(question)}],
                output_config={"effort": self.effort, "format": {"type": "json_schema", "schema": format()}},
                **backup,
            )
        except (self.api.RateLimitError, self.api.InternalServerError, self.api.APIConnectionError) as e:
            print(f"The AI could not be reached this turn ({type(e).__name__}).")
            return None
        used = reply.usage
        prices = self.PRICES.get(self.model, self.PRICES["claude-opus-5-6"])
        amounts = (used.input_tokens, used.cache_creation_input_tokens or 0, used.cache_read_input_tokens or 0, used.output_tokens)
        self.cost += sum(n * price for n, price in zip(amounts, prices)) / 1e6
        if reply.stop_reason != "end_turn":  # cut off, declined, or not in the format we asked for
            print(f"No usable reply this turn ({reply.stop_reason}).")
            return None
        return json.loads(next(block.text for block in reply.content if block.type == "text"))
