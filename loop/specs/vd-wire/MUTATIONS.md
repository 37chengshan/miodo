# VD-MC-WIRE mutations

Each mutation was applied to the working tree, the agent suite run, then reverted.
The number is the count of test methods that failed.

| # | Mutation (the bug being simulated) | Failures |
|---|---|---|
| 1 | `ScreenTarget.windowsOf` asks the **owner's screen** for every task (the shipped foreground-check bug) | 5 |
| 2 | `LaunchTarget.check` no longer consults `AppBlocklist` (a bank would be opened) | 5 |
| 3 | `DisplayAgentLoop` no longer pauses the budget around the gate (approval wait counts as agent time) | 3 |

After reverting all three: 0 failures.

Two further mutations were run earlier and are recorded in their commits:

| # | Mutation | Failures |
|---|---|---|
| 4 | `DisplayAgentStep` sends `Back` without going through the submitter (a channel around the gate) | 3 |
| 5 | `TargetLaunch.decide` falls back to the main display when a lease did not resolve | 3 |
| 6 | `TargetLaunch.decide` opens a bound task on the main display | 4 |
