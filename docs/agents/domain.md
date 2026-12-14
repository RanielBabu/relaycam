# Domain Docs

How engineering skills should consume this repo's domain documentation.

## Before exploring, read these

- `GLOSSARY.md` at the repo root.
- `docs/adr/` for decisions that touch the area being explored.

If a file or directory does not exist, proceed silently. Do not flag its absence or suggest creating it upfront. `/domain-modeling` creates these files lazily when terms or decisions are resolved.

## File structure

This is a single-context repo:

- `/GLOSSARY.md`
- `/docs/adr/`

## Use the glossary's vocabulary

When your output names a domain concept, use the term as defined in `GLOSSARY.md`. If the concept is missing, reconsider whether the project needs it or note the gap for `/domain-modeling`.

## Flag ADR conflicts

If your output contradicts an existing ADR, surface the conflict explicitly instead of silently overriding it.
