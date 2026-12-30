---
name: ui-redesign-audit
description: "Audit WildString Web and Android screens for layout shifts, redundant copy, inaccessible controls, inconsistent states and motion. Use the code-backed design system and the project’s risk-based checks."
---

# WildString UI review

Read the [design guide](../../../DESIGN.md), the applicable [topic](../../../DESIGN.md#专题索引) and the [acceptance levels](../../../AGENTS.md#3-验收分级). Resolve visual values through the [implementation index](../../../DESIGN.md#设计值从哪里读).

## Choose the scope

1. Reproduce the issue with synthetic data. Identify the user action, the object that should keep its place, and the state that may change. Find shared callers and old assertions with `git grep`.
2. For a redesigned flow, competing options or a cross-platform layout change, use a standalone HTML comparison with sample content. Align on the interaction before changing the application. Reuse an approved design when available.
3. Fix the shared cause at the narrowest useful boundary. Preserve permissions, playback state, drafts and return positions.

## Review

- **Components.** Use [Web primitives](../../../frontend/web/src/ui/) for controls, rows, tabs, menus, dialogs, drawers, feedback and empty states. Use the [Android design system](../../../frontend/android/app/src/main/java/com/wildstring/app/ui/designsystem/), themed Material controls and Navigation 3.
- **Hierarchy.** Keep the primary action clear. Remove duplicate titles, badges and instructions. Separate destructive actions from playback. Use tabular figures and stable cover placeholders.
- **Alignment.** Check control centers, baselines, wrapping, nested shapes, pointer targets, scrolling and the last item above the player. Try long names, missing data, large type and narrow windows.
- **Accessibility.** Verify names, selected and busy states, contrast, keyboard traversal and focus restoration. Follow the [accessibility floor](../../../DESIGN.md#无障碍底线) and distinguish [loading, empty, error and permission states](../../../DESIGN.md#边界状态).
- **Motion.** Verify menu origins, interruption, background anchors, final frames and reduced motion using [motion checks](../../../docs/design/motion.md). Check that playback ticks update only visible subscribers.

## Verify

Choose the highest applicable level from [AGENTS.md](../../../AGENTS.md#3-验收分级). Run checks relevant to each platform.

- **L1** — Run `make check-fast`, `make test-affected-desktop` and `make test-ui` or `make android-screenshots`. No routine manual screenshot pass is required.
- **L2** — Add `make audit-ui` with geometry assertions and Android Roborazzi comparisons where applicable. Review one or two key changed views or flagged differences. Exercise the affected actions and return path.
- **L3** — Include full CI, container delta checks and representative device tests. Keep the scheduled and release device gates separate from ordinary PR builds.

Report measured failures, fixes, tests and gaps. Investigate a mismatch before recording a new reference. Preserve the original assertion when a run fails for environmental reasons.
