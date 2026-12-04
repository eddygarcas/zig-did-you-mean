# Zig Did You Mean

JetBrains plugin: when a line of Zig doesn't compile, it suggests what you probably meant.

1. The Zig compiler finds the broken line.
2. A local Ollama model proposes a replacement, guided by `src/main/resources/zig-rules.md`.
3. The compiler checks the proposal. Only accepted ones are shown (Alt+Enter to apply).

To teach it something new, add a line to `zig-rules.md` and an example to `src/test/testData/mistakes`.

    mise exec -- ./gradlew runIde        # try it in a sandbox IDE (add -PzigBrains=32.0.0-262 for the Zig language plugin)
    mise exec -- ./gradlew test          # tests (needs zig)
    mise exec -- ./gradlew verifyPlugin  # JetBrains' compatibility check
    mise exec -- ./gradlew buildPlugin   # installable zip in build/distributions

    # score Ollama models on the example mistakes; report in build/live-models.txt
    ZIGDYM_MODELS=qwen3:14b mise exec -- ./gradlew test --tests '*LiveModelTest' --rerun

Settings (Ollama URL, model, zig path): Settings | Tools | Zig Did You Mean.

## Limits

- Each suggestion replaces one line.
- Files that use packages from `build.zig.zon` get syntax suggestions, but not type errors.
- On Windows, type errors need permission to create symlinks.

## License

[MIT](LICENSE)
