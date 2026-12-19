# anDroid design spec (desktop port)

This file tracks the redesign that brings anDroid close to 1:1 with Factory Desktop 1.10, adapted for phones, tablets and foldables. It lists every designed screen, the rules that hold across them, and how far each one is built. Update the status column as work lands.

Related docs. `SPEC.md` is the behavior spec. `docs/UI-REFERENCE.md` is the desktop reference (routes, daemon methods, copy). `docs/STATE-MACHINES.md` covers connection and session state. `docs/PLAN.md` is the older roadmap.

## Sources

| Source | Where |
|---|---|
| Paper file "anDroid", page "Desktop port" | https://app.paper.design/file/01M7AGQARBJTGW95BEEN4F0ZKZ/p-2-0 |
| PNG exports of every artboard at 2x | `anDroid-ref/design/paper/` |
| Desktop captures (152 shots, 17 measure files) | `anDroid-ref/design/desktop-capture/`, index in `INVENTORY.md` |
| Desktop bundle (method names, copy) | `anDroid-ref/factory-desktop/.vite/` |
| Decision log | `anDroid-ref/trails/root/decisions.tsv`, topic `design-desktop-port` |

## Decisions

1. **Home is the New session screen.** The app opens on artboard A. The sidebar is a drawer on phones and a docked column on wide screens. The old Home list of machines and sessions moves into the drawer's Projects section.
2. **Workstreams ship on Android, marked Beta.** Desktop 1.10 lists workstreams over REST with `GET /api/sessions/v2?missionSessions=true&missionVersion=v2&includeChildSessions=true&lite=true`, keeping sessions tagged `mission-v2` with metadata kind `orchestrator`. Agent sessions link through `callingSessionId` and `missionId`. Mission computers are unlisted and need `includeUnlisted=true`. The `daemon.sf.*` table came from the older 0.195.0 desktop bundle, and the CLI daemon 1.15.0 has no handler for it. Source: `anDroid-ref/trails/redesign/r0-workstreams.md`.
3. **Settings gets a "This device" group.** It holds what only the phone has: notifications, the foreground service, haptics, and the debug log export. Account and Org groups mirror desktop.
4. **Panel breakpoints** (below). Chosen by us, since the desktop app has no answer here. Its side panel clips off screen under about 1000px wide (measured in the captures).
5. **"Sessions" is renamed "Projects"** in every sidebar. Workstreams sit above Projects on every sidebar size.

## Window sizes and panel layout

Width classes follow Material 3 window size classes. Widths are in dp of the app window, not the screen.

| Class | Width | Sidebar | Session panel (Changes, Files, Terminal, ...) |
|---|---|---|---|
| Compact | < 600 | Drawer, 332 wide, over a scrim | Full-screen route with a back arrow (R, S, T). Light panels open as bottom sheets (P, Q, U). |
| Medium | 600 to 839 | Drawer, 280 wide, over a scrim (Fold A) | Full-height overlay from the right, `min(460, 85% of width)`, over a scrim. Chat stays mounted underneath. |
| Expanded | 840 to 1199 | Docked, 260 to 300 wide (Fold B) | Side by side with chat. The sidebar auto-collapses while a panel is open and comes back when it closes. |
| Large | >= 1200 | Docked, 300 wide | Sidebar, chat and panel all visible (Tablet D). Chat keeps at least 480. Panel is 460 by default, resizable. |

Rules that apply at every size.

- The panel keeps its tab state (open tabs, scroll, terminal session) when the layout class changes, for example on rotation or unfolding.
- Tabletop posture (a horizontal fold, half open) splits at the hinge via `WindowInfoTracker` and `FoldingFeature` (`FoldPosture.kt`, provided through `LocalFoldPosture`). The top half shows chat or one panel, chosen by a Chat / Changes / Files / Terminal switch in `chat/TabletopChatLayout.kt` alongside a trailing session action menu button, while the docked sidebar steps aside during a session. The bottom half holds quick actions (Stop, Plan, Changes) and the composer (Fold C, Fold D).
- `WindowClass` in `Navigation.kt` holds the table above. It replaced the single `TWO_PANES_MIN_WIDTH = 840.dp` breakpoint and its 320 home pane. Each class also says where the session panel goes (`PanelPlacement`), and `chat/SessionPanel.kt` draws it. The panel is not resizable yet, so on Large it stays 460 unless the chat would drop under 480.

