"""Scripted players built from interchangeable parts.

A strategy is one choice per part (defence, attack, economy, weapon). Players only use what a new player
can see: menu text, their own gold and XP, the map, and what is walking down the lanes. Numbers are read
from the menu text while playing, never from the config files.

To add a strategy, add a line to one of the tables below.
"""
import math
import random
import re
from collections import Counter
from dataclasses import asdict, dataclass

TOWERS = ["archer", "fire", "prismarine", "chorus", "redstone", "poison", "ice", "golem", "happy_ghast",
          "dripstone", "thunder", "turret", "bombardier", "beehive", "gold"]
MOBS = ["zombie", "spider", "skeleton", "creeper", "silverfish", "blaze", "zombie pigman", "witch", "slime",
        "giant", "warden", "ravager", "hoglin", "enderman", "breeze", "evoker", "vex"]
PATHS = {"turret": ["gatling", "scatter"], "bombardier": ["bigger_bombs", "landmines"],
         "beehive": ["queen_bee", "swarm"], "gold": ["high_roller", "syndicate", "gambling"]}

# Tower -> how much of the defence it should make up. "tower:path" picks an upgrade path.
DEFENCES = {
    "gatling": {"turret:gatling": 3, "archer": 1},
    "scatter": {"turret:scatter": 3, "archer": 1},
    "bombs": {"bombardier:bigger_bombs": 3, "archer": 1},
    "landmines": {"bombardier:landmines": 3, "archer": 1},
    "queen_bee": {"beehive:queen_bee": 3, "archer": 1},
    "swarm": {"beehive:swarm": 3, "archer": 1},
    "thunder": {"thunder": 3, "archer": 2},
    "elemental": {"fire": 2, "poison": 2, "ice": 1, "archer": 1},
    "slow_and_shoot": {"prismarine": 1, "ice": 1, "archer": 4},
    "boosted": {"redstone": 1, "archer": 4, "turret:gatling": 2},
    "golems": {"golem": 2, "archer": 2},
    "gold_economy": {"gold:syndicate": 2, "archer": 3},
    "send_back": {"chorus": 1, "fire": 2, "archer": 2},
    "spikes": {"dripstone": 3, "archer": 1},
}
# Which mobs to send. The player buys whichever gives the most health for its price, as shown in the menu.
ATTACKS = {
    "cheap_swarm": ["zombie", "spider"],
    "cavalry": ["skeleton", "zombie pigman"],
    "immune": ["silverfish", "blaze"],
    "flyers": ["blaze", "breeze", "vex"],
    "supported": ["witch", "skeleton"],
    "bruisers": ["hoglin", "ravager"],
    "bosses": ["warden", "giant"],
    "tricksters": ["enderman", "evoker", "creeper"],
}
# share: part of all gold spent on attacking. save: seconds of income to save up per wave.
# early_defence: seconds during which everything goes into defence first. xp: what to buy with XP, in order.
ECONOMIES = {
    "greedy": dict(share=0.35, save=45, early_defence=180, upgrades=0.6, xp=["gold_gen", "tiers", "weapon"]),
    "balanced": dict(share=0.5, save=25, early_defence=60, upgrades=0.5, xp=["gold_gen", "weapon", "tiers"]),
    "aggressive": dict(share=0.7, save=10, early_defence=0, upgrades=0.35, xp=["tiers", "gold_gen", "weapon"]),
    "big_waves": dict(share=0.6, save=90, early_defence=90, upgrades=0.6, xp=["gold_gen", "tiers", "weapon"]),
}
WEAPONS = ["sword", "bow"]
# keep: never sell. relocate: move towers to where they are needed and replace weak ones, at a 50% loss.
SELLING = ["keep", "relocate"]
# Habits every scripted player shares. Learning adjusts these along with the numbers in ECONOMIES.
# spell_danger: how far down the lane (0-1) mobs get before a defensive spell. spell_spare: gold needed for it.
# panic: how far mobs get before all gold goes to defence. opening_wave: gold per wave until income is upgraded.
# holder: a tower that only wins time, added to any mix once there are enough others behind it; "" for none.
HOLDERS = ["chorus", "ice", "prismarine", ""]
# aim: tower -> the mob it shoots first. Towers that are not in it stay on "first", as they are when built.
AIMS = ["first", "last", "strong", "weak", "close"]
HABITS = dict(spell_danger=0.6, spell_spare=400, panic=0.75, opening_wave=40, holder="", aim={})
# Reading the menus: a mob counters the enemy if at most this share of their firepower works on it, and we need
# more of the right towers if less than this share of ours works on what is attacking us.
COUNTER_SHARE = 0.5
ANSWER_SHARE = 0.35
PARTS = ("defence", "attack", "economy", "weapon", "selling")


