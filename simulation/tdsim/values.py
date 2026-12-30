"""The game numbers the balancer may change, and how they are written into the game's own files.

A set of values is a dict. Everything except castle_health and kill_gold multiplies the original number.
  castle_health               health of each castle; a fixed number that balancing must not change
  tower_damage, mob_health,
  mob_damage                  overall strength; mob_damage is what mobs do to castles
  sword_damage, bow_damage    the players' own weapons
  late_income                 passive gold per second at the two highest income levels
  kill_gold                   gold for a kill, as a percentage of the mob's price
  armageddon_growth           percent more mob health for every minute of Armageddon
  skull_doubling              minutes of Armageddon in which Withers double their pace; 0 is a steady pace
  repair_percent              what repairing a tower disabled by a Wither costs, as a percentage of everything paid for the tower
  unlock_cost                 EXP to unlock mob tiers
  income_cost, weapon_cost    EXP to upgrade the gold generator, and the sword and bow
  tower_price, tower_power    one tower's prices and damage; "turret:gatling" covers that path's upgrades only,
                              and "turret:gatling@4" only its level 4, on top of that
                              Ice, Prismarine and Chorus do no damage, so there tower_power scales how long
                              they freeze or slow and how far they teleport
  barrel_gold                 gold in the barrels of a Gold Tower path; "high_roller@4" covers only its level 4, on top of that
  mob_price, mob_power        one mob's price and health; "spider@4" covers only tier 4, on top of that; "all@4" is tier 4 of every mob
"""
import json
import re
import shutil
import time

from . import servers

ORIGINAL = {"castle_health": 1000, "tower_damage": 1.0, "mob_health": 1.0, "mob_damage": 1.0, "sword_damage": 1.0, "bow_damage": 1.0,
            "late_income": 1.0, "kill_gold": 20, "armageddon_growth": 0, "skull_doubling": 0, "repair_percent": 0,
            "unlock_cost": 1.0, "income_cost": 1.0, "weapon_cost": 1.0, "tower_price": {}, "tower_power": {}, "barrel_gold": {}, "mob_price": {}, "mob_power": {}}
RESOURCES = servers.REPO / "src" / "main" / "resources"
MOB_FILE = servers.REPO / "docker" / "match-server" / "mob_upgrades_polymorphic.csv"
GAME_FILES = [RESOURCES / "config.yml", RESOURCES / "towers.yaml", MOB_FILE]  # where the game's numbers live
FIRST_COPY = servers.SIM_DIR / "original-numbers"  # the numbers from before any balancing; never overwritten
CURRENT = servers.SIM_DIR / "current-numbers.json"  # what the game uses now, compared to the originals
BACKUPS = servers.SIM_DIR / "backups"


def save_copy(folder):
    folder.mkdir(parents=True)
    for f in GAME_FILES:
        shutil.copy2(f, folder / f.name)


def copy_originals(folder):
    """Values multiply the original numbers, so runs start from those and not from the game's current ones."""
    keep_first_copy()
    shutil.copytree(FIRST_COPY, folder)


def keep_first_copy():
    if not FIRST_COPY.exists():
        save_copy(FIRST_COPY)


def install(folder):
    """Replaces the game's numbers with the ones in `folder`, after backing up the current ones."""
    missing = [f.name for f in GAME_FILES if not (folder / f.name).is_file()]
    if missing:
        raise SystemExit(f"{folder} has no {', '.join(missing)}; nothing was changed")
    keep_first_copy()
    backup = BACKUPS / time.strftime("%Y%m%d-%H%M%S")
    save_copy(backup)
    for f in GAME_FILES:
        shutil.copyfile(folder / f.name, f)
    return backup


def _set(text, key, value):
    text, found = re.subn(rf"(?m)^(  {key}:) [\d.]+", rf"\g<1> {value}", text)
    if found != 1:
        raise RuntimeError(f"config.yml should have exactly one '{key}' setting, found {found}")
    return text


def config(text, values):
    text = _set(text, "max-castle-health", values["castle_health"])
    text = _set(text, "mob-damage-multiplier", values["mob_damage"])
    text = _set(text, "sword-damage-multiplier", values["sword_damage"])
    text = _set(text, "bow-damage-multiplier", values["bow_damage"])
    text = _set(text, "kill-gold-percent", values["kill_gold"])
    for key, setting in (("armageddon_growth", "armageddon-mob-growth"), ("skull_doubling", "armageddon-skull-doubling-minutes"),
                         ("repair_percent", "armageddon-repair-cost-percent"),
                         ("unlock_cost", "mob-unlock-cost-multiplier")):
        if values.get(key, ORIGINAL[key]) != ORIGINAL[key]:  # runs from before a setting existed do not have it
            text = _set(text, setting, values[key])
    item = None
    lines = text.split("\n")
    for i, line in enumerate(lines):
        if m := re.match(r"  ([\w-]+):\s*$", line):
            item = m[1]
        elif m := re.match(r"(      level\d:) (\d+)(\s*)$", line):  # only the upgrade costs are this deep
            factor = values.get("income_cost" if item == "gold-gen" else "weapon_cost", 1)
            lines[i] = f"{m[1]} {round(int(m[2]) * factor)}{m[3]}"
    text = "\n".join(lines)
    for level in (3, 4):
        text = re.sub(rf"(?m)^(    level{level}-income:) (\d+)", lambda m: f"{m[1]} {round(int(m[2]) * values['late_income'])}", text)
    return text


