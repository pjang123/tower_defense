# Balance simulation

Plays bot-versus-bot matches on real game servers and reports which strategies, towers and mobs win, and
how long matches last. The goal is matches that end naturally around 20 minutes, so Armageddon (25
minutes) stays a last resort.

## Running it

Build the plugin first, then from this folder:

```
python run.py explore --minutes 10
python run.py tournament --from C:\Users\you\td-sim\results\<explore folder> --minutes 10
python run.py report <results folder>
```

- **explore** pairs random strategies. Half the defences and attacks are random mixes, so every tower and
  mob gets tested. Use it for tower and mob statistics.
- **tournament** takes the most promising strategies from an explore run and plays them against each other
  on both sides of every map. Use it for the strategy ranking.
- **report** rebuilds the statistics for a run.

- **learn** lets bots improve by playing. See below.

### Balancing

```
python run.py balance --rounds 10
```

After every 50 matches it adjusts the game on the test servers:

| What it sees | What it changes |
|---|---|
| Matches too short or long | Tower damage, mob health and mob damage, all together. Never castle health: that is a fixed number |
| A tower or mob wins clearly too often or too rarely | Its price, and its damage (tower) or health (mob) |
| One player alone needs less than 8 or more than 20 seconds for a typical mob | Sword damage and bow damage, separately |
| Being ahead on gold halfway decides too many or too few matches | Late passive income and gold for kills |

It balances around players better than about 75% of the others. The settings are at the top of
`tdsim/balance.py`. It ends by playing the same matchups on the original and the new numbers.

Your game does not change until you say so:

```
python run.py apply C:\Users\you\td-sim\results\<folder of a balance or learn run>
python run.py restore
```

`current-numbers.json` lists how the game differs from the original numbers right now, and `compare --only "New balance"`
tests exactly that. Keep it up to date when you apply something else.

`restore` puts the original numbers back. They are kept in `original-numbers/`, which is never overwritten.
Every apply and restore also saves the numbers it replaces in `backups/`. After either one, rebuild the plugin and
copy the changed files to your server: it keeps its own `towers.yaml`, `config.yml` and mob file.

### Results page

Every run writes `~/td-sim/results.html`. Open it in a browser; it reloads itself during balancing.

### Watching every match at once

While a run is going, open `~/td-sim/live.html` in a browser. It shows all matches from above, sped up.

### Bot names

"Gatling + Spider #12" mostly builds Gatling Towers and prefers to send Spiders; the number tells apart bots that
play alike. It is only a summary: bots build other towers too, and send other mobs when those counter the enemy.
"Beginner:" marks bots that never improve, and "(dealt)" bots that got random towers and mobs for a fair test.

### Learning

```
python run.py learn --generations 8
```

1. Start with random players. Each has its own numbers: how to split gold, when to save, which towers and mobs.
2. Everyone in a generation plays the same opponents, on both sides.
3. The best quarter survives. The rest are replaced by mixes of the survivors with small random changes.
4. Repeat. Each generation's best player also plays a fixed set of beginners that never affects who survives,
   so that number shows real progress.

At the end, the learned players meet beginners they have never seen, and each other. `learn.md` has the
results, and `players.json` the players; `--from <players.json>` continues from there. Learning only adjusts
what the scripted player can already do. It can't invent a new kind of move.

`--include chorus dripstone` adds players built around those towers, for example after changing what a tower does.

### Watching a match

```
python run.py watch --speed 2
```

When it says so, open Minecraft (the same version as the server), choose Multiplayer > Direct Connection
and enter `127.0.0.1:25566`. The match starts once you are in. You are a spectator: fly around freely, and
the bots' moves appear in chat. `--speed 1` is normal speed. Add `--match <a match_*.json file>` to replay
the matchup from an earlier match; it plays out very similarly, but not identically. Press Ctrl+C to stop.
Only your own computer can connect.

Results go to `~/td-sim/results/`: one file per match, `report.html`, `report.md`, and a CSV per table.

It needs Python 3.12 or later and a working test server in `~/td-server` (set `TD_SERVER` to use another).
That server is only copied, never changed. Each match running at once uses about
1.7 GB of memory; by default it runs as many as fit.

### Letting an AI play

```
python run.py ai --practice        free: simple rules stand in for the AI
python run.py ai --local gemma4:12b    free: a model on your own computer (install Ollama, then `ollama pull gemma4:12b`)
python run.py ai --budget 2        Claude plays; stops asking after about 2 dollars
```

One match, an AI player against a scripted bot. Every 15 seconds of game time the AI is told what a player could see
and answers with notes and actions. The loop is explained in `tdsim/ai_player.py`: change `RULES` to change what it is
told, `ACTIONS` for what it can do, and `describe` for what it sees. Every question and reply is saved in
`~/td-sim/ai-matches/`. Playing with Claude needs `python -m pip install anthropic` and an API sign-in:
`ant auth login   # or set ANTHROPIC_API_KEY, ant CLI: https://platform.claude.com/docs/en/cli-sdks-libraries/cli/quickstart`

Local models can also join the big runs as opponents: add `--ai gemma4:12b` to `learn`, `balance` or `compare`.
In `learn` they play 4 matches per generation (`--ai-matches`), which don't count towards the ranking. They are asked
every 30 seconds of game time and take turns on the graphics card, so those matches are slower.