@dataclass(frozen=True)
class Strategy:
    defence: str
    attack: str
    economy: str
    weapon: str
    selling: str = "keep"
    seed: int = 0  # picks the towers and mobs of "random" parts
    name: str = ""      # set for learned players
    tuned: dict | None = None  # learned players: their own mix, mobs and plan instead of the tables
    ai: str = ""        # a local model such as "gemma4:12b" that makes the decisions instead of the rules
    coach: str = ""     # who designed this bot, such as "Gemma"; see coach.py

    def label(self):
        if self.name:
            return self.name
        towers, mobs = ("random towers" if self.defence == "random" else self.defence.replace("_", " "),
                        "random mobs" if self.attack == "random" else self.attack.replace("_", " "))
        text = f"{towers} + {mobs} ({self.economy.replace('_', ' ')}, {self.weapon}{', moves towers' if self.selling == 'relocate' else ''})"
        return text[0].upper() + text[1:]

    def as_dict(self):
        return asdict(self)


def describe(tuned):
    """A player's main tower and first mob, such as "Gatling + Spider"."""
    tower = max(tuned["mix"], key=tuned["mix"].get).split(":")[-1]
    return " + ".join(x.replace("_", " ").title() for x in (tower, tuned["mobs"][0]))


class Names:
    """Gives players names such as "Gatling + Spider #12". No number is used twice, also not one in `taken`."""

    def __init__(self, taken=()):
        self.last = max((int(m[1]) for n in taken if (m := re.search(r"#(\d+)", n))), default=0)

    def new(self, tuned, start=""):
        self.last += 1
        return f"{start}{describe(tuned)} #{self.last}"


def coach_name(model):
    """ "gemma4:12b" -> "Gemma"."""
    return re.match(r"[A-Za-z]*", model)[0].capitalize() or model


def ai_strategy(model):
    """A player run by a local model through Ollama; see ai_player.py. It chooses its own towers, mobs and weapon."""
    return Strategy("learned", "learned", "learned", "sword", name=f"{coach_name(model)} (plays itself)", ai=model)


def random_strategy(rng, surprise=0.5):
    """Half of all defences and attacks are random mixes, so every tower and mob gets a fair test."""
    return Strategy(
        "random" if rng.random() < surprise else rng.choice(list(DEFENCES)),
        "random" if rng.random() < surprise else rng.choice(list(ATTACKS)),
        rng.choice(list(ECONOMIES)), rng.choice(WEAPONS), rng.choice(SELLING), rng.randrange(1 << 30))


def number(pattern, text, default=None):
    found = re.search(pattern, text or "")
    return float(found.group(1)) if found else default


def works_on(tower, path, tower_text, mob_text):
    """How much of a tower's damage gets through to a mob (0-1), going only by what the two menus say."""
    immune = re.search(r"Immune: ([A-Z, ]+)", mob_text)
    if immune and tower.upper() in immune.group(1).split(", "):
        return 0
    only = re.search(r"only (\w+) Towers can target it", mob_text)
    if only and only.group(1).lower() != tower:
        return 0
    deflects = re.search(r"Deflects all shots from (.*) Towers", mob_text)
    if deflects and tower in deflects.group(1).lower().split(" and "):
        return 0
    exempt = re.search(r"\((\w+)s immune\)", tower_text)
    if exempt and exempt.group(1).upper() in mob_text.split("\n")[0]:
        return 0
    if "dodges projectiles" in mob_text and tower in ("archer", "turret"):
        return 0.5
    return 0.7 if "chance to dodge" in mob_text else 1


def kind_of_mob(text):
    """The kind of mob in a tier's menu, from a first line such as "Tier 4: CAVE_SPIDER"."""
    return re.search(r"Tier \d: (\w+)", text).group(1).lower()


