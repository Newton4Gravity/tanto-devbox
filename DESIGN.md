# DESIGN.md — Tanto (checkable rules only)

Instrument, not toy. Every screen answers: what's running, what's
blocked, what needs approval, what it cost.

## Tokens (dark-first, light supported)
- bg #0A0C0A, surface #121612, surface-muted #1A201A, border #263026
- text #E8F0E8, muted #9DB09D
- signal green #3DFF7A: ONLY live dots/cursor/status, never body text
  or large fills; filled accent #22C55E with black text
- flame red #FF3B30: destructive / approval-danger only
- amber #FFB020: waiting / approval-needed; info blue #4CC3FF

## Rules (CI/screenshot-QA checkable)
- Status is color + text, never color alone
- Approvals show exact tool + args + scope; destructive never green
- Touch targets >= 48dp, mono text >= 12sp, contrast >= 4.5:1
- Type scale 12/14/16/20/28, tabular numbers; mono for terminal/logs/
  hashes/metrics
- Cards 12dp radius, chips/buttons 8dp, 1dp hairlines, no heavy shadows
- Motion 150-250ms state-change only, reduced-motion respected,
  streaming never layout-jumps
- Lucide-style line icons, no emoji as UI icons
- No purple/pink AI gradients, no glassmorphism, no hero screens,
  no hidden state, no approval card without exact args
