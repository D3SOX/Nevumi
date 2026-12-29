# Agent instructions

## Show visual changes

After implementing or fixing a UI change, inspect the running app and include a screenshot or recording in your final response. If blocked, explain why and what remains unverified. Keep secrets and personal data out of captures.

## Keep it simple

- Search for an existing helper or component before writing a new one.
- Test shared behaviour once, in `desktopTest`. Keep `androidTest` for behaviour that only Android has.
- Do not add production code that only tests use, or switches that are always on.
- Long-lived coroutine collectors must survive one failure.
- Clickable rows with visible text use `onClickLabel`, not `contentDescription`.
