# Agent instructions

## Show visual changes

After implementing or fixing a UI change, inspect the running app and include a screenshot or recording in your final response. If blocked, explain why and what remains unverified. Keep secrets and personal data out of captures.

## Keep it simple

- Search for an existing helper or component before writing a new one.
- Test shared behaviour once, in `desktopTest`. Keep `androidTest` for behaviour that only Android has.
- Do not add production code that only tests use, or switches that are always on.
- Long-lived coroutine collectors must survive one failure.
- Clickable rows with visible text use `onClickLabel`, not `contentDescription`.

## Tests that pull requests skip

- Pull requests don't run the Android instrumentation tests or the Windows and macOS packages, which run after each push to `master`. Before a pull request is merged, run the Android tests it affects on a local emulator. If it changes native code, packaging or a pinned library for Windows or macOS, run everything on its branch once with `gh workflow run tests.yml --ref <branch>`.
- After merging, follow the Tests run on `master` that covers the merge (`gh run list --workflow tests.yml --event push`). A newer push replaces a waiting run, so if yours was cancelled, follow the newest one. Fix what the merge broke.

## Release notes

Write `.github/release-notes/<version>.md` in the commit that prepares a release. The release fails without it.

- Read the descriptions of all pull requests since the last release tag, not only their titles. Check commits without a pull request too.
- Describe what users notice, in plain words. Leave out refactoring, tests, CI and very small fixes.
- Start with `## New and improved`, then `## Fixes`, grouped under bold names such as **Playback**, **Library and playlists** or **Android**. Leave out empty sections and groups.
- Write one bullet per change and end it with its pull request, such as `(#302)`. Say when a change affects only one platform.
- F-Droid shows the notes as plain text, so use only the headings, bold group names and bullets described here, without links or other Markdown.
- Don't add a title, a list of all pull requests or a link to the full changelog. The workflow adds the title and the link.
