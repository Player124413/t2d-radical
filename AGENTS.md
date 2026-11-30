# Rules for agents working in this repo

This repo is the T2D port on Radical. Radical (`xob0t/radical`, checked out at `C:\Users\admin\.t3\projects\radical`) is the engine. Read Radical's `AGENTS.md` and `docs/plan.md` first. Its rules apply here too: no focus-stealing windows, silent runs, no game files in the repo, the Steam policy, and the shared hardware.

## What goes where

- **Radical:** anything generic. Hooks a game pack fills in, such as texture substitution from a manifest, the recovered-IL pipeline driver, the run harness and the ownership check. Radical's code never names T2D or any other game.
- **This repo:** anything that only applies to T2D. That covers repair rules, gates, the Steam platform pass, the InControl replacement, the atlas repack layout and tool, input scripts, coverage runs and Vita packaging.
- If a T2D change needs a new hook in Radical, open a PR on Radical for the generic hook and one here for the T2D side. Each PR names the other.

## How changes land

- Same as Radical: every agent works in its own git worktree on its own branch, named `<area>/<short-topic>`. Open a PR against `main` with `gh pr create`, and say what changed, how it was verified and what's left. Never push to `main`, merge your own PR or force-push someone else's branch.
- The repo is `xob0t/t2d-radical`. It's private. Don't change its settings or visibility.

## Content

- No game files: no assets, dumped data, recovered or decompiled code, pages or manifests built from the game. Output goes under `work/`, which is gitignored.
- Code copied from t2d-no-fate-vita (MIT) is credited in the file and in `THIRD_PARTY_NOTICES`. That repo stays read-only.
- Every tool that reads the game first runs Radical's ownership check: a Valve-signed `steam_api64.dll` and the expected game build.