## Tokens

The Paper tokens match `ui/theme/FactoryColors.kt` (Midnight preset) value for value, for example page `#060505`, surface `#0C0B0A`, accent `#FF5A00` (checked against the source). No palette work is needed. Theme presets from `AppearancePresets.kt` keep working.

| Group | Tokens |
|---|---|
| Dark surfaces | page `#060505`, surface `#0C0B0A`, surface-raised `#100E0D`, hover `#151311`, selected `#26211F`, code `#151311` |
| Dark borders | outer `#1D1A18`, inner `#2E2926`, strong `#564E4A` |
| Dark text | primary `#FDFCFB`, secondary `#B5ADA7`, tertiary `#80756F` |
| Accent | accent `#FF5A00`, accent-text `#FFA675`, accent-dim `#210B00`, on-accent `#000000`, link `#50ACF2` |
| Status | success `#4F8F41` / text `#6FAE5D`, warning `#EE9611` / text `#F7A828`, error `#D72D17` / text `#F0442E` |
| Light | page `#FFFFFF`, surface `#FCFAFA`, hover `#F4F1EF`, selected `#E9E4E1`, border-inner `#B5ADA7`, text `#1D1A18` / `#564E4A` / `#998F89`, accent-text `#B34000`, success-text `#3B6F32`, warning-text `#93570A` |
| Type | Geist and Geist Mono. label 11, mono 12, caption 13, ui 14, body 15, title 18 |
| Spacing | 4, 8, 12, 16 |
| Radius | xs 2, sm 4. Cards and bubbles 6 to 8, sheets 12 on the top corners |

## Shared components

- **Rows.** Drawer and list rows are 40 tall, padding 10, icon 14 to 16, text 13 or 14. Section headers are 32 tall, Geist Mono 11 uppercase, tertiary, with an action icon on the right.
- **Beta chip.** Geist 10, 1px border-inner, radius 4, padding 0 5.
- **Sheets.** surface-raised, top radius 12, a 36x4 handle, content padding 12. They sit over a scrim.
- **Composer.** A glass card, 388 wide on phones. A 44-tall text area above a footer with plus, autonomy, model and effort, mic, and send. Placeholder "Type your message…" in sessions, "Describe a task or ask a question" on A, "Message the orchestrator…" in a workstream.
- **Transcript.** User bubble on the right in surface-raised with a border-inner outline and radius 8. Tool rows are 28 tall in mono 12. Assistant text is body 15/23. Code blocks use the code fill and a border-outer outline.
- **Panel tabs.** Pills 30 tall, the active one on selected. A trailing plus opens U.

## Screens

Status legend.

- **Built.** Behavior and look already match.
- **Restyle.** Behavior exists in the app. The look or placement changes.
- **New UI.** The daemon already has the methods. The app has no screen for it.
- **New.** Needs protocol work and UI, or the protocol support is not confirmed.

### Phone (412 x 915)

