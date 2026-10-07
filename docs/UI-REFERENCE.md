# Factory Desktop v0.191.0 UI reference

Read-only analysis of the extracted Electron app at `/tmp/factory-desktop-src/app`. Nothing was launched.

## Source files and conventions

| Short name | Path |
|---|---|
| CSS | `/tmp/factory-desktop-src/app/.vite/renderer/main_window/assets/index-CV7QR_pz.css` (170 KB, the only stylesheet) |
| Main JS | `/tmp/factory-desktop-src/app/.vite/renderer/main_window/assets/index-CghSWIKu.js` (17 MB renderer bundle, minified React 19.2.3) |
| Main process | `/tmp/factory-desktop-src/app/.vite/build/initLifecycle-DwjWHB1w.js` |
| package.json | `/tmp/factory-desktop-src/app/package.json` |

Every fact is tagged as **found in X** (read directly) or **inferred** (deduced from code shape, naming, or arithmetic). Numbers in `[brackets]` are character offsets into Main JS, so you can grep back to them.

Main styling facts:
- Most component styling lives in **styled-components** template literals inside Main JS. The CSS file holds the token variables plus a few `[data-*]` attribute-styled surfaces. There is no Tailwind (zero `--tw-` variables). Found in CSS and Main JS.
- There are two design systems side by side:
  - **Legacy tokens** (`--surface-*`, `--text-*`, `--tungsten-*` and others) are switched by `html[data-theme=dark]`.
  - **Core UI v2 tokens** (`--core-v2-*`) are switched by `[data-core-ui-v2-theme=light|dark]`.
  - v2 is gated by the feature flag `Un.CoreUiV2`. When it is on, the session view gets `data-session-detail-v2`.
  - Inside the v2 surfaces (`[data-new-session-composer-v2]`, `[data-session-detail-v2]`, `[data-mission-control-v2]`, `[data-mission-sidebar-v2]`, `[data-sw-factory-v2]`, `[data-command-palette-v2]`, `[data-onboarding-v2]`, `[data-windows-title-bar-v2]`, portals), the legacy variables are re-pointed at v2 values. Found in CSS (offset about 79570) and Main JS [13728606].
  - **Recommendation for the clone:** treat v2 as the current look.

## 1. Design tokens

### 1.1 Core UI v2 primitive palette (the source of truth)

Found in Main JS (`er={tungsten:{...},orange:{...},...}`). These are the hex values behind every `--core-v2-*` semantic token.

| Ramp | Steps |
|---|---|
| tungsten | 0 #ffffff, 10 #fdfcfb, 15 #fcfafa, 25 #faf8f7, 35 #f7f5f3, 50 #f4f1ef, 100 #e9e4e1, 200 #d2ccc7, 300 #b5ada7, 400 #998f89, 500 #80756f, 600 #6b615c, 700 #564e4a, 800 #463f3c, 875 #38322f, 900 #2e2926, 925 #26211f, 950 #1d1a18, 975 #151311, 980 #100e0d, 990 #0c0b0a, 995 #060505, 1000 #000000 |
| orange (accent) | 50 #fff3ed, 300 #ffa675, 500 #ff5a00, 600 #d94d00, 700 #b34000, 950 #210b00 |
| error | 50 #fff0ec, 200 #ffaa99, 400 #f0442e, 500 #d72d17, 600 #a91f10, 700 #741b12, 950 #170504 |
| warning | 50 #fff7e8, 200 #ffd48a, 400 #f7a828, 500 #ee9611, 700 #93570a, 950 #170d01 |
| success | 50 #f1f8ee, 200 #b9ddae, 400 #6fae5d, 500 #4f8f41, 600 #3b6f32, 700 #2f4a2b, 950 #0c150c |
| merged (PR) | 400 #a371f7, 500 #8250df |
| checkNeutral (PR) | 400 #58a6ff, 500 #0969da |

### 1.2 Core UI v2 semantic colors (light and dark)

Found in CSS (`:root,[data-core-ui-v2-theme=light]` and `[data-core-ui-v2-theme=dark],[data-core-ui-v2-portals=dark]`).

| Role | Token | Light | Dark |
|---|---|---|---|
| Background | `--core-v2-bg-page` | #ffffff | #060505 |
| Background | `--core-v2-bg-surface` | #fcfafa | #0c0b0a |
| Background | `--core-v2-bg-surface-inset` | #ffffff | #060505 |
| Background | `--core-v2-bg-surface-raised` | #faf8f7 | #100e0d |
| Background | `--core-v2-bg-hover` | #f4f1ef | #151311 |
| Background | `--core-v2-bg-selected` | #e9e4e1 | #26211f |
| Background | `--core-v2-bg-overlay` (menus, popovers) | #ffffff | #0c0b0a |
| Border | `--core-v2-border-outer` | #f4f1ef | #1d1a18 |
| Border | `--core-v2-border-inner` | #b5ada7 | #2e2926 |
| Border | `--core-v2-border-strong` | #998f89 | #564e4a |
| Border | `--core-v2-border-focus` | #ff5a00 | #ff5a00 |
| Text | `--core-v2-text-primary` | #1d1a18 | #fdfcfb |
| Text | `--core-v2-text-secondary` | #564e4a | #b5ada7 |
| Text | `--core-v2-text-tertiary` | #998f89 | #80756f |
| Text | `--core-v2-text-inverse` | #ffffff | #000000 |
| Text | `--core-v2-text-disabled` | #b5ada7 | #564e4a |
| Accent | `--core-v2-accent-fill` | #ff5a00 | #ff5a00 |
| Accent | `--core-v2-accent-fill-hover` | #d94d00 | #d94d00 |
| Accent | `--core-v2-accent-fill-active` | #b34000 | #b34000 |
| Accent | `--core-v2-accent-text` | #b34000 | #ffa675 |
| Accent | `--core-v2-accent-fg` (text on accent) | #000000 | #000000 |
| Accent | `--core-v2-accent-bg-dim` | #fff3ed | #210b00 |
| Button | `--core-v2-button-disabled-fg` / `-bg` | #80756f / #e9e4e1 | #80756f / #2e2926 |
| Button | `--core-v2-button-neutral-primary-bg-pressed` | #000000 | #80756f |
| Button | secondary bg default / hover / pressed | #fcfafa / #f4f1ef / #e9e4e1 | #0c0b0a / #1d1a18 / #2e2926 |
| Button | secondary border default / hover / pressed | #80756f / #000000 / #26211f | #6b615c / #80756f / #564e4a |
| Button | text fg default / hover / pressed | #564e4a / #1d1a18 / #1d1a18 | #d2ccc7 / #ffffff / #b5ada7 |
| Button | destructive fg; bg default / hover / pressed | #ffffff; #d72d17 / #a91f10 / #741b12 | same as light |
| Code | `--core-v2-code-bg` / `-border` / `-fg` / `-fg-muted` | #f7f5f3 / #f4f1ef / #1d1a18 / #998f89 | #151311 / #1d1a18 / #fdfcfb / #80756f |
| Input | bg / fg / placeholder / bg-disabled | #ffffff / #1d1a18 / #998f89 / #f4f1ef | #0c0b0a / #fdfcfb / #80756f / #1d1a18 |
| Input | border default / hover / focus / error / disabled | #d2ccc7 / #998f89 / #ff5a00 / #d72d17 / #e9e4e1 | #463f3c / #564e4a / #ff5a00 / #f0442e / #2e2926 |
| Switch | handle / handle-disabled | #ffffff / #ffffff | #000000 / #2e2926 |
| Switch | track-off / border / hover / pressed / disabled | #b5ada7 / #d2ccc7 / #998f89 / #80756f / #d2ccc7 | #998f89 / #998f89 / #80756f / #6b615c / #564e4a |
| Status | success fill / fg / bg-dim(=surface) / border | #4f8f41 / #3b6f32 / #f1f8ee / #b9ddae | #4f8f41 / #6fae5d / #0c150c / #2f4a2b |
| Status | warning fill / fg / bg-dim / border | #ee9611 / #93570a / #fff7e8 / #ffd48a | #ee9611 / #f7a828 / #170d01 / #93570a |
| Status | error fill / fg / bg-dim / border | #d72d17 / #a91f10 / #fff0ec / #ffaa99 | #d72d17 / #f0442e / #170504 / #741b12 |
| Status | info fill / fg / bg-dim / surface / border | #564e4a / #6b615c / #f7f5f3 / #fcfafa / #b5ada7 | #b5ada7 / #b5ada7 / #151311 / #100e0d / #38322f |
| PR | `--core-v2-pull-request-merged` / `-check-neutral` | #8250df / #0969da | #a371f7 / #58a6ff |
| Table | `--core-v2-table-header-label` | #564e4a | #b5ada7 |
| Shadow | `--core-v2-shadow-modal` | `0 8px 12px rgb(0 0 0 / 14%)` | `0 8px 12px rgb(0 0 0 / 50%)` |
| Shadow | `--core-v2-shadow-drag` | `0 2px 8px rgb(0 0 0 / 12%)` | `0 2px 8px rgb(0 0 0 / 45%)` |
| Scrim | `--core-v2-scrim-dialog` | `rgb(0 0 0 / 30%)` | `rgb(0 0 0 / 60%)` |