def towers(text, values):
    tower = path = level = None
    lines = text.split("\n")
    for i, line in enumerate(lines):
        if m := re.match(r"(\w+):\s*$", line):
            tower, path = m[1], None
        elif re.match(r"  \w+:", line):
            path = None
        elif m := re.match(r"    ([a-z_]+):\s*$", line):
            path = m[1]
        elif m := re.match(r"\s+(\d):\s*$", line):
            level = m[1]
        elif m := re.match(r"(\s+)(cost|damage): ([\d.]+)(\s*)$", line):
            name = f"{tower}:{path}" if path else tower
            if m[2] == "cost":
                factor = values["tower_price"].get(name, 1) * values["tower_price"].get(f"{name}@{level}", 1)
                new = max(5, 5 * round(int(m[3]) * factor / 5))
            else:
                factor = values["tower_power"].get(name, 1) * values["tower_power"].get(f"{name}@{level}", 1) * values["tower_damage"]
                new = round(float(m[3]) * factor, 2)
            if factor != 1:
                lines[i] = f"{m[1]}{m[2]}: {new}{m[4]}"
        elif path and (m := re.match(r"(\s+)gold_per_barrel: (\d+)(\s*)$", line)):
            gold = values.get("barrel_gold", {})
            factor = gold.get(path, 1) * gold.get(f"{path}@{level}", 1)
            if factor != 1:
                lines[i] = f"{m[1]}gold_per_barrel: {5 * round(int(m[2]) * factor / 5)}{m[3]}"
        elif m := re.match(r"(\s+)(freeze_duration|slowness_duration|teleport_back): ([\d.]+)(\s*)$", line):
            factor = values["tower_power"].get(tower, 1) * values["tower_power"].get(f"{tower}@{level}", 1)
            if factor != 1:
                new = float(m[3]) * factor
                lines[i] = f"{m[1]}{m[2]}: {round(new, 1) if '.' in m[3] else round(new)}{m[4]}"
    return "\n".join(lines)


def mobs(text, values):
    lines = text.split("\n")
    for i, line in enumerate(lines[1:], 1):
        cells = line.split(",", 6)  # name, tier, entity, price, damage, HP, then text that must stay untouched
        if len(cells) < 7:
            continue
        name = cells[0].lower()
        price, power = (values[k].get(name, 1) * values[k].get(f"{name}@{cells[1]}", 1) * values[k].get(f"all@{cells[1]}", 1) for k in ("mob_price", "mob_power"))
        for column, factor in ((3, price), (5, power * values["mob_health"])):
            if factor != 1:
                cells[column] = str(max(1, round(float(cells[column]) * factor)))
        lines[i] = ",".join(cells)
    return "\n".join(lines)


def mob_health(values, source):
    """Health of every mob with these values: {(mob, tier): health}."""
    with open(source / MOB_FILE.name, encoding="utf-8", newline="") as f:
        rows = [line.split(",", 6) for line in mobs(f.read(), values).split("\n")[1:]]
    return {(r[0].lower(), int(r[1])): float(r[5]) for r in rows if len(r) == 7}


def write(values, source, targets):
    """Applies values to the files in `source` (a folder made by save_copy) and writes them to `targets`."""
    for file, change, target in zip(GAME_FILES, (config, towers, mobs), targets):
        with open(source / file.name, encoding="utf-8", newline="") as f:
            text = f.read()
        with open(target, "w", encoding="utf-8", newline="") as f:
            f.write(change(text, values))


def now(file=None):
    """What the game uses now, with the changes in a JSON file on top."""
    values = {**ORIGINAL, **(json.loads(CURRENT.read_text(encoding="utf-8")) if CURRENT.exists() else {})}
    changes = json.loads(file.read_text(encoding="utf-8")) if file else {}
    unknown = set(changes) - set(ORIGINAL)
    if unknown:
        raise SystemExit(f"These settings don't exist: {', '.join(sorted(unknown))}")
    return {**values, **changes}


def tweak(values, source):
    """For servers.prepare: gives test servers these values."""
    def apply(base):
        data = base / "plugins" / "Tower_Defense"
        write(values, source, [data / "config.yml", data / "towers.yaml", base / MOB_FILE.name])
        servers.offline(data)
    return apply
