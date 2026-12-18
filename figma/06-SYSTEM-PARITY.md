# 06 · System Parity & Governance — Figma ⇄ Code

This is the **senior-grade contract** that keeps the design system a single living
system instead of two drifting copies. Three sources of truth, one direction.

## Sources of truth

| Layer | Artifact | Role |
|---|---|---|
| **Tokens (Figma)** | `01-DESIGN-SYSTEM/tokens.json` | W3C design tokens — the *design* source of truth |
| **Tokens (code)** | `clients/web/src/styles/tokens.css` | CSS custom properties — the *code* source of truth, bound into Tailwind via `tailwind.config.js` |
| **Components** | Figma: `Haawks Tokens & Components` page (plugin output) · Code: `clients/web/src/components/ui/` | The two halves of the same component library |

**Direction:** tokens change in `tokens.json` → mirrored to `tokens.css` → both Figma
(variables) and code pick it up. Components change in Figma (the design) → implemented in
`components/ui/` (the code) → the gallery page `/design-system` is the acceptance check.

## Parity map (spec → Figma → code)

| Spec section | Figma (plugin output) | Code component | Notes |
|---|---|---|---|
| 03 §1 Button | `Button — 6 variants × 3 sizes` grid | `Button.tsx` (variants `primary/secondary/ghost/danger/success`, sizes `sm/md/lg`, `loading`, `icon`) | Figma shows a manual grid + tip to make a set; code is the canonical variant/size API |
| 03 §6 Badge | `Badge — 6 tones` row | `Badge.tsx` (tones `default/success/warning/danger/info/brand`, `mono`) + `roleTone()` | |
| 03 §2 Forms | `Inputs & Form Controls` | `Inputs.tsx`: `Input`, `Select`, `OtpInput`, `Toggle`, `PasswordInput` | field states: default / focus / error / disabled |
| 03 §3 Table | `Table — Audit Events` | `AuditTable.tsx` | maps to `tenant_common.audit_events`; mono hash copy-on-click; row → JSON drawer |
| 03 §4 Modal | `Modal (destructive)` | `Modal.tsx` + `ConfirmModal` (type-guard) | |
| 03 §5 Toast | `Toasts` | `Toast.tsx` (`ToastProvider` + `useToast`; error = sticky) | mounted in `main.tsx` |
| 04 banners | `Banners` | `Banner.tsx` | account states overlay the shell, never separate pages |
| 03 §7–§9 states | `Empty · Loading · Progress · Tabs` | `Display.tsx`: `EmptyState`, `Skeleton`, `Spinner`, `UploadProgress`, `Tabs` | |
| 04 error pages | (mockup SVGs) | `Display.tsx`: `ErrorPage` (403/404/500) | 403 shows the missing permission; 500 shows correlation ref |
| 04 alerts | (mockup SVGs) | `Common.tsx`: `Alert`, `SectionTitle` | |
| tokens | `Design Tokens (reference)` card | `DesignSystemPage.tsx` swatches read live from `tokens.css` at runtime | QA that the token wiring is correct |

## The gallery as acceptance test

`/design-system` (`src/features/design-system/DesignSystemPage.tsx`, reachable from the
shell nav as **Design System**) renders every component and every token in one scroll.
A designer or developer verifies a change by opening that route — if a swatch, variant,
or state looks wrong there, the fix is in `tokens.css` or `components/ui/`, and the
gallery is where the discrepancy shows up. This is the "complete system" in one view.

## Change process

1. **Token change** — edit `tokens.json` *and* `tokens.css` (identical names/values),
   re-run the Figma import (or Tokens Studio) to refresh variables. Never hardcode a hex
   in a component; use a token.
2. **New component / variant** — design it in Figma on the `Design` page, implement it in
   `components/ui/`, export it from `components/ui/index.ts`, add a live instance to
   `DesignSystemPage.tsx`. The gallery is part of the definition of "done".
3. **Per-firm theming** — a firm theme overrides only the `--color-brand-*` block
   (documented at the bottom of `tokens.css`). Semantic, neutral, type and motion
   tokens are fixed and must not drift between firms.
4. **Motion discipline** — security surfaces (audit lists, hash display, signature state)
   never animate; `index.css` disables all motion under `prefers-reduced-motion`.

## Known limitation (honest audit)

This Figma build's plugin **Variables API is not exposed** (`figma.variables` is empty),
so the import creates the visual token reference card but not live Figma *variables*.
The values are fully carried by the reference card + `tokens.json`/`tokens.css`, and
`tokens.json` remains the clean import path the moment a Variables-capable Figma (or
Tokens Studio) is available. Code is unaffected — it reads `tokens.css` directly.
