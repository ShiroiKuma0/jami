---
name: jami-build
description: Build the user's patched fork of GNU Jami for Android (package shiroikuma.jami, label "白い熊 GNU Jami"), installable side-by-side with the official Jami (cx.ring) from F-Droid/Play. Use this skill any time the user mentions Jami, GNU Jami, jami-client-android, shiroikuma.jami, their Jami fork, the Jami daemon/contrib build, asks to pull a new Jami version, rebase their changes, or rebuild Jami. The fork carries install-identity edits, a yellow-on-black theme and a per-element fonts & colours feature, plus one re-applied daemon-contrib fix; the daemon (C++ libjami + all contrib) compiles from source for arm64. Default to assuming this skill applies when in doubt during a Jami-for-Android session.
---

---

## Claude Code mode (vs sandbox mode)

This skill was originally written for the Claude.ai sandbox workflow (recon clone at `/home/claude/jami-recon`, python `swap()` + `git diff --cached`, save patch to `/mnt/user-data/outputs/`, user applies on host). **In Claude Code you ARE on the host, working directly in `~/git/shiroikuma-jami`** — so:

- Edit files in place with the standard edit tools; no recon clone, no python swap dance, no `present_files`.
- Run `gradlew`, `adb`, `git` directly via bash; no paste-ready shell blocks for the user, no patches as deliverables — work happens directly in the git tree.
- The **push workflow is unchanged**: commit → push to `origin custom`, with the same staging discipline (only `jami-android/app/src/main` for app-source changes; only the named build-config files for build-config changes; **never** `daemon/`, generated SWIG bindings under `net/jami/daemon/`, or the gnutls `sed` to `daemon/contrib/src/gnutls/rules.mak`).
- All banked facts below — build invariants, ColorPrefs roles, layout-editing lessons, the `newDsl=false` migration constraint, the daemon-gitlink-must-match-upstream rule — apply identically.

Below this section, references to "the sandbox" or "the recon clone" describe how the same banked facts were *originally exercised*; the facts themselves carry over.

---

# GNU Jami — patched fork build skill