### 1.3 Legacy tokens (still used by many components; re-pointed to v2 inside v2 surfaces)

Found in CSS (`:root` and `[data-theme=dark]`).

| Token | Light | Dark |
|---|---|---|
| `--primary-1` / `-2` / `-10` | #f27b2f / #342f2d / #161413 | #d56a26 / #e4e2e1 / #ffa469 |
| `--text-default` / `-heading` | #000000 / #000000 | #f2f0f0 / #f2f0f0 |
| `--text-subheading` / `-muted` / `-label` | #736864 / #b3a9a4 / #1d1b1a | #a89895 / #b3a9a4 / #bfb7b3 |
| `--text-inverted` | #f2f0f0 | #000000 |
| `--text-success` / `-warning` / `-error` | #5b8e63 / #f0a330 / #e54048 | #5b8e63 / #e3992a / #d9363e |
| `--text-link` / `-highlight` | #157ac6 / #f27b2f | #50acf2 / #d56a26 |
| `--text-progress-active` / `-paused` / `-completed` | #ee6018 / #948781 / #a19f65 | same |
| `--surface-1..5` | #f2f0f0, #e4e2e1, #d8d4d2, #c8c5c2, #bfb7b3 | #161413, #1d1b1a, #282523, #342f2d, #403a37 |
| `--surface-inverted` | #161413 | #f2f0f0 |
| `--border-1..4` | #9b8e87, #59514d, #000000, #a89895 | #342f2d, #a89895, #f2f0f0, #4c4542 |
| `--icon-accent` | #bc4b00 | #ee6018 |
| `--sidebar-bg` / `-hover` / `-active` | #e4e2e1 / #d8d4d2 / #d8d4d2 | #1d1b1a / #282523 / #282523 |
| `--sidebar-text` / `-text-hover` / `-active-text` | #736864 / #1d1b1a / #000000 | #a89895 / #f2f0f0 / #f2f0f0 |
| `--sidebar-notification` | #ee6018 | #ee6018 |

Legacy named ramps (`:root` only; they are used by the terminal and some tool chrome):
- tungsten-1..20: #f2f0f0 #e4e2e1 #d8d4d2 #c8c5c2 #bfb7b3 #b3a9a4 #a89895 #9b8e87 #948781 #80756f #736864 #665c58 #59514d #4c4542 #403a37 #342f2d #282523 #1d1b1a #161413 #000000
- ruby-1..4: #c43037 #d9363e #e54048 #ff9494
- mica-1..7: #bc4b00 #ed4823 #ee6018 #d56a26 #f27b2f #ffa469 #ebb28c
- topaz-1..4: #b1761e #e3992a #f0a330 #a19f65
- jade-1..3: #4a7450 #5b8e63 #6fab78
- azurite-1..3: #157ac6 #378bc8 #50acf2
- amethyst-1: #9b59b6
- cyan-1: #00bcd4

Extra hard-coded legacy tool colors, found in Main JS [4210770]:
- `#EDEBEB`: light tool background
- `#1A1817`: dark tool background
- `#dc656a`: tool error

### 1.4 Typography

| Item | Value | Source |
|---|---|---|
| UI font | `"Geist", system-ui, sans-serif` (v2); legacy stack `"Geist", -apple-system, BlinkMacSystemFont, "Segoe UI", Roboto, "Helvetica Neue", Arial, sans-serif` | found in CSS |
| Mono font | `"Geist Mono", ui-monospace, monospace` (v2); legacy `"Geist Mono", "SF Mono", Monaco, Inconsolata, "Roboto Mono", Consolas, "Liberation Mono", Courier, monospace` | found in CSS |
| v2 font sizes | 10, 11, 12, 13, 14, 16, 18, 20, 24, 28, 56 px | found in CSS |
| v2 weights | light 300, regular 400, medium 500 (v2 never uses 600 or 700) | found in CSS |
| v2 line heights | display 1.1, heading 1.2, control 1.25, body 1.4, code 1.5 | found in CSS |
| v2 tracking | tight -0.01em (applied globally under `[data-core-ui-v2-theme]`) | found in CSS |
| v2 root text | 12px, regular, line-height 1.25, tracking -0.01em | found in CSS |
| Legacy root | 16px html, body letter-spacing -0.13px, html line-height 1.2, antialiased | found in CSS |
| Legacy sizes | 3xs .5rem, 2xs .625rem, xs .75rem, sm .8125rem, md .875rem, base 1rem, lg 1.125rem, xl 1.25rem, 2xl 1.5rem, 3xl 2.25rem | found in CSS |

v2 text variants (`re` enum), found in Main JS (`IAo`):

| Variant | Font | Size | Weight | Line height |
|---|---|---|---|---|
| body | sans | 20 | light 300 | 1.4 |
| caption | sans | 14 | 400 | 1.4 |
| code | mono | 14 | 400 | 1.4 |
| buttonLabel | sans | 12 | 400 | 1.25 |
| uiLabel | mono | 11 | 400 | 1.25 |
| section label (`v5t`) | mono | 11 | medium 500, UPPERCASE | 1.25 |

Text tones: accent = accent-text, error = error-fg, primary, secondary, success = success-fg, tertiary. Found in Main JS.

Legacy text variants (`Ae` component), found in Main JS:
- weight 400 unless noted
- subtitle-1/3 md; subtitle-2/4 xs
- body-1/3 sm (13px); body-2/4 xs (12px)
- button-1 md 600; button-2 xs 700
- label-1 xs 700; label-2 xs 400
- code xs mono
- display-1 3xl, display-2 2xl, display-3 xl