#### The coach

```
python run.py coach --from <a learn run>/players.json
```

Here the local model doesn't play. It is the coach, "Coach Gemma": it designs strategies, and fast bots, "Gemma's
student: Ice + Slime #7", play them. Before each round it sees the menus, how the best bots play, and how its earlier
students did against each opponent, and writes down its lessons. All students and bots meet the same opponents, so their
win rates can be compared. On the results page the coach stands right above its best students. The run ends with new
matches that check whether the best student really beats the best normal bot (`coach.md`). Everything the coach was
told and answered is in `coach-round*.json`; the loop is in `tdsim/coach.py`.

#### Learning between matches

After each match the AI reads a short record of it and rewrites its lessons (at most 10). It gets them back before its
next match. They are in `~/td-sim/ai-notebooks/`, in a file you can read, edit or delete to start over. `balance`
updates the notebook; `compare` only reads it, so that every change meets the same AI.

```
python run.py ai --local gemma4:12b --matches 10                               practise and learn
python run.py ai --local gemma4:12b --matches 10 --seed 100 --notebook read    test with the lessons
python run.py ai --local gemma4:12b --matches 10 --seed 100 --notebook off     the same opponents without them
```

### Measuring every tower

```
python run.py towers
python run.py towers --only ice chorus
```

One tower of each level stands alone while 1 and then 10 mobs walk past. The table shows the damage it really did,
also per 1000 gold, and how many seconds later the mobs reached the castle on average. Takes about 5 minutes; `--workers 4`
makes it two. It says why a tower wins or loses; whether it does still comes from the fair matches.

### Testing single changes

```
python run.py compare --from C:\Users\you\td-sim\results\<folder of a balance or learn run>
```

Plays the same matchups on the original numbers and on each change listed in `CHANGES` in `tdsim/compare.py`.

`--from` takes several folders of learn, coach or fair runs. With the folder of a fair run, it replays that run's matches
that reached Armageddon. To test your own numbers instead, put them in a JSON file and add `--changes file.json`:

```
{"Pricier spiders": {"mob_price": {"spider": 1.5}}, "Slower income": {"income_cost": 3}}
```

All settings are explained at the top of `tdsim/values.py`. `learn`, `coach` and `fair` take one set of them with
`--values file.json`, such as `{"income_cost": 3}`.

### Is every tower and mob fair?

```
python run.py fair --from C:\Users\you\td-sim\results\<folder of a learn or coach run> --matches 300
```

Good players get three random towers and two random mobs, so luck decides who gets what. 40-60% is fine (`fair.md`).
The same tower can easily differ by 15 points between two runs, so look at several before changing anything. If a run was
stopped, repeat the command with `--resume <its folder>`.

Each match needs about 1.5 GB of memory. If the computer runs out, use fewer with `--workers`.

## How bots counter each other

Every bot reads the menu text of all towers and all mob tiers (`works_on()` in `tdsim/strategies.py`): immunities,
"only Fire Towers can target it", deflected shots and dodging. With that it

- sends mobs that at most half of the enemy's firepower works on, also if they are not on its own list,
- saves XP for a tier that would be a much better counter, such as invisible Spiders,
- builds towers that work on what is attacking it, if too few of its own do. Towers that hit several mobs at once
  count for more against the big groups it has seen.

Most bots also have a "holder": a Chorus, Ice or Prismarine Tower they add for every five towers that do damage.
Learning can change which one, or drop it.

Each bot also has a targeting mode for the towers it builds (`aim`), such as "strong" for Dripstone. Learning changes
these too. In fair matches, towers a bot has no mode for stay on "first".

What it did is saved under `counters` in each match file. If you change an ability's menu text, check `works_on()`.

## How it works

| File | Job |
|---|---|
| `bridge/Bot.java` | A player with no client: moves, fights, collects gold barrels, clicks menus |
| `bridge/SimBridge.java` | Runs matches, describes the game to the players and carries out their moves |
| `tdsim/servers.py` | Creates and runs the test servers |
| `tdsim/strategies.py` | The scripted players. Add strategies to the tables at the top |
| `tdsim/pool.py` | Plays many matches at once |
| `tdsim/balance.py`, `tdsim/values.py` | Adjusts the game's numbers; saves, applies and restores them |
| `tdsim/page.py` | The results page |
| `tdsim/learn.py` | Improves the scripted players over generations |
| `tdsim/report.py` | The statistics |

- Every 5 seconds of game time, the match stops while both players choose their moves. Thinking time never
  affects the result, so matches run as fast as the computer allows.
- Players act through the real menus, so they follow the same rules and prices as people.
- Players know only what a new player can see: menu text, their own gold and XP, the map, and the towers
  and mobs in both lanes. They never read the config files.
- Balance numbers come from this repo, not from the server that was copied.

## Reading the results

- Look at the 95% range, not just the win rate. A wide range means too few matches to say.
- "Win rate used" favours expensive things, because whoever is winning can afford them. "Win rate when
  assigned at random" is the fairer comparison.
- Results describe how these bots play. A strategy that needs skill the bots lack will look weaker than it is.
- Both lanes stay loaded for the whole match. In a real game, that depends on where the players are.