The user maintains a downstream-renamed build of [jami-client-android](https://github.com/savoirfairelinux/jami-client-android) on Android, used on a Huawei Mate XT alongside the official F-Droid/Play Jami (`cx.ring`). The fork's purpose is a distinct package + label so it installs side-by-side, plus the minimal build fixes needed to compile cleanly on the user's desktop toolchain.

Only the **Android client repo** is forked — not the `jami-project` meta-tree. `savoirfairelinux/jami-client-android` is its own actively-mirrored GitHub repo. It has exactly one submodule, `daemon` → `https://review.jami.net/jami-daemon` (Gerrit, **not** GitHub); GitHub never mirrors submodule contents, so the daemon is fetched from Gerrit on clone/submodule-update. The user's machine reaches review.jami.net fine.

## Project identity

| Item | Value |
|------|-------|
| Upstream repo | `savoirfairelinux/jami-client-android` (remote `upstream`, HTTPS, fetch-only) |
| Fork repo | `git@github.com:ShiroiKuma0/jami.git` (remote `origin`, SSH — push here) |
| Local working tree | `~/git/shiroikuma-jami` |
| Android app subdir (Gradle root) | `jami-android/` |
| Native submodule | `daemon` → `https://review.jami.net/jami-daemon`, built from source |
| Custom applicationId | `shiroikuma.jami` |
| Custom app label | `白い熊 GNU Jami` |
| Java/Kotlin namespace (unchanged) | `cx.ring` |
| Product flavor | `withUnifiedPush` (Google-free push via a UnifiedPush distributor, e.g. ntfy) → task `assembleWithUnifiedPushRelease`. Working runtime config, confirmed on-device by 白い熊: pick the **UnifiedPush connectivity mode** (Settings → Connectivity; sets `enablePushNotifications=true` + `enablePermanentService=false`), keep **UPnP ON**, keep **"Run in background" OFF** (that flag = `enablePermanentService` = always-on Local-DHT-node mode ≈ 11% CPU). Push works with **"Use DHT proxy" OFF** (it is NOT required for push — proven). Do NOT prescribe proxy/UPnP/background changes from theory; trust 白い熊's tested setup. The old `noPush` flavor kept the daemon awake 24/7 and is retired. |
| Target ABI | `arm64-v8a` only, via `-Parchs=arm64-v8a` |
| Custom signing keystore | `~/.android-keystores/jami-custom.jks` (PKCS12, alias `jami-custom`; the password is read from `~/.android-keystores/jami-custom.pw`, mode 600, and is never written into a tracked file) |
| Output APK directory | `~/tmp/` (local backup) + on-device `/sdcard/tmp/` |
| Build host | Tuxedo OS (Ubuntu Noble base) |
| Build JDK | OpenJDK 21 at `/usr/lib/jvm/java-21-openjdk-amd64` (Java target is 17; 21 host builds it fine) |
| Android SDK | `~/android-sdk` (`sdkmanager` at `~/android-sdk/cmdline-tools/latest/bin/sdkmanager`) |
| NDK | `30.0.16248370` since the 20261106-01 sync (was `29.0.14206865`) |
| CMake | `4.1.2` (SDK **beta** channel) — invoked by AGP externalNativeBuild |
| build-tools / platform / compileSdk | `36.1.0` / `android-36` / `36` |
| SWIG | ≥ **4.2** required (apt `swig` 4.2.0 on Noble is OK) |
| APK filename | `shiroikuma-jami_<versionName>_arm64-v8a.apk` (versionName already carries the `+N` build tail; no timestamp) |

`versionName` (e.g. `20260515-01`) and `versionCode` (e.g. `494`) come from upstream, but `custom` rewrites both to carry a per-build `+N` tail (see **Build versioning & quieter logs** under Customization layers), so every rebuild is an Android upgrade, never a downgrade.

Apply the `shell-block-formatting` conventions: cyan `>>>` echo prefix on every command, stderr recolored red via the ANSI-C-quoted `r()` helper — `r() { "$@" 2> >(sed $'s/.*/\033[1;31m&\033[0m/' >&2); }` — and a `read -p` pause gate before the (expensive) Gradle build.

## Branch / remote model (same as SimpleX / ArcaneChat)

| Branch | Purpose | Update mode |
|--------|---------|-------------|
| `master` | Mirrors `savoirfairelinux/jami-client-android`. Never carries our changes. | Fast-forward only |
| `custom` | Carries the install edits + theme/fonts layers below. | Rebased onto each upstream tip at sync |

`origin` = the user's fork (SSH, push). `upstream` = savoirfairelinux (HTTPS, fetch only). The daemon submodule's commit is pinned by the superproject gitlink, so it follows upstream automatically on rebase; re-run `git submodule update --init --recursive` after every checkout/rebase.

## The four install customizations on `custom` (install-critical, committed)

1. **applicationId** — `jami-android/app/build.gradle.kts`: add `applicationId = "shiroikuma.jami"` to `defaultConfig`. (Upstream sets only `namespace = "cx.ring"`; with no applicationId it defaults to the namespace. `namespace` stays `cx.ring` — it's the R/BuildConfig package.)
2. **App label** — `jami-android/app/src/main/res/values/strings.xml`: `app_name` (translatable=false) → `白い熊 GNU Jami` (was `Jami`).
3. **JAMI_DATADIR** — `jami-android/app/build.gradle.kts`: the CMake arg `-DJAMI_DATADIR=/data/data/$namespace/files` bakes in `cx.ring`; since applicationId now differs, change it to `-DJAMI_DATADIR=/data/data/shiroikuma.jami/files` so the daemon's data path matches the real install dir.
4. **FileProvider authority** — `jami-android/app/src/main/AndroidManifest.xml`: the `<provider android:name="androidx.core.content.FileProvider">` hardcodes `android:authorities="cx.ring.file_provider"`. Change to `android:authorities="${applicationId}.file_provider"`. **This is mandatory** — without it the install is refused with `INSTALL_FAILED_CONFLICTING_PROVIDER` (the authority collides with official cx.ring), and even if it installed it would crash on file-share because `ContentUri.kt` builds the authority from `BuildConfig.APPLICATION_ID` (= `shiroikuma.jami.file_provider`). The `${applicationId}` placeholder makes manifest and code agree. (The only other declared authority, `${applicationId}.androidx-startup`, is already placeholder-based — nothing else collides.)

These commit cleanly and rebase without conflict in normal cases.

## Customization layers on `custom`

Beyond the four install edits above, `custom` carries a **yellow-on-black theme**, a **UI fonts & colors** feature (per-element fonts *and* runtime text colours), and a **split-view toggle**. All of it replays on rebase; commit subjects are self-describing (`git log master..custom`). The stack is **31 commits** over upstream as of 2026-05-29 (tip `d142957`): the two install commits, the colour-theme steps, the line-driven sizing, the status-icon/badge/avatar/top-bar passes, the split-view toggle, the fonts-settings reshape, the squashed **UI fonts & colors** commit, the **presence-dot colours + black-yellow settings theming** commit, then the Stage B / build-config run: **bubble fill+border colours**, the **AGP-9 built-in-Kotlin build-config migration + libjamiclient warning suppression** (one commit), the **RGBA-slider colour picker**, **link-preview / file card fill+border + account-badge colours**, **status-icon / online-offline-icon / unread-row-border colours**, a **file-card overflow fix** (outgoing card left-anchor), and an **online/offline menu icon swap fix** (`MenuItemCompat.setIconTintList` instead of mutating-and-reassigning the icon drawable). Stage B (the runtime-recolour pass over bubbles → cards/badges → misc surfaces) is **complete**.

### Yellow-on-black theme
Black backgrounds + `#FFFF00` foreground across chat list, chat text, toolbars, bubbles, compose/search bars, dialogs, file messages, link-preview cards, unread/pending badges, generated avatars and the home top bar. Key resources:
- `values/colors.xml` + `values-night/colors.xml` (`background`->#000000, `colorOnSurface`->#FFFF00); styles `ShiroikumaToolbar` / `ShiroikumaDialog` + `TextAppearance.Shiroikuma.SearchBar` in `values/styles.xml`; drawable `dialog_black_yellow.xml`.
- **Settings-screen theming (black/yellow).** The custom settings screen (`frag_settings.xml`) uses `MaterialSwitch` toggles (via `CustomMaterialSwitch` -> `material_switch_*_tint` CSLs) and group cards styled `CustomRelativeLayout` whose background is `@drawable/rounded_background`. Toggles are yellow-when-on via `material_switch_track_checked`->#FFFF00 + `material_switch_thumb_checked`->#000000 — set in **both** `values/colors.xml` AND `values-night/colors.xml`, because Dark-theme forces night mode so the **night** values are what render (the original blue was night's `color_primary_light`). Cards are black via `rounded_background.xml` -> black fill + 2dp #FFFF00 stroke (matches `dialog_black_yellow`); **do NOT repoint `@color/settings_option_background`** — it also colours the *unchecked* switch track, which must stay grey. Leave the unchecked switch colours alone so "off" still reads. `rounded_background` is shared with `frag_acc_summary.xml` + `menu_conversation.xml`, which get the same on-theme look.
- **Presence dots** (chat-list avatars, global): `AvatarDrawable.presenceConnectedColor`/`presenceAvailableColor` read `ColorPrefs.getColor(PRESENCE_CONNECTED/PRESENCE_AVAILABLE)` (defaults == the old `online_indicator` yellow / `available_indicator` light-blue), exposed as the "Presence dots" group in the UI fonts & colors screen; refresh on the existing live-refresh since avatars rebuild on bind.
- Bubble/card shapes (black fill + 2dp #FFFF00 stroke + rounded corners): `textmsg_bg_*`, `filemsg_background_*`, `linkpreview_bg_*`, `textmsg_bg_preview`.
- **Unread/pending badges** (black fill, 2dp yellow rounded-square border, **bold yellow** count): drawable `badge_black_yellow.xml` backs the `invitationBadge` TextView in `res/layout/item_account.xml` (account-selection dialog); `AccountAdapter` now **recolours it at runtime** from `BADGE_FILL/BORDER` when the badge is shown (mutates its `GradientDrawable`). The `frag_invitation_card.xml` two-tone `new_invitation` envelope vector is **not** runtime-recoloured — that layout has no Kotlin binding site.
- **Generated (no-photo) avatars** in `java/cx/ring/views/AvatarDrawable.kt`: black fill (`color = Color.BLACK` in the text/placeholder branch), yellow initials/placeholder (`textPaint` colour + the placeholder `setColorFilter` -> `Color.YELLOW`), and a yellow ring drawn in `draw()` **only when `bitmaps == null`** (photo avatars get no ring), stroke width ~8% of the radius via the new `avatarRingPaint` member. The `getAvatarColor` palette is now unused (harmless warning).
- **Home top bar** (`HomeFragment.kt` + `res/layout/frag_home.xml`): the account avatar is the SearchBar `navigationIcon`, rebuilt per current account. Enlarged ~50% via `AvatarDrawable.setInSize(54dp)` (36dp default) with the `BitmapUtils.withPadding` inset trimmed 6dp->2dp — the Toolbar nav button uses CENTER scaleType, so a larger drawable intrinsic size simply draws bigger. The "Search or add" hint is bumped to 24sp through `android:textAppearance="@style/TextAppearance.Shiroikuma.SearchBar"`; Material `SearchBar` **does** honour `android:textAppearance` for the hint (confirmed on-device).
- Runtime tint-clearing in `MessageBubble.setBubbleColor`, `ConversationAdapter` (file icons/bubbles) and `AccountAdapter`.

Lessons banked: M3 dialogs are grey via `colorSurfaceContainerHigh` (tonal), not `colorSurface`; the search bar grey was a Material **elevation overlay** (`elevationOverlayEnabled=false` to kill it); "black border" meant black fill + **yellow** outline; for the Chip badge use chip-specific attrs (chipBackgroundColor/chipStrokeColor/chipStrokeWidth/chipCornerRadius), not `android:background`/`backgroundTint`; scope the avatar ring to `bitmaps == null` so photo avatars aren't ringed; the SearchBar nav icon scales with the drawable's intrinsic size (`setInSize`), not via the toolbar.

### UI fonts & colors (per-element fonts + runtime text colours)
A single **"UI fonts & colors"** screen lets each text surface pick **family + weight + size** AND, per element, **text colour(s)** — every colour defaulting to the current palette value, so an unset element looks exactly as before. Reached two ways: the **App Settings overflow menu -> "UI fonts & colors"** (jumps straight in), and **Settings -> Appearance -> "UI fonts & colors"** (row `settings_fonts_layout`; the "Appearance" header in `frag_settings.xml` MUST carry explicit `layout_width`/`layout_height` — `SettingsHeader` omits them and inflation crashes otherwise — this bit us once). External `.ttf`/`.otf` import from `/sdcard` via SAF (no permission), stored in `filesDir/fonts`, referenced as `file:<path>`.

Foundation (all under `jami-android/app/src/main`, package `cx.ring`):
- `java/cx/ring/utils/FontPrefs.kt` — `shiroikuma_fonts` prefs; per-category family/weight/size + DEFAULT fallback (`effectiveFamily/Weight/Size`); imported-font registry. Categories: `DEFAULT`, `CHAT_TEXT`, `CONV_TITLE`, `LIST_TITLE`, `LIST_PREVIEW`, `SETTINGS`, plus **`LIST_DATE`, `MSG_TIME`, `SEARCH_HINT`** (added with the colours work).
- `java/cx/ring/utils/ColorPrefs.kt` — **sibling to FontPrefs for per-element runtime colours** (text, fills, borders, tints). `shiroikuma_colors` prefs, `color_<role>` keys, `isSet`/`getColor`/`setColor`/`reset`, and a central `defaultColor(ctx, role)` so an unset role returns the exact current value (default `YELLOW 0xFFFFFF00`; `R.color.textColorSecondary` grey for `LIST_DATE`/`MSG_TIME`/`LINK_DOMAIN`; `R.color.available_indicator` for `PRESENCE_AVAILABLE`; `BLACK 0xFF000000` for all `*_FILL` roles; `R.color.grey_500` for `STATUS_SENDING`/`STATUS_SUCCESS`/`STATUS_OFFLINE`; green `0xFF4CAF50` for `STATUS_ONLINE`). Roles: text — `LIST_NAME`, `LIST_PREVIEW`, `LIST_DATE`, `CONV_TITLE`, `MSG_SENT`, `MSG_RECEIVED`, `MSG_TIME`, `LINK_TITLE`, `LINK_DESC`, `LINK_DOMAIN`, `FILE_NAME`, `FILE_ARROW`, `SEARCH_HINT`, `SETTINGS`; presence — `PRESENCE_CONNECTED`, `PRESENCE_AVAILABLE`; bubble/card fill+border — `MSG_SENT_FILL/BORDER`, `MSG_RECEIVED_FILL/BORDER`, `LINK_CARD_FILL/BORDER`, `FILE_CARD_FILL/BORDER`, `BADGE_FILL/BORDER`; status/indicator tints — `STATUS_SENDING`, `STATUS_SUCCESS`, `STATUS_ONLINE`, `STATUS_OFFLINE`, `UNREAD_BORDER`. "Unset" is tracked by key presence (0 is a valid colour). **Pattern for icon tints whose intrinsic look must be preserved (`STATUS_*`): gate on `isSet` — tint only when the user has picked, else leave the drawable's intrinsic colour / null tint.**
- `java/cx/ring/utils/FontUtil.kt` — `resolveTypeface`, idempotent `apply`/`applyTree`/`installSettingsFont`, `chatTextLineHeightPx`/`statusIconSizePx`, `FAMILIES`/`WEIGHTS`. `installSettingsFont` now also paints the `SETTINGS` colour over the tree (`applySettingsColor`/`colorTree`). **Critical guard: `applyTree` and `colorTree` skip any subtree whose root `tag == SKIP_SETTINGS_FONT_TAG`.** The fonts screen tags its own root with that constant — otherwise the settings-font `OnGlobalLayoutListener` (registered on the parent `SettingsFragment` view, which contains the fonts `fragment_container`) re-applies the SETTINGS font/size over the whole screen on every layout pass, flattening the group/element heading sizes and overwriting every live preview. That was the root cause of "group headers not bigger" + "size/weight/font changes don't show in the preview."
- `java/cx/ring/settings/FontsSettingsFragment.kt` + `res/layout/frag_fonts_settings.xml` — plain `Fragment`. Data-driven `groups -> elements`; each element has an optional font category + a list of colour roles. Renders per element: a bold **group header** (30sp, full-width underline), an indented **element heading** (18sp, **text-width** underline drawn as a `LayerDrawable` bottom band on a wrap_content view — a `MATCH_PARENT` underline `View` stretches full width inside a wrap_content parent, which was the "underline spans whole line" bug), then further-indented font controls (family/weight/size value rows + live preview + SeekBar) and/or colour rows (swatch + label + hex/"Default"). **Colour picker = `MaterialAlertDialog` with a live preview swatch, four 0-255 SeekBars (Alpha/Red/Green/Blue) with numeric labels, and a two-way `#AARRGGBB` hex field** (slider→hex and valid-hex→sliders, with a `var updating` guard + the SeekBar `fromUser` check to break the loop); alpha is exposed for every role so any colour can be translucent. "Default" resets the role; OK commits the live value. (Earlier hex-field + 7-preset picker and the standalone `FontPickerDialog.kt`/`dialog_font_picker.xml` are gone/dead.) `onCreateView` sets `root.tag = FontUtil.SKIP_SETTINGS_FONT_TAG`; **`onDestroyView` calls `(activity as? HomeActivity)?.refreshThemedViews()`** for live refresh. **To add an element: one entry in `groups` + the matching `FontUtil.apply` / `ColorPrefs.getColor` at that surface's bind site.**

Apply-points wired (fonts after any typeface reset; colours via `ColorPrefs.getColor`, default == current so unset is a no-op):
- `CHAT_TEXT` font -> `MessageBubble.updateStandard`; **per-message text + time colour + `MSG_TIME` font** -> `MessageBubble.applyShiroikuma(textColor, timeColor)`, called from `ConversationAdapter` after `updateStandard`/`updateEmoji` with `MSG_SENT`/`MSG_RECEIVED` (chosen by `interaction.isIncoming`) and `MSG_TIME`.
- `CONV_TITLE` font + colour -> `ConversationFragment` (`contactTitle`).
- `LIST_TITLE`/`LIST_PREVIEW`/`LIST_DATE` fonts + `LIST_NAME`/`LIST_PREVIEW`/`LIST_DATE` colours -> `SmartListViewHolder` (`convParticipant`/`convLastItem`/`convLastTime`), after the read/unread bold block.
- Link preview (`LINK_TITLE`/`LINK_DESC`/`LINK_DOMAIN`) + file message (`FILE_NAME` on name+size, `FILE_ARROW` as `imageTintList` on the download button) -> `ConversationAdapter` at those bind sites. **Card fill+border** (`LINK_CARD_*`, `FILE_CARD_*`) and **bubble fill+border** (`MSG_*_FILL/BORDER`) are recoloured at runtime by `ConversationAdapter.applyBubbleColors` / `applyCardColors` — both `mutate()` the shape's `GradientDrawable` (or the reply `LayerDrawable`'s `main_bubble` layer) and set `solid` + 2dp `stroke`; called after `setBackgroundResource`/`updateMessageBackground`. The file card's call also clears `mFileInfoLayout`'s tint so the fill shows. **Account/invitation count badge** (`BADGE_FILL/BORDER`) is recoloured in `AccountAdapter` when the `invitationBadge` is made visible (mutates its `GradientDrawable` bg).
- `SEARCH_HINT` font + hint colour -> `HomeFragment` on `searchBar.textView` (Material `SearchBar.getTextView()`).
- `SETTINGS` font + colour -> `FontUtil.installSettingsFont` (SettingsFragment / BasePreferenceFragment / VideoSettingsFragment).
- **Status-icon + online/offline-icon + unread-row tints (Stage B, shipped).** `MessageStatusView.updateSending`/`updateSuccess` tint the SENDING and SUCCESS icons from `STATUS_SENDING`/`STATUS_SUCCESS`, **gated on `isSet`** so the current look (grey sending / intrinsic success) is preserved until a colour is picked; the DISPLAYED state stays as read-receipt **avatars** (not colourable). `HomeFragment` tints the account online/offline top-bar menu icon (`STATUS_ONLINE`/`STATUS_OFFLINE`, isSet-gated). `SmartListViewHolder` recolours the 2dp stroke of the unread-row `background_item_smartlist_unread` layer-list from `UNREAD_BORDER` (default yellow). All exposed in a **"Status & indicators"** group. (The status-icon *height* below is separate and shipped earlier.)
- **NOT done — theme-level surfaces (app background + accent `colorOnSurface`).** Both are static theme attributes (`@color/background` is also hardcoded in ~13 layouts), resolved at inflation. A runtime `ColorPrefs` dial would be invisible (root colour sits behind opaque surfaces) or a no-op (`recreate()` re-reads the same static colour) — so they were deliberately left out rather than ship dead controls. If ever wanted, the real path is a few **predefined theme variants** switched via `recreate()` (fixed choices, not the RGBA picker) — a separate effort.

**Live refresh** (changes apply on leaving the screen, not only after an account switch): `HomeActivity.refreshThemedViews()` -> `mHomeFragment?.refreshSmartListTheme()` (-> `SmartListFragment.refreshTheme()` -> `notifyDataSetChanged`) + `fConversation?.refreshTheme()` (-> `notifyDataSetChanged`); called from `FontsSettingsFragment.onDestroyView`. Necessary because Settings is an `R.id.frame` overlay, so the chat list behind it never receives `onResume` — only an account switch (a data change) forced a re-bind before.

**Menu entry:** `menu_ui_fonts_colors` in `res/menu/smartlist_menu.xml` (overflow, under "App Settings") -> `HomeFragment` handler -> `HomeActivity.goToAdvancedSettings(openFonts = true)`, which sets an `open_fonts` argument that `SettingsFragment.onViewCreated` consumes via `view.post { goToFontsSettings() }`.

**Line-driven sizing** (so larger fonts stay legible instead of clipping):
- `res/layout/item_smartlist.xml` row: fixed `72dp` height -> `wrap_content` + `minHeight=72dp`.
- `SmartListViewHolder`: the avatar (`photo`) is sized from `convParticipant.lineHeight + convLastItem.lineHeight` (+3dp), floored at 56dp. **Use `val b = binding; if (b != null) { … }`, never `run { }`** — a `run{}` lambda loses the nullable-`binding` smart-cast and fails to compile.
- Message **status icon** height: `MessageStatusView.setIconSize(px)`; `ConversationAdapter.configureDisplayIndicator` (runs for **every** message type) sets it to `FontUtil.statusIconSizePx(context)`. Configurable via `FontPrefs.getStatusIconLines` (key `status_icon_lines`, default `1.0` × chat-text line height); control at **Settings -> Appearance -> "Message status icon height"** (`SettingsFragment.showStatusIconSizeDialog`, 0.5x-3.0x). Outgoing text bubble (`item_conv_msg_me.xml`) + image are constrained `End_toStartOf="@id/status_icon"` so a large icon doesn't overlap.

Recycle caveat: applies/colours are non-destructive (only change when set), and the live-refresh re-binds the list + open conversation on screen exit, so changes show immediately there. The conversation **title** is no longer recycler-bound but `ConversationFragment.refreshTheme()` now re-applies its `CONV_TITLE` font+colour to `binding.contactTitle`, so a title change also lands on fonts-screen exit (visible live in split-view; on a single pane it's seen on return).

### Split-view toggle
A toggle to force single-pane — disable the side-by-side list+conversation that the tablet/foldable layout shows on wide/unfolded screens. Stored in **`UiPrefs`** (`java/cx/ring/utils/UiPrefs.kt`, prefs file `shiroikuma_ui`, key `split_view`, default **on**). Exposed two ways, both writing the same pref: **Settings -> Appearance -> "Split view"** (the `settings_split_view` switch, wired in `SettingsFragment`) and a **checkable item in the search-bar overflow menu** (`menu_split_view` in `res/menu/smartlist_menu.xml`, handled in `HomeFragment`'s `setOnMenuItemClickListener`, with initial `isChecked` set right after `inflateMenu`).
- `HomeActivity` owns application of the pref: `isSplitViewEnabled` / `setSplitViewEnabled` / `applySplitViewPref`; `applySplitViewPref` sets `mBinding?.panel?.forceSinglePane` and is called in `onStart`, so a change made in settings takes effect on return to the list.
- `TwoPaneLayout.forceSinglePane` (the custom SlidingPaneLayout fork) is the mechanism. **Force it in the `onMeasure` first pass** — `lp.slideable = forceSinglePane || widthRemaining < 0` — so `mSlideableView` and the slide-mode (full-width) child measurement are set up exactly as on a narrow screen. **Do NOT force `canSlide = true` late (after the measure loop): that leaves `mSlideableView` null and the app crashes with an NPE when opening a conversation.** (This cost one build.)

### Build versioning & quieter logs
Two committed `jami-android/app/build.gradle.kts` tweaks (localized to that file; re-derive on rebase like the install-identity edits):
> **Build-warning state (current).** The two AGP-9 warnings that used to print — `WARNING: … android.suppressUnsupportedOptionWarnings … is experimental` (#1a) and `w: ⚠ Deprecated 'org.jetbrains.kotlin.android' plugin usage` (#1b) — are **GONE** as of the built-in-Kotlin migration commit, as are the `:libjamiclient` Kotlin `w:` lines. **Two harmless warnings still print and are NOT repo-fixable — do not chase them unless the user explicitly asks:**
> 1. `[CXX5304] This version only understands SDK XML versions up to 3 but … version 4 …` — a native-build note from an **NDK/SDK-tooling version skew on the build machine** (the NDK's bundled SDK parser is older than the installed SDK packages). Fixable only by aligning the NDK / cmdline-tools versions locally, never by a source patch.
> 2. javac `ノート:` deprecation/unchecked notes (host-locale Japanese) — javac **mandatory** notes from the app's Java sources + the SWIG-generated daemon bindings. No reliable global mute flag (`-nowarn`/`-Xlint:none` don't suppress mandatory notes); only durable fix is `@SuppressWarnings` at each site, and the generated bindings regenerate each build. Can be **enumerated** with a one-off `-Xlint:deprecation,unchecked` JavaCompile arg if the user ever wants the offender list.

- **Per-build version tail.** `versionCode` and `versionName` honour a Gradle property `shiroikumaBuild` (default 0): `versionCode = <upstreamCode> * 10000 + shiroikumaBuild`, `versionName = "<upstreamBase>" + (if N>0 then "+N")`. A build invoked with `-PshiroikumaBuild=N` comes out as `20260515-01+N` / versionCode `4940000+N` — always an upgrade over prior builds and above the next upstream code bump. The build block keeps **N in a TRACKED, COMMITTED counter** `jami-android/shiroikuma-build.txt` (one line: `<upstreamBase> <N>`): it increments per **successful** build and **resets to 1 when the upstream base changes**; consumed only on success. APK name is `shiroikuma-jami_<versionName>_arm64-v8a.apk` (no timestamp). **The counter is in-repo (not `~/tmp`) on purpose — a `~/tmp` counter was ephemeral and got lost, resetting N to 1 and producing a *downgrade* APK. On every successful build the block stages ONLY `jami-android/shiroikuma-build.txt`, commits it (`build: bump version tail to <vn>`), and pushes to `origin custom` — this push is the one exception to "no push until the user says Push" (the user requested the bump number always be committed+pushed). It is narrow: never let that commit pick up `daemon/`, generated JNI, or feature code.**
- **Build config — AGP-9 built-in Kotlin (committed, `jami-android/gradle.properties` + both `build.gradle.kts`).** `android.builtInKotlin=true`, and the standalone `alias(libs.plugins.kotlin.android)` is **removed** from `:app` and the root `plugins { }` (built-in Kotlin provides it → removes #1b). **`android.newDsl=false` MUST stay** — the `protobuf-gradle-plugin` casts the Android extension to the legacy `BaseExtension`, which doesn't exist under the new DSL (config-time `GroovyCastException` at `ProtobufPlugin.doApply`; this cost a failed build). `android.suppressUnsupportedOptionWarnings` is kept and **self-included** (`=android.builtInKotlin,android.newDsl,android.suppressUnsupportedOptionWarnings`) so it no longer warns about itself → removes #1a. Built-in Kotlin tolerates the legacy DSL here (verified by a fast `./gradlew :app:help --console=plain` config check before the full build). **`:libjamiclient/build.gradle.kts` has `suppressWarnings = true`** in its `kotlin { compilerOptions { } }` (mirroring `:app`) to silence the pre-existing upstream `w:` lines that surface on a clean recompile. `@file:Suppress("DEPRECATION")` atop `:app`'s `build.gradle.kts` still silences the build-script DSL deprecation.
- **The `BasePreferenceFragment.java` unchecked note** (`@SuppressWarnings("unchecked")` on `onCreatePreferences`) is committed and independent of the above — leave it.
- **Migration caveat for rebases:** built-in Kotlin fights upstream's deliberate `builtInKotlin=false` (blame `90da59f`, chosen for the Hilt+KSP+protobuf+kapt+native-CMake build). It can't be statically verified in the sandbox. If a future rebase/upstream bump breaks the build on this, suspect the `kotlin { compilerOptions { jvmTarget = JvmTarget.JVM_17 } }` block / `tasks.withType<KotlinCompile>()` / the `JvmTarget`/`KotlinCompile` imports in `:app`; fallback is to restore `builtInKotlin=false` + the `kotlin.android` plugin alias in `:app`+root and re-mute via the self-included suppress line.
- All these `gradle.properties` / `build.gradle.kts` edits sit on upstream's flags, so they are clobbered every rebase and replay with the rest of the `custom` stack.

### Backup export/import — accounts, chats, chat files (2026-07-28)

The Export/Import panel is a real phone-migration tool, not just a settings backup. Three categories
sit at the top of the list: **Accounts** (on), **Chats — messages & history** (on), **Chats —
received & sent files** (off, because it is the only gigabyte-scale one).

Facts that shape it, all verified in the daemon source — do not re-derive them from guesswork:

- `ConversationModule::loadConversations()` scans `filesDir/<accountId>/conversations/` and builds a
  `Conversation` per git repository it finds. **History on disk at account-load time never gets
  downloaded.** At load the daemon also writes `convInfos_[repository] = sconv->info` *from the
  repository*, so a restored conversation repairs its own metadata entry.
- Attachment bytes live in the CLIENT tree `filesDir/conversation_data/<accountId>/<convId>/<name>`
  (`ConversationFacade.sendFile` **moves** outgoing files there; downloads land there too). The
  daemon's `<accountId>/conversation_data/<convId>/<fileId>` entries are **hard links** to those same
  inodes — `createFileLink(..., hard=true)`, same filesystem. Pack the client tree only and rebuild
  the links from the recorded `fileId → filename` map, or every photo is stored twice. They are NOT
  symlinks into `/storage/emulated/0`: deleting the original there cannot break a chat.
- A conversation still on disk is **provably** a superset of the same conversation in a backup taken
  from this device: swarm history is append-only and the client cannot truncate a repository
  (`clearHistory` touches only the client model + legacy DB; `removeConversation` deletes it whole).
  So merge skips existing conversations by design, not as a shortcut — and there is no git library in
  the app to splice commits with anyway.
- Deliberately deleted conversations are flagged in `convInfo`; at load the daemon calls
  `setRemovingFlag()` and deletes them again. Normal import therefore reports and skips them; the
  separate 「削除済み会話の復元」 entry restores picked ones by dropping their `convInfo` entry
  (`MsgPackLite`, no dependency) so the daemon rebuilds it from the restored repository.

Import reuses the archive's own account id via `addAccount(details, accountId)` — hence the SWIG
patch below. Order matters and is the whole trick: **unpack first, create the account second.** When
the account already exists, the flow inverts to quiesce → merge only what is missing → 
`reloadConversationsAndRequests`. Files: `ChatArchive.kt`, `EximRunner.kt`, `EximJob.kt`,
`MsgPackLite.kt`, `service/EximService.kt`, plus the rewritten `SettingsExport.kt` (format version 2,
fully streaming — the old `ByteArray` engine would OOM on a chat corpus).

**Restore traps — every one of these cost a failed on-device run on 2026-07-28. Do not relearn them.**

- **The daemon DELETES a still-pending account at the next start, directory and all.**
  `Manager::addAccount` marks every new Jami account pending; only `markAccountReady` clears it, and
  that fires when `loadAccount` has actually read the archive. At startup both `loadAccountFromNode`
  and the account-directory scan do
  `if (isAccountPending(id)) { removeAccount(id, /*flush*/true); cleanupAccountStorage(id); }` —
  and `flush=true` runs `JamiAccount::flush()`, which is `removeAll(idPath_)`. So an account created
  by an import and restarted-on too soon loses **the account and every conversation restored into
  it**. Measured load times after `addAccount`: 3.5 s, 12 s, **22.5 s**, and one run that never
  finished inside 60 s. The importer therefore waits for the identity (the account's `username`
  matching the archive's `uri` — `loadAccount` sets it just before scheduling the ready callback),
  settles 2 s, and on timeout REMOVES the account and reports a failure rather than leaving
  something that evaporates on restart.
- **Deleting an account leaves `CustomPeerProfiles` and `profiles` behind** in `filesDir/<accountId>`.
  Treating a non-empty directory as "id occupied" made every retry fall onto the merge path under a
  fresh random id — the archive's own id could never be reused, which is the whole basis of the
  design. If no account owns the id, the leftovers are orphaned data (the daemon's own
  `cleanupAccountStorage` deletes exactly this) → reclaim the id.
- **`AccountService.removeAccount` does NOT delete the client attachment tree.** The daemon flushes
  `filesDir/<accountId>`; `filesDir/conversation_data/<accountId>` survives. That is why a restore
  onto a deleted account meets an existing destination — and why `installFresh` must MERGE, never
  rename-or-copy: the old `copyRecursively(overwrite=false)` aborted on the first conflict and left
  the rest of the tree behind while reporting success.
- **Never call `setLevel()` on a live `ZipOutputStream`.** Switching the shared `Deflater` between
  entries corrupted 1 entry in 3258 of a real 1.6 GiB archive — structurally perfect zip, one entry
  that inflates to "invalid block type", invisible until a restore. Export now verifies every entry's
  CRC before renaming the `.part` into place.
- **The automation export cannot run in the broadcast receiver.** `goAsync()` does not extend the
  ~10 s/~60 s window; a multi-GB export was ANR-killed mid-write every time, leaving truncated
  archives indistinguishable from real ones. It runs in `StateExportService` (foreground + wakelock);
  the receiver only validates and hands off.
- **EMUI drops this package's logcat output.** 73k lines captured across an import window contained
  not one line of ours. That is why the test twin writes `<archive>.zip.import.log` to shared storage
  (gated on `packageName.endsWith(".test")` — 白い熊 does not want log files beside real backups).

## The daemon-contrib fix (NOT committed — re-applied each build)

This lives in the `daemon` submodule, so it is applied as an **idempotent sed in the build block** rather than committed, and re-applies itself on every pull:

**gnutls brotli/zstd off.** `daemon/contrib/src/gnutls/rules.mak` adds `--without-brotli`/`--without-zstd` to gnutls's configure only for macOS and iOS — the Android branch is missing them, and Jami's contrib has no `brotli`/`zstd` package to build. On a desktop host (which has brotli/zstd dev headers lying around), gnutls's configure auto-detects them, enables the compression shim, then the arm64 cross-compile dies with `fatal error: 'brotli/encode.h' file not found` (the `yaml-cpp` CMake `find_package` error after it is just cascade fallout once contrib's `make` aborts). The fix appends the two flags to the unconditional `--without-idn` line:

```bash
grep -q -- '--without-idn --without-brotli' daemon/contrib/src/gnutls/rules.mak \
  || sed -i 's/--without-idn/--without-idn --without-brotli --without-zstd/' daemon/contrib/src/gnutls/rules.mak
```

**Guard gotcha (cost a wasted build):** do NOT guard on `grep -q -- '--without-brotli'` — that string already exists in the macOS/iOS blocks, so the guard always passes and the sed never runs. Guard on the **combined** string `--without-idn --without-brotli`, which only exists once our edit is in.

If a gnutls rebuild after applying the fix still fails on the brotli header, the previous run left a brotli-configured tree behind; clean just that package and rebuild:
`rm -rf daemon/contrib/build-aarch64-linux-android/gnutls daemon/contrib/build-aarch64-linux-android/.gnutls`

**dhtnet LAN-interface preference (2026-07-17).** dhtnet's `ip_utils::getHostName()` (Linux `SIOCGIFCONF` branch, `MIN_INTERFACE=1`) takes the FIRST up non-loopback IPv4 interface. On the Mate XT with mobile data up that is cellular `rmnet0` (`<NOARP,UP>`, no multicast, CGNAT /32) — not `wlan0` — so libupnp always failed with `UPNP_E_INVALID_INTERFACE` (the repeating `E pupnp.cpp` logcat line) and NAT-PMP queried a phantom carrier gateway (`100.80.246.1`). Upstream dhtnet master still has the bug (checked 2026-07-17). The fix — prefer `BROADCAST+MULTICAST`, non-`POINTOPOINT` interfaces, falling back to the old first-match — lives as a **canonical patch in the fork repo: `patches/dhtnet-prefer-lan-interface.patch`** (committable; stage it at Push time when it changes). It is applied per build, gnutls-style, never committed to `daemon/`:

```bash
# dhtnet LAN-interface fix (idempotent; submodule, not committed — canonical patch tracked at patches/)
r bash -c 'cp patches/dhtnet-prefer-lan-interface.patch daemon/contrib/src/dhtnet/; grep -q dhtnet-prefer-lan-interface.patch daemon/contrib/src/dhtnet/rules.mak || sed -i "s|^\t\$(MOVE)|\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-prefer-lan-interface.patch\n\t\$(MOVE)|" daemon/contrib/src/dhtnet/rules.mak'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/dhtnet" ] && ! grep -q lanCapable "$d/dhtnet/src/ip_utils.cpp"; then (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-prefer-lan-interface.patch && rm -f "$d/.dhtnet"; fi'
```

The first line covers fresh extractions (`$(APPLY)` in `rules.mak`); the second patches an already-extracted tree and **rebuilds dhtnet via contrib make immediately** (`make -C … .dhtnet`, incremental, seconds). The direct `make` is mandatory: the gradle/CMake daemon build does NOT re-enter contrib make on an already-built tree, so a removed stamp alone is silently ignored and the old `libdhtnet.a` gets relinked (this cost one wasted build on 2026-07-17). On-device verification: logcat should show `PUPnP: Initialized on 192.168.1.<x>` instead of the invalid-interface error.

**pjproject stuck-epoll-socket eviction (2026-07-19).** Root cause of the 12%-background-CPU regression seen after UPnP came alive: each `dhtnet::IceTransport` runs a dedicated `handleEvents` poll thread; a dead socket (failed TCP connect, candidate on a vanished interface) makes level-triggered epoll re-report `EPOLLERR`/`EPOLLHUP` forever with no pending pjnath op to consume it, and pjlib's anti-busy-loop backoff in `pjlib/src/pj/ioqueue_epoll.c` was capped at **10 ms** — so every such transport span at ~80-100 Hz (~1.2% CPU each), accumulating with connectivity events (diagnosed on-device with simpleperf on a `<profileable android:shell="true"/>` build). Two-layer fix in the canonical patch **`patches/pjproject-evict-stuck-epoll-sockets.patch`** (committable; stage at Push when it changes): (1) the backoff now sleeps the caller's full remaining poll budget instead of 10 ms; (2) after 5 consecutive unconsumed reports a key's fd is disarmed with `EPOLLONESHOT` (`ioqueue_note_unhandled()`), self-re-arming via any later `update_epoll_event_set`. Applied per build gnutls/dhtnet-style, never committed to `daemon/`:

```bash
# pjproject stuck-epoll eviction (idempotent; submodule, not committed — canonical patch at patches/)
r bash -c 'cp patches/pjproject-evict-stuck-epoll-sockets.patch daemon/contrib/src/pjproject/; grep -q pjproject-evict-stuck-epoll-sockets.patch daemon/contrib/src/pjproject/rules.mak || sed -i "s|\t\$(APPLY) \$(SRC)/pjproject/0001-android.patch|\t\$(APPLY) \$(SRC)/pjproject/0001-android.patch\n\t\$(APPLY) \$(SRC)/pjproject/pjproject-evict-stuck-epoll-sockets.patch|" daemon/contrib/src/pjproject/rules.mak'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/pjproject" ] && ! grep -q ioqueue_note_unhandled "$d/pjproject/pjlib/src/pj/ioqueue_epoll.c"; then (cd "$d/pjproject" && patch -flp1) < patches/pjproject-evict-stuck-epoll-sockets.patch; fi'
# rebuild needs the cross env that daemon/CMakeLists.txt exports for autoconf contribs — a bare
# `make .pjproject` dies at configure with "C compiler cannot create executables" (cost one attempt):
#   export ANDROID_NDK=~/android-sdk/ndk/30.0.16248370 TARGET=aarch64-linux-android API=26
#   export TOOLCHAIN=$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64
#   export CC=$TOOLCHAIN/bin/${TARGET}${API}-clang CXX=$TOOLCHAIN/bin/${TARGET}${API}-clang++
#   export AS="$CC -c" AR=$TOOLCHAIN/bin/llvm-ar RANLIB=$TOOLCHAIN/bin/llvm-ranlib STRIP=$TOOLCHAIN/bin/llvm-strip LD=$TOOLCHAIN/bin/ld
# then: rm -f "$d/.pjproject" && make -C "$d" .pjproject   (guard: skip if stamp newer than the patched .c)
```

The refreshed pjproject headers make CMake rebuild jami-core (~90 objects) — expected, and it guarantees the relink.

**dhtnet UPnP circuit breaker (2026-07-20).** With UPnP enabled but the router's UPnP/NAT-PMP service dead (observed: router config change — `upnpc -l` from the LAN found no IGD), `requestUpnpMappings()` blocked EVERY ICE transport setup for up to `PORT_MAPPING_TIMEOUT` (4 s) waiting for a mapping that could never come — in exactly ICE's time-critical window. **`patches/dhtnet-upnp-circuit-breaker.patch`** (committable; per-build re-apply like the LAN patch, guard: `upnpBreakerFails` in the extracted `src/ice_transport.cpp`): (1) skip the request outright when `upnp_->isReady()` is false (no valid IGD); (2) after 6 consecutive mapping failures open a 5-minute breaker during which requests are skipped entirely (ICE proceeds exactly as with UPnP disabled), then half-open probe; any success closes it. dhtnet rebuild via plain `make -C "$d" .dhtnet` (CMake-cached — no cross env needed, unlike pjproject). **Since dhtnet `818ed67e` (the 20261023-01 daemon) the 4 s wait is upstream's configurable `upnpMappingTimeout_`** (`IceTransportOptions::upnpMappingTimeout`, default 4 s), and **zero means "use only mappings already open"** — the daemon passes zero for call-handover connections (`jamiaccount.cpp`). A miss under a zero timeout says nothing about the router, so the regenerated patch feeds the breaker **only when `upnpMappingTimeout_ > 0`**; counting those would trip it on every handover. Upstream also now stops waiting as soon as one `reserveMapping()` returns null, which overlaps the breaker's purpose without replacing it: the breaker still skips the request entirely when the IGD is dead.

**opendht proxy-connect resilience (2026-07-20, first hit on the 20260717-01 base / OpenDHT 4.2.0).** Root cause of "sending dead, contacts red, daemon says 4/4 connected, nothing resets it": each account CACHES its chosen `dhtproxy.jami.net:[80-100]` port persistently (`proxyServerCached_` in jamiaccount, survives re-register AND hard reset); when the cached endpoint black-holes, OpenDHT 4.2.0 fails over never — its `02d49b9f` http change removed the synchronous resolver-callback path that used to carry connect-failure propagation, connects sit in ~2-min kernel SYN limbo per endpoint (observed as piles of SYN_SENT sockets in `/proc/net/tcp` for uid 10954), and the proxy client's io thread additionally dies PERMANENTLY on any handler exception (try/catch around `run()`, never restarted — fatal-silent under 4.2.0 since every request posts to that thread). **`patches/opendht-proxy-connect-resilience.patch`** (committable; per-build re-apply, guard: `connectDeadlineFired` in extracted `opendht/src/http.cpp`; opendht is a CMAKE_PKGS contrib → direct `make -C "$d" .opendht` needs no cross env): (1) 15-s connect deadline per `Connection::async_connect`, surfacing as `timed_out` (NOT `operation_aborted`, which upper layers treat as user-cancel) so the daemon's existing proxy-status/failover machinery fires; (2) io-thread run-loop that logs and RESUMES on handler exceptions instead of dying. Header `http.h` changes Connection layout → contrib reinstall makes CMake rebuild jami-core (expected). Upstream has no fix as of 2026-07-20 — this is ours to upstream.

**opendht proxy subscription-refresh (2026-07-22, build +17, OpenDHT 4.2.0, push/UnifiedPush mode).** Root cause of the recurring proxy wedge — "registered/connected but inbound dead, contacts red, a hard reset fixes it instantly, recurs ~every 30 min on cellular; oscillates 2/4 healthy because each account subscribes to its OWN proxy (`dhtproxy1/3/4/5.jami.net`)". In push-subscribe mode a subscription can silently lapse on the proxy while the server stays reachable. OpenDHT's only sub-daily check is `nextProxyConfirmationTimer_` (15 min) → `getProxyInfos()` → `queryProxyInfo`, which polls the proxy `/` endpoint over a FRESH connection (server-reachability + node stats only) and NEVER verifies the account's listen/subscription is still delivering; `restartListeners` (resubscribe) only fires on a Disconnected→Connected transition, which never happens because the server stays reachable; the sub's own refresh (`refreshSubscriberTimer`) is on a 22-hour timer (`OP_TIMEOUT 24h − OP_MARGIN 2h`). So a dead sub is invisible to the daemon until a re-register / connectivity-change rebuilds it. **`patches/opendht-proxy-subscription-refresh.patch`** (committable; per-build re-apply, guard: `SK-SUBREFRESH` in extracted `opendht/src/dht_proxy_client.cpp`; opendht is CMAKE_PKGS → `make -C "$d" .opendht`, no cross env — but force a daemon relink, e.g. `find app/build/intermediates/cxx/RelWithDebInfo -name libjami-core-jni.so -delete`, else the cached `.so` ships old opendht): (1) confirmation interval 15 min → 3 min; (2) `handleProxyConfirm` now `resubscribe()`s EVERY push listener on each fire (RESUBSCRIBE extends the existing sub, no inbound gap), so a lapsed sub is rebuilt within 3 min by the daemon itself. Pairs with the app-side **differential-deafness watcher** (`ConnectionWatchdog.perAccountTick`, build +17): on a verified-alive network, if SOME accounts are receiving while another is silent past the limit, the silent one is a per-account proxy wedge (idle would silence all — each account has its own proxy) → `forceReconnectAccount`+`resubscribeAccountPresence` for THAT account, at the ~1-min tick (`recovery_tick_min` default dropped 3→1). 白い熎 chose **full DHT as the default** (`UiPrefs.isFullDhtMode`, settable; `applyProxyState` keeps proxy OFF except restricted-net); the proxy is usable again with these two safety nets. Error-storm redesign (same build): storms are corroborated (network-down OR stuck-to-reachable) before recovering, ignored for 2 min after any recovery (teardown noise), escalate only on persistence — a 3-hour self-inflicted recover→re-register→re-storm loop on 2026-07-22 was the recovery feeding the monitor its own teardown fatals.

**Current-CRL-only — the DHT "landfill" fix (2026-07-26, build +87). FIRST patch to the daemon's OWN source, not contrib.** Root cause of the ~118 MiB/h floor that survived every 2026-07-25 fix and would NOT decay: each account key carried the account's *entire CRL history* — shiroikuma 266 values / 274 KB = 35 distinct revocation lists (Oct 2024 → Jul 2026) at 8 copies each; howo 147/21, torakuma 187/17. Three facts compound: (1) `account_manager.cpp` `startSync` republishes **every CRL ever pinned** (the receive side at `:326` pins every CRL it hears, so the set only grows); (2) each put builds a fresh `dht::Value` with an unset id, and opendht assigns a **random** one (`dht.cpp`: `if (val->id == Value::INVALID_ID) val->id = uniform_int_distribution{1}(rd)`) — so a re-put ADDS a copy instead of replacing, and copy counts are uniform per account across both the announcement and every CRL (the fingerprint of "N registrations × whole set"); (3) `permanent = true` + `DEFAULT_VALUE_EXPIRATION` 10 min means all of it is re-announced to the ~8 closest nodes 6×/hour **forever** — hence a plateau, not a decay. Put side alone ≈ 30 MB/h across four accounts before any listen traffic. **`patches/jami-publish-current-crl-only.patch`** (committable; guard: `SK-CRL-CURRENT` in `daemon/src/jamidht/account_manager.cpp`): publish ONLY the newest CRL (selected by `getUpdateTime()`), under a content-derived `Value::id` from new `crlValueId()` in `account_manager.h`, so re-registration OVERWRITES; same stable id on the post-revocation announce in `archive_account_manager.cpp`. Safe because CRLs are **strictly cumulative** — verified across all 35, each list a superset of its predecessor, so the newest (8 revocations) loses nothing. **Correction 2026-07-26:** an earlier note here claimed the DeviceAnnouncement could not take a derived id because its id participates in the signature — that is **wrong**. `Value::msgpack_pack_to_sign` packs only `seq`/`owner`/`recipient`/`type`/`data`/`user_type`, **never `id`**, so a signed value's id can change freely. The stable-id trick is safe because `dht.cpp` (~2769) routes same-id-identical-content stores to `storageRefresh()` without consulting `editPolicy` (**correction 2026-07-31:** `Value::operator==` is `id == o.id and contentEquals(o)` — it does NOT ignore the id; the refresh branch is selected precisely because a stable id AND identical bytes make both halves true); only same-id-DIFFERENT-content hits `DEFAULT_EDIT_POLICY`, which denies. The announcement therefore duplicates once per daemon run (12 copies observed on one key) and can be fixed the same way — analysed, not yet implemented. Since this is daemon src, not contrib: no `rules.mak` `$(APPLY)`, no contrib rebuild — gradle/CMake compiles it, but delete the cached `libjami-core-jni.so` first. Upstream touched this exact code on 2026-05-20 (`6773692fb`, priority only) — expect a rebase conflict there. Worth upstreaming: it is an upstream bug, visible only at our multipliers (4 accounts × deep revocation history × frequent re-registration).

**Watchdog reactive detectors (2026-07-20, app+libjamiclient source).** The 52-minute silent outage (links died 10:42, no recovery until manual hard reset 11:47) exposed two blind spots in the tick-based heuristic (daemon state said "connected" — stale; nothing outgoing stuck — the loss was inbound). Two new detectors, both traffic-free: (1) **error-storm monitor** — `cx/ring/utils/LogStormMonitor.kt` tails own-pid logcat `*:E` (no permission needed) and fires `ConnectionWatchdog.onErrorStorm` on ≥8 TLS-fatal/ICE-failure lines in 60 s (fresh-inbound-evidence veto kills benign-teardown false positives; single "Broken pipe" pairs are benign — banked); smart recover, ×2 within 10 min → hard reset. (2) **passive aliveness clock** — `net/jami/utils/InboundEvidence.kt` (libjamiclient) timestamped from 7 peer-originated DaemonService callbacks (incoming msg/swarm, receipts status 2|3, presence status>0, typing, trust request, incoming call); `deafnessTick` in `ConnectionWatchdog` fires when quiet >10 min with network up: smart, then hard, doubling backoff (10→20→40→60 m cap). Incidents append full context + recent daemon error lines to `Android/data/shiroikuma.jami/files/diag/watchdog-incidents.txt` (named `.log` and in the files root until 2026-11-04 — EMUI's nightly clean-up deletes `*.log` under Android/data, so diag files are never `.log`; `DiagFiles` migrates old ones) and post a Japanese notification (「白い熊 Jami 自動回復」). Staging: these span `jami-android/app/src/main` AND `jami-android/libjamiclient/src/main`.

**Wedge-metric presence triage (2026-07-20, build +10).** The original NOT_SYNCING trigger looped a full recover every tick when a recipient was merely offline (airplane) — an undelivered message alone is NEVER local-fault evidence. Now: `Contact.lastPresence` (stored field, set in `setPresence`) triages `ConnectionHealth.accountStuckMessages` (new presence-annotated scanner over ALL convs; old `accountStuckConvUris` kept for the UI dialogs): CONNECTED-peer-no-ACK → recover; OFFLINE → benign; AVAILABLE → halves the deafness limit (10→5 min); breadth = ≥2 distinct non-offline stuck + inbound quiet >2 min. All wedge recoveries pass `wedgeWithLedger`: identical evidence fingerprint recovers once → one HARD escalation → 60-min stand-down + notification; re-arms on any new evidence. Do NOT reintroduce a bare stuck-message trigger.

**Deafness probe gate (2026-07-20, build +11).** Presence announces are ~10-15 min periodic, so a bare silence clock fires on quiet evenings (~12-min recover loop observed). The clock (now 5 min) only SUSPECTS; on expiry a silent probe re-subscribes the ≤3 best-presence peers per account (`subscribeBuddy(…, true)` — DHT listen re-arm, invisible, no message). Answered within 60 s → reset, nothing else. Unanswered → verified deafness → the smart→hard escalation. Do NOT recover on silence without the probe verdict, and do NOT shorten the limit below the probe window.

**Per-account health model (2026-07-20, build +4).** The global model was blind to PARTIAL failure: healthy accounts mask deaf ones, and "connected" (registration/`accountConnectionSnapshot`) is NOT "receiving" — an account reads REGISTERED while presence + channels deliver nothing ("4/4 connected yet contacts red"). Presence dots come from a SEPARATE per-contact DHT-listen mechanism (`newBuddyNotification`) that no recover re-armed. Now: `InboundEvidence` is per-account (`note(accountId,kind)`/`quietMs(id)`, 7 DaemonService hooks pass accountId); `ConnectionWatchdog.perAccountTick` judges/probes/recovers each account individually (strike1 = `forceReconnectAccount`+`resubscribeAccountPresence`, strike2 = `recoverAccountFromWedge` — that account's proxy off→on, ONE account at a time since all-at-once SIGSEGVs the daemon); every recover path re-arms presence via `resubscribeAccountPresence`; `allHealthy` (ALL accounts connected AND not deaf) gates light-vs-full recover. Do NOT restore a "≥1 connected" light-recover rule, and do NOT re-register without re-subscribing presence (dots stay red). New libjamiclient APIs live in `AccountService`.

**Restricted-network mode (2026-07-20, build +12).** Hostile-WiFi trap = UDP blocked while TCP works (presence probe answers via proxy TCP, ICE dead — probe false-negative). Detection is demand-driven only (never cadence-based): after a visibly failed recovery, `maybeDiagnoseTransport` (10-min throttle) runs `NetProbe.kt` — raw STUN Binding over UDP + bare TCP connect to `turn.jami.net:3478`, ~2 s, zero Jami traffic. UDP-blocked+TCP-ok → `UiPrefs.restricted_net` (persisted): proxy PINNED ON overriding everything incl. manual forced-off (**normal proxy-OFF recovery is exactly wrong there — the full DHT is UDP**), `fullRecover` degrades to re-register-only, TURN-TCP relays carry traffic, honest 「制限ネットワーク」 notification. Exit: 2-min UDP re-tests, TWO consecutive passes (flap damping), retest chain resumed from `tick()` after process restart.

## The peer-key refetch — the central data finding (2026-07-31)

Idle data cost in proxy mode is dominated by ONE mechanism, and it is worth knowing before touching
anything connectivity-related.

Each account listens on `SHA1("peer:" + deviceId)` — a DHT key where peers post
`PeerConnectionRequest` values to reach it. Those values are non-permanent (10-min TTL), are
**never withdrawn** (not on success, not on failure — opendht has no delete: no DELETE route in
proxy mode, no delete message in the protocol, and `cancelPut` is local bookkeeping that is a no-op
for non-permanent values), and each dial mints a **fresh random value id**, so retries accumulate
rather than replace. Steady-state size = inbound dial rate x 10 min, measured at ~60 values.

A push carries only the changed value **ids**; the client discards them and re-GETs the **whole**
key. Measured: **148 / 128 / 80 KiB per push** on three of four accounts, **81 % of all inbound
bytes**, against 4-9 KiB for a healthy account key.

Diagnosing this again: `SK-PROXYDIAG` logs `get key=<hash> bytes=<n>` per GET and `push key=<hash>
ids=<...> pt=<...>` per push (`patches/opendht-push-refetch-hardening.patch`, byte threshold 0).
A 40-hex key that matches no account, contact or conversation member is a DERIVED key — the daemon
listens on `inbox:<deviceId>` and `peer:<deviceId>`, both `SHA1` of that literal string.
`presence-map.txt` (written by `cx.ring.utils.PresenceMap` from the watchdog tick) prints each
account's device id and both derived hashes, which is what turns an unexplained fat key into a
named one. Do NOT assume a fat key is a contact's landfilled account key — that guess was wrong.

Mitigations shipped: per-listener GET coalescing (measured **4.1x**), success-gated cache sweep,
speculative-dial backoff, offline-edge de-listing, and a process-local rendezvous for co-resident
accounts (which were **35 %** of all transports). Everything else is upstream — see
`patches/UPSTREAM-REPORT-dht-connection-costs.md`.

---

## Other build traps

- **A DAEMON BUMP THAT MOVES A PATCHED CONTRIB PACKAGE (2026-08-08, the `20260731-01 → 20260807-01` sync). Three separate defects fired in one afternoon, each costing a build; all three are now fixed in the canonical block, and the fixes are worth understanding rather than trusting blindly.**
  1. **`SK-PATCHSUM` was blind to the package's own version.** It hashes only *our* patch files, so when upstream bumped opendht `4.2.0 → 4.3.1` and dhtnet to a new commit, the gate passed and both OLD extracted trees survived with valid stamps. Diagnostic: compare the mtimes of `contrib/aarch64-linux-android/lib/lib{dhtnet,opendht}.a` — one fresh and one days old is the signature. The gate now hashes the `*_VERSION :=` lines from `rules.mak` too, and **the stamp writer at the end of the block must use the identical formula** or every build re-extracts.
  2. **Dependency order decides which `rules.mak` a package is extracted with.** See the ORDERING RULE comment in the block. Short version: dhtnet depends on pjproject *and* opendht, `make .dhtnet` will pull either in, and a dependency-triggered build uses whatever exists at that moment. Anything we patch goes above whatever needs it.
  3. **Patch failures are not fatal — the block has no `set -e` and cannot have one** (many guards legitimately return non-zero). A failed hunk plus a failed `make` scrolled past into gradle, heading for a link against the stale library. The **contrib sanity gate** before the SWIG step now asserts no `*.rej` anywhere and a build stamp per package, and exits non-zero otherwise. When driving a build from a monitor, still grep the log for `Hunk #… FAILED|saving rejects|make.*(Error|エラー)` — the gate catches the state, the grep catches it sooner.
  - **When one of our patches loses hunks to a bumped package**, regenerate it: apply the preceding patches into a scratch tree, edit the SOURCE there, `diff -u`, and dry-run the result back onto a pristine extract. Never hand-edit the `.patch` body. If upstream moved the code your patch hooks into (2026-08-08: `shutdownAsync()` took over the write-error path), carry the *intent* to the new call path rather than dropping the hunk — a silently degraded diagnostic is worse than a loud failure.
- **A DAEMON BUMP THAT MOVES A *NON-PATCHED* CONTRIB PACKAGE (2026-10-27, the `20260925-01 → 20261023-01` sync). Four failed runs before the fifth built; none of it was our patches.**
  1. **New host tool: `meson` (≥ 0.63).** That daemon added meson package support to contrib (`4e2bf3c5b`) and moved webrtc-audio-processing to 2.1, which builds with meson. Symptom: `/bin/sh: 1: meson: not found` → `make: *** [Makefile:…: .webrtc-audio-processing] エラー 127`, then the cascade `webrtc.h: fatal error: 'api/audio/audio_processing.h' file not found`. Upstream's own image apt-installs it (`docker/Dockerfile`). Installed here user-locally with **`pipx install meson`** (lands in `~/.local/bin`, already on PATH; no sudo needed; undo with `pipx uninstall meson`). `ninja` was already present. It is now in the preflight below.
  2. **A contrib package that failed during a Gradle build is NOT retried by the next Gradle build.** The daemon's CMakeLists runs contrib `make` from `execute_process` at **configure** time only; once the native build directory is configured, Gradle goes straight to ninja and never re-enters contrib. So after fixing the cause, build the package directly — with the NDK cross env exported exactly as in the pjproject block — `rm -f .<pkg> && make .<pkg>` in `daemon/contrib/build-aarch64-linux-android`.
  3. **The CMake cache pins pkg-config results.** Even with webrtc-audio-processing-2 installed, compiles kept `-isystem …/include/webrtc_audio_processing` (the old 1.x path, from the leftover `webrtc-audio-processing.pc` 0.3.1) because `webrtcap_*` was cached. Whenever a contrib package's include path or `.pc` name changes, the native configure must be redone.
  4. **Redo it by deleting the WHOLE configure directory — never `CMakeCache.txt` alone (cost two runs).** With only the cache file gone, ninja's `rebuilding 'build.ninja'` rule re-runs cmake **without AGP's toolchain arguments**: `ANDROID_ABI` is empty, the daemon falls back to `gcc -dumpmachine`, and it starts building a HOST contrib (`-- Building contrib for x86_64-linux-gnu`), which dies on `*** Libnettle 3.10 was not found.` from the host gnutls. Tell-tale: `Building contrib for architectures: Linux-…` instead of `Android-1`. That run leaves `daemon/contrib/{build-,}x86_64-linux-gnu/` behind — untracked, unused, harmless. The correct reset is `rm -rf jami-android/app/.cxx/RelWithDebInfo/<hash> jami-android/app/.cxx/Debug/<hash>`. **Both:** `assembleWithUnifiedPushRelease` ALSO runs `:app:buildCMakeDebug[arm64-v8a]`, so a stale Debug configuration fails the release build just the same. Read `Execution failed for task ':app:buildCMake<Variant>…'` to see which, and use the directory named on the `ninja: Entering directory` line — `.cxx` keeps old hash directories that nothing uses. Compiled contrib is untouched; the daemon objects recompile in a few minutes.
- **NDK 29 / CMake 4.1.2 are on the SDK beta channel.** Install with `sdkmanager --channel=1`; a stable-channel sdkmanager won't list them.
- **`[CXX5304] … SDK XML versions up to 3 … version 4 was encountered`** (printed twice, once per native config pass) is an **environment toolchain mismatch** in the daemon's native build: the installed cmdline-tools/sdkmanager wrote a package `package.xml` at schema **v4**, but the NDK's bundled SDK-meta parser only understands **≤v3**. It is **harmless** and **NOT fixable in project config** — there is no Gradle/CMake suppression for it. It clears only by aligning the cmdline-tools and NDK versions (update or pin both via `sdkmanager`). Do not chase it and do not try to silence it in the build files.
- **Host-lib contamination is a class, not a one-off.** The desktop has more dev libraries than upstream's clean CI container, so other contrib packages can pick up host libs the same way gnutls did. If a new contrib package fails on a missing Android-sysroot header for something the host has, the fix is the same shape: disable that feature in the package's `rules.mak` configure line.
- **Release is unsigned upstream.** The declared `signingConfigs { config }` is never attached to `release`, and there's no `keystore.bin` in-tree. So we build the unsigned release and zipalign + apksigner it ourselves.
- **pkg-config note (not yet hit).** Upstream warns that after a clean, Jami's own cross-compile pkg-config may not rebuild and fall back to the system one. If shared-lib location errors appear, `cd daemon/extras/tools && ./bootstrap && make`.
- **Moving the local repo breaks the daemon contrib's baked paths.** contrib bakes *absolute* install prefixes into its generated pkg-config `.pc` files and CMake metadata. After relocating the working tree (this happened on the `~/git/jami` -> `~/git/shiroikuma-jami` rename), the CMake **configure** step dies with `CMake Error ... Imported target "PkgConfig::dhtnet" includes non-existent path ".../OLD/daemon/contrib/aarch64-linux-android/include"`. Fix without a full contrib rebuild — rewrite the old prefix across contrib metadata, drop the CMake configure cache, rebuild:
  ```bash
  OLD=$HOME/git/jami; NEW=$HOME/git/shiroikuma-jami
  grep -rlI -- "$OLD/" daemon/contrib | while read f; do sed -i "s|$OLD/|$NEW/|g" "$f"; done
  rm -rf jami-android/app/.cxx       # CMake configure cache only; compiled contrib is kept, reconfigure is ~1s
  ```
  Bulletproof fallback if a non-text config can't be rewritten: `rm -rf daemon/contrib/aarch64-linux-android daemon/contrib/build-aarch64-linux-android` and rebuild (slow, tens of minutes).
- **Conversation-item ConstraintLayout edits can't be previewed in the sandbox — change ONE constraint at a time and verify on-device.** Stacking several constraint changes at once cost two regressions on the outgoing file card (`item_conv_file_me.xml`): a multi-change patch that moved the status tick beside the card + re-anchored both ends first overflowed the card off the **left**, then a follow-up blanked the whole conversation (a render failure RecyclerView couldn't recover from). The shipped fix is a **single** line and nothing else. Banked facts about these layouts: outgoing **text bubble** (`message_content`) and **image** already constrain `End_toStartOf="@id/status_icon"` (they reserve the tick column); the **file card** historically did not. The **download button is `GONE` on a sent (outgoing) file**, so anchoring the card's `Start` to it (`Start_toStartOf="@id/file_download_button"`, upstream) left `constrainedWidth` with no firm left bound and a long filename overflowed. **Shipped fix (commit `dddd66a`): `fileInfoLayout` → `Start_toStartOf="parent"`; status tick and right edge left exactly as upstream (tick stays *below* the card).** The "tick beside / right-anchored" idea is NOT in the tree — do not reintroduce it without on-device iteration. The **incoming** file card (`item_conv_file_peer.xml`) was deliberately left untouched: it's bounded by the download button in the normal case, with the same button-`GONE` edge case latent but lower-risk — only revisit if incoming cards are actually seen to overflow.

- **`lintVital` can die on a lint/UAST bug, not on a lint rule — read the message before hunting your code.** 2026-07-28, cost one build: `lintVitalAnalyzeWithUnifiedPushRelease FAILED` with *"Unexpected failure during lint analysis of SettingsExport.kt (this is a bug in lint or one of the libraries it depends on) … Bad parent: class org.jetbrains.kotlin.psi.KtNameReferenceExpression"* in `LightClassUtil.getWrappingClass`. No rule was violated; lint's Kotlin→UAST converter crashed. The trigger was a one-line function body of the shape **`"literal" + if (cond) "a" else ""`** — an unparenthesised `if` expression as the right operand of `+`. Writing it out (`val base = …; return if (cond) "$base-x" else base`) clears it. Distinguishing feature: the failure names a *file* and says "this is a bug in lint", never a lint issue id. Do not go looking for the applicationId/namespace trap — that one reports real issues (`MissingClass` etc.), with line numbers.
- **The test twin (`-PshiroikumaTwin`).** A second, isolated install for destructive testing: `applicationId = shiroikuma.jami.test`, label 「白い熊 GNU Jami 試験」 via the `${appLabel}` manifest placeholder, its own uid and private data dir. It installs alongside because the FileProvider authority (`${applicationId}.file_provider`) and the automation actions are templated, and there is no `sharedUserId`. It **reuses the cached native library** — `JAMI_DATADIR` in the CMake args is only the ringtone-resource fallback (`fileutils::get_resource_dir_path`), never the account data dir (that comes from the client's `filesDir` via `GetAppDataPath`), so the CMake configuration is deliberately left unparameterised and no daemon rebuild is triggered. Only visible cost: call ringtones fall back in the twin, since it cannot read the real install's files directory. Its backup folder defaults to `…/shiroikuma-jami-test` so it cannot accidentally import the real install's archive. Build with `TWIN=1` in the build script; the APK is named `shiroikuma-jami-test_<vn>_arm64-v8a.apk` and still consumes a build number, so none is ever reused.

## One-time toolchain preflight

Host deps (Ubuntu/Noble), SDK beta packages, and the stable keystore. Run once.

```bash
r() { "$@" 2> >(sed $'s/.*/\033[1;31m&\033[0m/' >&2); }

r sudo apt-get update
r sudo apt-get install -y build-essential autoconf automake autogen autopoint libtool m4 nasm yasm ninja-build pkg-config gettext bison bc bzip2 curl unzip zip python-is-python3 cmake swig libpcre2-dev libpcre3-dev

r swig -version   # must be >= 4.2

# meson >= 0.63 — contrib builds webrtc-audio-processing 2.x with it since the 20261023-01 daemon.
# Installed user-locally on this host (no sudo); `sudo apt-get install meson` works equally.
command -v meson >/dev/null || r pipx install meson

export SDKMANAGER=$(find ~/android-sdk/cmdline-tools -name sdkmanager -type f 2>/dev/null | head -1)
r bash -c 'yes | "$SDKMANAGER" --channel=1 --licenses'
r "$SDKMANAGER" --channel=1 "ndk;30.0.16248370" "cmake;4.1.2" "build-tools;36.1.0" "platforms;android-36"

# The keystore cannot be recreated: a new key would not update the installed app. If it or its
# password file is missing, restore both from backup; never generate a new one.
[ -f ~/.android-keystores/jami-custom.jks ] && [ -f ~/.android-keystores/jami-custom.pw ] || echo -e "\033[1;31m>>> restore ~/.android-keystores/jami-custom.jks and jami-custom.pw from backup\033[0m"
```

## First-time clone

```bash
r() { "$@" 2> >(sed $'s/.*/\033[1;31m&\033[0m/' >&2); }

cd ~/git
r git clone git@github.com:ShiroiKuma0/jami.git shiroikuma-jami
cd ~/git/shiroikuma-jami
r git remote add upstream https://github.com/savoirfairelinux/jami-client-android.git
r git fetch upstream
r git checkout -b custom master
r git submodule update --init --recursive   # daemon from review.jami.net, large
```

Then apply the four customizations (edits 1–4 above), commit on `custom`, and push. After that, every build uses the block below.

## UI-surface discipline (HARD RULE, 2026-07-23 — from 白い熊)

**Never replace, remove, or re-map an EXISTING user-facing control or gesture without 白い熊's explicit prior authorization.** That covers tap and long-press assignments, icon actions, menu items, dialog buttons/pills, and any established navigation path (e.g. dot-tap → Dashboard, Dashboard → Monitor pill). New functionality goes into NEW, previously-empty slots (a new button, a free dialog-button slot, a new row) and every existing behaviour stays exactly as it is. If a design genuinely seems to require changing an existing action, STOP and ask first — and when announcing a build, describe added controls precisely so an addition is never mistaken for a replacement. (Icon *reordering* or other changes explicitly requested by 白い熊 are of course fine — the rule is about unauthorized repurposing.)

## Per-change delivery workflow (STRICT — the user tests between every step)

The user builds, sideloads and tests **every** change on-device before it is ever committed. Follow this ordering exactly, with no exceptions:

1. **Deliver the patch + the apply-and-build block ONLY.** Generate the change as a `.patch` (see `patch-naming`), present it, and give the shell block that applies it and builds/signs/sideloads. **Then stop.** Do **NOT** include any `git commit`, `git push`, `git fetch`, rebase, or `git reset --hard` code in that turn — not even "for when you're ready". Pre-empting the push is wrong every single time.
2. **Wait for the user to test.** They may report problems; iterate with more build-only patches. Multiple fix patches can stack on the uncommitted working tree (build block stays `git checkout custom` to keep prior uncommitted patches in place).
3. **Only when the user explicitly says "Push"** do you provide, in that turn: the commit + push block (stage explicit `jami-android/app/src/main` paths — never the daemon submodule or generated JNI — `git commit`, `git push origin custom`), and then the sync/verify in the recon clone (`git fetch fork custom`, check the new tip's content + that the `daemon` gitlink still equals upstream, then `git reset --hard fork/custom`).

One logical change per patch; build-only until the user says "Push". If several related uncommitted patches were tested together, they may be squashed into one commit at push time when that reads as a single logical change.

## Build + sign + deploy

> **Use the block below verbatim — do not hand-roll a fresh one from memory.** Every glitch in practice has come from re-deriving the block instead of lifting it: dropping the `JAVA_HOME` export (Gradle aborts on JDK 11), guessing the build-tools path (it is `~/android-sdk/build-tools/36.1.0`, exported onto `PATH` so `zipalign`/`apksigner` are called bare — never `$BT/zipalign`), adding a `$(date)` stamp to the APK name (there is none — `versionName` carries `+N`), and hand-rolling delivery instead of ending with the **`/after-build`** skill (auto adb-push to the phone, else scp to skhw — no prompt). Copy this block; change only the patch path and the `-PshiroikumaBuild` plumbing.


The daemon and all contrib compile from source on the **first** build (long — tens of minutes, a few hundred MB downloaded; LTO is on). Subsequent builds reuse the cache and finish in minutes; contrib only recompiles when the daemon submodule moves.

> **MANDATORY — never emit a build block without the `JAVA_HOME` export below.** The host's default `java` on `PATH` is **JDK 11**; Gradle 9.x aborts at startup with `Gradle requires JVM 17 or later to run. Your build is currently configured to use JVM 11.` before compiling a single line. The `export JAVA_HOME=<JDK21>` + `PATH` lines are not optional boilerplate — they are the fix. If `java -version` still shows 11 after exporting, check for a stale `org.gradle.java.home` in `gradle.properties` / `~/.gradle/gradle.properties`.

```bash
r() { "$@" 2> >(sed $'s/.*/\033[1;31m&\033[0m/' >&2); }

export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64
export PATH="$HOME/android-sdk/build-tools/36.1.0:$JAVA_HOME/bin:$PATH"

cd ~/git/shiroikuma-jami
r git checkout custom

# daemon-contrib fix (idempotent; submodule, not committed)
r bash -c "grep -q -- '--without-idn --without-brotli' daemon/contrib/src/gnutls/rules.mak || sed -i 's/--without-idn/--without-idn --without-brotli --without-zstd/' daemon/contrib/src/gnutls/rules.mak"

# SK-PATCHSUM (2026-08-06) — MUST run before every contrib guard below. Replaces the one-time
# heals that used to sit here; keep this instead of adding another.
#
# Every guard below is "skip if grep finds MARKER in the extracted source". That cannot see a
# patch which was REGENERATED — the old version contains the same marker, so the step is skipped
# and the stale code ships. It happened twice in two days: dhtnet's SK-ICEREAP on 2026-08-05, and
# pjproject's eviction on 2026-08-06, where SK_EVICT was already present from the previous build
# and hid a missing ENOENT suppression. Picking a fresh marker each time only re-arms the trap.
#
# A checksum over the patch FILES cannot be fooled: change any byte of any patch and the package is
# re-extracted, so rules.mak re-applies the whole chain from the tarball. Stamps are written ONLY
# after a fully successful build (see the end of the block) — a failed build must re-extract again
# next time rather than record "up to date" for code that never compiled.
#
# THE SUM MUST ALSO COVER THE PACKAGE'S OWN VERSION (2026-08-08). The patch-file hash says nothing
# about which upstream tarball is extracted, so when the 20260807-01 daemon bumped opendht
# 4.2.0 -> 4.3.1 and dhtnet to a new commit, our patches were unchanged, the gate passed, and both
# OLD extracted trees survived with valid stamps. `make` skipped them and the new daemon was about
# to link a two-day-old libdhtnet.a built against opendht 4.2.0 — the +163 stale-library failure
# again, from the opposite direction. The version lines live in each package's rules.mak and are
# NOT touched by our $(APPLY) edits, so they are safe to hash (hashing the whole rules.mak would
# re-extract on every build, because this block appends to it after the gate has run).
sk_sum() { cat "$@" 2>/dev/null | md5sum | cut -d" " -f1; }
sk_ver() { grep -hE '^[A-Z0-9_]+_VERSION[[:space:]]*:=' "daemon/contrib/src/$1/rules.mak" 2>/dev/null; }
# A RE-EXTRACT IS NOT ENOUGH ON ITS OWN (2026-09-06, the 20260904-01 sync). The package's OLD
# headers are still sitting in the contrib INSTALL PREFIX, and every contrib compile line puts
# `-I<prefix>/include` BEFORE the package's own `-I../include`. So a bumped package compiles
# against its own stale installed headers and dies on symbols its new source introduced:
# pjproject e9c9ea65 -> 3a92a7ee added TCP-keepalive tuning to sock_bsd.c, whose PJ_TCP_KEEPALIVE_*
# macros exist in the new config.h but NOT in the month-old copy installed in the prefix — "use of
# undeclared identifier PJ_TCP_KEEPALIVE_IDLE", four errors, contrib dead. It reads exactly like a
# broken patch and is not one. Tell-tale: the prefix header's mtime predates the tarball. So
# whenever the gate re-extracts, purge that package's installed footprint too, and let its own
# `make` reinstall. Purge ONLY the three packages we patch — never the whole prefix, which would
# rebuild ffmpeg, gnutls and 35 others for hours.
sk_purge_prefix() {  # $1=pkg
  local p=daemon/contrib/aarch64-linux-android
  case "$1" in
    pjproject) rm -rf "$p"/include/pj "$p"/include/pjlib-util "$p"/include/pjnath \
                      "$p"/include/pjmedia "$p"/include/pjmedia-audiodev "$p"/include/pjmedia-codec \
                      "$p"/include/pjmedia-videodev "$p"/include/pjsip "$p"/include/pjsip-simple \
                      "$p"/include/pjsip-ua "$p"/include/pjsua-lib "$p"/include/pjsua2 \
                      "$p"/include/pj*.h "$p"/include/pjsua2.hpp \
                      "$p"/lib/libpj*.a "$p"/lib/pkgconfig/libpjproject.pc ;;
    opendht)   rm -rf "$p"/include/opendht "$p"/include/opendht.h "$p"/lib/libopendht.* \
                      "$p"/lib/pkgconfig/opendht.pc "$p"/lib/cmake/opendht ;;
    dhtnet)    rm -rf "$p"/include/dhtnet "$p"/lib/libdhtnet.* \
                      "$p"/lib/pkgconfig/dhtnet.pc "$p"/lib/cmake/dhtnet* ;;
  esac
}
sk_gate() {  # $1=pkg, rest=patch files
  local pkg=$1; shift
  local d=daemon/contrib/build-aarch64-linux-android
  local sum; sum=$( { sk_ver "$pkg"; cat "$@" 2>/dev/null; } | md5sum | cut -d" " -f1)
  if [ -d "$d/$pkg" ] && [ "$(cat "$d/.sk-patchsum-$pkg" 2>/dev/null)" != "$sum" ]; then
    echo ">>> $pkg patch set or upstream version changed — forcing re-extract + prefix purge"
    rm -rf "$d/$pkg" "$d/.$pkg" "$d/.dep-$pkg"
    sk_purge_prefix "$pkg"
    # dhtnet is compiled against opendht's HEADERS (2026-11-27). A patch that changes one — the
    # suspend-aware clock changes the type behind dht::time_point — leaves a libdhtnet.a built
    # against the old header unless dhtnet is rebuilt too. Dropping its stamp is enough: the
    # rebuild runs in the existing tree and recompiles what includes the reinstalled headers.
    [ "$pkg" = opendht ] && rm -f "$d/.dhtnet"
  fi
}
r sk_gate dhtnet    patches/dhtnet-*.patch
r sk_gate pjproject patches/pjproject-*.patch
r sk_gate opendht   patches/opendht-*.patch

# ORDERING RULE — EVERY PACKAGE WE PATCH IS SET UP BEFORE ANYTHING THAT DEPENDS ON IT.
# dhtnet depends on BOTH pjproject and opendht, so `make .dhtnet` will pull either in as a
# dependency, and a dependency-triggered build uses whatever rules.mak and environment exist AT
# THAT MOMENT — not what a later section of this block would have set up. Hence: pjproject, then
# opendht, then dhtnet. Both instances of this bug cost a build:
#
#   pjproject (2026-08-06): pulled in as a dependency, its autoconf configure ran WITHOUT the NDK
#     cross env exported inside the pjproject block — the "C compiler cannot create executables"
#     already documented for a bare `make .pjproject`.
#   opendht (2026-08-08): pulled in as a dependency while opendht/rules.mak still had NO $(APPLY)
#     lines, so a PRISTINE opendht was extracted and built. The direct guards further down then
#     applied 2 of our 5 patches onto it out of order — push-refetch expects subscription-diag's
#     context — double-applying one (SK-PUSHGET x6 where one application belongs, SK-SUBREFRESH
#     and connectDeadlineFired at ZERO) and leaving dht_proxy_client.cpp unable to compile.
#
# This was written as a fact about pjproject and was really a fact about dependency order. If a
# future daemon adds another patched contrib dependency, it goes ABOVE the package that needs it.
# pjproject stuck-epoll eviction (idempotent; submodule, not committed — see "The daemon-contrib fix" section)
r bash -c 'cp patches/pjproject-evict-stuck-epoll-sockets.patch daemon/contrib/src/pjproject/; grep -q pjproject-evict-stuck-epoll-sockets.patch daemon/contrib/src/pjproject/rules.mak || sed -i "s|\t\$(APPLY) \$(SRC)/pjproject/0001-android.patch|\t\$(APPLY) \$(SRC)/pjproject/0001-android.patch\n\t\$(APPLY) \$(SRC)/pjproject/pjproject-evict-stuck-epoll-sockets.patch|" daemon/contrib/src/pjproject/rules.mak'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/pjproject" ] && ! grep -q "SK-EPOLLQUIET" "$d/pjproject/pjlib/src/pj/ioqueue_epoll.c"; then (cd "$d/pjproject" && patch -flp1) < patches/pjproject-evict-stuck-epoll-sockets.patch; fi'

# pjnath rate-limit for a permanently-erroring STUN socket (SK-RXERR). Guard: SK_RX_ERR_LOG_EVERY.
# on_data_recvfrom() logged EVERY failed read at PJ_PERROR level 2, which always formats even when
# the client discards the line — measured at ~13% of a burning core, and the discard is why the
# fault was invisible in logcat. First failure plus one in N now, carrying the fd and the count.
r bash -c 'cp patches/pjproject-throttle-erroring-stun-socket.patch daemon/contrib/src/pjproject/; grep -q pjproject-throttle-erroring-stun-socket.patch daemon/contrib/src/pjproject/rules.mak || sed -i "s|\t\$(APPLY) \$(SRC)/pjproject/pjproject-evict-stuck-epoll-sockets.patch|\t\$(APPLY) \$(SRC)/pjproject/pjproject-evict-stuck-epoll-sockets.patch\n\t\$(APPLY) \$(SRC)/pjproject/pjproject-throttle-erroring-stun-socket.patch|" daemon/contrib/src/pjproject/rules.mak'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/pjproject" ] && ! grep -q SK_RX_ERR_LOG_EVERY "$d/pjproject/pjnath/src/pjnath/stun_sock.c"; then (cd "$d/pjproject" && patch -flp1) < patches/pjproject-throttle-erroring-stun-socket.patch; fi'
# SK-DIAGGATE (2026-11-01): LAST in the pjproject chain — turns SK_EVICT into a no-op unless Settings →
# Diagnostics → Connections is on. Both halves, like every contrib patch: rules.mak line + direct guard.
r bash -c 'cp patches/pjproject-diag-gate.patch daemon/contrib/src/pjproject/; m=daemon/contrib/src/pjproject/rules.mak; grep -q pjproject-diag-gate.patch "$m" || sed -i "s|^\t\$(APPLY) \$(SRC)/pjproject/pjproject-throttle-erroring-stun-socket.patch\$|&\n\t\$(APPLY) \$(SRC)/pjproject/pjproject-diag-gate.patch|" "$m"'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/pjproject" ] && ! grep -q SK-DIAGGATE "$d/pjproject/pjlib/src/pj/ioqueue_epoll.c"; then (cd "$d/pjproject" && patch -flp1) < patches/pjproject-diag-gate.patch; fi'

# Rebuild pjproject if the stamp is older than ANY patched source. Naming only ioqueue_epoll.c here
# is the same trap that shipped a stale libdhtnet in +163 — stun_sock.c alone would be skipped.
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ ! -f "$d/.pjproject" ] || [ -n "$(find "$d/pjproject/pjlib/src/pj/ioqueue_epoll.c" "$d/pjproject/pjnath/src/pjnath/stun_sock.c" -newer "$d/.pjproject" 2>/dev/null | head -1)" ]; then
  export ANDROID_NDK="$HOME/android-sdk/ndk/30.0.16248370" TARGET=aarch64-linux-android API=26
  export TOOLCHAIN="$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64"
  export CC="$TOOLCHAIN/bin/${TARGET}${API}-clang" CXX="$TOOLCHAIN/bin/${TARGET}${API}-clang++"
  export AS="$CC -c" AR="$TOOLCHAIN/bin/llvm-ar" RANLIB="$TOOLCHAIN/bin/llvm-ranlib" STRIP="$TOOLCHAIN/bin/llvm-strip" LD="$TOOLCHAIN/bin/ld"
  rm -f "$d/.pjproject" && make -C "$d" .pjproject
fi'

# opendht rules.mak $(APPLY) coverage (2026-08-06). opendht/rules.mak carried ZERO $(APPLY) lines
# while FIVE of our patches were live in the extracted tree — they survived only because the
# working tree persists, so a fresh clone or a forced re-extract dropped every one of them silently.
# Same hole that was closed for dhtnet on 2026-08-05. ORDER IS LOAD-BEARING and was verified against
# a pristine 4.2.0 tarball: connect-resilience, subscription-refresh, subscription-diag,
# push-refetch-hardening, dht-message-stats-diag. Moving subscription-diag ahead of
# subscription-refresh makes it FAIL outright and silently loses a hunk (SK-PROXYDIAG 10 not 11).
r bash -c 'om=daemon/contrib/src/opendht/rules.mak
cp patches/opendht-proxy-connect-resilience.patch daemon/contrib/src/opendht/
grep -q opendht-proxy-connect-resilience.patch "$om" || sed -i "s|^\t\$(MOVE)|\t\$(APPLY) \$(SRC)/opendht/opendht-proxy-connect-resilience.patch\n\t\$(MOVE)|" "$om"
prev=opendht-proxy-connect-resilience
for p in opendht-proxy-subscription-refresh opendht-proxy-subscription-diag opendht-push-refetch-hardening opendht-dht-message-stats-diag opendht-proxy-rx-stats opendht-suspend-aware-clock opendht-diag-gate; do
  cp "patches/$p.patch" daemon/contrib/src/opendht/
  grep -q "$p.patch" "$om" || sed -i "s|^\t\$(APPLY) \$(SRC)/opendht/$prev.patch\$|&\n\t\$(APPLY) \$(SRC)/opendht/$p.patch|" "$om"
  prev=$p
done'

# opendht push-refetch hardening (SK-PUSHGET): coalesce post-push gets, sweep the value cache only
# on a SUCCESSFUL get (a failed one used to expire every cached value = mass false-offline), and
# per-key byte attribution for gets. rules.mak carries the $(APPLY); this also heals an existing tree.
r bash -c 'cp patches/opendht-push-refetch-hardening.patch daemon/contrib/src/opendht/'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/opendht" ] && ! grep -q "SK-PUSHGET" "$d/opendht/src/dht_proxy_client.cpp"; then (cd "$d/opendht" && patch -flp1) < patches/opendht-push-refetch-hardening.patch && rm -f "$d/.opendht"; fi'
# suspend-aware clock (SK-BOOTCLOCK, 2026-11-27) — in the chain BEFORE the diag gate, which stays last.
# dht::clock becomes CLOCK_BOOTTIME (monotonic, but counting the time the phone was suspended) instead of
# std::chrono::steady_clock, and DhtRunner looks at its scheduler at least once a minute. With the stock
# clock a phone that sleeps wakes up believing no time has passed: the refresh of its presence announcement
# is still "minutes away" while every storing node dropped the value long ago. rules.mak carries the
# $(APPLY); this heals an existing tree, and sits BEFORE the make below so that a heal is also built.
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/opendht" ] && ! grep -q SK-BOOTCLOCK "$d/opendht/include/opendht/utils.h"; then (cd "$d/opendht" && patch -flp1) < patches/opendht-suspend-aware-clock.patch && rm -f "$d/.opendht" "$d/.dhtnet"; fi'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ ! -f "$d/.opendht" ]; then echo ">>> opendht missing/changed — rebuilding"; make -C "$d" .opendht; fi'

# dhtnet LAN-interface fix (idempotent; submodule, not committed — see "The daemon-contrib fix" section)
r bash -c 'cp patches/dhtnet-prefer-lan-interface.patch daemon/contrib/src/dhtnet/; grep -q dhtnet-prefer-lan-interface.patch daemon/contrib/src/dhtnet/rules.mak || sed -i "s|^\t\$(MOVE)|\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-prefer-lan-interface.patch\n\t\$(MOVE)|" daemon/contrib/src/dhtnet/rules.mak'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/dhtnet" ] && ! grep -q lanCapable "$d/dhtnet/src/ip_utils.cpp"; then (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-prefer-lan-interface.patch && rm -f "$d/.dhtnet"; fi'

# dhtnet UPnP circuit breaker (idempotent; submodule, not committed — canonical patch at patches/)
r bash -c 'cp patches/dhtnet-upnp-circuit-breaker.patch daemon/contrib/src/dhtnet/; grep -q dhtnet-upnp-circuit-breaker.patch daemon/contrib/src/dhtnet/rules.mak || sed -i "s|\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-prefer-lan-interface.patch|\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-prefer-lan-interface.patch\n\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-upnp-circuit-breaker.patch|" daemon/contrib/src/dhtnet/rules.mak'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/dhtnet" ] && ! grep -q upnpBreakerFails "$d/dhtnet/src/ice_transport.cpp"; then (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-upnp-circuit-breaker.patch && rm -f "$d/.dhtnet"; fi'

# dhtnet IceTransport lifecycle census (SK-ICEDIAG) — MUST be applied before the throttle patch,
# whose diff context includes these lines. Guard: skIceStateName (NOT skIceCreated — that marker
# is also in the superseded version, so it would mask a stale tree; see the one-time heal above).
r bash -c 'cp patches/dhtnet-ice-transport-diag.patch daemon/contrib/src/dhtnet/; grep -q dhtnet-ice-transport-diag.patch daemon/contrib/src/dhtnet/rules.mak || sed -i "s|\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-upnp-circuit-breaker.patch|\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-upnp-circuit-breaker.patch\n\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-ice-transport-diag.patch|" daemon/contrib/src/dhtnet/rules.mak'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/dhtnet" ] && ! grep -q skIceStateName "$d/dhtnet/src/ice_transport.cpp"; then (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-ice-transport-diag.patch && rm -f "$d/.dhtnet"; fi'

# dhtnet spin throttle for IceTransport event threads (SK-ICEREAP v2). Guard: SK_ICE_SPIN_TRIP.
# v1 was gated on _isFailed() and never fired once — the census behind it read pj_ice_strans_state
# with an off-by-one legend, so RUNNING spinners were recorded as FAILED. v2 gates on observed
# behaviour instead: a run of polls that neither blocked nor delivered payload is capped at 100 Hz.
r bash -c 'cp patches/dhtnet-throttle-failed-ice-transports.patch daemon/contrib/src/dhtnet/; grep -q dhtnet-throttle-failed-ice-transports.patch daemon/contrib/src/dhtnet/rules.mak || sed -i "s|\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-ice-transport-diag.patch|\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-ice-transport-diag.patch\n\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-throttle-failed-ice-transports.patch|" daemon/contrib/src/dhtnet/rules.mak'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/dhtnet" ] && ! grep -q SK_ICE_SPIN_TRIP "$d/dhtnet/src/ice_transport.cpp"; then (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-throttle-failed-ice-transports.patch && rm -f "$d/.dhtnet"; fi'

# dhtnet SK-ICEDIAG family — apply IN THIS ORDER, each one's diff context includes the previous.
# Guards: SK_CM / SK_CM("request / mxshutdown / SK_CM("established
# rules.mak $(APPLY) coverage (2026-08-05): these five were only ever applied by the direct-patch
# guards below, and those guards grep files that do NOT exist on a fresh contrib extract — so a
# clean tree silently dropped all five (rules.mak carried 4 $(APPLY) lines for 9 patches). Chain
# them after the throttle patch, in order; each one's diff context includes the previous.
r bash -c 'prev=dhtnet-throttle-failed-ice-transports; m=daemon/contrib/src/dhtnet/rules.mak;
for p in dhtnet-ice-churn-diag dhtnet-ice-reason-diag dhtnet-shutdown-reason-diag dhtnet-peer-account-diag dhtnet-local-sibling-rendezvous dhtnet-local-rendezvous-diag dhtnet-late-answer-redial dhtnet-turn-skip-ipv6-lookup dhtnet-diag-gate; do
  cp "patches/$p.patch" daemon/contrib/src/dhtnet/
  grep -q "$p.patch" "$m" || sed -i "s|^\t\$(APPLY) \$(SRC)/dhtnet/$prev.patch\$|&\n\t\$(APPLY) \$(SRC)/dhtnet/$p.patch|" "$m"
  prev=$p
done'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; grep -q "SK_CM" "$d/dhtnet/src/connectionmanager.cpp"                || { (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-ice-churn-diag.patch; rm -f "$d/.dhtnet"; }'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; grep -q "SK_CM(\"request" "$d/dhtnet/src/connectionmanager.cpp"      || { (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-ice-reason-diag.patch; rm -f "$d/.dhtnet"; }'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; grep -q "mxshutdown" "$d/dhtnet/src/multiplexed_socket.cpp"          || { (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-shutdown-reason-diag.patch; rm -f "$d/.dhtnet"; }'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; grep -q "SK_CM(\"established" "$d/dhtnet/src/connectionmanager.cpp" || { (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-peer-account-diag.patch; rm -f "$d/.dhtnet"; }'
# dhtnet process-local rendezvous for co-resident accounts (SK-LOCALRDV). Guard: SK-LOCALRDV.
r bash -c 'cp patches/dhtnet-local-sibling-rendezvous.patch daemon/contrib/src/dhtnet/; grep -q dhtnet-local-sibling-rendezvous.patch daemon/contrib/src/dhtnet/rules.mak || sed -i "s|\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-peer-account-diag.patch|\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-peer-account-diag.patch\n\t\$(APPLY) \$(SRC)/dhtnet/dhtnet-local-sibling-rendezvous.patch|" daemon/contrib/src/dhtnet/rules.mak'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/dhtnet" ] && ! grep -q "SK-LOCALRDV" "$d/dhtnet/src/connectionmanager.cpp"; then (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-local-sibling-rendezvous.patch; fi'
# connection-failure + local-rendezvous diagnostics (SK-RDVDIAG, 2026-10-31) — AFTER the rendezvous patch,
# whose code it instruments. dhtnet's logger is null in release, so every ICE/TLS/trust failure on the
# connect path was silent; this mirrors each one to logcat (tag SK-ICEDIAG, "fail …" / "localrdv …").
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/dhtnet" ] && ! grep -q "SK-RDVDIAG" "$d/dhtnet/src/connectionmanager.cpp"; then (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-local-rendezvous-diag.patch; fi'
# late-answer redial hook (SK-LATEANSWER, 2026-11-26) — BEFORE the diag gate, which stays last. A peer in doze
# answers a connection request after the 30 s wait; dhtnet dropped that answer and nothing dialled again.
# The hook reports it; jami-late-answer-redial.patch (daemon's own source) then redials at once.
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/dhtnet" ] && ! grep -q SK-LATEANSWER "$d/dhtnet/src/connectionmanager.cpp"; then (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-late-answer-redial.patch; fi'
# no AAAA question for the TURN server on a network without IPv6 (SK-TURNV6, 2026-12-05) — BEFORE the diag gate.
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/dhtnet" ] && ! grep -q SK-TURNV6 "$d/dhtnet/src/turn/turn_cache.cpp"; then (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-turn-skip-ipv6-lookup.patch && rm -f "$d/.dhtnet"; fi'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/dhtnet" ] && ! grep -q SK-DIAGGATE "$d/dhtnet/src/connectionmanager.cpp"; then (cd "$d/dhtnet" && patch -flp1) < patches/dhtnet-diag-gate.patch; fi'   # SK-DIAGGATE, last

# Rebuild dhtnet if ANY of its sources is newer than the stamp. The old form named ice_transport.cpp
# and ip_utils.cpp explicitly, so a change to connectionmanager.cpp alone was SILENTLY SKIPPED and
# +163 shipped a stale libdhtnet with the new diagnostics simply absent from the APK (2026-07-30).
#
# NOTE THE PARENTHESES (2026-08-05). Without them this reads
#   ( -name "*.cpp" )  OR  ( -name "*.h" AND -newer stamp )
# because find's -o binds looser than its implicit AND — so EVERY .cpp matched unconditionally and
# dhtnet was rebuilt on every single build, stamp or no stamp. It failed safe (over-building, never
# under-building) so it only ever cost time, but the guard was not actually testing anything. Same
# operator-precedence family as the `pgrep -f` self-match invariant in CLAUDE.md.
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ ! -f "$d/.dhtnet" ] || [ -n "$(find "$d/dhtnet/src" \( -name "*.cpp" -o -name "*.h" \) -newer "$d/.dhtnet" 2>/dev/null | head -1)" ]; then echo ">>> dhtnet sources changed — rebuilding"; rm -f "$d/.dhtnet" && make -C "$d" .dhtnet; fi'


# de-list absent devices (SK-ABSENTNODE; idempotent; daemon's OWN source). Honours the presence
# OFFLINE edge, which upstream discards, so an absent device leaves the speculative dial pool.
r bash -c 'grep -q SK-ABSENTNODE daemon/src/jamidht/conversation.cpp || (cd daemon && patch -flp1) < patches/jami-delist-absent-devices.patch'
# history-load diagnostics (SK-LOADDIAG, 2026-11-01; daemon's OWN source). AFTER absent-devices, which
# also edits conversation.cpp. Logs slow history loads and io-pool starvation to logcat (tag SK-LOADDIAG).
r bash -c 'grep -q SK-LOADDIAG daemon/src/jamidht/conversation.cpp || (cd daemon && patch -flp1) < patches/jami-loadhistory-diag.patch'
# swarm-sync trace (SK-SWARMSYNC, 2026-11-01; daemon's OWN source) — AFTER loadhistory-diag, whose lines it extends.
r bash -c 'grep -q SK-SWARMSYNC daemon/src/jamidht/conversation.cpp || (cd daemon && patch -flp1) < patches/jami-swarmsync-diag.patch'
# the one diagnostics switch (SK-DIAGGATE; daemon's OWN source). Defines sk_diag_on(), which every SK diagnostic
# in the daemon and the contrib libraries consults; reads <data dir>/sk-diag, written by Settings → Diagnostics.
r bash -c 'grep -q SK-DIAGGATE daemon/src/manager.cpp || (cd daemon && patch -flp1) < patches/jami-diag-gate.patch'

# opendht DHT message-stats diag (SK-DHTSTATS): per-kind in/out message counts + passively-learned
# node count, one line per confirmNodes tick. FULL-DHT mode only (proxy mode constructs no Dht).
r bash -c 'cp patches/opendht-dht-message-stats-diag.patch daemon/contrib/src/opendht/'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/opendht" ] && ! grep -q "SK-DHTSTATS" "$d/opendht/src/dht.cpp"; then (cd "$d/opendht" && patch -flp1) < patches/opendht-dht-message-stats-diag.patch && rm -f "$d/.opendht"; fi'
# proxy receive figures for the watchdog (SK-PROXYRX, 2026-11-27) — BEFORE the diag gate, which stays last.
# NOT a diagnostic: dht::skProxyRxStats(accountId) is what the watchdog's "did this account's proxy
# deliver?" acquittal reads, through jami-proxy-rx-stats.patch. Until then it parsed the SK-PROXYDIAG tick
# out of logcat, so switching that diagnostic off (the default) silently disabled the acquittal.
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/opendht" ] && ! grep -q SK-PROXYRX "$d/opendht/src/dht_proxy_client.cpp"; then (cd "$d/opendht" && patch -flp1) < patches/opendht-proxy-rx-stats.patch && rm -f "$d/.opendht"; fi'
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; if [ -d "$d/opendht" ] && ! grep -q SK-DIAGGATE "$d/opendht/src/dht.cpp"; then (cd "$d/opendht" && patch -flp1) < patches/opendht-diag-gate.patch; fi'   # SK-DIAGGATE, last

# swarm redial backoff (SK-SWARMBACKOFF; idempotent; daemon's OWN source — no rules.mak, no contrib
# rebuild). 60 s base doubling to a 30 min cap, gating ONLY maintainBuckets' speculative dial.
r bash -c 'grep -q SK-SWARMBACKOFF daemon/src/jamidht/swarm/swarm_manager.cpp || (cd daemon && patch -flp1) < patches/jami-swarm-redial-backoff.patch'

# trust-request confirm-once (SK-TRUSTCONFIRM; idempotent; daemon's OWN source). Without it every
# re-delivered trust request on an already-active contact re-sends a confirmation: one putEncrypted
# PER DEVICE with an RSA sign+encrypt, on every restore. Profiled at 49% of CPU samples.
r bash -c 'grep -q SK-TRUSTCONFIRM daemon/src/jamidht/contact_list.cpp || (cd daemon && patch -flp1) < patches/jami-trust-request-confirm-once.patch'
# outgoing-transfer progress (SK-OUTPROGRESS, 2026-11-22; idempotent; daemon's OWN source). The sender
# learns nothing while a peer pulls a file; this announces the start and serves the byte count under
# "<fileId>?sk-out" for the sent-file bubble (FileHandover.kt). Touches only data_transfer.{cpp,h}.
r bash -c 'grep -q SK-OUTPROGRESS daemon/src/data_transfer.cpp || (cd daemon && patch -flp1) < patches/jami-outgoing-transfer-progress.patch'

# DHT client mode (SK-CLIENTMODE; idempotent; daemon's OWN source). Inert in proxy mode; applies
# only on the full-DHT escalation path. Honoured by every opendht since 1.4.0 (2017).
r bash -c 'grep -q SK-CLIENTMODE daemon/src/jamidht/jamiaccount.cpp || (cd daemon && patch -flp1) < patches/jami-dht-client-mode.patch'

# audio-path diagnostics (SK-AUDIODIAG; idempotent; daemon's OWN source — no rules.mak, no contrib
# rebuild). Counts raw inbound RTP before decrypt, the peer's decoded RMS, our own captured RMS, and
# logs the peer's voice_activity INFO, which upstream parses and drops. Diagnostic only.
#
# THE GUARD CHECKS BOTH HALVES, and heals a half-applied tree before re-applying. This is the ONLY
# patch of ours that CREATES a file (src/media/audio/sk_audio_diag.h), and that file is UNTRACKED in
# the submodule — so its two halves can drift apart, in either direction, and a marker-only guard is
# blind to both (2026-09-06, cost two builds):
#   * An upstream sync needs `git reset --hard` in daemon/ for the submodule to advance. That
#     reverts the nine tracked files and LEAVES the untracked header, so the patch rejects with
#     "The next patch would create the file ... which already exists!".
#   * Delete the header alone and you get the mirror image: the marker is still in
#     audio_rtp_session.cpp, the guard skips the patch, and the native build dies four times over
#     with "'sk_audio_diag.h' file not found".
# Either half missing must re-apply BOTH halves, so revert the tracked nine first — patch would
# otherwise refuse them as already applied. No other patch touches those files, so the revert is safe.
r bash -c 'if ! grep -q SK-AUDIODIAG daemon/src/media/audio/audio_rtp_session.cpp || [ ! -f daemon/src/media/audio/sk_audio_diag.h ]; then
  echo ">>> SK-AUDIODIAG half-applied or absent — reverting its files and re-applying whole"
  git -C daemon checkout -- src/media/audio/audio_receive_thread.cpp src/media/audio/audio_receive_thread.h \
    src/media/audio/audio_rtp_session.cpp src/media/audio/audio_rtp_session.h \
    src/media/audio/audio_sender.cpp src/media/audio/audio_sender.h \
    src/media/socket_pair.cpp src/media/socket_pair.h src/sip/sipcall.cpp 2>/dev/null
  rm -f daemon/src/media/audio/sk_audio_diag.h
  (cd daemon && patch -flp1) < patches/jami-audio-rtp-diag.patch
fi'

# capture-silence fallback (SK-CAPTUREZERO; idempotent; daemon's OWN source). 5 s of exact-zero raw
# capture on a low-latency MMAP VOICE_COMMUNICATION stream => re-open on VOICE_RECOGNITION +
# PERFORMANCE_MODE_NONE, persisted per device.
#
# This REPLACED jami-honour-capture-format.patch (SK-CAPTUREFMT), which is GONE — that half was
# 白い熊's Gerrit 35396/35397 and LANDED UPSTREAM in the 20260731-01 daemon (a8f6aa1f6, a676e1b1b).
# Re-applying it rejected two hunks and fuzz-inserted a duplicate `const bool isFloat` — a compile
# error. The patch file no longer exists. Never re-add the format half.
r bash -c 'grep -q SK-CAPTUREZERO daemon/src/media/audio/aaudio/aaudiolayer.cpp || (cd daemon && patch -flp1) < patches/jami-capture-silence-fallback.patch'

# pjsip/pjnath errors reach the log at all (SK-SIPLOG; idempotent; daemon's OWN source). setSipLogLevel()
# defaulted to 0, so the pj_log callback it installs two lines later was never invoked and EVERY pjsip and
# pjnath diagnostic was discarded — on Android the env var that raises it cannot practically be set, so
# that is permanent blindness, and it is why a 100%-CPU pjnath spin was invisible for 24 h in Aug 2026.
# Default is now 2 (fatal+error). Nearly free: pj_perror_imp() formats the message BEFORE invoke_log()
# checks the level, so raising it adds the write, never the formatting. Pairs with SK-RXERR's rate limit —
# without that a wedged socket would deliver ~16 000 identical lines a second.
r bash -c 'grep -q SK-SIPLOG daemon/src/manager.cpp || (cd daemon && patch -flp1) < patches/jami-sip-log-errors-by-default.patch'

# (jami-namedirectory-reresolve.patch / SK-NSRESOLVE was here until 2026-11-22: 白い熊's Gerrit 36883,
# merged upstream as daemon ab2dd626d in 20261106-01. The patch file is gone; never re-add it.)

# current-CRL-only (idempotent; daemon's OWN source — no rules.mak, no contrib rebuild)
r bash -c 'grep -q SK-CRL-CURRENT daemon/src/jamidht/account_manager.cpp || (cd daemon && patch -flp1) < patches/jami-publish-current-crl-only.patch'
r bash -c 'find jami-android/app/build/intermediates/cxx -name libjami-core-jni.so -delete 2>/dev/null; true'

# SWIG import APIs (idempotent; daemon's OWN .i files — MUST precede make-swig.sh, it feeds it)
r bash -c 'grep -q "const std::string& accountId" <(grep "^std::string addAccount" daemon/bin/jni/configurationmanager.i) || (cd daemon && patch -flp1) < patches/jami-swig-import-apis.patch'
# proxy receive figures (SK-PROXYRX, 2026-11-27; idempotent; daemon's OWN source + configurationmanager.i, so it
# MUST precede make-swig.sh and follow jami-swig-import-apis, which edits the same .i file). Adds
# libjami::getProxyRxStats(accountId); needs opendht-proxy-rx-stats.patch — without it this does not compile.
r bash -c 'grep -q SK-PROXYRX daemon/src/client/configurationmanager.cpp || (cd daemon && patch -flp1) < patches/jami-proxy-rx-stats.patch'
# fetch retry (SK-FETCHRETRY, 2026-11-23; idempotent; daemon's OWN source). A fetch that failed on a dead git
# channel (peer process killed, nothing closed the channel) is retried once, 2 s later, on a fresh channel.
r bash -c 'grep -q SK-FETCHRETRY daemon/src/jamidht/conversation_module.cpp || (cd daemon && patch -flp1) < patches/jami-fetch-retry.patch'
# channel diagnostics (SK-CHANDIAG, 2026-11-23; idempotent; daemon's OWN source). AFTER jami-dht-client-mode,
# which also edits jamiaccount.cpp. Logs each incoming channel request with its verdict, and the swarm
# channel's results, at ERROR level under the Connections switch.
r bash -c 'grep -q SK-CHANDIAG daemon/src/jamidht/jamiaccount.cpp || (cd daemon && patch -flp1) < patches/jami-channel-diag.patch'
# late-answer redial (SK-LATEANSWER, 2026-11-26; idempotent; daemon's OWN source). AFTER jami-channel-diag, which
# also edits jamiaccount.cpp. Needs dhtnet-late-answer-redial.patch (ConnectionManager::onLateAnswer) — without
# the dhtnet half this does not compile.
r bash -c 'grep -q SK-LATEANSWER daemon/src/jamidht/jamiaccount.cpp || (cd daemon && patch -flp1) < patches/jami-late-answer-redial.patch'
# queued read receipts (SK-READRETRY, 2026-11-26; idempotent; daemon's OWN source). AFTER jami-late-answer-redial,
# which also edits jamiaccount.cpp. A read receipt was sent only over a channel open at that instant and dropped
# otherwise; it now goes through the message engine and is sent once the peer is reachable.
r bash -c 'grep -q SK-READRETRY daemon/src/jamidht/jamiaccount.cpp || (cd daemon && patch -flp1) < patches/jami-read-receipt-retry.patch'
# alive ping (SK-ALIVE, 2026-11-26; idempotent; daemon's OWN source). AFTER jami-read-receipt-retry, whose
# isSilent() in im/message_engine.cpp it extends. Keeps only the newest undelivered "application/x-sk-alive"
# account message per peer (the bridge's bridge_ping) and raises no message status for it.
r bash -c 'grep -q SK-ALIVE daemon/src/im/message_engine.cpp || (cd daemon && patch -flp1) < patches/jami-alive-ping.patch'
# presence reset (SK-PRESRESET, 2026-11-27; idempotent; daemon's OWN source, presence_manager.cpp only). A buddy
# that is no longer listened for, or whose DHT was restarted, is reported offline instead of staying in the
# account's presence cache as online — the cache answered the next subscription, so a dot stayed blue for a
# peer that had left.
r bash -c 'grep -q SK-PRESRESET daemon/src/jamidht/presence_manager.cpp || (cd daemon && patch -flp1) < patches/jami-presence-reset.patch'
# re-announce (SK-REANNOUNCE, 2026-11-27; idempotent; daemon's OWN source + configurationmanager.i, so it MUST
# precede make-swig.sh). LAST of the daemon patches: it was generated on top of all of them (jamiaccount.cpp/.h,
# account_manager.cpp/.h, and the three files of jami-proxy-rx-stats). Adds libjami::reannouncePresence(accountId),
# which the app's keep-alive timer calls on a full-DHT phone on battery (FullDhtKeepAlive.kt).
r bash -c 'grep -q SK-REANNOUNCE daemon/src/client/configurationmanager.cpp || (cd daemon && patch -flp1) < patches/jami-reannounce-presence.patch'
# redial undelivered (SK-REDIAL, 2026-11-28; idempotent; daemon's OWN source: im/message_engine.cpp/.h,
# sip/sipaccountbase.h, jamidht/jamiaccount.h). AFTER jami-reannounce-presence (jamiaccount.h) and jami-alive-ping
# (message_engine.cpp): generated on top of both. While a message waits undelivered, an account on the FULL DHT asks
# its peer's devices for a channel again every 3 minutes (a proxy account does not); a redial does not count
# against MAX_RETRIES.
r bash -c 'grep -q SK-REDIAL daemon/src/im/message_engine.cpp || (cd daemon && patch -flp1) < patches/jami-redial-undelivered.patch'
# call waits for the device (SK-CALLWAIT, 2026-11-29; idempotent; daemon's OWN source: jamidht/jamiaccount.cpp/.h).
# AFTER jami-redial-undelivered (jamiaccount.h): generated on top of everything above. A call asks a device for its
# SIP channel up to three times (3 x dhtnet's 30 s) instead of failing after the first unanswered request — a phone
# in doze needs 40-50 s to wake. The app shows "Waiting for the other device…" meanwhile (CallFragment).
r bash -c 'grep -q SK-CALLWAIT daemon/src/jamidht/jamiaccount.cpp || (cd daemon && patch -flp1) < patches/jami-call-wait-for-device.patch'
# silent dial (SK-DIALPEER, 2026-11-29; idempotent; daemon's OWN source + configurationmanager.i, so it MUST precede
# make-swig.sh). LAST of the daemon patches, AFTER jami-call-wait-for-device (same two jamiaccount files). Adds
# libjami::dialPeer(accountId, peerUri): ask every device of a contact for the message channel, sending nothing.
# The app calls it for a blue contact whose conversation is on screen (ConversationPresenter.dialBluePeerOnce).
r bash -c 'grep -q SK-DIALPEER daemon/src/client/configurationmanager.cpp || (cd daemon && patch -flp1) < patches/jami-dial-peer.patch'
# move an account to another DHT proxy (SK-PROXYSWITCH, 2026-12-05; daemon's OWN source and bin/jni/configurationmanager.i,
# so it MUST precede make-swig.sh). LAST of the daemon patches, AFTER jami-dial-peer (same five files). Adds
# libjami::switchProxyServer(accountId, proxy): replaces the proxy the account drew and cached for two weeks; the
# app re-registers. cx.ring.utils.ProxyGuard decides when — an account must never stay on a proxy that refuses it.
r bash -c 'grep -q SK-PROXYSWITCH daemon/src/client/configurationmanager.cpp || (cd daemon && patch -flp1) < patches/jami-proxy-switch.patch'

# CONTRIB SANITY GATE (2026-08-08) — MUST sit between the patch steps and the build.
#
# This block deliberately has NO `set -e`: many guards legitimately return non-zero (`[ -d … ] &&`
# on an absent dir, `grep -q … ||` when a marker is missing), so aborting on any non-zero status
# would break it. The cost is that a REAL failure scrolls past just as quietly. On 2026-08-08 a
# patch lost 2 of 8 hunks and `make` returned an error for the dhtnet target; the block sailed on
# into gradle, which would have linked the stale libdhtnet.a still sitting in the install prefix.
# Nothing in the output distinguished that from a good run — it was caught only because a monitor
# happened to be grepping for "Hunk … FAILED".
#
# So assert the two things that are true of every good contrib run, and stop if either fails:
# no reject files anywhere, and a build stamp for each package we patch.
sk_contrib_ok() {
  local d=daemon/contrib/build-aarch64-linux-android bad=0 rej pkg
  rej=$(find "$d/dhtnet" "$d/opendht" "$d/pjproject" daemon/src daemon/bin -name "*.rej" 2>/dev/null)
  if [ -n "$rej" ]; then
    echo -e "\033[1;31m>>> REJECTED HUNKS — a patch did not apply to this source:\033[0m"
    echo -e "\033[1;31m$rej\033[0m"; bad=1
  fi
  for pkg in pjproject opendht dhtnet; do
    [ -f "$d/.$pkg" ] || { echo -e "\033[1;31m>>> contrib $pkg has NO build stamp — it did not build\033[0m"; bad=1; }
  done
  [ "$bad" = 0 ]
}
if ! sk_contrib_ok; then
  echo -e "\033[1;31m>>> ABORTING before the build: contrib is not in a shippable state.\033[0m"
  echo -e "\033[1;33m    Regenerate the failing patch against the new source (never hand-edit the\033[0m"
  echo -e "\033[1;33m    .patch body), then rm -rf the package dir AND its stamps and re-run.\033[0m"
  exit 1
fi
echo -e "\033[1;36m>>> contrib sanity OK (no rejects, all packages stamped)\033[0m"

# SWIG JNI bindings (compile.sh's prerequisite step)
( cd daemon/bin/jni && PACKAGEDIR="$HOME/git/shiroikuma-jami/jami-android/libjamiclient/src/main/java" ./make-swig.sh )

# per-build +N tail (TRACKED in-repo counter; resets when the upstream base changes)
VG="$HOME/git/shiroikuma-jami/jami-android/app/build.gradle.kts"
counter="$HOME/git/shiroikuma-jami/jami-android/shiroikuma-build.txt"
base_vn=$(grep -oP 'upstreamVersionName = "\K[^"]+' "$VG" | head -1)
code_base=$(grep -oP 'upstreamVersionCode = \K[0-9]+' "$VG" | head -1)
# Upstream-base pin (git-versioning skill). Must mirror build.gradle.kts exactly, or the APK
# filename and the versionName inside it disagree.
pin_sha=$(git -C ~/git/shiroikuma-jami merge-base HEAD master 2>/dev/null | cut -c1-8)
pin=""
if [ ${#pin_sha} -eq 8 ]; then
  # UTC, from the raw epoch -- must match build.gradle.kts character for character, and the GitHub
  # API normalises committer dates to Z. Measured: 3 of upstream's last 60 commits fall on a
  # different day in UTC than in their own timezone.
  #
  # HH-MM since 2026-08-12 (白い熊): a bare date ties whenever two syncs land on one day and hands
  # the ordering back to the random sha. `+` opens each top-level group -- upstream's version, the
  # pin, our counter -- while the pin's own date, time and sha stay dot-joined, all three describing
  # one commit. This block and build.gradle.kts MUST be changed together: the format moved there in
  # f34e9618b while this one was missed, which would have named the APK differently from the
  # versionName inside it.
  pin_stamp=$(date -u -d @"$(git -C ~/git/shiroikuma-jami show -s --format=%ct "$pin_sha" 2>/dev/null)" +%Y-%m-%d.%H-%M 2>/dev/null)
  if [ ${#pin_stamp} -eq 16 ]; then pin="+$pin_stamp.g$pin_sha"; else pin="+g$pin_sha"; fi
fi
stored_vn=""; stored_n=0
[ -f "$counter" ] && read stored_vn stored_n < "$counter"
if [ "$stored_vn" = "$base_vn" ]; then N=$((stored_n + 1)); else N=1; fi
versionName=$(printf "%s%s+%03d" "$base_vn" "$pin" "$N")
apk_name="shiroikuma-jami_${versionName}_arm64-v8a.apk"
echo -e "\033[1;36m>>> Will produce: $apk_name (versionCode $((code_base*10000+N)))\033[0m"

read -p $'\033[1;33m>>> Continue with the daemon + app build? (y/n) \033[0m' ans
if [[ "$ans" =~ ^[Yy]$ ]]; then
  cd ~/git/shiroikuma-jami/jami-android
  build_ok=0
  r ./gradlew -Parchs=arm64-v8a -PshiroikumaBuild="$N" assembleWithUnifiedPushRelease && build_ok=1

  if [ "$build_ok" != 1 ]; then
    # Only sign on success — a failed Gradle run leaves a stale APK in the output dir that ls would happily pick up and sign.
    echo -e '\033[1;31m>>> Gradle FAILED — NO APK signed. Paste What went wrong / Caused by. Do NOT install any leftover APK.\033[0m'
  else
    echo "$base_vn $N" > "$counter"   # consume the build number only on success
    # Persist the bump number in git so it can never be lost (a lost counter = downgrade APK).
    # Narrow stage: ONLY the counter file. Then commit + push to origin custom.
    # The commit names the path too: a bare commit takes whatever else is staged (2026-11-27,
    # a staged file removal went out inside a counter bump).
    ( cd ~/git/shiroikuma-jami \
        && git add jami-android/shiroikuma-build.txt \
        && git commit -m "build: bump version tail to ${base_vn}+${N}" -- jami-android/shiroikuma-build.txt \
        && git push origin custom ) \
      && echo -e "\033[1;36m>>> counter ${base_vn}+${N} committed + pushed\033[0m" \
      || echo -e "\033[1;31m>>> counter commit/push failed — push jami-android/shiroikuma-build.txt manually\033[0m"
    unsigned_apk=$(ls -t app/build/outputs/apk/withUnifiedPush/release/*.apk 2>/dev/null | head -1)
    r ls -lh "$unsigned_apk"
    r zipalign -p -f 4 "$unsigned_apk" /tmp/jami-aligned.apk
    r apksigner sign --ks ~/.android-keystores/jami-custom.jks --ks-key-alias jami-custom --ks-pass file:$HOME/.android-keystores/jami-custom.pw --out /tmp/jami-signed.apk /tmp/jami-aligned.apk
    r apksigner verify --verbose /tmp/jami-signed.apk

    # SK-PATCHSUM stamps — written ONLY here, after a fully successful build. Writing them at gate
    # time would record "up to date" for code that never compiled, so a failed build would not
    # re-extract on the next run. That is the whole point of the gate.
    #
    # The formula MUST match sk_gate exactly — version lines first, then the patch files. If the
    # two ever drift apart the stamp never matches and every build re-extracts all of contrib.
    r bash -c 'd=daemon/contrib/build-aarch64-linux-android; cd ~/git/shiroikuma-jami; for pkg in dhtnet pjproject opendht; do { grep -hE "^[A-Z0-9_]+_VERSION[[:space:]]*:=" "daemon/contrib/src/$pkg/rules.mak" 2>/dev/null; cat patches/$pkg-*.patch 2>/dev/null; } | md5sum | cut -d" " -f1 > "$d/.sk-patchsum-$pkg"; done'

    # local backup FIRST, unconditionally — a missing cable never costs the build
    r bash -c "mkdir -p ~/tmp && cp /tmp/jami-signed.apk ~/tmp/\"$apk_name\""
    r ls -lh ~/tmp/"$apk_name"

    echo -e "\033[1;33m>>> Built & signed: ~/tmp/$apk_name\033[0m"
    echo -e "\033[1;36m>>> Deliver it with /after-build (auto: adb-push if the phone is connected, else scp to skhw).\033[0m"
  fi
else
  echo "Aborted."
fi
```

**Deliver via `/after-build`.** Once the block ends with the signed APK in `~/tmp/`, invoke the global **`/after-build`** skill: it runs `/adb-check` (UNSANDBOXED — a sandboxed check falsely reports no device), then `/adb-push` to `/sdcard/tmp/` if the phone is connected, otherwise `/scp` to `skhw:~/tmp/`, and announces the filename that landed. Never prompt "is the phone connected?" — `/adb-check` answers that itself. (This replaces the old manual connect-phone gate; the git-push hold in **Push discipline** is unrelated and still applies.)

`assembleWithUnifiedPushRelease` triggers the CMake daemon build automatically (the CMake tasks are wired as dependencies of Kotlin compilation), so there's no separate daemon step beyond the SWIG generation.

## Sync to a new upstream version

```bash
r() { "$@" 2> >(sed $'s/.*/\033[1;31m&\033[0m/' >&2); }

cd ~/git/shiroikuma-jami
r git fetch upstream
r git checkout master
r git merge --ff-only upstream/master
r git push origin master
r git checkout custom
r git rebase master
r git push --force-with-lease origin custom
r git submodule update --init --recursive   # daemon advances with the superproject gitlink
```

Then run the build block (the gnutls sed re-applies itself). Cheap guard each sync: diff upstream's `.gitmodules` against ours in case the daemon URL/path ever changes — both repos are public on GitHub and readable directly. If any custom commit conflicts on rebase, re-derive it against the new files: the install-identity targets (`defaultConfig`, `app_name`, `JAMI_DATADIR`, the FileProvider `<provider>` authority) are stable across versions, and the theme/fonts edits are localized to the files listed in **Customization layers** above.

## Deploy / install notes

- Build output: `~/tmp/shiroikuma-jami_<versionName>_arm64-v8a.apk` (**no timestamp** — `versionName` already carries the `+N` tail; matches the APK-filename row in the env table), plus `/sdcard/tmp/<same>` when the phone is connected. Install on-device via the file manager. Never `adb install`/`adb uninstall` — the user installs manually.
- The keystore is stable, so updates over an existing `shiroikuma.jami` build install in place without uninstall.
- Coexists with official `cx.ring` Jami: different applicationId **and** different FileProvider authority (edit #4). Do not try to install over official Jami — different signing keys, Android refuses.
- If a previous failed attempt left a partial `shiroikuma.jami` record, uninstall that (not `cx.ring`) before installing the fixed APK.

---

**Commit convention — no Claude attribution.** Never add a `Co-Authored-By: Claude …` / "Generated with Claude" trailer to commit messages or PR bodies; end the message at the last line of the body. This overrides the harness default. (Global rule: `~/.claude/CLAUDE.md`.)