class ScriptedPlayer:
    def __init__(self, strategy):
        self.strategy = strategy
        rng = self.rng = random.Random(strategy.seed)
        if strategy.tuned:
            self.mix, self.mobs, self.plan = (strategy.tuned[k] for k in ("mix", "mobs", "plan"))
            return
        if strategy.defence == "random":
            towers = rng.sample(TOWERS, rng.randint(2, 4))
            self.mix = {t + (":" + rng.choice(PATHS[t]) if t in PATHS else ""): rng.randint(1, 3) for t in towers}
        else:
            self.mix = dict(DEFENCES[strategy.defence])
        self.mobs = rng.sample(MOBS, rng.randint(1, 3)) if strategy.attack == "random" else ATTACKS[strategy.attack]
        self.plan = {**HABITS, **ECONOMIES[strategy.economy], "holder": rng.choice(HOLDERS)}
        self.plan["aim"] = {t.split(":")[0]: rng.choice(AIMS) for t in self.mix}

    def start(self, info, index):
        self.plots = info["plots"][index]
        self.full_health = info["castle_health"]
        self.waves_sent = 0
        self.price, self.range = {}, {}
        for tower, text in info["tower_menu"].items():
            self.price[tower] = number(r"Cost: (\d+)", text)
            self.range[tower] = number(r"(?:Range|Boost Radius): ([\d.]+)", text, 10)
        self.mob_menu = info["mob_menu"]
        self.menus = {}
        self.xp_costs = info["xp_costs"]  # what the upgrades menu asks for each next level
        self.tower_text = info["tower_menu"]
        # Towers whose menu shows damage: the others only slow, boost or earn.
        self.damage = {t: number(r"Damage: ([\d.]+)", text, 0) for t, text in self.tower_text.items()}
        # What an attacking mob looks like -> its menu text. The first, lowest tier that looks like that is used.
        self.looks = {}
        for chain in sorted(self.mob_menu, key=lambda c: c != "endermite"):  # a Silverfish of tier 4 looks like an Endermite
            for text in self.mob_menu[chain].values():
                entity = kind_of_mob(text)
                self.looks.setdefault(("invisible " if "Invisible" in text else "") + entity, text)
        self.threats = {}          # how much health of each kind of mob has come at us lately
        self.crowd = {}            # and the most of them we have seen at once
        self.enemy_towers = {}
        self.counters = Counter()  # what it did to counter the enemy, for the statistics
        self.big = set()        # towers the game has told us need a 5x5 plot
        self.attack_gold = 0.0  # the part of our gold set aside for attacking
        self.last_gold = 0
        self.last_spell = -999
        self.spells = Counter()  # how often it cast each spell; the menu allows 3 of each every 10 minutes
        self.spell_period = 0
        self.last_move = -999
        self.danger = 0
        self.rejected = Counter()  # moves the game refused, to spot mistakes in the bots

    def decide(self, view, results):
        for r in results:
            if "cannot place a 5x5 tower" in r["result"]:
                self.big.add(r["action"]["tower"])
            if re.search("cannot|Not enough|Invalid|cooldown|Slow down|already|Nothing|must", r["result"]):
                self.rejected[r["action"]["do"] + ": " + re.sub(r"\d+", "#", re.sub(r"[0-9a-f]{8}", "<plot>", r["result"]))] += 1
        self.menus.update(view["new_tower_menus"])
        self.gold = view["gold"]
        now = view["seconds"]
        # The Wither of Armageddon can't be killed and never hits the castle, so it is no reason to stop attacking.
        danger = self.danger = max((m["furthest"] for m in view["mobs_attacking_me"] if m["mob"] != "wither"), default=0)

        self.enemy_towers = view["enemy_towers"]
        self.threats = {k: v * 0.95 for k, v in self.threats.items() if v > 1}
        for m in view["mobs_attacking_me"]:
            if m["mob"] in self.looks:
                self.threats[m["mob"]] = max(self.threats.get(m["mob"], 0), m["total_health"])
                self.crowd[m["mob"]] = max(self.crowd.get(m["mob"], 0) * 0.95, m["count"])

        earned = max(0, self.gold - self.last_gold)
        # A few cheap mobs from the start earn the XP for income upgrades, even for defensive plans.
        if now >= self.plan["early_defence"] or view["gold_gen_level"] < 3 and len(view["my_towers"]) >= 2:
            self.attack_gold += earned * self.plan["share"]
        if danger > self.plan["panic"]:  # losing ground: defend with everything
            self.attack_gold = 0
        self.attack_gold = min(self.attack_gold, self.gold)

        actions = []
        if view["weapon"] != self.strategy.weapon:
            actions.append({"do": "weapon", "name": self.strategy.weapon})
        self.spend_xp(view, actions)
        self.aim(view, actions)
        self.build(view, actions)
        self.cast(view, danger, actions)
        if not view["build_phase"]:
            self.attack(view, now, actions)
        self.last_gold = self.gold
        return actions

    # --- XP ---

    def spend_xp(self, view, actions):
        """Works down the list; a goal it can't afford yet blocks the later ones."""
        xp = view["xp"]
        for goal in self.plan["xp"]:
            if goal == "gold_gen" and view["gold_gen_level"] < 4:
                if xp >= self.xp_costs["gold_gen"][view["gold_gen_level"] - 1]:
                    actions.append({"do": "buy", "name": "gold_gen"})
                return
            if goal == "weapon":
                level = view[self.strategy.weapon + "_level"]
                costs = self.xp_costs[self.strategy.weapon]
                if level <= len(costs):
                    if xp >= costs[level - 1]:
                        actions.append({"do": "buy", "name": self.strategy.weapon})
                    return
            if goal == "tiers":
                aim = None if self.plan.get("in_turn") else self.counter_to_unlock(view)  # it only sends what it was given
                if aim:
                    mob, tier = aim
                    if xp >= number(r"Unlock Cost: (\d+)", self.mob_menu[mob][str(tier)], 1e9):
                        actions.append({"do": "unlock", "mob": mob, "tier": tier})
                        self.counters[f"unlocked {mob} {tier}"] += 1
                    return
                options = [(view["mob_tiers_unlocked"][m] + 1, m) for m in self.mobs
                           if str(view["mob_tiers_unlocked"][m] + 1) in self.mob_menu[m]]
                if options:
                    tier, mob = min(options)
                    if xp >= number(r"Unlock Cost: (\d+)", self.mob_menu[mob][str(tier)], 1e9):
                        actions.append({"do": "unlock", "mob": mob, "tier": tier})
                    if tier <= 3:  # only save up for the affordable early tiers
                        return

    # --- Counters: everything here comes from the menus and from looking at the two lanes ---

    def firepower(self, towers):
        """[(tower, path, weight)] of the towers that do damage. Weight: what they cost, times their level."""
        return [(t["tower"], t["path"], self.price[t["tower"]] * t["level"]) for t in towers.values()
                if self.damage.get(t["tower"]) and not t.get("withered")]

    def share_that_works(self, towers, mob_text):
        power = self.firepower(towers)
        total = sum(w for *_, w in power)
        if not total:
            return 1
        return sum(w * works_on(t, p, self.tower_text[t], mob_text) for t, p, w in power) / total

    def worth(self, text):
        """Health per gold, more if the enemy's towers can do little about this mob."""
        return number(r"HP: (\d+)", text) / number(r"\nCost: (\d+)", text) / max(0.15, self.share_that_works(self.enemy_towers, text))

    def is_counter(self, text):
        return len(self.firepower(self.enemy_towers)) >= 3 and self.share_that_works(self.enemy_towers, text) <= COUNTER_SHARE

    def counter_to_unlock(self, view):
        """(mob, next tier) on the way to a tier that beats the enemy's towers much better than what we can send now."""
        unlocked = view["mob_tiers_unlocked"]
        now = max(self.worth(self.mob_menu[m][str(t)]) for m in self.mob_menu for t in range(1, unlocked[m] + 1)
                  if str(t) in self.mob_menu[m])
        better = [(self.worth(text), m) for m, tiers in self.mob_menu.items() for t, text in tiers.items()
                  if int(t) > unlocked[m] and self.is_counter(text)]
        if not better or max(better)[0] < 1.5 * now:
            return None
        mob = max(better)[1]
        return mob, unlocked[mob] + 1

    def answer(self, view, towers, free, actions):
        """Puts up towers that work on what is attacking us, if too few of ours do. One every turn."""
        total = sum(self.threats.values())
        for look, health in sorted(self.threats.items(), key=lambda x: -x[1]):
            text = self.looks[look]
            if health < 0.25 * total or len(towers) < 3 or self.share_that_works(towers, text) >= ANSWER_SHARE:
                continue
            fits = [t for t, damage in self.damage.items() if damage and t not in self.big
                    and works_on(t, None, self.tower_text[t], text) == 1 and self.price[t] <= self.gold]
            if not fits:
                continue

            def value(t):
                """Damage per second per gold; for towers that hit every mob in range, times how many that will be.

                The whole crowd is rarely in range at once, so half of it counts, up to 8.
                """
                crowd = max(1, self.crowd.get(look, 1) / 2)
                most = 8 if re.search(r"all mobs|AoE|explosive", self.tower_text[t]) else number(r"T2: (\d+) spikes", self.tower_text[t], 1)
                area = min(most, crowd)
                return area * self.damage[t] / number(r"Attack Speed: ([\d.]+)", self.tower_text[t], 5) / self.price[t]
            tower = max(fits, key=value)
            plot = self.best_plot(tower, free)
            if not plot and view["seconds"] - self.last_move >= 15:
                # No room: replace the cheapest tower that does nothing against this mob.
                useless = [p for p, t in towers.items() if t["tower"] not in self.big and t["tower"] != self.plan.get("holder") and self.plots[p]["size"] < 5 and not t.get("withered")
                           and not (self.damage.get(t["tower"]) and works_on(t["tower"], t["path"], self.tower_text[t["tower"]], text))]
                if useless:
                    plot = min(useless, key=lambda p: (towers[p]["level"], self.price[towers[p]["tower"]]))
                    actions.append({"do": "sell", "plot": plot})
                    self.gold += self.refund(towers.pop(plot))
                    free.append(plot)
                    self.last_move = view["seconds"]
            if not plot:
                continue
            actions.append({"do": "place", "plot": plot, "tower": tower})
            self.gold -= self.price[tower]
            self.attack_gold = min(self.attack_gold, self.gold)
            free.remove(plot)
            towers[plot] = {"tower": tower, "path": None, "level": 1}
            self.counters[f"built {tower} against {look}"] += 1
            return

    def hold(self, towers, free, actions):
        """One tower that stops or moves mobs for every five that do damage: time only helps if something shoots."""
        tower = self.plan.get("holder")  # players from before this existed have none
        have = sum(t["tower"] == tower for t in towers.values())
        if not tower or len(self.firepower(towers)) < 5 * (have + 1) or self.price[tower] > self.gold - self.attack_gold:
            return
        if any(works_on(tower, None, "", self.looks[k]) == 0 for k in self.threats):  # it can't touch what is coming
            return
        plot = self.best_plot(tower, free)
        if plot:
            actions.append({"do": "place", "plot": plot, "tower": tower})
            self.gold -= self.price[tower]
            free.remove(plot)
            towers[plot] = {"tower": tower, "path": None, "level": 1}
            self.counters[f"built {tower} to win time"] += 1

    def aim(self, view, actions):
        """Sets the targeting mode of new towers, two every turn. Towers without that button report no mode."""
        wanted = self.plan.get("aim", {})  # players from before this existed have none
        wrong = [(plot, t["tower"]) for plot, t in view["my_towers"].items()
                 if t.get("mode") and not t.get("withered") and t["mode"] != wanted.get(t["tower"], "first")]
        for plot, tower in wrong[:2]:
            actions.append({"do": "target", "plot": plot, "mode": wanted.get(tower, "first")})
            self.counters[f"{tower} aims at {wanted.get(tower, 'first')}"] += 1

    # --- Spells ---

    def refresh_spells(self, view):
        """The menu says when all uses come back: every 10 minutes of the match."""
        if view["seconds"] // 600 != self.spell_period:
            self.spell_period = view["seconds"] // 600
            self.spells.clear()

    def cast(self, view, danger, actions):
        """A defensive spell when mobs get close and there is gold left after building, at most every 20 seconds."""
        spare = self.gold - self.attack_gold
        self.refresh_spells(view)
        ready = [s for s in (("freeze", 200), ("damage_storm", 300), ("overcharge", 250)) if self.spells[s[0]] < 3]
        if ready and danger > self.plan["spell_danger"] and spare > self.plan["spell_spare"] and view["seconds"] - self.last_spell >= 20:
            self.last_spell = view["seconds"]
            spell, cost = self.rng.choice(ready)
            self.spells[spell] += 1
            actions.append({"do": "spell", "name": spell})
            self.gold -= cost

    # --- Towers ---

    def build(self, view, actions):
        towers = self.mine = dict(view["my_towers"])
        free = [p for p in self.plots if p not in towers]
        self.answer(view, towers, free, actions)
        self.hold(towers, free, actions)
        if self.strategy.selling == "relocate":
            self.relocate(view, towers, free, actions)
        for _ in range(12):
            budget = self.gold - self.attack_gold
            upgrades = self.upgrade_options(towers)
            place, plot = self.next_tower(towers, free)
            if upgrades and (not place or len(towers) >= 3 and self.rng.random() < self.plan["upgrades"]):
                cost, plot, path = min(upgrades)
                if cost > budget:
                    return
                actions.append({"do": "upgrade", "plot": plot, **({"path": path} if path else {})})
                if towers[plot].get("withered"):  # this repairs it; its level stays the same
                    towers[plot] = {k: v for k, v in towers[plot].items() if k != "withered"}
                    self.gold -= cost
                    continue
                towers[plot] = {**towers[plot], "level": towers[plot]["level"] + 1, "path": path or towers[plot]["path"]}
            else:
                if not place:
                    return
                saving = 40 * view["income_per_second"] * (1 - self.plan["share"])
                if self.price[place] > budget + saving and (len(towers) < 6 or self.danger > 0.6):
                    # Too far off to stand undefended until then: put down the cheapest tower meanwhile.
                    place = min(self.price, key=self.price.get)
                    plot = self.best_plot(place, free)
                if not plot or self.price[place] > budget:
                    return
                cost = self.price[place]
                free.remove(plot)
                towers[plot] = {"tower": place, "path": None, "level": 1}
                actions.append({"do": "place", "plot": plot, "tower": place})
            self.gold -= cost

    def refund(self, tower):
        """What the sell button offers for a tower like this, once we have seen its menu."""
        menu = self.menus.get(f"{tower['tower']}/{tower['path'] or ''}/{tower['level']}", {})
        if "paths" in menu:  # not upgraded yet; the menu text says half of what was paid
            return self.price[tower["tower"]] // 2
        return number(r"Refund: (\d+)", menu.get("sell"), 0)

    def relocate(self, view, towers, free, actions):
        """Sells at most one tower every 15 seconds, and only if the replacement can go up right away."""
        now, budget = view["seconds"], self.gold - self.attack_gold
        if now - self.last_move < 15 or len(towers) < 4:
            return
        mine = {plot: t for plot, t in towers.items() if not t.get("withered")}
        wanted = {name.split(":")[0] for name in self.mix}
        sell = buy = target = None
        if self.danger > 0.9:
            # Mobs are at the castle: move the tower furthest from it to a plot that reaches them.
            away = [p for p in mine if self.plots[p]["lane_position"] < 0.7]
            if away:
                sell = min(away, key=lambda p: (mine[p]["level"], self.plots[p]["lane_position"]))
                buy = mine[sell]["tower"]
                target = self.best_plot(buy, free)
                if target and self.plots[target]["lane_position"] < 0.9:
                    target = None
        else:
            # Quiet: swap the cheapest leftover tower for one we want, on the same well-placed plot.
            leftover = [p for p in mine if mine[p]["tower"] not in wanted and mine[p]["tower"] != self.plan.get("holder")]
            if leftover:
                sell = min(leftover, key=lambda p: self.price[mine[p]["tower"]])
                fits = [t for t in wanted if (t in self.big) == (self.plots[sell]["size"] >= 5)
                        and self.price[t] > self.price[mine[sell]["tower"]]]
                buy, target = (min(fits, key=self.price.get), sell) if fits else (None, None)
        if not target or budget + self.refund(mine[sell]) < self.price[buy]:
            return
        self.last_move = now
        actions += [{"do": "sell", "plot": sell}, {"do": "place", "plot": target, "tower": buy}]
        self.gold += self.refund(mine[sell]) - self.price[buy]
        del towers[sell]
        free.append(sell)
        free.remove(target)
        towers[target] = {"tower": buy, "path": None, "level": 1}

    def next_tower(self, towers, free):
        """The tower furthest below its share of the mix that still has a plot to go on, cheapest first."""
        have = {}
        for t in towers.values():
            have[t["tower"]] = have.get(t["tower"], 0) + 1
        wanted = sorted(self.mix, key=lambda k: (have.get(k.split(":")[0], 0) / self.mix[k], self.price[k.split(":")[0]]))
        for name in wanted:
            tower = name.split(":")[0]
            plot = self.best_plot(tower, free)
            if plot:
                return tower, plot
        return None, None

    def upgrade_options(self, towers):
        paths = dict(k.split(":") for k in self.mix if ":" in k)
        options = []
        for plot, t in towers.items():
            if t.get("withered"):
                options.append((number(r"Cost: (\d+)", t["repair"]), plot, None))
                continue
            menu = self.menus.get(f"{t['tower']}/{t['path'] or ''}/{t['level']}")
            if not menu:
                continue
            path = paths.get(t["tower"]) if "paths" in menu else None
            cost = number(r"Cost: (\d+)", menu["paths"][path] if path else menu.get("upgrade"))
            if cost:
                options.append((cost, plot, path))
        return options

    def boosted_from(self, plot):
        """Worth of our towers that a Redstone Tower on this plot would be the first to speed up."""
        def reach(a, b):
            return math.hypot(self.plots[a]["x"] - self.plots[b]["x"], self.plots[a]["z"] - self.plots[b]["z"]) <= self.range["redstone"]
        others = [p for p, t in self.mine.items() if t["tower"] == "redstone"]
        return sum(self.price[t["tower"]] * t["level"] for p, t in self.mine.items()
                   if t["tower"] not in ("redstone", "gold") and reach(p, plot) and not any(reach(p, o) for o in others))

    def best_plot(self, tower, free):
        """The free plot with the most lane in range, preferring earlier in the lane when tied.

        Once mobs are at the castle they stay there attacking it, so then the plot must reach the lane's end.
        """
        big = tower in self.big
        if tower == "redstone":  # it only speeds up its neighbours, and only once
            fits = [p for p in free if (self.plots[p]["size"] >= 5) == big]
            best = max(fits, key=self.boosted_from, default=None)
            return best if best and self.boosted_from(best) >= 4 * self.price["archer"] else None
        if tower == "gold":  # barrels only need a bit of road; the good places are for towers that shoot
            fits = [p for p in free if (self.plots[p]["size"] >= 5) == big and self.plots[p]["path_blocks_within"]["8"] >= 4]
            return min(fits, key=lambda p: self.plots[p]["path_blocks_within"]["16"], default=None)
        radius = "8" if self.range[tower] < 10 else "12" if self.range[tower] < 14 else "16"
        fits = [p for p in free if (self.plots[p]["size"] >= 5) == big]
        if self.danger > 0.9:
            at_castle = [p for p in fits if self.plots[p]["lane_position"] > 0.93 and self.plots[p]["path_distance"] < int(radius) - 2]
            fits = at_castle or fits
        return max(fits, key=lambda p: (self.plots[p]["path_blocks_within"][radius], -self.plots[p]["lane_position"]), default=None)

    # --- Attacking ---

    def attack(self, view, now, actions):
        # XP only comes from mobs we send that get killed, so open with whatever earns XP cheapest.
        opening = view["gold_gen_level"] < 3
        wave = self.plan["opening_wave"] if opening else max(60, view["income_per_second"] * self.plan["save"])
        if self.attack_gold < wave:
            return
        options = []
        # In tests that compare mobs, each one it was given gets its turn, even if another is better value.
        turn = self.mobs[self.waves_sent % len(self.mobs)] if self.plan.get("in_turn") and not opening else None
        for mob in [turn] if turn else self.mob_menu:
            for tier in range(1, view["mob_tiers_unlocked"][mob] + 1):
                text = self.mob_menu[mob].get(str(tier))
                cost = number(r"\nCost: (\d+)", text)
                if not cost or cost > self.attack_gold:
                    continue
                if opening:
                    options.append((number(r"EXP Payout: (\d+)", text) / cost, mob, tier, cost))
                elif mob in self.mobs or self.is_counter(text):
                    options.append((self.worth(text), mob, tier, cost))
        if not options:
            # Still saving for the mobs this strategy wants.
            return
        _, mob, tier, cost = max(options)
        self.waves_sent += bool(turn)
        count = min(30, int(self.attack_gold // cost))
        if not opening and self.is_counter(self.mob_menu[mob][str(tier)]):
            self.counters[f"sent {mob} {tier}"] += count
        actions.append({"do": "queue", "mob": mob, "tier": tier, "count": count})
        actions.append({"do": "send"})
        self.refresh_spells(view)
        ready = [s for s in ("haste_rush", "tower_emp", "slow_shield") if self.spells[s] < 3]
        if ready and count * cost >= 1500 and self.gold - self.attack_gold > 600:
            spell = self.rng.choice(ready)
            self.spells[spell] += 1
            actions.append({"do": "spell", "name": spell})
            self.gold -= 250
        self.gold -= count * cost
        self.attack_gold -= count * cost