Chat-specific sizes, found in Main JS [6527318]:
- message body 13px; line height about 1.725 (`u7t*1.725`, about 22.4px)
- tool content 11px mono, line-height 1.55
- code font size: user-adjustable 10 to 13 px
- UI font size: user-adjustable 11 to 14 px; default UI 12, code 11 (`EDe`, `e1e`)

### 1.5 Spacing, radii, sizes

| Token | Values | Source |
|---|---|---|
| v2 space | 2, 4, 6, 8, 10, 12, 16, 20, 24 px | found in CSS |
| v2 radius | control 2px, surface 4px, full 9999px | found in CSS |
| v2 control height | xs 24, sm 28, md 32, lg 36, row 40, textarea 96 px | found in CSS |
| v2 icon size | xs 8, sm 12, md 16 px; brand icon xs 16, sm 20, md 24 px | found in CSS |
| v2 border width | 1px | found in CSS |
| v2 z-index | modal 1000, popover 1100 | found in CSS |
| Legacy spacing | none 0, xs 2, sm 4, md 8, lg 12, xl 16, 2xl 24, 3xl 32, 4xl 64 px | found in CSS |
| Legacy radius | none 0, xs 2, sm 4, md 12, lg 24, full 9999 px | found in CSS |
| Chat column | max-width 768px, horizontal padding 2xl (24px) | found in Main JS (`i6="768px"`, `hse()`) |
| Right side pane | min size 350px | found in Main JS [13728606] |
| Bottom tab bar | 34px tall (terminal tabs) | found in Main JS (`Tgt`) |

