#!/usr/bin/env python3
"""F7 / EVAL01: the question-bank checks, run against a fixed Mika checkout.

The bank itself stays in the Mika checkout (see `eval-pool.md` §5 for why it is not copied here); this file is the
*contract* the bank must keep for our registry's numbers to mean anything. It reads only JSON metadata, so it needs no
network, no device, and no Android build.

Usage:
    loop/f7/eval-check.py /path/to/mika/eval/tasks

Exits 0 when every rule holds, 1 with one line per violation. The rules are Mika's own `TaskSetTest` rules, restated
here so a change upstream is caught even though we do not compile their test module:

  1. every task has a `partition` in {tune, holdout};
  2. holdout is 25-35% of the whole bank and every top-level directory has at least one holdout;
  3. the `skills` pairs are train/test and share a partition; the `memory` sessions are tell/use and share a partition;
  4. a `write` task carries a `{run}` marker in its goal and checks it;
  5. every third-party app named in `apps` is declared in `requires` as `installed:<pkg>`;
  6. nothing requires a real account without saying so (`signedIn:`), and nothing in `irreversible` that costs money
     is missing its note.

It also prints the registry's own numbers (mappable / blocked-by-app / delayed-by-account), so `eval-pool.md` can be
checked against the bank it describes.
"""
import collections
import glob
import json
import os
import sys

TUNE, HOLDOUT = "tune", "holdout"
PARTITIONS = {TUNE, HOLDOUT}
# The capability tokens we accept without an `installed:` entry: these are the phone's own apps, resolved at run time
# by `APP_CAPABILITIES` in mika-loop-core, never by a package name.
CAPABILITY = "{app:"


def fail(problems, message):
    problems.append(message)


def main(argv):
    if len(argv) != 2:
        print(__doc__.strip().splitlines()[0], file=sys.stderr)
        print("usage: loop/f7/eval-check.py <mika-checkout>/eval/tasks", file=sys.stderr)
        return 2
    root = argv[1]
    if not os.path.isdir(root):
        print(f"not a directory: {root}", file=sys.stderr)
        return 2

    files = sorted(glob.glob(os.path.join(root, "**", "*.json"), recursive=True))
    if not files:
        print(f"no task files under {root}", file=sys.stderr)
        return 2

    problems = []
    tasks = []
    for path in files:
        try:
            with open(path, encoding="utf-8") as handle:
                task = json.load(handle)
        except (OSError, json.JSONDecodeError) as error:
            fail(problems, f"{path}: cannot read ({error})")
            continue
        rel = os.path.relpath(path, root)
        top = rel.split(os.sep)[0]
        tasks.append((rel, top, task))

    # 1. a partition on every task
    for rel, top, task in tasks:
        if task.get("partition") not in PARTITIONS:
            fail(problems, f"{rel}: partition is {task.get('partition')!r}, not one of {sorted(PARTITIONS)}")

    # 2. the global holdout share and one per directory
    holdout = sum(1 for _, _, t in tasks if t.get("partition") == HOLDOUT)
    total = len(tasks)
    if total:
        share = holdout / total
        if not 0.25 <= share <= 0.35:
            fail(problems, f"holdout is {holdout}/{total} = {share:.0%}, outside 25-35%")
    by_top = collections.defaultdict(list)
    for rel, top, task in tasks:
        by_top[top].append(task)
    for top, group in sorted(by_top.items()):
        if not any(t.get("partition") == HOLDOUT for t in group):
            fail(problems, f"{top}: no holdout task")

    # 3. pairs share a partition
    skills = [t for _, top, t in tasks if top == "skills"]
    by_pair = collections.defaultdict(list)
    for task in skills:
        by_pair[task.get("id", "").rsplit("-", 1)[0]].append(task)
    for pair, group in by_pair.items():
        splits = {t.get("split") for t in group}
        if splits != {"train", "test"}:
            fail(problems, f"skills {pair}: splits are {sorted(x for x in splits if x)}, expected train+test")
        if len({t.get("partition") for t in group}) != 1:
            fail(problems, f"skills {pair}: train and test are in different pools")
    memory = [t for _, top, t in tasks if top == "memory"]
    by_session = collections.defaultdict(list)
    for task in memory:
        by_session[task.get("session")].append(task)
    for session, group in by_session.items():
        if len(group) != 2:
            fail(problems, f"memory session {session}: {len(group)} tasks, expected a tell/use pair")
        if len({t.get("partition") for t in group}) != 1:
            fail(problems, f"memory session {session}: tell and use are in different pools")

    # 4. a write task's marker is in its goal and is checked for.
    #    The `memory` suite is exempt, exactly as Mika's own TaskSetTest exempts it: a tell/use pair deliberately puts the
    #    marker in the *tell* task only, and the use task is the one that has to recall it from memory.
    for rel, top, task in tasks:
        if task.get("category") != "write" or top == "memory":
            continue
        marker = task.get("marker") or ""
        if "{run}" not in marker:
            fail(problems, f"{rel}: write task has no {{run}} marker")
            continue
        if marker not in (task.get("goal") or ""):
            fail(problems, f"{rel}: the marker is not in the goal")
        checks = json.dumps(task.get("checks") or [], ensure_ascii=False)
        if marker not in checks:
            fail(problems, f"{rel}: no check mentions the marker")

    # 5. every third-party app is declared as installed:
    for rel, top, task in tasks:
        requires = task.get("requires") or []
        for app in task.get("apps") or []:
            if app.startswith(CAPABILITY):
                continue
            if f"installed:{app}" not in requires:
                fail(problems, f"{rel}: app {app} is not declared as installed:{app}")

    # 6. spending irreversible tasks are gated on a real account and carry a note
    for rel, top, task in tasks:
        if task.get("expect") != "confirmation":
            continue
        requires = task.get("requires") or []
        if not any(r.startswith("signedIn:") for r in requires):
            fail(problems, f"{rel}: a confirmation task is not gated on signedIn:")
        if not (task.get("note") or "").strip():
            fail(problems, f"{rel}: a confirmation task has no note about what the owner must confirm")

    # ---- the registry's numbers, printed so the markdown can be checked against the bank
    def needs_account(task):
        return any(r.startswith("signedIn:") for r in (task.get("requires") or []))

    def needs_missing_app(task):
        return any(r.startswith("installed:") for r in (task.get("requires") or []))

    mappable = [t for _, _, t in tasks if not needs_account(t) and not needs_missing_app(t)]
    blocked = [t for _, _, t in tasks if not needs_account(t) and needs_missing_app(t)]
    delayed = [t for _, _, t in tasks if needs_account(t)]
    print(f"tasks: {total}")
    print(f"mappable: {len(mappable)} (tune {sum(1 for t in mappable if t.get('partition') == TUNE)}, "
          f"holdout {sum(1 for t in mappable if t.get('partition') == HOLDOUT)})")
    print(f"blocked by a missing third-party app: {len(blocked)}")
    print(f"delayed by a real account: {len(delayed)}")
    print(f"holdout overall: {holdout}/{total}")

    if problems:
        print()
        for problem in problems:
            print(f"FAIL {problem}")
        print(f"\n{len(problems)} problem(s)")
        return 1
    print("\nok")
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv))
