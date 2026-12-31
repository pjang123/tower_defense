# Tower Defense

A tower defense gamemode for Minecraft (Paper 26.4.1). Mobs march down a path toward your castle. You build towers beside the path to stop them, earn gold from every kill, and spend it on more and better towers. Play alone against 100 hand-built waves, or against other players, where the mobs coming down your path are the ones your opponent sends at you.

## Contents

- [Game modes](#game-modes)
- [How a match works](#how-a-match-works)
- [Gold and EXP](#gold-and-exp)
- [Building towers](#building-towers)
- [Towers](#towers)
- [Mobs](#mobs)
- [Multiplayer: sending mobs](#multiplayer-sending-mobs)
- [Spells and sabotage](#spells-and-sabotage)
- [Player upgrades](#player-upgrades)
- [Armageddon](#armageddon)
- [Commands](#commands)
- [Match logs](#match-logs)

## Game modes

Pick a mode from the lobby menu: **Single Player**, **Multiplayer: Blitz** or **Multiplayer: Standard**.

| | Single Player | Multiplayer |
|---|---|---|
| Opponent | The wave engine | Other players, Blue team vs Red team |
| Mobs come from | 100 pre-designed waves, then endless mode | Whatever the other team sends |
| Players | 1 | 2 by default, up to 4v4 |
| Map | Random single-player map | Players vote on the map |
| Difficulty | Easy, Normal or Hard | Always Normal |
| Win by | Surviving as long as you can | Having your castle outlast theirs |

**Difficulty (single player):**

| Difficulty | Mobs per wave | Starting gold |
|---|---|---|
| Easy | 60% | 150% |
| Normal | 100% | 100% |
| Hard | 150% | 75% |

**Multiplayer comes in two kinds:**

| | Blitz | Standard |
|---|---|---|
| Made for | Short, fast matches | Long matches with time to build |
| Gold and EXP | Doubled | Normal |
| Armageddon | Begins by itself after 20 minutes, or earlier if players vote for it | Only if players vote for it |
| Spells come back | Every 5 minutes | Every 10 minutes |

In Blitz, kills, Gold Towers and the gold generator all pay double. Selling a tower still pays back half of its price, and the jackpot stays at 1,000,000. The numbers are in `config.yml` under `blitz`.

Blitz and Standard each have their own queue and their own map vote, for 2 to 8 players. The match starts 30 seconds after the first player joins, and each new player adds 10 seconds. A full queue starts right away. The players are split into two teams, and with an odd number one team has an extra player. In teams of two or more:

- **Pick your team** (Blue or Red) during the map vote. Anyone who doesn't pick gets a free place.
- **You share** a castle, a path and its plots with your teammates. Gold, EXP, upgrades and unlocked mobs are your own.
- **Kill gold is split** between the teammates, and EXP goes to whoever sent the mob. Passive income is not split.
- **Send gold** to a teammate with `/td pay <amount>`. It comes out of your own gold, so you can't send more than you have.
- **Towers:** you can upgrade, repair and re-target your teammates' towers, but only the player who placed a tower can destroy it or collect its gold.
- **If a teammate leaves,** the match goes on and their towers go to the rest of the team.

You can also challenge someone directly to a 1v1 duel with `/td challenge <player>`. They have 30 seconds to `/td accept`.

## How a match works

1. **Queue up.** Join a queue from the lobby menu. When the multiplayer countdown ends, everyone votes on a map and the match starts. If someone leaves during the vote, the others play on as long as two are left. If someone leaves after the vote but before the match begins, it is cancelled and the others go back to the front of the queue. A server plays one match at a time (unless each match gets its own container), so the queue may have to wait for the current match to end.
2. **Build phase.** You get a short build phase (10 seconds) before mobs can be sent. Use it to place your first towers.
3. **Defend.** Mobs walk the path from their spawn to your castle. Your castle starts with **5,000 health**, and every mob that reaches it takes a bite out of that.
4. **Fight back yourself.** You aren't just a builder: you have a sword and a bow, and you can upgrade both.
5. **Game over.** In multiplayer, the first castle to fall loses (if both fall together it's a draw). In single player, the run ends when your castle falls. At the end you see your stats: how long it lasted, mobs spawned and killed, gold earned and XP gained.

Leave a match with `/td forfeit` (or `/td lobby`), which counts as a loss. In a team match your teammates play on without you.

## Gold and EXP

There are two currencies.

**Gold** builds and upgrades towers, and casts spells. You start with 150 gold and earn more by:

- **Killing mobs** on your path (each mob has a gold bounty, split between teammates).
- **Passive income** from your gold generator, every second.
- **Gold Towers**, which drop collectible barrels of gold on the track.

**EXP** unlocks things for good. You earn it when mobs die: in multiplayer, from the mobs *you sent* that the other team kills; in single player, from your own kills. Spend it on [player upgrades](#player-upgrades) and on unlocking stronger mob tiers to send.

## Building towers

Each arena has **plots** beside the path, marked out on the map.

- **Right-click an empty plot** to open the **Build a Tower** menu. The top row has the 3x3 towers, which fit on every plot. The bottom row has the 5x5 towers, which need a large plot. Your current gold is shown at the bottom.
- **Right-click a plot with a tower** to manage it:
  - **Upgrade** it to the next level.
  - **Choose a path:** some towers branch into two or three specialisations. Picking one locks it in.
  - **Targeting mode:** cycle between **First**, **Last**, **Strong**, **Weak** and **Close** to choose which mob it shoots. Towers that hit everything in range don't have this button.
  - **Destroy** it for a refund of half the gold you spent on it.
- **Shift+right-click a tower** to upgrade it right away without opening the menu. A tower disabled by a Wither gets repaired instead. If the tower has to choose a path first, the menu opens.

If you stand where a tower is built, you are moved on top of it.

You can only build on your own plots.

## Towers

Costs are the price to build. Every tower can be upgraded after that.

### Basic towers

| Tower | Build cost | Max level | What it does |
|---|---|---|---|
| **Archer** | 100 | 3 | Long range, steady single-target arrows at the first mob in range. |
| **Prismarine** | 125 | 3 | Slows every mob in its radius. |
| **Chorus** | 135 | 3 | Teleports the leading mobs backwards along the path: 1, 3 and 5 at once at levels 1 to 3. Slow to recharge, and Redstone Towers don't speed it up. |
| **Poison** | 150 | 3 | Poisons every mob in its radius (damage over time). |
| **Fire** | 175 | 3 | Sets every mob in its radius on fire (damage over time). |
| **Redstone** | 200 | 3 | Doesn't attack. Nearby towers fire 30% faster, except Chorus Towers. |
| **Ice** | 250 | 3 | Freezes mobs solid, stopping them completely for a moment. The cold spreads around the first mob: 4, 8 and 12 blocks at levels 1 to 3. |

### Advanced towers

| Tower | Build cost | Upgrades | What it does |
|---|---|---|---|
| **Golem** | 500 | 2 levels | A large tower that sends a Copper (later Iron) Golem patrolling up and down the path, fighting mobs. |
| **Happy Ghast** | 525 | 3 levels | A large tower with a Happy Ghast you can ride. Right-click to mount and steer, left-click to shoot fireballs. Left alone, it fights on autopilot. |
| **Dripstone** | 375 | 3 levels | Drops pointed dripstone on mobs: 1 at a time, 4 from level 2, 16 from level 3. Higher levels leave hazards on the path that work like landmines. |
| **Turret** | 500 | Choose a path, up to level 4 | **Gatling:** extreme fire rate on one target. **Scatter:** a spread of arrows that covers an area. |
| **Bombardier** | 500 | Choose a path, up to level 4 | Fires TNT. **Bigger Bombs:** larger, harder-hitting explosions. **Landmines:** places explosive charges on the path. Flying mobs don't set them off. |
| **Beehive** | 500 | Choose a path, up to level 6 | Summons bees. **Queen Bee:** one huge, hard-hitting bee. **Swarm:** a cloud of small, fast bees. |
| **Gold** | 1,150 | Choose a path, up to level 4 | Never attacks. Drops barrels of gold on the track; click one to collect it. See below. |
| **Thunder** | 5,000 | 3 levels | Strikes mobs with lightning. At level 3 it can strike every mob in the arena at once. |

**Gold Tower paths:**

- **High Roller:** big payouts per barrel (210, then 280, then 345 gold), but the barrels disappear faster each level (15 s, 10 s, 5 s). Barrels flash in their last 3 seconds. Rewards paying attention.
- **Syndicate:** the tower collects its own barrels for you after about 2 seconds, for slightly less gold (190, 240, 330). No clicking needed.
- **Gambling:** every barrel is a gamble. Most of the time it's gold, usually around 300, 400 or 500 depending on the level, sometimes much less or more. On average that is a bit less than the other two paths earn, but one prize in 10,000 is the 1,000,000 gold jackpot. Just as rarely, a barrel sells all of your own towers for the usual refund; your teammates keep theirs. Sometimes it's an event instead: a damage boost for your towers, or a setback like weakness, slower towers, or a wave of cheap mobs sent down your own path. Every upgrade makes the barrels come faster and the setbacks rarer.

## Mobs

There are 18 kinds of mob, each with 5 tiers. Higher tiers have more health, hit your castle harder, and some gain new tricks.

| Mob | Special ability |
|---|---|
| Zombie, Skeleton | None: the bread and butter of every wave (Skeletons are immune to fire from tier 4) |
| Zombie Pigman | Immune to fire |
| Silverfish | Immune to Archer, Poison and Ice Towers |
| Spider | Immune to poison. Invisible from tier 4: only Fire Towers can target it |
| Creeper | Explodes at the castle: one hard hit of 30, 45, 60, 90 or 120 damage by tier. Regenerates health from tier 2. At tier 5 it spawns charged, and its death blast knocks out nearby towers |
| Blaze | Flies; immune to fire |
| Witch | Heals the mobs around it, except other Witches, every 30 seconds: 5, 10, 20, 35 or 50 health at tiers 1 to 5 |
| Slime | Shrinks and keeps going twice before it dies: first with half, then with a quarter of its health |
| Giant | Summons zombies and regenerates |
| Warden | Siege commander: speeds up and armours every mob near it |
| Ravager | A heavily armoured siege beast that can't be slowed or frozen |
| Hoglin | None, but it is strong; immune to fire at tier 5 |
| Enderman | Has a 30% chance to dodge each attack |
| Endermite | Immune to Chorus Towers |
| Breeze | Flies fast and deflects all shots from Archer and Turret Towers, and from bows. Everything else hurts it, apart from landmines |
| Evoker | Surrounded by a shield ring that soaks up damage; break the shield before you can hurt it |
| Vex | Flies very fast, and splits in two when it's slowed, stunned or teleported |

Some mobs are immune to certain effects, so a mix of tower types works better than ten of the same one.

**Single player waves** start with a few tier-1 zombies and build up to wave 100, with bosses and heavy mobs leading every 5th and 10th wave. After wave 100 the game keeps going in endless mode.

## Multiplayer: sending mobs

In multiplayer, the mobs attacking you come from the other team, and yours go to them.

1. Open the **Mob Spawner Menu** (the nether star in your hotbar, or `/td gui`).
2. Pick a mob, then a tier. Each mob shows its cost, health, damage, speed, abilities and the EXP it pays out.
3. Queue them up: left-click adds 1, shift+left-click adds 5. Right-click (or shift+right-click) takes them back out and refunds the gold.
4. Hit **send** to spawn everything you queued on your opponent's path, one mob a second. **Express Delivery** sends them all at the same moment for 10% extra.

Sending mobs costs gold, but when the other team kills them, **you** earn the EXP. Higher mob tiers are locked at first; spend EXP to unlock them: 300, 800, 1,800 and 3,600 for tiers 2 to 5.

### Mob Mastery

Unlock all 5 tiers of a mob, and **every mob you send** gets a buff for the rest of the match. The same buff from several mobs adds up. Everyone in the match is told, so the other team can change its towers. The buffs are yours alone: your teammates' mobs don't get them.

| Master this mob | All mobs you send... |
|---|---|
| Zombie, Slime, Hoglin, Giant | have 15% more health |
| Spider, Silverfish, Endermite, Vex | walk 8% faster |
| Creeper, Ravager, Zombie Pigman | do 30% more damage to castles |
| Blaze | take 25% less damage from Fire Towers |
| Witch | take 25% less damage from Poison Towers |
| Skeleton, Breeze | take 15% less damage from Archer and Turret Towers |
| Warden | are slowed and frozen 25% less |
| Enderman | dodge 10% of all tower hits |
| Evoker | take 10% less damage from everything |

The book in a mob's tier menu shows its buff and all the buffs you have. The percentages are in `config.yml` under `mob-mastery`.

## Spells and sabotage

Spells are in the **Player Upgrades Menu** (the emerald in your hotbar, or `/td upgrades`) and cost gold. You can cast each spell 3 times, and all uses come back every 10 minutes. Casting the same spell again within 10 seconds doubles its price each time.

The TNT in the bottom right corner of that menu sells all of your towers at once for half of what you paid. It asks for confirmation first. Withered towers have to be repaired before they can be sold.

**On your own path:**

| Spell | Cost | Effect |
|---|---|---|
| Overcharge | 250 | Your towers attack 15% faster for 10 s |
| Freeze | 200 | Mobs on your path move 30% slower for 10 s (30 s cooldown) |
| Damage Storm | 300 | Every mob on your path takes 2 damage per second for 10 s |

**On your opponent's path (multiplayer):**

| Sabotage | Cost | Effect |
|---|---|---|
| Haste Rush | 200 | Their mobs move 20% faster for 6 s |
| Tower EMP | 250 | Knocks out one of their towers at random for 6 s |
| Slow Shield | 150 | Mobs spawned on their path for the next 5 s can't be slowed, frozen or teleported by Chorus Towers |

## Player upgrades

Also in the Player Upgrades Menu. These cost **EXP** and last for the rest of the match.

| Upgrade | Levels | Cost (EXP) |
|---|---|---|
| **Passive gold generator** | 5 → 20 → 38 → 75 gold per second | 300, 900, 1,800 |
| **Sword** | Wood → Stone → Iron → Diamond → Netherite | 80, 200, 450, 900 |
| **Bow** | Bow → Crossbow (Quick Charge I) → Crossbow (Quick Charge III, Piercing IV) | 150, 450 |

## Armageddon

When a multiplayer match drags on, the players can vote to start **Armageddon**. Then:

- Night falls.
- Castles above 25% health drop to 25%. Weaker castles keep the health they have.
- Mobs you send get +25% health and speed.
- A Wither boss appears on each team's path. It can't be killed, and it fires skulls that disable towers within 15 blocks of it until you pay to repair them (a repaired tower is safe from the Wither for 3 minutes; its menu shows the time left), faster and faster as Armageddon goes on. It also walks a little faster every minute.

**Voting for it:** after 30 minutes everyone is asked, and players who haven't agreed are asked again every 10 minutes. To vote earlier, use `/td vote` or the skull in the Player Upgrades Menu. It takes more than half of the players, with at least one from each team: both players in a 1v1, three of the four in a 2v2. Voting again takes your vote back.

Armageddon doesn't start without enough votes unless `armageddon-automatic` is `true` in `config.yml`. Then it begins by itself after 30 minutes, with a countdown for the last 5.

In Blitz, Armageddon always begins by itself after 20 minutes, with the same countdown.

From there, it's a race to see whose castle falls first. Single player has no Armageddon.

## Commands

| Command | What it does |
|---|---|
| `/td list` | Show all commands |
| `/td challenge <player>` | Challenge someone to a 1v1 duel |
| `/td accept` | Accept a duel challenge |
| `/td pay [player] <amount>` | Send some of your gold to a teammate (the name is only needed with more than one) |
| `/td vote` | Vote to start Armageddon now, or take back your vote |
| `/td forfeit` | Give up the current match |
| `/td lobby` | Go back to the lobby (forfeits a match in progress) |
| `/td gui` | Open the Mob Spawner Menu |
| `/td upgrades` | Open the Player Upgrades Menu |
| `/td giveitems` | Get the two menu items back in your hotbar |
| `/td status` | Show the current game state |

Server admins (`towerdefense.admin`, given to ops by default) also have commands to start or force-start matches, give gold or EXP for testing, trigger Armageddon early, and set up maps (plots, mob paths and arenas, with the setup wand from `/td wand`).

### Practice bots

**Play Against a Bot** in the Open Games menu starts a match without other people: choose the bot's level, then Blitz or Standard, then the map. The bot leaves again after the match. There is one bot at a time, and it pays normal prices and gets no extra gold.

| Level | Name | How it plays |
|---|---|---|
| Beginner | BeginnerBot | Buys a bit of everything, much of it at random. |
| Intermediate | IntermediateBot | Builds towers that work on the mobs you send and sends mobs your towers are weak against, but decides slowly and misjudges things. |
| Expert | ExpertBot | Always takes the best choice it finds, prepares for invisible mobs, replaces towers that don't help, uses Redstone Towers, express delivery and sabotages. |

The two smarter ones work like the bots in `simulation/`: they compare what towers do, measured with `python simulation/run.py towers`, with the immunities and speed of every mob. After changing towers a lot, update the numbers at the top of `SmartBrain.java`. They also learn during a match (`WaveMemory.java`): they watch how far their waves get and switch mobs when a wave fails. The Expert also saves up for bigger waves, repairs towers with EXP and keeps attacking in Armageddon.

An admin can also keep a bot in the lobby with `/td addbot [beginner|intermediate|expert]` and take it away with `/td removebot`:

- Join the Blitz or Standard queue and it joins too, without making you wait longer. If you leave or switch queues, it follows.
- It accepts a duel (such as `/td challenge ExpertBot`), and votes for Armageddon only after a person has.
- After the match it goes back to the lobby and waits for you. A match with only the bot left is ended.

Bots don't play Single Player and don't work with a separate server for each match.

## Match logs

Every match is recorded to `plugins/Tower_Defense/match-logs/<date>_<match id>.jsonl`. Set
`match-log.enabled: false` in `config.yml` to turn this off. The files stay on the server, but they
contain player names and UUIDs, so check before sharing them.

Each line is one JSON object with an `event` and a `tick`. There are 20 ticks per second, and tick 0 is
when the match goes live (the start of the build phase).

| Event | What it records |
|---|---|
| `match_start` | Format version, map, mode, difficulty, castle health and players |
| `build_phase_end` | Mobs can now be sent |
| `snapshot` | Every 5 seconds: wave, castle health, living mobs per arena, and each player's gold, XP and totals |
| `wave_start` | Wave number (single-player) |
| `castle_damage` | Arena hit, damage, health left and which mob did it |
| `tower_place`, `tower_upgrade`, `tower_sell`, `tower_targeting`, `tower_reenable` | Tower decisions |
| `mob_unlock`, `mob_mastery`, `mob_queue`, `mob_dequeue`, `mob_queue_clear`, `mob_send` | Mob decisions |
| `spell_cast`, `player_upgrade` | Spells and gear upgrades |
| `gold_send` | Gold sent to a teammate |
| `armageddon_vote` | A vote to start Armageddon early, given or taken back |
| `player_disconnect`, `player_forfeit` | A player left before the end |
| `match_end` | Winner, reason, castle health and final player stats |
| `match_aborted` | The match was cancelled or the server stopped |

Player decisions also include the player, their arena, the cost or refund, and their gold and XP afterwards.
