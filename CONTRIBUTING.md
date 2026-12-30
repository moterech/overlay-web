# Contributing

Thanks for your interest. Issues and pull requests are welcome.

## Setup

You need Node.js 20 or later, Java 17 or later (for shadow-cljs), and, for the
end-to-end tests, ffmpeg and Google Chrome or Chromium.

```sh
npm install
npx shadow-cljs watch app        # live builds into public/js
node out/server.js --dev         # after `npx shadow-cljs release server` once
```

## Before you open a pull request

```sh
npm test          # unit tests (Node)
npm run build     # release build: must finish with 0 warnings
npm run e2e       # headless Chrome (set CHROME=/path/to/chrome if needed)
```

- **Keep the key concept.** There is no timeline and no frame-level timing.
  Every overlay spans the whole video and every animation runs from the first
  frame to the last. Features that need cuts or time ranges belong in separate
  single-shot projects, not in this tool.
- **State changes go through `overlay.state`.** That code runs in both the
  worker and the host, and the host's replay depends on it being
  deterministic.
- **Changing what scripts can do:** update `overlay.api` (the command table and
  the assistant's reference), `docs/DSL.md`, and the tests in
  `test/overlay/dsl_test.cljs`. Anything that widens the sandbox (new SCI
  namespaces, interop, globals) needs a note in the pull request and a test.
- **Changing what the assistant sees or does:** keep `overlay.host.chat`'s
  system prompt, tools and the selftest in `overlay.host.selftest` in step.
- **Release builds have no warnings.** Hint JS values with `^js` where shadow-cljs
  can't infer their type.

## License

By contributing, you agree that your contributions are licensed under the
Eclipse Public License 2.0, the license of this project (see `LICENSE`).
