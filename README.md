# Zig Did You Mean

[![JetBrains Marketplace](https://img.shields.io/jetbrains/plugin/v/37042?label=JetBrains%20Marketplace)](https://plugins.jetbrains.com/plugin/37042-zig-did-you-mean)
[![Downloads](https://img.shields.io/jetbrains/plugin/d/37042)](https://plugins.jetbrains.com/plugin/37042-zig-did-you-mean)

JetBrains plugin: when a line of Zig doesn't compile, it suggests what you probably meant.

For Neovim / LazyVim: [zig-did-you-mean.nvim](https://github.com/eddygarcas/zig-did-you-mean.nvim) has the
learning mode, the fixes and goal help.

![Older ArrayList code updated across the function with Alt+Enter](docs/media/arraylist-fix.gif)

Video (26 s): https://youtu.be/VzoCl-B6gjs

Learning mode and goal help (2 min): https://youtu.be/6u-tUeM1eUs

1. The Zig compiler finds the broken line.
2. A local Ollama model proposes a replacement, guided by `src/main/resources/zig-rules.md`.
3. The compiler checks the proposal. Only accepted ones are shown (Alt+Enter to apply).
   Mechanical updates come first, without the model (`Migrations.kt`): renamed builtins, removed std
   functions, the old `for` index capture, type names from other languages, and containers that no
   longer keep their allocator (`ArrayList(T).init(a)`), updated across the function using std's
   real signatures. The model is shown the real signatures, read from your Zig's std (`StdApi.kt`),
   of the types the error names, the declaration zig's notes point at, and what the function's own
   parameters offer (`io.sleep`), so it doesn't rely on older APIs it remembers. An unused parameter
   is looked past, to the code that should use it. No fix changes a function's parameters. When no one-line fix works, it
   rewrites the whole function, keeping its first line; that is shown only if the file then compiles
   with nothing new broken elsewhere.
4. Outdated code is found the same way: the plugin keeps a copy of your Zig's standard library
   (in the IDE's cache folder, about 20 MB per Zig version) in which everything documented as
   "Deprecated" fails to compile, quoting its note. Type-checking against it marks only real uses.
   Each deprecated declaration has an unmarked twin in the copy, and where std itself uses one on
   your code's path, that use is pointed at the twin, so your own uses stay marked.
5. Working code that has a current way of writing it is found by rules in `Idioms.kt`, without
   the model: `@memset` instead of a fill loop, `@splat`, no `@as` when the type is declared,
   `.{ }` and decl literals when the type is known, plain conditions instead of `if (c) true else false`.
   Each rewrite means the same as the original by construction. It is only shown if zig analyses
   that line (a probe error placed before it must be reported) and still compiles with it.
   Examples, with tests that must pass before and after, are in `src/test/testData/idioms`.
6. Functions you edit are looked over by the model once the file compiles (`Reviewer.kt`), for
   lines written an outdated or roundabout way that no rule catches, such as `if (a > b) a else b`
   for `@max(a, b)`. A rewrite is shown only if zig analyses that line and still compiles with it,
   and if it uses no name or value the line didn't have (and avoids known traps, such as a
   `@memcpy` of slices whose lengths may differ). The compiler can't prove it does the same, so these
   are marked as coming from the model. Functions as they were when the file was opened aren't reviewed.
   Accepted rewrites are saved too, and suggested for the same line elsewhere without the model.
7. Accepted fixes are saved with the line's names as blanks, so the same mistake is fixed again
   at once, without the model, even with other names. Values like `"0"` or `5` must match exactly.
   They are saved in the IDE's config folder (`zig-did-you-mean/saved-fixes.json`); Alt+Enter >
   "Don't suggest this again" forgets one, and Settings has a button to clear them all.
8. While you type (`TypingHints.kt`): when typing stops for a moment (1 s, set in Settings) on an old
   name such as `std.mem.trimLeft(`, `@enumToInt(` or `std.rand.`, a hint offers the current one;
   Alt+Enter applies it, typing on hides it. Names come from the rules in `Migrations.kt` and from
   your std's own "Deprecated in favor of `x`" notes, and are offered only if your std has the new
   name and no longer has the old one, or deprecates it.
   Optionally (off by default, `MemberHints.kt`), after `std.mem.` and the like a small
   fill-in-the-middle model (`qwen2.5-coder:1.5b`, about 50 ms a guess) guesses what comes next, and
   each guess only points at a real, current member of that std type; nothing it invents is shown.
   On the `std.X.` spots of the test code, the right member is among the options about half the time.
   With two graphics cards, this model can run in a second Ollama (its own URL in the settings), so
   hints stay quick while the larger model works on a fix.
9. Learning mode (off by default, Settings): for people learning Zig, mistakes are explained before
   they are fixed. Every line that doesn't compile is marked at once with the compiler's message, and
   Alt+Enter goes one step further each time: a question that points at the idea, then the idea
   itself (what Zig expects and why Zig works that way), with a link to that section of the
   language reference that comes with your Zig, and only then the fix (or an example when there is
   none). The ideas are written by hand in `src/main/resources/learning/concepts.md` and picked by
   patterns on the compiler's message and the code, not by the model; the tests compile every
   example with your Zig, and check which idea each of the habits from other languages in
   `src/test/testData/habits` and the other test mistakes gets, so none gets an idea that doesn't fit.
   The help fades as you learn (`Learning.kt`): once you have fixed an idea's mistake on your own,
   Alt+Enter ends with an example instead of the fix; after twice, the line is only marked, and
   "I'm stuck" brings the hints back (and that idea one level of help). A fix counts as yours when
   the mistake goes away without the plugin's fix, and zig gets at least as far as before, so a new
   syntax error that only hides it doesn't count. Settings shows how many ideas you have learned,
   with a button to start over.
   When no pattern explains a mistake, the model picks an idea from the same catalogue (`Concepts.pick`),
   in the background: only one of its ids, or none. It is then asked a second, narrower question, whether
   following that idea's explanation fixes this exact error, and the idea is taught only if it says yes;
   the explanation says the model chose it. An unused function parameter is never sent, as the mistake is
   elsewhere in the function. `ZIGDYM_PICK=<model>` runs `ConceptsTest.livePicks` over all the test
   mistakes and writes the picks to `build/live-picks.tsv`.
10. Goal help (learning mode, `Goals.kt`): write what a function should do as a `// goal:` comment in
   it, and a `test "..."` that calls it. Alt+Enter on the goal gives the next step a little at a time,
   like the mistakes: the step in words, then the std names it uses, then the line. Without a test it
   first shows how to write one. Behind the steps is a solution you don't see: the model writes it, the
   plugin compiles it with your file and runs your tests, and while it doesn't compile or the tests fail
   the model gets zig's errors with the real signatures from your Zig's std, the idea behind the error,
   and the failing check, and writes it again (up to 6 times). A goal with no checked solution gets no
   steps. When your lines go another way than the solution, it is worked out again from your code; if a
   new test means a line you wrote has to change, the step says which line and what goes there.
   Without a test, it can suggest one (`SuggestedTests.kt`): "Goal: suggest a test from the goal and
   where it's called" gives the model the goal, the function's header and the places it is called (in
   the file, and found with ZLS across the project), and adds the test it writes below the function once
   zig compiles it against the header (with the body stubbed, as it isn't written yet; every test block
   it wrote is compiled, and zig's errors go back to the model, up to 3 times). You check the expected
   values, as they are what the steps aim for. A goal in `main` gets none: a test can't call `main`.
   Once a goal has a test, the solution is worked out in the background before you ask, and solutions
   are kept between IDE runs (Settings: "Work out goal steps ahead of time"). When you're done, it
   points out a case your tests don't try yet: an empty input, a `null` answer, or an error.
   `ZIGDYM_GOALS=<model>` runs `GoalsTest.liveGoals`: a learner who types each step for every case in
   `src/test/testData/goals`, then a hidden test the model never saw. qwen3:14b passes 9 or 10 of 10
   there, but those goals were used to tune it. `ZIGDYM_GOAL_DIR` picks another set: `goals-new` (written
   after that tuning; the fixes in 0.15.5 came from its failures) passes 5 of 10, and `goals-new2`
   (written after those fixes, never tuned on) passes 7 of 10, against 6 of 10 before them. A run varies
   by about one goal.
11. Finishing the line you are typing (`Finish.kt`): when typing stops on an unfinished call or
   assignment, the ways to finish it are worked out from what ZLS knows there: the call's parameters and
   their types, the names in scope with theirs, and the type of what is assigned. After
   `var intern: [100]u8 = undefined;`, `intern = @splat(` is finished as `intern = @splat(0);`;
   `const same = std.mem.eql(` takes `u8` from the slices in scope and passes them (an array as `&a`,
   where a slice goes); your own `area(` gets `width, height` for its `w` and `h`; a method such as
   `init.minimal.args.toSlice(` finds `init.arena.allocator()` inside the values in scope. Each way is
   checked by zig with the rest of the file, all at once, and only those it accepts are offered: first in
   completion ("checked by zig"), as Alt+Enter intentions ("Finish: ..."), and as a hint at the cursor
   with the signature, its doc comment and where each value comes from ("`width` is `u32` (line 6)").
   The plugin runs its own ZLS for this (`Zls.kt`, one per project, stopped with it), attached to no
   editor, whether or not a Zig plugin runs one; set its path in Settings, or leave it empty to find
   `zls` on PATH. Without ZLS it reads the file's own declarations, which is enough for the builtins
   (`@splat`, `@memset`, `@as`, `@intCast` and the like). With the std member hints on, the small
   model's ways to finish the line are tried too. Settings: "Finish the line you are typing".

## Skills: teaching the model your own fixes

The model's context is small, so guides for particular mistakes are added to a prompt only when they
apply. A skill is a Markdown file whose `when:` pattern (a regular expression) is matched against the
error, zig's notes and the code around it:

```markdown
---
when: no member named 'Timer'|std\.time\.Timer
---
Measure time with std.Io.Timestamp.now(io, .awake) before and after, then a.durationTo(b).
```

Put a project's own skills in `.zig-did-you-mean/skills/*.md` at the project root. They're read on every
request, so edits apply at once. They come before the bundled ones (`src/main/resources/skills`), and
can be committed so a team shares them. At most three skills are added to one prompt, the ones that
match most. Write only what is true for the Zig you use: the compiler still checks every answer, but
a wrong guide makes the model give up rather than find the right fix.

Mechanical changes, where the old code says exactly what the new code is, belong in `Migrations.kt`
instead: they're tried before the model, take under a second and need no guidance.

To teach it something new, add a line to `zig-rules.md` (or a rule to `Migrations.kt`) and an example to
`src/test/testData/mistakes`: `old_*` for code from an older Zig, `syntax_*` for habits from other
languages, `new_*` for common mistakes.

    mise exec -- ./gradlew runIde        # try it in a sandbox IDE (add -PzigBrains=32.0.0-262 for the Zig language plugin)
    mise exec -- ./gradlew test          # tests (needs zig)
    mise exec -- ./gradlew verifyPlugin  # JetBrains' compatibility check
    mise exec -- ./gradlew buildPlugin   # installable zip in build/distributions

    # score Ollama models on the example mistakes and reviews; reports in build/live-models.txt
    # and build/live-reviews.txt
    ZIGDYM_MODELS=qwen3:14b mise exec -- ./gradlew test --tests '*LiveModelTest' --rerun

Settings (Ollama URL, model, zig path, how long to keep the model loaded): Settings | Tools | Zig Did You Mean.
The model is loaded in the background while you edit Zig files, and stays loaded for the chosen time
after the last edit (30 minutes by default). It uses the graphics memory the whole time.

### llama.cpp's llama-server instead of Ollama

The model, and the small one for the hints while typing, can each run on
[llama-server](https://github.com/ggml-org/llama.cpp) instead of Ollama: choose "llama.cpp's
llama-server" as the Server in the settings, with its address as the URL. A recent llama.cpp can be much
quicker than the one inside Ollama. On an Arc Pro B60, with `qwen3.6` (the same file, flash attention and
a q8_0 cache in both), llama-server generated 74 tokens/s and Ollama 43–47. Start the server with the
model:

```sh
llama-server -m qwen3.6.gguf --port 11436 -ngl 99 -fa on -ctk q8_0 -ctv q8_0 -ub 1024 -c 32768 -np 4 \
  --sleep-idle-seconds 7200
```

The server answers with the model it was started with; the model name in the settings then only keys
the saved goal steps. Answers are held to the plugin's JSON schemas (`response_format`), with thinking
off. The hints while typing use its `/infill`, so they need a fill-in-the-middle model there too.
"Keep model loaded" doesn't apply: the server keeps its model.

## Screenshots

Code from an older Zig: `ArrayList` no longer keeps its allocator, so the whole function is updated.

![Why the line is outdated](docs/media/01-arraylist-explained.png)
![Alt+Enter previews the rewritten lines](docs/media/02-arraylist-alt-enter-preview.png)
![The function after the fix](docs/media/03-arraylist-applied.png)

A habit from another language, fixed by the model and checked by the compiler:

![if without parentheses](docs/media/04-habit-if-parentheses.png)

Code that still compiles but uses something std has deprecated:

![std.fmt.allocPrint is outdated](docs/media/07-outdated-allocprint-alt-enter.png)

## Limits

- A suggestion replaces one line, or a whole function of up to 60 lines when no one-line fix works.
- A review suggestion compiles, but may not do exactly the same: read it before applying it.
- When the standard library uses a deprecated declaration in a way the plugin can't point at its
  twin (the name isn't on the line zig reports), that declaration is no longer marked.
- Files that use packages from `build.zig.zon` get syntax suggestions, but not type errors.
- On Windows, type errors need permission to create symlinks.
- Hints while typing appear for characters you type, not for text a completion inserts.
- A line is finished only right after a pause on it, while it reads the same; ways in a function nothing
  calls yet are offered, but zig hasn't checked them (the hint says so).
- Learning mode explains about 40 ideas; other mistakes are marked with the
  compiler's message and get the usual fix.
- Goal help is only as good as your tests: the solution passes them, which may not be all you meant.
  Working one out can take minutes on a small graphics card. On goals it wasn't tuned on, about 6 or 7
  in 10 get a solution; the others get no steps.

## License

[MIT](LICENSE)
