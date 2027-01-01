# Third-party notices

The release build (`public/js/main.js`, `shared.js` and `worker.js`) bundles the
following software, unmodified, compiled by the ClojureScript and Google Closure
compilers. Each part stays under its own license. The source code for each is
available at the location given.

| Component | Version | License | Source |
|---|---|---|---|
| ClojureScript | 1.12 | EPL-1.0 | https://github.com/clojure/clojurescript |
| Google Closure Library | (via ClojureScript) | Apache-2.0 | https://github.com/google/closure-library |
| SCI (Small Clojure Interpreter) | 0.15.60 | EPL-1.0 | https://github.com/babashka/sci |
| edamame | 1.6.44 | EPL-1.0 | https://github.com/borkdude/edamame |
| tools.reader | 1.6.0 | EPL-1.0 | https://github.com/clojure/tools.reader |
| sci.impl.types | 0.0.3 | EPL-1.0 | https://github.com/babashka/sci.impl.types |
| Reagent | 2.0.1 | MIT | https://github.com/reagent-project/reagent |
| React, React DOM, scheduler | 19.3.1 / 0.28.0 | MIT | https://github.com/facebook/react |
| transit-cljs | 0.8.280 | Apache-2.0 | https://github.com/cognitect/transit-cljs |
| transit-js | 0.8.874 | Apache-2.0 | https://github.com/cognitect/transit-js |
| mediabunny | 1.66.8 | MPL-2.0 | https://github.com/Vanilagy/mediabunny |

mediabunny is used unmodified, under the Mozilla Public License 2.0. Its
source code is available from the repository above and from the npm package
`mediabunny@1.66.8`.

These are used only to build and test, and are not distributed with the app:
shadow-cljs (EPL-1.0), the Google Closure Compiler (Apache-2.0) and
puppeteer-core (Apache-2.0).

The full license texts are available at:

- EPL-1.0: https://www.eclipse.org/legal/epl-v10.html
- Apache-2.0: https://www.apache.org/licenses/LICENSE-2.0
- MIT: the `LICENSE` file of each project listed above
- MPL-2.0: https://www.mozilla.org/MPL/2.0/

The `e2e/run.mjs` test clip is generated at test time by ffmpeg's `testsrc2`
and `sine` sources. It is not part of the repository.