| ID | Artboard | Node | Status | Notes and code |
|---|---|---|---|---|
| A | New session (home) | T3-0 | Built | `chat/NewSessionScreen.kt` is the start screen: mark, "What should we work on?", composer, machine and folder chips. Send starts the session with the message as its first turn. The composer footer and the wallpaper art are still open. |
| B | Sidebar drawer | UV-0 | Built | `home/Sidebar.kt`, which replaced `home/HomeScreen.kt`. Nav rows New Session, Automations, Search, More (Mission Control, Inbox). Workstreams (Beta) above Projects, then Projects grouped by project, then the account footer. |
| C | Active session | YA-0 | Built | `chat/ChatScreen.kt`, `chat/TranscriptRows.kt`, `chat/Composer.kt`. Centered header with mono `project · branch` subtitle (tapping opens P) and horizontal overflow menu (Q); right-aligned rounded user bubble, compact 28dp mono tool rows with green done dot, bordered code blocks, bottom changes chip, and rounded composer card with effort text + 3-bar autonomy meter. |
| D | Approval (permission) | 1L1-0 | Built | `chat/Approvals.kt`. Bottom-docked card in the composer frame with orange status dot, "Waiting for your approval", `Approval X of Y` counter, risk-labeled tool rows, and 6dp rounded numbered option rows. |
| E | Question (AskUser) | 1N7-0 | Built | `chat/Approvals.kt`. Bottom-docked card with topic breadcrumb, question text, numbered answer rows including custom answer input, and divided Cancel / Submit action bar. |
| F | Model picker sheet | 1QZ-0 | Built | `chat/Composer.kt`. Search field (`Search Models`), Recent and All Models section headers, rounded model rows with mono multiplier and checkmark, and bottom Effort slider/selector wired to `setReasoningEffort`. |
| G | Autonomy sheet | 1SM-0 | Built | `chat/Composer.kt`. Rounded autonomy level rows with 3-bar orange meter, title, 1-line description, selected highlight and border, and orange checkmark. Learn more link omitted (no help URL wired). |
| H | Composer plus menu | 1YP-0 | Built | `chat/ComposerSettings.kt` (`ComposerMenuSheet`). Connectors (when MCP servers exist), Skills (when loaded), Spec Mode toggle switch, Add photos (`PickMultipleVisualMedia`), Add files (`OpenMultipleDocuments`), and Take a photo (`TakePicture`). |
| I | Machine and project sheet | 21A-0 | Built | `machines/MachineSheet.kt` (`MachineSheet`, `MachineCardRow`, `ProjectPickRow`, `MachineProjectPicker`) wired into `chat/NewSessionScreen.kt` with per-machine folder state (`rememberMachineFolder`), project search, and "+ Add new project" custom path entry. |
| J | Search | 25X-0 | Built | `sessions/SessionSearch.kt`, `home/AllSessionsScreen.kt`. Top search input with clear button and Cancel, horizontal scope tabs (All, Sessions, Pages, Settings, Actions), mono `SESSIONS (N MATCHES IN M SESSIONS)` header with filters button, orange substring highlights, and bottom Look back bar (7d, 30d, 90d, All). |
| K | Automations | 28F-0 | Built | `automations/AutomationsScreen.kt` and `automations/AutomationsUi.kt` over `AutomationsRepository` (`GET /api/v0/automations`, `/ci/scan`, `/ci/jobs`). Read-only Private/Shared tabs, search, trigger/status filter sheet, and detail bottom sheet with web/GitHub links. Create, edit, run, and pause controls are omitted until write endpoints exist. |
| L | Mission Control | 2A4-0 | Built | `missions/MissionsScreen.kt`, `missions/MissionUi.kt`, `missions/Missions.kt`. Scrollable Mission Control hero with New Mission CTA, inverted filter pills (All, Running, Paused, Completed), and divider-separated mission rows showing status badge, mono `cwd · machine`, segmented feature progress bar, and formatted timestamp (`d MMM, HH:mm`, with relative age fallback). |
| M | Mission detail | 2D2-0 | Built | `missions/MissionScreen.kt`, `missions/MissionUi.kt`. Compact header with mono `∴ MISSION {cwd}` overline and overflow settings button, 3-column metrics strip (TIME, PROGRESS, USAGE), status and Pause/Resume bar, underline tabs (Chat, Mission, Changes, Files, Workers), and unified Mission overview pane (Model roles with reasoning meter, Features checklist, mono-timestamped Progress Log). |
| N | Account menu sheet | 2GP-0 | Built | `home/AccountSheet.kt`: Settings, the machines with their actions, log export, diagnostics, and Log out with a confirm. Analytics, Wiki, Academy and Support are not built yet. |
| O | Session filters sheet | 2KJ-0 | Built | `home/AllSessionsScreen.kt` (`SessionFiltersSheet`). Bottom sheet with Clear filters, Last activity (look-back window + multi-select buckets), Project, Computer, Status, Group by (None, Project, Computer), and Sort by (Recent, Title). |
| P | Session panel sheet | 2RP-0 | Built | `chat/SessionMenu.kt` (`SessionDetails`). Title with rename pencil, mono `project · cwd` subtitle, Environment section (machine, Changes `+a -d >` opening R, branch, View context usage opening `ContextSheet`), and session facts. Subagents and Artifacts rows omitted (no session data source yet). |
| Q | Session menu sheet | 3CX-0 | Built | `chat/SessionMenu.kt` (`SessionMenu`). Grouped rows with divider: Rename, Fork, Archive, Open Machine Terminal | Copy Working Directory, Copy Session ID, Copy as Markdown, Session details. Share and Pin remain deferred (see Answered questions). |
| R | Changes panel | 2VB-0 | Built | `chat/changes/ChangesPane.kt` and `chat/diff/DiffView.kt` in `chat/SessionPanel.kt`. Branch row with accented git action split button, scope dropdown with `+a -d` stat, overflow menu (commit box toggle, refresh, collapse/expand all), file filter, and diff accordions with 2dp left accent bar, single line-number gutter, and 20-line "Show N more lines" expansion. |
| S | Files panel | 303-0 | Built | `chat/files/FilesPane.kt` in `chat/SessionPanel.kt`. Compact project folder header with settings visibility menu, rounded search box, 40dp tree rows with disclosure chevrons, file icons, and git marks, plus surface-filled mono viewer/editor bar keeping S12 wrapped-line and scroll-persistence guarantees. |
| T | Terminal panel | 34Q-0 | Built | `chat/terminal/TerminalPane.kt` and `chat/terminal/TerminalPalette.kt` in `chat/SessionPanel.kt`. Status dot header with active terminal and shortened cwd (scrollable tab pills for multiple terminals) plus overflow menu for create/close, accent cursor color, and scrollable `esc`/`tab`/`ctrl`/`alt`/arrow extra-key bar with one-shot Ctrl/Alt. |
| U | New panel menu sheet | 3F3-0 | Built | The panel's plus opens "Open panel" in `chat/SessionPanel.kt`: Changes, Files and Terminal with their descriptions, each marked "Open" once it has a tab. Browser, Side chat, Subagents and Artifacts are New. |
| V | Settings index | 3W6-0 | Built | `settings/SettingsScreen.kt` `SettingsScreen`: the account card opens General, then This device (Connection, Notifications in system settings, Appearance, Dynamic loading statuses, Export logs) and Org (Manage on the web). Desktop's settings search and its other account pages are not built, since the app has no data for them. |
| W | Settings General | 3Z6-0 | Built | `GeneralScreen` over `settings/SessionDefaults.kt`: the account, then each computer's default model, reasoning level and autonomy level through `daemon.get_default_settings` and `daemon.update_session_defaults`. A default the organization sets is read-only. Organization and code providers are on the web. |
| X | Settings Appearance | 41J-0 | Built | `AppearanceScreen`: the preset for the mode on screen as a field that opens its list, then its accent, background, bubble and contrast, read-only. Theme mode, import and copy, the contrast slider and the UI font are not built. |
| Y | Offline (reconnecting) | 45W-0 | Built | `chat/ChatScreen.kt` (`StatusBanner`, `QueuedStrip`) and `chat/TranscriptRows.kt`. Warm amber reconnecting banner with wifi-off icon (and optional "Retry now" action when a reconnect handler is wired), plus dashed-border right-aligned queued message bubbles with clock icon and "Queued. Sends when you're back online". |
| Z | Can't reach computer | 48I-0 | Built | `chat/ChatScreen.kt` (`UnreachableComputerCard`) shared with `workstreams/WorkstreamScreen.kt`. Centered monitor-x tile, headline, body copy, mono error metadata, full-width accent Retry button, bordered Connection settings button, and subtle "Browse sessions offline" link. |
| AA | Workstream (orchestrator) | 4C1-0 | Built | Session tabs (Orchestrator plus one per agent), orchestrator transcript, agent cards with Open. The workstream comes from the REST mission list (decision 2). A tab's live chat is `daemon.load_session` on the session's own machine. The CLI daemon has no `daemon.sf.get_workstream`. `workstreams/WorkstreamScreen.kt`. Agent cards sit in the Orchestrator tab and each agent's tab rather than inline at the spawn call. A session on an unlisted mission computer shows a can't-reach card. |
| AB | This workstream sheet | 4E7-0 | Built | Environment, Models and PRs, Sharing, usage share per session. Phone version of desktop's "This Workstream" pane. Every row comes from the orchestrator's `mission-v2` tag metadata and each session's `factoryCredits` in the REST mission list. `ThisWorkstreamSheet` in `workstreams/WorkstreamScreen.kt`. The orchestrator's model, PR auto-fix, Edit and Manage have no source and are left out. |

