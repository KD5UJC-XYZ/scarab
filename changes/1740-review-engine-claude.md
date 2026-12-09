### Added (development process, #1740)

- `scripts/codex_review.py --engine claude` runs the independent review on Claude Sonnet (`claude-sonnet-5-5`) in Claude Code's restricted mode (reading, searching and the web; no commands, settings, instructions, memory or MCP servers), with the same stamp, chain and effort floors, and the PR policy accepts its stamp. For a change a Claude agent wrote, CONTRIBUTING.md sets the reviewer order: Codex, then Gemini, then Claude Sonnet, each only when those before it are unavailable.
