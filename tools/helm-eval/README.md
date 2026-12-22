# helm-eval

Runs a fixed set of jobs through Helm with `tools/helm-try`, grades them, and compares builds. `./helm-eval --help` lists the options, `./helm-eval list` the tasks. Nothing here needs more than Python 3.

## Before and after

Name each build. The name is tied to the app installed at its first run, so results from two apps can't end up under one name. `--tree` is the source that app was built from; its `helm-try` drives the run.

    # with the old app installed
    ./helm-eval run --build before --tree ../../../old-worktree --models sonnet,opus --reps 2 --split all --dry-run
    ./helm-eval run --build before --tree ../../../old-worktree --models sonnet,opus --reps 2 --split all
    # install the new app on the same devices
    ./helm-eval run --build after --models sonnet,opus --reps 2 --split all
    ./helm-eval compare before after

The same command again picks up where a stopped run was. Only cells that were finished in both, with the task unchanged, are compared.

## Rules

- Held-out tasks measure whether a change helps in general. Don't read their transcripts or change Helm for them. `run` leaves them out unless asked, and `compare` withholds why they failed.
- The phone lane only looks things up. It never uses a browser with the owner's sign-ins (Chrome, or Chrome Canary, which is Helm's own); web jobs go to Chrome Beta, which is signed in nowhere. It never clears anything, and leaves nothing behind but the app histories; files are named `helm-eval-*` and removed. A program that opened either signed-in browser is reported as a side effect.
- The emulator's apps are cleared before and after each run, contacts and calendars included. Use one with nothing on it, and not joined to a Layer store.
- Can't tell is never a pass. `regrade <build>` tries those again.
- Results hold what the phone showed. They go outside the repo, which is public.

## A task

A JSON file in `tasks/`. `{name}` is filled in from one of `params`, and `{page}` is the address of the local pages (`pages.py`). `apps` are the packages it uses: no two tasks sharing one run at once, `*` runs alone. `setup`, `teardown` and `restore` (settings put back afterwards) are for the emulator. The checks are described in `grade.py`, and the facts looked up when grading are in `facts.py`.

## learn()

    ./helm-eval learn --tasks long-table,drawn-board,contact-edit --reps 3

Each task runs twice with learning on and twice with it off, always from cleared apps, the second time with other parameters. Only the difference between the two changes is learning's doing. It needs a debug build of Helm.