### Tablet (1280 x 800, light theme)

| ID | Artboard | Node | Status | Notes |
|---|---|---|---|---|
| Tablet A | New session | 10N-0 | Built | Docked sidebar, collapsible from its toggle, hero centered in the content. |
| Tablet B | Sidebar open | 12F-0 | Built | Docked at 300, Workstreams (Beta) above Projects. |
| Tablet C | Active session | 15X-0 | Built | Sidebar plus restyled chat (inline header title and mono `project · branch` subtitle, centered 720dp reading column, rounded composer card). |
| Tablet D | Session plus Changes panel | 3MJ-0 | Built | Large class. Sidebar 300, chat 519, panel 460 with a 1dp border, narrower when the chat would drop under 480. Not resizable yet. Uses the restyled Changes pane from R. |

### Foldable

| ID | Artboard | Node | Status | Notes |
|---|---|---|---|---|
| Fold A | Unfolded portrait, sidebar open | 1B8-0 | Built | Medium class, 673 x 841. A 280 drawer over a scrim. |
| Fold B | Unfolded landscape | 1D2-0 | Built | Expanded class, 841 x 673. Docked sidebar, 260 wide. |
| Fold C | Tabletop | 1H3-0 | Built | `FoldPosture.kt` + `chat/TabletopChatLayout.kt`. Chat on top, quick actions and composer below the hinge, Chat / Changes / Files / Terminal switch and session menu button. |
| Fold D | Tabletop, Terminal on top | 3TH-0 | Built | Same tabletop layout with Terminal active in the top half. |

