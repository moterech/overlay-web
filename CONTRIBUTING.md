# Contributing

Thanks for your interest in overlay-web, a free, casual video editor for
one-take videos. Bug reports, ideas, documentation fixes and pull requests are
all welcome.

- **Found a bug?** Open an issue with what you did, what you expected and
  what happened. Include the browser and OS, and, if you can, the lines from
  the log bar at the bottom of the editor.
- **Have an idea?** Check the [roadmap](ROADMAP.md) first, then open an
  issue. Tell us what you are trying to make, not just the feature.
- **Security problem?** Don't open a public issue. See [SECURITY.md](SECURITY.md).

Good places to start are the "Next" items on the roadmap. Those are everyday
editing features that don't need scripts. For bigger changes, open an issue
first so we can agree on the approach. Larger features get a product requirements
document in [docs/prd](docs/prd/) before they are built.

## Scope: no timeline

The editor deliberately has no timeline and no frame-level timing.
- Every overlay spans the whole video.
- Every animation runs from the first frame to the last.
- Long text is paged automatically.

This keeps it casual and makes editing by conversation reliable. Proposals for
cuts, trimming, time ranges or multi-clip editing will be declined; see "Not
planned" in the roadmap. Features that make single-take editing easier are
very welcome.

## Setup

You need Node.js 20 or later and Java 17 or later (for shadow-cljs). The
end-to-end tests also need ffmpeg and Google Chrome or Chromium.

```sh
npm install
npm run build                    # once, to get out/server.js
npx shadow-cljs watch app        # live builds into public/js
node out/server.js --dev         # --dev relaxes the CSP for watch builds
```

[docs/ARCHITECTURE.md](docs/ARCHITECTURE.md) explains how the pieces fit.

## Before you open a pull request

```sh
npm test          # unit tests (Node)
npm run build     # release build: must finish with 0 warnings
npm run e2e       # headless Chrome (set CHROME=/path/to/chrome if needed)
```

- **State changes go through `overlay.state`.** That code runs in both the
  worker and the host, and the host's replay depends on it being
  deterministic.
- **Changing what scripts can do:** update all of these together:
  - `overlay.api` (the command table and the assistant's reference);
  - `docs/DSL.md`;
  - the tests in `test/overlay/dsl_test.cljs`.

  Anything that widens the sandbox (new SCI namespaces, interop, globals)
  needs a note in the pull request and a test.
- **Changing what the assistant sees or does:** keep `overlay.host.chat`'s
  system prompt and tools in step with the selftest in
  `overlay.host.selftest`. The selftest uses a fake Messages API, so tests
  never need a key.
- **Changing the UI:** update [docs/GUIDE.md](docs/GUIDE.md), and regenerate
  the screenshot with `npm run screenshot` if the window changes visibly.
- **Release builds have no warnings.** Hint JS values with `^js` where
  shadow-cljs can't infer their type.
- **User-facing text** is plain and short, and names no internal IDs.

## License

By contributing, you agree that your contributions are licensed under the
Eclipse Public License 2.0, the license of this project (see `LICENSE`).
