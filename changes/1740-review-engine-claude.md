### Added (development process, #1740)

- `scripts/codex_review.py --engine claude` runs the independent review on Claude Sonnet (`claude-sonnet-5-5`) with read-only tools, the same stamp, chain and effort floors, and the PR policy accepts its stamp. For a change a Claude agent wrote, CONTRIBUTING.md sets the reviewer order: Codex, then Gemini, then Claude Sonnet, each only when those before it are unavailable.