## Not designed yet

Add an artboard here before building any of these.

- Commit box and Create PR flow (the desktop capture skipped them because they write).
- Slash command menu.
- Connectors and Skills submenus of the plus menu.
- Browser, Side chat, Subagents and Artifacts panels on phones. Desktop shots exist at 1440 wide.
- The other 17 settings sections: Identity, Connectors, Session Management, Droid Computers, Secrets, Environments, Session Defaults, Missions, Workstream Defaults, BYOK, Worktrees, Usage, Support, Organization, Members, Fleet, Delegations, Billing. Desktop shots for all of them are in the capture folder.
- Tablet and fold versions of the sheets (F to I, N to Q, U). Plan: anchored popovers at Expanded and Large, sheets below that.
- Workstream view on tablet and fold. Plan: AB's content becomes the docked panel at Expanded and Large. Until then AB is a sheet at every size.
- New workstream flow, and the Software Factory signals, changes and goals views.
- Automation detail and create forms.
- Onboarding and sign-in in the new style.

## Build order

Each phase ends in something usable, so daily driving can start after phase 1.

1. **Shell.** Window size classes, New session as home, the drawer, a panel host that switches between route, overlay and side by side, and posture detection.
2. **Restyle what exists.** C to J, L, M, P to T, X to Z, and the tablet and fold layouts.
3. **Settings.** Index with the three groups, General, This device. Read-only versions of the desktop sections where the daemon has data.
4. **Small new pieces.** Account menu, Group by and Sort by, new panel types as their protocol is confirmed.
5. **Workstreams (Beta) and Automations.** AA, AB, K. Both lists come from REST (decision 2, `SPEC.md` "Workstreams and Automations data").

## Answered questions

- **Pin.** Desktop keeps pinned sessions on the client (its sidebar code splits `pinnedSessions` from `unpinnedSessions` locally). anDroid stores pins in its own preferences.
- **Share.** No daemon method found. Deferred until one turns up.
- **Relay.** anDroid already sends every `daemon.*` call through `wss://relay.factory.ai/v0/computer/{id}/client`, so any method the daemon serves works remotely too.
- **Settings scope.** Bring in as many sections as the daemon or the REST API can serve. A section is editable when a write method exists and read-only otherwise. Sections with no data source link out to the web app.
- **Workstream data.** Desktop 1.10 reads it from REST, not from the daemon. The list is `GET /api/sessions/v2` with `missionSessions=true&missionVersion=v2`, the transcripts are ordinary sessions, and a live tab is `daemon.load_session` on the session's machine. `daemon.sf.*` came from the 0.195.0 bundle, and the CLI daemon answers it with -32601. Source: `anDroid-ref/trails/redesign/r0-workstreams.md`.