Design character (inferred from the tokens): flat, warm-gray neutrals; tiny radii (2px controls, 4px surfaces); hairline 1px borders; almost no shadows except menus and modals; one hot accent (#ff5a00).

### 1.6 Shadows

Found in CSS and Main JS:
- modal and menu: `--core-v2-shadow-modal` (table above)
- drag: `--core-v2-shadow-drag`
- legacy popovers: `0 2px 8px #0000001f, 0 0 0 1px #0000000d`
- coming-soon overlay: `inset 0 1px #ffffff08, 0 10px 28px #0000003d`

### 1.7 Motion

| Use | Value | Source |
|---|---|---|
| Default v2 transition | 100ms ease-out on background, border, color (`--core-v2-motion-duration: .1s`, `--core-v2-motion-easing: ease-out`) | found in CSS |
| Hover snap | many buttons use `transition: none` on hover (instant in, 100ms out) | found in Main JS |
| Sidebar rows | background and color 80ms ease-out | found in CSS |
| Tool card collapsible open | height 0 to content in 280ms `cubic-bezier(0.22, 1, 0.36, 1)`; children enter from `translateY(8px) scale(0.985) blur(2px)` with opacity 0 to 1 | found in Main JS [6528000] |
| Tool card collapsible close | 200ms, same curve, reverse | found in Main JS |
| Running-tool shimmer | text gradient sweep, `background-size: 400% 100%`, 2s linear infinite (2.8s variant elsewhere) | found in Main JS |
| Streaming placeholder | fade-in 200ms ease-out (`streaming-placeholder-fade-in`) | found in Main JS |
| Detail-row enter | from opacity 0, blur(1px), translateY(4px) | found in Main JS |
| Panel easing | `220ms cubic-bezier(0.16, 1, 0.3, 1)` (`RFe`) | found in Main JS |
| Dialog scrim | backdrop blur 3px; open 162ms ease-out, close 126ms ease-in | found in Main JS |
| Spinner | Braille frames `⠋⠙⠹⠸⠼⠴⠦⠧⠇⠏` at 80ms per frame | found in Main JS |
| Typing caret | `typewriter-blink` 1s infinite | found in CSS |
| Sidebar pan | `sidebar-pan-enter/exit-left/right` .3s ease-in-out | found in CSS |
| Command palette | `cmdk-fade-in` 100ms ease-out | found in CSS |
| Reduce motion | setting System/On/Off; when on, all durations become 0.01ms | found in Main JS |

CSS keyframe names: cmdk-fade-in, sf-chart-line-draw, sf-chart-point-in, sf-chart-scan, sf-gauge-shimmer, sf-value-caret-blink, sidebar-pan-enter-left, sidebar-pan-enter-right, sidebar-pan-exit-left, sidebar-pan-exit-right, software-factory-change-detail-enter, typewriter-blink, wiki-heading-highlight-v2, wiki-version-fold-out, wiki-version-fold-out-v2. Found in CSS.

### 1.8 Appearance customization (Settings, Appearance)

Found in Main JS (`wDe`, `Sl`, `Pm`, `l1`, `nm`, `Nk`). The user picks:
- a theme **preset**, then optional overrides for accent, background, foreground, user message bubble, and contrast (0 to 100)
- UI font, content font, and code font
- UI and code font sizes
- whether diff markers use color or `+`/`-` symbols
- reduce motion
- native macOS anti-aliasing

The preset overrides are written to `--core-v2-appearance-*` variables.

| Preset | Light accent / bg / fg / bubble | Dark accent / bg / fg / bubble | Mode limits |
|---|---|---|---|
| Factory | #ff5a00 / #ffffff / #181818 / #ececec | #ff5a00 / #121212 / #ffffff / #212121 | both |
| Midnight | #ff5a00 / #ffffff / #1d1a18 / #e4e2e1 | #ff5a00 / #060505 / #fdfcfb / #282523 | dark only |
| Studio | #007aff / #ffffff / #1d1d1f / #f2f2f7 | #0a84ff / #1c1c1e / #f5f5f7 / #2c2c2e | both |
| Obsidian | (Midnight light) | #a3a3a3 / #0b0b0b / #d4d4d4 / #171717 | dark only |
| OLED | (Midnight light) | #ffffff / #000000 / #f2f2f2 / #141414 | dark only |
| Paper | #1f1f1f / #fbfaf7 / #2b2a27 / #efede7 | (Midnight dark) | light only |
| GitHub | #0969da / #ffffff / #1f2328 / #eaeef2 | #1f6feb / #0d1117 / #e6edf3 / #21262d | both |
| Atom One | #4078f2 / #fafafa / #383a42 / #e5e5e6 | #61afef / #282c34 / #abb2bf / #333842 | both |
| Catppuccin | #8839ef / #eff1f5 / #4c4f69 / #dce0e8 | #cba6f7 / #1e1e2e / #cdd6f4 / #313244 | both |
| Dracula | (Midnight light) | #bd93f9 / #282a36 / #f8f8f2 / #343746 | dark only |
| Tokyo Night | (Midnight light) | #7aa2f7 / #1a1b26 / #c0caf5 / #292e42 | dark only |
| Ayu | #fa8d3e / #fcfcfc / #5c6166 / #e7e9ea | (Midnight dark) | light only |
| Gruvbox | #af3a03 / #fbf1c7 / #3c3836 / #ebdbb2 | (Midnight dark) | light only |
| Nord | #5e81ac / #eceff4 / #2e3440 / #d8dee9 | #88c0d0 / #2e3440 / #eceff4 / #3b4252 | both |
| Solarized | #268bd2 / #fdf6e3 / #586e75 / #f2ebd6 | #268bd2 / #002b36 / #93a1a1 / #073642 | both |
| Eleezzá | #d7827e / #fffaf3 / #575279 / #f0e5e5 | #ebbcba / #191724 / #e0def4 / #26233a | both |
| Blush | #e0567f / #fff7f9 / #3d2a33 / #fbe4ea | #ff8fb1 / #1f1519 / #f5e6eb / #33242a | both |
| Lavender | #7c5cff / #f8f6ff / #2e2a45 / #ebe5ff | #a996ff / #17152a / #e8e4ff / #26223f | both |
| Matcha | #6b8f4e / #f6f8f1 / #2f3a2a / #e3ead6 | #9cc27a / #161a14 / #e2e8d8 / #242b20 | both |
| Sorbet | #ff7a59 / #fff8f2 / #3a2c24 / #ffe8d9 | (Midnight dark) | light only |
| Synthwave '84 | (Midnight light) | #ff7edb / #262335 / #ffffff / #34294f | dark only |

Preset notes:
- Contrast default is 50 for Factory, Midnight, Studio, Obsidian, OLED, Paper and GitHub. It is 75 for all the others. Found in Main JS (`ZT=50`, `Y0=75`).
- Which preset is selected by default: not determined. Midnight matches the raw v2 tokens.

Other appearance options:
- Accent swatches: Default, Orange #ff5a00, Blue #2563eb, Teal #0d9488, Green #16a34a, Purple #7c3aed, Pink #db2777, Red #dc2626, Yellow #ca8a04, Graphite #71717a, White #ffffff.
- UI font options: Default, System, Rounded, Serif, Avenir Next, Cochin, Futura, Iowan Old Style, Lucida Grande, Optima, Tahoma. The content font list is the same plus "Same as UI".
- Code font options: Default, System, Andale Mono, Monaco.
- Text size presets: Small (90%), Default (100%), Medium (110%), Large (120%), Extra Large (130%).

## 2. Fonts and assets

### Fonts

Found in the assets dir and CSS `@font-face`.

| Family | Files | Notes |
|---|---|---|
| Geist | Geist-Regular (400), Geist-Medium (500), Geist-SemiBold (600), Geist-Bold (700), Geist-Light, Geist-Italic_wght_ (variable italic), Geist_wght_ (variable) | woff2 only |
| Geist Mono | GeistMono-Regular (400) | woff2 only; only one weight ships |
| KaTeX_* | AMS, Caligraphic, Fraktur, Main, Math, SansSerif, Script, Size1-4, Typewriter (ttf, woff, woff2) | math rendering in markdown |

For Android, bundle Geist (300 to 600) and Geist Mono 400. Both are OFL licensed from Vercel (inferred).

### Images

Found via `file` and Main JS references.

| File | Size | Purpose |
|---|---|---|
| apollo-8hujjDW-.png | 256x256 RGBA | Apollo.io connector logo (`connector:apollo`) |
| clay-WkkUEH_I.png | 128x128 RGBA | Clay connector logo (`connector:clay`) |
| jira-assign-AocPx2ag.png | 607x475 | Remote delegation setup illustration: assigning a Jira issue to Droid |
| jira-mention-D0eYIUHF.png | 457x281 | Jira @droid mention illustration |
| linear-assign-CXL3CTPK.png | 452x295 | Linear assign illustration |
| linear-mention-CKNXe_eQ.png | 666x302 | Linear mention illustration |
| slack-mention-Bw5UA4Bc.png | 737x297 | Slack @droid mention illustration |
| teams-delegation-CFKuwkvz.png | 1850x364 | Microsoft Teams delegation illustration |

Many other connector logos are inline SVG or base64 inside Main JS. A tray icon `assets/tray-icon.png` and `factory-icon.png` are referenced by the main process from outside the asar (found in Main process).

### Sounds

Found in Main JS (`xz`, `pdd`) and via the `wave` module.

| File | Length | Purpose |
|---|---|---|
| fx-ok01-B4cy17uX.wav | 0.26 s, mono 44.1 kHz | "Soft chime (default)". Default **completion sound**, played when a session goes from working to idle. |
| fx-ack01-BXq4PvVn.wav | 1.0 s, stereo 44.1 kHz | "Acknowledge tone". Default **awaiting-input sound**, played on `waiting_for_tool_confirmation`. |

Sound settings:
- Choices per slot: Off, Bell (a synthesized 880 Hz sine wave), Soft chime, Acknowledge tone, Custom… (user file, 25 MB cap).
- Focus mode: "Always play", "Only when window is focused", "Only when window is unfocused".
- Subagent sounds: "Silent for subagents", "Soft chime for subagents", "Same as parent session".

## 3. Information architecture

### 3.1 Routes

Found in Main JS (`Ut={...}` [11320653]). The router is TanStack Router (found via Sentry `tanstack_router` integration in Main JS).

| Path | Screen |
|---|---|
| `/` | Home, redirects into the app |
| `/login`, `/logout`, `/callback`, `/welcome`, `/welcome/finish`, `/welcome/desktop-callback` | Auth and onboarding |
| `/new`, `/sessions/new` | New session composer |
| `/sessions/$sessionId` | Session detail (the chat) |
| `/sessions`, `/sessions/all` | All sessions table |
| `/missions`, `/missions/$id` | Mission Control and mission detail |
| `/inbox` | Inbox (questions and permission requests across sessions) |
| `/automations`, `/automations/templates`, `/automations/new`, `/automations/$id` | Automations |
| `/software-factory`, `/software-factory/$stage` | Software Factory (Beta): workstreams, signals, changes, goals |
| `/review` | Review (PR review) |
| `/customize` | Customize (skills, plugins, MCP, custom droids) |
| `/wiki`, `/academy`, `/droids`, `/evaluations/*`, `/analytics/*`, `/analytics2` | Secondary tools |
| `/settings/*` | Settings (see 3.4) |
| `/health`, `/debug`, `/close`, `/open-desktop`, `/open-vscode`, `/voucher` | Utility |

### 3.2 Main sidebar (left)

Found in Main JS [11097621 to 11101901, 10860475].
- Section header **Sessions**, with a "New session" (+) icon button whose tooltip is "New session".
- Links: **Inbox**, **New Session**, **All Sessions**, **Mission Control**, **Software Factory** with a **Beta** chip, **Automations**, **Customize**, **Review**.
- A session list follows. Each row shows the title and a status.
  - Statuses (`HS`): Working, Waiting for you, Unread, Idle.
  - Age buckets: "Last 24 hours", "1–3 days ago", "3–7 days ago", "7–30 days ago", "Over 30 days ago".
  - Session types with icons: Interactive (message-square), Mission Orchestrators (target), Mission Agents (users), Workstream (factory), Evaluations (flask-conical), Exec (terminal), Automations (workflow), Subagents (bot).
  - All-sessions filters: Type, Project, Mission, Machine, Activity, Status, Artifacts.
- The user menu ("Open user menu") contains: Settings, Analytics, Analytics (Legacy), Wiki, Academy, Switch organization, Active organization, Support, Feature Flags.
- Sidebar toggle labels: "Open sidebar", and icons `panel-left-open` / `panel-left-close`.
- An orange dot (`--sidebar-notification`) marks unread or waiting sessions (inferred from the token name).

### 3.3 Session detail layout

Found in Main JS.
- **Header**:
  - Title, with "Generating title..." shown while the title is being generated.
  - "Session menu" with: Share, Rename, Archive, Force Reboot, Copy Working Directory, Copy Session ID, Copy Session Link, Copy as Markdown.
  - "Session details" opens a dialog with: Session ID, Previous Session, Repository, Workspace, Directory, Machine, Cloud Sync, Computer Name, Daemon Version, "Update available", Usage in Factory Standard Credits, Status.
  - An "Open Changes" button.
- **Read-only banners**:
  - "This session is cloud-synced but not available on your local machine. You can view messages but cannot interact with it."
  - "This session is archived. You are viewing it in read-only mode." with an **Unarchive** action.
- **Center**: the message list (max width 768px), then the composer pinned at the bottom.
- **Right pane tabs** (resizable, min 350px): Browser, Side chat, File preview, Files, Agents, Plan, Changes, Terminal. Found in Main JS [12974184].
- **Archive while running** dialog: title "Session is still running", buttons "Stop and archive" and "Cancel".

### 3.4 Settings sections

Found in Main JS (settings search index `vUt`, nav `nf.*`).

| Page | Sections and items |
|---|---|
| General | Your Account (Name, Email); Your Organization; Airgap Mode; Code Providers; Your Apps; Preferences (Theme, Role, Text size, Hide todo list, Disable dynamic loading statuses, Auto-open file previews, Keep droid running when screen is off); Keyboard Shortcuts (Toggle spec mode, Cycle reasoning level, Open model selector, Cycle autonomy level, Voice dictation); Session Diff Sidebar (Default view Unified/Split, Wrap long lines); Cloud Sync; Auto Model (Show Auto Model pick); Notifications (Notify when Droid finishes work, Notify when Droid needs input); Email Notifications; Sounds (Notification volume, Completion sound, Awaiting-input sound, Focus mode, Subagent sounds); Personalize; Danger Zone (Close Organization) |
| Appearance | Appearance (mode); Theme (Preset, Accent, Background, Foreground, User message bubble, Contrast); Text (UI font, Content font, Code font, UI font size, Code font size, Use native macOS font anti-aliasing); Code Diffs (Default view, Wrap long lines, Diff markers); Interaction (Reduce motion) |
| API Keys | API Keys, Service Accounts |
| Secrets | Personal and organization secrets |
| Connectors | All integrations, MCP servers |
| Session Management | Session retention, Delete sessions |
| Cloud Templates | Cloud Machine Templates |
| Droid Computers | This Computer, Managed Computers |
| Templates | Templates |
| Session Defaults | Preference sync; General (Default model, Default reasoning level, Default interaction mode, Default autonomy level, Default image model, Enable 1hr Anthropic caching); Spec Mode (model, reasoning, Spec save directory); Compaction (token limit, model, threshold compaction); Subagent Task Models; Delegations |
| Missions | Orchestrator, Worker and Validator models; Skip scrutiny; Skip user testing; Remote delegation; Orchestrator compaction budget |
| Custom Models, Worktrees, Usage, Commitment Usage, Support | Self-explanatory (Worktrees: directory, ephemeral limit, setup profiles, managed worktrees) |
| Org/admin | Organization, Members, Enterprise Controls (large policy list), Remote Delegations, OpenCompute, Audit Log, Directory, Organizations, Billing, Credits, Security & Identity |

The settings search placeholder is "Search settings". Found in Main JS.

### 3.5 New session screen

Found in Main JS [14465000 to 14530000].
- Composer placeholder: "What would you like to work on?". In workstream mode it is "Describe the goal this workstream should own".
- Environment picker:
  - Options: "Local", "Droid Computers", "Templates", "Organization default". Placeholder "Select a computer or template".
  - Empty state: "No Droid Computers are available. You can also open Droid Computers", with "Create a Droid Computer" and "Manage templates".
- Branch controls:
  - "On session start": Pull from origin / Stay on local.
  - "Create a branch copy" / "Use existing branch", "Include origin branches", "Local branches only", "Create branch" (placeholder `new-branch-name`).
  - Note: "The branch is created in the new worktree when the session starts. Your current checkout stays on its branch."
- Loading state: "Initializing Session".
- Errors: "Remote session limit reached.", "Session Limit Reached" with "Try Again", "Template provisioning failed".

## 4. Session and chat components

### 4.1 Messages

- **User message**: a bubble that spans slightly wider than the column (negative margin of spacing-lg, 12px). Found in Main JS [6527900].
  - Background: the `--core-v2-appearance-user-message-bubble` override if set. Otherwise surface-2 (#e4e2e1) in light and tungsten-17 (#282523) in dark.
  - Border: 1px; mixed 8 to 12% foreground into the bubble color.
  - Text: tungsten-20 in light, tungsten-3 in dark.
  - Hover actions: "Copy message", and "Rewind conversation to this message" (calls `daemon.get_rewind_info` and `daemon.execute_rewind`).
- **Assistant text**: plain markdown, no bubble.
  - Markdown is rendered with remark/rehype, with KaTeX math, Mermaid diagrams (expand and close controls), and shiki code blocks.
  - Message font 13px. Found in Main JS.
- **Streaming**: `assistant_text_delta` appends text; a placeholder fades in over 200ms. Found in Main JS.
- **Steering and queued messages** (sent while Droid works): label "Steering messages" / "Queued messages".
  - Actions: "Send now", "Remove from queue", "Edit message", "Clear all pending messages" / "Clear all".
  - Error: "Queued message cannot be edited".
  - Found in Main JS [8116092].
- **Interrupted**: "Interrupted", "Interrupted by user", rendered as `⎿ Interrupted`. Found in Main JS.

### 4.2 Thinking block

Found in Main JS [6592602, 8199323].
- A collapsible row with a caret.
- While streaming, the label is "Thinking" with a shimmer. A random phrase from a list of 92 can replace it, for example "Following a thread here...", "Something's taking shape...", "Reticulating the splines...". This can be turned off via "Disable dynamic loading statuses".
- When done, the label is "Thought for {duration}", rendered as "Thought " plus a muted span "for 12s". It falls back to "Thought" if no duration is known.
- Redacted thinking shows "Thinking content redacted by provider".
- Consecutive thinking chunks are merged.

### 4.3 Tool calls

The registry `X_i` (v2) and `tqs` (v3) maps tool name to a renderer with `getDisplayName`, `getHeaderLabel`, `renderResult` and `renderDetailedView`. Found in Main JS [7486552].

Display names (`JRe`), found in Main JS [2986776]:

| Tool | Display name | Header verb / label pattern | Icon (lucide name) |
|---|---|---|---|
| Execute | Execute | command text (shell wrapper `bash -c` stripped) | terminal |
| Read | Read | `file, offset: N, limit: M`; result "N lines read" | book-open |
| Edit / MultiEdit | Edit / Multi Edit | `(path)`; renders a diff card with +adds/-dels | edit-3 / file-diff |
| Create | Create | `(path)`; diff card in create variant | file-plus |
| ApplyPatch | Apply Patch | multi-file diff cards | file-diff |
| Grep | Grep | "Grepped for" `"pattern" in dir, glob: x, content mode` | search |
| Glob | Glob | "Searched files for" `patterns in dir, excluding ...`; result "Found N files matching x" | search |
| LS | LS | "Listed content of" `dir, ignoring a, b` ; "N items listed" | list-tree |
| TodoWrite | Plan | "Updated: N total (a pending, b in progress, c completed)" | list |
| WebSearch | Web Search | "Searched the web for" `"query"`; "Found N results." / "Found 0 results." / "Search completed." / "Search failed: …" | globe |
| FetchUrl | Web Fetch | `("url")`; "Failed to fetch URL: …" | link |
| AskUser | Ask User | questionnaire (see 4.6) | help-circle |
| ExitSpecMode | Propose Specification | spec review card (see 4.7) | (inferred: none listed) |
| Task | Task | subagent card, "Subagent Output", "Stop {Subagent}:" | bot |
| Skill | (skill) | "Skill activated" / "Loaded skill:" `"name"` | wrench |
| GenerateImage, GenerateDroid, ProposeMission, StartMissionRun, Create/Edit/Run/DeleteAutomation, ConnectApp ("Connect App", "Searched connected apps"), WaitForScript ("Wait for Script") | as named | specialized cards | |
| MCP tools | `Server Name / Tool Name` (title-cased from snake/camel) | | connector logo |

Icon map found in Main JS (`Ffi`). Display names and patterns found in Main JS [6868314 to 7391669].

Tool row geometry (v3), found in Main JS [6488947, 6529500]:
- Row min-height 34px (28px when nested or dense; 48px with a subtitle).
- Padding 3px 6px, gap 6px, radius 4px.
- `font-variant-numeric: tabular-nums` so live line counts do not jitter.
- An expanded card bleeds 6px past the column on each side.
- The detailed content area has a max height of about 300px.

Tool color variables:

| Variable | Value |
|---|---|
| `--v2-tool-accent-fg` | accent-fill |
| `--v2-tool-hover-background` | bg-hover |
| `--v2-tool-content-background` | bg-surface |
| `--v2-tool-content-border` | border-inner |
| `--v2-tool-action-fg` (verb) | text-secondary |
| `--v2-tool-details-fg` (args) | text-tertiary |
| `--v2-tool-success-fg` | success-fg |
| `--v2-tool-error-fg` | error-fg |

Tool states (`Tl`): streaming, pending, executing, completed, error. Result placeholders:
- "Waiting for command output..."
- "Output will appear here once you approve"
- "Running…"
- "Tool call failed"
- "No output"
- "Waiting for response..."
- cancelled strings: "Tool execution cancelled by user" (shown greyed, tungsten-8, or tungsten-10 in dark)

Found in Main JS.

Execute output:
- an "Expand command output" toggle and "Copy contents"
- "Time elapsed" timer
- "User Bash Command" label for user `!` commands

Found in Main JS [7443287 to 7466063, 7546803].

Grouping:
- Consecutive read and search tools (Read, Grep, Glob, LS) collapse into one summary row: "Explored N file(s)" if all are Read, otherwise "Explored N search(es)".
- Connector calls group separately.
- TodoWrite and "planning" are pulled out of the transcript and shown in the composer todo widget.

Found in Main JS [7523885, 8215359].

Live activity strip: while working, a compact row shows a `chevron-right` accent icon, the shimmering tool name, and a muted preview. It can expand into the recent-activity list. Found in Main JS [7621000].

### 4.4 Diffs

- Library: **@pierre/diffs** (with **@pierre/trees** for file trees), highlighted by **shiki**. Themes `pierre-light` / `pierre-dark`; also Soft, Vibrant, Protanopia & Deuteranopia, and Tritanopia variants. Found in Main JS.
- Metrics: line height 11px times 1.55 (about 17px) in chat cards, 20px in the full diff view. Hunk separator 32px, diff header 44px in the full view. Found in Main JS.
- Edit card: file path, `+N -M`, and actions open file / open in default app / reveal / download / preview. Found in Main JS (`jj` props).
- v2 diff row backgrounds (`color-mix` in srgb; the hex values are my arithmetic, so treat them as approximate):

| Theme | Addition | Deletion |
|---|---|---|
| Light | surface-inset 78% + success-fill 22% ≈ #d8e6d5 | surface-inset 78% + error-fill 22% ≈ #f6d1cc |
| Dark | surface-inset 84% + success-fill 16% ≈ #121b0f | surface-inset 84% + error-fill 16% ≈ #270b08 |

- **Changes** pane:
  - Unified and Split views; "Search diff" with previous/next match and close; "No diff available".
  - Review comments: "Leave a review comment...", Outdated/Resolved badges.
  - Git action menu ("Select Git action"): Commit, Commit and push, Push, plus PR creation.
  - Progress copy: "Committing changes", "Committing and pushing changes", "Pushing changes", "Creating pull request", "Creating draft pull request", "Creating stacked (draft) pull request".
  - Disabled reasons: "Droid is currently running", "No changes to commit", "No changes to push", "This session cannot change the repository".
  - Git actions are sent to the agent as a `<factory-git-action>` message rather than run directly. This is inferred from the tag constant in Main JS; the daemon also exposes `git_commit`, `git_push` and `create_pr`.
  - After a PR exists: "View PR", "Open PR on GitHub".

### 4.5 Permission prompts

- Request: `daemon.receive_permission_request`; response via `daemon.request_permission`. The **option labels come from the daemon request** (`options: [{label, value}]`). The renderer validates the chosen value against them. Found in Main JS [3054502].
- Option values (`Ab`): proceed_once, proceed_always, proceed_always_file, proceed_auto_run, proceed_auto_run_low, proceed_auto_run_medium, proceed_auto_run_high, proceed_new_session (and _low, _medium, _high), proceed_edit, proceed_always_tools, proceed_always_server, proceed_report_false_positive, cancel. Found in Main JS [2102427].
- Confirmation types (`L0`): edit, exec, create, ask_user, exit_spec_mode, recommend_mission, propose_mission, start_mission_run, apply_patch, mcp_tool, sandbox_violation, droid_shield_violation, script. Found in Main JS.
- The prompt shows:
  - an Execute risk badge: "Low Risk", "Medium Risk", "High Risk"
  - a "Risk reason" (`riskLevelReason`) with a Show/Hide toggle
  - "Droid-Shield details" for secret-scan violations
  - number keys 1..N choose an option; Esc cancels

  Found in Main JS [7655458 to 7661465].
- "Don't ask again" checkbox label. Found in Main JS [7883670].
- Autonomy descriptions used in policy UIs: Off "Require approval for all actions", Low "Allow file edits and read-only commands", Medium "Allow reversible commands", High "Allow all commands". Found in Main JS (`Mld`).

### 4.6 AskUser questionnaire

Found in Main JS [7891965 to 7894610].
- Multi-question pager. Each option row shows a number badge and the option text. Number keys select; arrow and hover set the active row.
- Multi-select shows "Select all that apply" and the error "Select at least one option".
- Free-text field: "Or type your own answer...".
- Buttons: "Cancel", "Submit".
- Abort dialog: title "Exit AskUser?", body "What would you like to do?", actions "Cancel (Stay)", "Abort Message", "Restart AskUser".
- When the session is disconnected: "You will be able to respond once the session reconnects." with a "Connect" button.

### 4.7 Spec mode plan approval

Found in Main JS [9979785].
- The spec renders as markdown, using a TipTap/ProseMirror viewer with an inline comment layer:
  - comment UI: "Add comment", "Leave a comment...", "Save comment (Enter)", "Cancel comment (Esc)", "Edit comment", "Delete comment"
  - formatting buttons: Bold, Italic, Inline code
- Approval bar (`spec-review-approval-bar`): a top border, page background, padding 16px 20px.
  - Spec mode: primary button **"Approve Spec"** with a chevron-up menu, plus **"Keep iterating"**. Approving offers an autonomy choice for implementation: "Auto (Off)", "Auto (Low)", "Auto (Medium)" (default), "Auto (High)", mapping to `proceed_once` / `proceed_auto_run_low|medium|high`. Confirm label "Proceed with Spec".
  - Mission mode: "Approve Mission", "Request changes", "Proceed with comments". Hint: "Add an inline comment to request changes".
- Status chips: "Spec needs approval", "Spec approved", "Spec not approved", "Specification awaiting approval".
- Rejection system text: "Plan not approved - remaining in Spec Mode. Provide feedback to refine the spec."

### 4.8 Todo list

- TodoWrite input is `todos[]` with fields `content`, `status` (pending, in_progress, completed), optional `id` and `priority`. Found in Main JS [3010001].
- Shown as a widget inside the chat composer (`todo-plan-scroll-container`, `todo-item`). It can be hidden with the "Hide todo list" preference ("Show or hide the todo list in the chat composer."). Found in Main JS.
- The current plan step title also labels assistant message groups. Inferred from `planStepTitle` in Main JS [4258261].

### 4.9 Composer

Found in Main JS [7599066 to 7671555, 7620373, 14513884].
- The editor is ProseMirror/TipTap. TipTap is present and the placeholder "Write something …" is a TipTap default (inferred).
- Tips rotate under the input: "Tip: Use @ to reference files", "Tip: Press Esc to interrupt", "Tip: Drag files to attach", "Tip: Use /help for commands", "Tip: Enable Auto mode for less confirmations".
- **Send** button: 24x24, `chevron-up` icon, primary submit variant. Tooltip "Send ⏎". When disabled the tooltip is the disabled reason or "Sending is disabled".
- **Stop** button: 24x24, radius 2px, tungsten-16 background (hover tungsten-15), with an 8x8 square inside (radius 1px). Tooltip "Cancel Esc". aria-label "Stop agent".
- **Attach**: "Attach a file..." (multi-file picker), drag and drop, paste. Errors: "Failed to read file", "Failed to upload file", "Failed to process file attachments". Attachment chips use "Attachment preview".
- **@ mentions**: files via `daemon.search_files` / `daemon.list_files`, plus resources and connectors. Empty states: "No files found", "No files or integrations found".
- **Slash commands**: list from `daemon.list_commands`; empty state "No commands found".
- **Skills** button: "Skills" with a count. "Search skills...", "Add to chat", "Model only", "No skills available".
- "Recent prompts" popover.
- **Model selector**:
  - Labels: "Search Models", "Filter models", "Hide legacy models", "No models available.", "Loading model".
  - Models are grouped with group labels.
  - "Auto Model" appears as an option. "Fast mode" toggle, with messages "Fast mode is only available in an active session" and "Fast mode is disabled by your organization's model policy".
  - Failure message: "Failed to switch model".

  Found in Main JS [4021702, 14465437].
- **Reasoning effort**:
  - Levels: None, Dynamic, Off, Minimal, Low, Medium, High, Extra High (`xhigh`), Max. The model supplies its supported subset.
  - Tooltip text: "Reasoning Level: {X}".
  - Display is a set of small bars filled up to the current level (inferred from `YTo` returning a boolean array, plus a bar component with `$active` / `$height`).
  - Found in Main JS.
- **Autonomy**:
  - Levels Off/Low/Medium/High. Interaction modes (`w0`): normal, spec, auto-low, auto-medium, auto-high.
  - The keyboard help dialog "Shortcuts & Modes" lists Modes (Spec "Research and plan only", Mission "Long-running multi-agent task") and Autonomy (Low "File edits and read-only commands", Medium "Adds reversible commands", High "Runs all commands").
- **Shortcuts dialog**:
  - Rows: Command palette (Cmd/Ctrl K, inferred from the "K" literal), Clear input (Cmd/Ctrl L, inferred), Stop generating (Esc), Toggle spec mode, Cycle reasoning level, Open model selector, Cycle autonomy level.
  - The last four are configurable in Settings. The exact default keys were not determined.
  - Voice dictation default: Ctrl+Shift+D.

  Found in Main JS [7635548 to 7646407].
- **Context and token usage**: a modal titled "CONTEXT USAGE" that shows:
  - the model display name
  - `{used}/{budget} tokens ({pct}) · compaction at {budget}`
  - a category breakdown
  - footnote "Token counts reflect raw LLM tokens and not Factory Standard Credits."
  - loading "Loading context breakdown...", error "Failed to load context breakdown."

  Data comes from `daemon.get_context_breakdown`, with live updates via the `session_token_usage_changed` notification. Found in Main JS [9244787].
- Working states (`Fn`): idle, thinking, streaming_assistant_message, waiting_for_tool_confirmation, executing_tool, compacting_conversation. Found in Main JS.

## 5. Other surfaces and libraries

| Surface | Implementation | Source |
|---|---|---|
| Terminal | **xterm.js** with Fit, Serialize and WebLinks addons. Options: Menlo/Monaco 12px, block cursor, blinking, 50,000 scrollback, transparency allowed. Tabs bar 34px high; "Create new terminal"; "(exited)" label. Daemon methods `daemon.create_terminal` / `terminal_create`, `write_terminal_data`, `resize_terminal`, `close_terminal`, `list_terminals`; notifications `terminal_data`, `terminal_exit`, `terminal_error`. | found in Main JS [9276841, 14295287] |
| Terminal colors, dark | bg #161413 (v2: replaced by `--core-v2-bg-page`), fg #f2f0f0, cursor #f2f0f0, selection #59514d, inactive selection #403a37; ANSI black #282523, red #d9363e, green #5b8e63, yellow #e3992a, blue #378bc8, magenta #d56a26, cyan #50acf2, white #f2f0f0; bright: black #59514d, red #e54048, green #6fab78, yellow #f0a330, blue #50acf2, magenta #f27b2f, cyan #50acf2, white #f2f0f0 | found in Main JS (`T7s`, `uSi`), hex resolved from CSS ramps |
| Terminal colors, light | bg #f2f0f0, fg #000000, selection #c8c5c2, inactive #d8d4d2; ANSI black #282523, red #c43037, green #4a7450, yellow #b1761e, blue #157ac6, magenta #bc4b00, cyan #157ac6, white #736864; bright: black #59514d, red #d9363e, green #5b8e63, yellow #e3992a, blue #378bc8, magenta #ee6018, cyan #378bc8, white #000000 | found in Main JS (`k7s`, `fSi`) |
| File browser and preview | @pierre/trees for the tree; shiki for highlighting (many grammar and theme chunks: github, vitesse, catppuccin, dracula, nord and others); "Open in default app", "Open in folder", "Save as...", "Change editor", "Open in VS Code". Files are written via `daemon.write_workspace_file_content`. **No Monaco and no CodeMirror** (only a "monaco" emoji and a font name match). | found in Main JS and chunk filenames |
| Document previews | pdfjs, docx-preview, exceljs/xlsx, pptxgen, html2pdf, pdfmake, plotly, mermaid, cytoscape, KaTeX | chunk filenames |
| In-app browser | Electron `<webview>` (`webviewTag: true`). Device presets: Custom, Laptop, iPad Air, iPhone 15 Pro, Samsung Galaxy S24 Ultra, iPhone SE. "Rotate dimensions", "Hide device toolbar", "Clear cookies", "Clear cache", localhost suggestions, "Send to session". | found in Main JS [8017031 to 8041241], Main process |
| Command palette | **cmdk**. Placeholder "Search sessions, pages, settings, and actions…"; tabs; session snippet results. | found in CSS and Main JS |
| UI primitives | **Radix UI** (Collapsible, Tooltip, Dropdown, ScrollArea, Dialog), **styled-components**, **jotai** state, Recharts charts, Sentry | found in Main JS |
| Icons | **lucide** icon names via an `Icon`/`xt` component (`name:"plus"`, size sm/md). A custom 16px-viewBox set with stroke width 1 adds glyphs such as PanelRight, Worktree and FolderWorktree. The full enum is `fe` (activity, archive, bot, check, chevron-*, circle-*, copy, file-diff, git-branch, git-pull-request*, list-filter, loader-circle, panel-left, plus, search, settings, sparkles, square-terminal, terminal, trash-2, triangle-alert, workflow, x and others). Brand icons for connectors (github, slack, linear, jira, notion, sentry, openai and others). | found in Main JS |
| MCP and connectors | "Connectors" ("Connect the apps Droid can act in, and manage the MCP servers you run yourself."), "Manage MCP servers", "Add MCP Server Manually", "Search MCP registry…", "View Tools", "Disabled by organization policy", "No MCP servers configured" | found in Main JS [8084738 to 8170065] |
| Plugins | "Plugins", "Search available plugins…", "Search installed plugins…", marketplace `owner/repo or https://github.com/owner/repo` | found in Main JS [9264616 to 9275708] |
| OS notifications | Electron `Notification` via IPC `notification:show`, using the tray icon. Titles "Droid finished" (body = session title) and "Droid needs input" (body "{title}", then an em dash character U+2014, then "waiting for your approval"). Clicking focuses the session. | found in Main JS [16985824], Main process |
| Window | 1200x800 default, `titleBarStyle: "hidden"`, custom traffic light position on macOS, title bar overlay on Windows and Linux, background = surface-1 for the current OS theme | found in Main process |
| App menu | New Session Cmd/Ctrl+N, New Window Cmd/Ctrl+Shift+N, Settings Cmd/Ctrl+,, Close Window Cmd/Ctrl+W, Zoom In/Out/Actual Size | found in Main process |
| Empty and error states | "No sessions yet" / "Start a session and it will show up here." with a "New session" button; "Retry"; "Reload Application", "Go Home", "Logout" on the crash screen; "404 Error" | found in Main JS |

## 6. Daemon JSON-RPC surface used by the renderer

Found in Main JS: 166 distinct `daemon.*` strings. There are also `droid.*` equivalents for the in-session protocol (`droid.initialize_session`, `droid.add_user_message`, `droid.get_context_stats`, `droid.list_tools` and others).

| Screen or feature | Methods |
|---|---|
| Session lifecycle | initialize_session, load_session, close_session, interrupt_session, kill_worker_session, fork_session, compact_session, rename_session, archive_session, unarchive_session, list_available_sessions, list_opened_sessions, search_sessions, get_session_messages, get_session_turn_outcome |
| Chat input | add_user_message, resolve_queued_user_message, list_commands, list_skills, set_skill_disabled, search_files, list_files, pull_url_to_cwd_file, push_cwd_file_to_url |
| Prompts | receive_permission_request then request_permission; receive_ask_user_request then ask_user; receive_pick_options_request then pick_options |
| Settings in session | update_session_settings, list_models, get_default_settings, update_session_defaults, list_custom_models, upsert_custom_model, delete_custom_model, get_user_preferences_state, apply_user_preferences, resolve_user_preferences |
| Context and rewind | get_context_breakdown, get_rewind_info, execute_rewind |
| Git and changes | get_git_diff, get_git_diff_file_contents, get_git_branch_divergence, list_git_branches, checkout_git_branch, git_commit, git_push, create_pr, resolve_pull_request_statuses, generate_semantic_diff, get_semantic_diff_cache, save_semantic_diff_cache, start_pull_request_layer_manifest_generation |
| Worktrees | list_managed_worktrees, cleanup_worktree, inspect_worktree_deletion, list_worktree_setup_profiles, save_worktree_setup_profile, delete_worktree_setup_profile; notifications worktree.branch_changed, worktree.removed |
| Files | get_workspace_file_content, write_workspace_file_content, change_working_directory, validate_working_directory, check_folder_trust, trust_folder |
| Terminal | create_terminal, terminal_create, write_terminal_data, resize_terminal, close_terminal, list_terminals; terminal_data, terminal_exit, terminal_error |
| MCP | list_mcp_servers, list_mcp_tools, list_mcp_registry, add_mcp_server, remove_mcp_server, toggle_mcp_server, toggle_mcp_tool, get_mcp_config, update_mcp_config, authenticate_mcp_server, submit_mcp_auth_code, submit_mcp_auth_error, cancel_mcp_auth, clear_mcp_auth, refresh_connector_tool_catalog |
| Plugins | list_available_plugins, list_installed_plugins, install_plugin, uninstall_plugin, update_plugin, set_plugin_enabled, list_marketplaces, add_marketplace, update_marketplace, remove_marketplace |
| Automations and crons | list_automations, create_automation, update_automation (and update_automation_model, update_automation_prompt, update_automation_schedule, update_automation_privacy), rename_automation, fork_automation, pause_automation, resume_automation, run_automation, dispatch_automation_run, delete_automation, get_automation_history, get_automation_visual, apply_automation_config, list_crons, create_cron, update_cron, delete_cron, hold_session_crons, resume_session_crons; cron.state_changed |
| Missions | inspect_mission_readiness, acknowledge_mission_readiness_warning, droid_spawn |
| Software Factory | sf.list_workstreams, sf.get_workstream, sf.create_workstream, sf.update_workstream, sf.delete_workstream, sf.list_signals, sf.list_changes, sf.list_activities, sf.list_events, sf.mark_events_read, sf.mark_events_unread, sf.resolve_activity_review, sf.hydrate_workstream_content, sf.publish_workstream_content |
| Machine and remote access | connection_status, relay_connect, relay.start, relay.stop, relay.get_status, relay.status_changed, install_ssh_key, get_proxy_token, rpc_request, rpc_dispatch |
| Account and app | authenticate, logout, trigger_update, idle_update, warmup_cache, submit_bug_report, receive_notification |
| Notifications from daemon | session_notification, session.optimistic_message, session.setup_step_progress, session.archive_state_changed |

`daemon.session_notification` payload types (`Bi` enum), found in Main JS:
- tool_result, tool_progress_update, tool_call
- create_message, error
- droid_working_state_changed, session_compacted, loop_state_changed, permission_resolved, settings_updated
- session_title_updated, session_working_directory_changed, child_session_available
- mcp_status_changed, mcp_auth_required, mcp_auth_completed
- assistant_text_delta, assistant_text_complete, assistant_message_retracted, structured_output
- thinking_text_delta, thinking_text_complete
- session_token_usage_changed, agent_turn_completed
- mission_state_changed, mission_features_changed, mission_progress_entry, mission_heartbeat, mission_worker_started, mission_worker_completed
- hook_execution_started, hook_execution_completed
- queued_messages_discarded, llm_retry, tool_execution_heartbeat, tool_execution_phase_changed

Turn outcome reasons (`SC`), found in Main JS: completed, cancelled, permission_rejected, error, process_exit, spec_handoff, structured_output_missing, structured_output_invalid, structured_output_schema_invalid, model_usage_exhausted, model_authentication_failed, model_request_rejected, model_provider_unreachable, model_provider_unavailable, model_rate_limited (truncated in the source read).

## 7. Not determined

- Which appearance preset is the default (Factory or Midnight). The raw v2 tokens equal Midnight.
- Exact default key bindings for Toggle spec mode, Cycle reasoning, Open model selector and Cycle autonomy. Only Esc, the "K"/"L" letters and Ctrl+Shift+D were seen.
- The exact composer container CSS (border, radius, padding) in v2. The send and stop buttons were extracted, but not the shell.
- A pixel-exact main sidebar width. No constant was found.
- The literal permission button labels. They are supplied at runtime by the daemon, not by the renderer.
- Hex values for `color-mix` diff backgrounds are hand-computed approximations.
