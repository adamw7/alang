---
name: ordering-tasks
description: "Put tasks in an order in which each comes after the tasks it waits for, with the schedule tool of examples/task_scheduler.al. Use when the user lists the steps of a project, a launch, an event or a build and asks what to do first, or whether their plan can work at all."
license: MIT
---
# Ordering tasks

1. Make one task per step, its `deps` the tasks that must be finished before it can start (not the ones that
   come after it). A task that waits for nothing has `"deps": []`: the field is always sent.
   - Names are at most 16 bytes and unique, and each dependency is spelled exactly as the task it names. Shorten
     the user's steps (`Book the venue for the party` as `book venue`), keep which short name is which step, and
     answer in the user's words.
   - A task waits for at most 4 others. When one waits for more, add a milestone task that waits for 4 of them,
     and have the task wait for the milestone instead: `prep done` waits for `site`, `docs`, `pricing` and
     `support`, and `launch` for `prep done` and `press release`. Leave milestones out of what you show.
   - At most 16 tasks, milestones included. With more, merge steps that always go together into one task, and
     tell the user which you merged.
   - List the tasks in the order the user gave them: of the tasks ready at the same time, the one listed first
     goes first, so the answer keeps their order wherever it can.
2. Call `schedule` with `{"tasks": [...]}`.
3. Read the plan:
   - `Order`: show it numbered, in the user's words. It is one order that works; tasks next to each other in it
     need not depend on each other.
   - `UnknownDependency` `[task, dep]`: `task` waits for `dep`, and no task has that name. It is most often a
     name spelled two ways (`tests`, `test`): if the spelling was yours, fix it; otherwise ask the user what `dep`
     is. Only the first such problem comes back, so check every dependency against the names before calling again.
   - `DuplicateTask` `[name]`: two tasks have that name. The same step twice is one task waiting for what both
     waited for; two steps shortened alike need two names.
   - `Cycle` `[names]`: these tasks can never start. Some of them wait for each other in a loop; the rest wait,
     directly or not, for the loop. Find the loop by following `deps` among the names (`write draft` waits for
     `get feedback`, which waits for `write draft`), show it to the user, and ask which wait to drop. No order
     comes back for the other tasks: those can all go ahead, so call again with only them for their order.
4. A call the tool cannot take fails with `bad_arguments`, whose message names the field and the limit
   (`tasks[0].deps: at most 4 items allowed, found 5`): fix that and call again.

See [examples of what to send](examples/request.md).
