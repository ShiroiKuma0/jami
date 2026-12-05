# CLAUDE.md — guide for Claude Code in this repo

This repository is **ShiroiKuma0/jami**, a downstream-renamed fork of GNU Jami for Android:

- `applicationId` = `shiroikuma.jami`, label `白い熊 GNU Jami`, installs side-by-side with official `cx.ring` from F-Droid.
- Work branch: **`custom`**. Remotes: `origin` = ShiroiKuma0's fork (push here), `upstream` = `savoirfairelinux/jami-client-android` (fetch only).
- Build host: Tuxedo OS, JDK 21 at `/usr/lib/jvm/java-21-openjdk-amd64`, Android build-tools at `~/android-sdk/build-tools/36.1.0`.

## Read this first

Before any work on this project, read **`.claude/skills/jami-build/SKILL.md`**. It contains every banked technical fact for this fork — the canonical build/sign/deploy steps, the AGP-9 built-in-Kotlin migration constraint, the full `ColorPrefs` role catalogue and how each surface is wired, the layout-editing pitfalls earned the hard way, the gnutls contrib fix, the SWIG step, the version-tail counter, every commit's role in the stack, and what's been deferred and why.

## Non-negotiable invariants

These are the things that cost real time when forgotten. Do not violate them without an explicit, deliberate, user-acknowledged reason.

- **`export JAVA_HOME=/usr/lib/jvm/java-21-openjdk-amd64`** before any `gradlew` invocation. The host's default `java` is JDK 11; Gradle 9.x aborts. The canonical build block sets it; if you run gradle outside that block, set it yourself.
- **`jami-android/local.properties` pins the SDK location** (`sdk.dir=/home/shiroikuma/android-sdk`). It is **gitignored** (`jami-android/.gitignore`) and host-specific — never commit it. It exists because a build run from a non-login/background shell does not inherit `ANDROID_HOME` from the interactive profile, and Gradle then aborts at config with `SDK location not found` (this cost one failed build). If it ever goes missing, recreate it or `export ANDROID_HOME="$HOME/android-sdk"` before `gradlew`. The daemon cross-compile is unaffected — only AGP's config step needs the SDK path.
- **The `daemon/` submodule gitlink stays pinned to upstream.** Never modify, never bump, never commit changes that touch `daemon/`. Every push-verification step must check `git ls-tree fork/custom daemon == git ls-tree origin/master daemon`.
- **`android.newDsl=false` in `jami-android/gradle.properties` MUST stay.** The protobuf-gradle-plugin casts the Android extension to the legacy `BaseExtension`, which doesn't exist under the new DSL → `GroovyCastException` at configuration. Built-in Kotlin (`android.builtInKotlin=true`) is on and tolerates the legacy DSL; that's the shipped state.
- **Push staging is explicit and narrow:**
  - App-source change → `git add jami-android/app/src/main`.
  - Build-config change → `git add jami-android/gradle.properties jami-android/build.gradle.kts jami-android/app/build.gradle.kts jami-android/libjamiclient/build.gradle.kts` (whichever apply).
  - **Never stage:** `daemon/`, the generated SWIG bindings under `jami-android/libjamiclient/src/main/java/net/jami/daemon/`, the `--without-brotli/--without-zstd` sed on `daemon/contrib/src/gnutls/rules.mak`, the SWIG interface edits under `daemon/bin/jni/` (`configurationmanager.i`, `conversation.i`), or the dhtnet/pjproject patches' in-submodule footprint (`daemon/contrib/src/dhtnet/*.patch`, `daemon/contrib/src/pjproject/pjproject-*.patch` + their `rules.mak` `$(APPLY)` lines) — all per-build re-applies, never committed. The **canonical** patches at the repo root ARE committable — `patches/dhtnet-prefer-lan-interface.patch`, `patches/dhtnet-upnp-circuit-breaker.patch`, `patches/pjproject-evict-stuck-epoll-sockets.patch`, `patches/pjproject-throttle-erroring-stun-socket.patch`, `patches/jami-sip-log-errors-by-default.patch`, `patches/opendht-proxy-connect-resilience.patch`, `patches/opendht-proxy-subscription-refresh.patch`, `patches/jami-publish-current-crl-only.patch`, `patches/jami-trust-request-confirm-once.patch`, `patches/dhtnet-ice-transport-diag.patch`, `patches/dhtnet-throttle-failed-ice-transports.patch`, the four SK-ICEDIAG patches (`dhtnet-ice-churn-diag`, `dhtnet-ice-reason-diag`, `dhtnet-shutdown-reason-diag`, `dhtnet-peer-account-diag`) `patches/jami-swig-import-apis.patch`, `patches/opendht-proxy-subscription-diag.patch`, `patches/opendht-push-refetch-hardening.patch`, `patches/jami-swarm-redial-backoff.patch`, `patches/jami-delist-absent-devices.patch`, `patches/dhtnet-local-sibling-rendezvous.patch`, `patches/jami-dht-client-mode.patch`, `patches/dhtnet-local-rendezvous-diag.patch` (guard `SK-RDVDIAG`, applied after the local-rendezvous patch), the diagnostics switch — `patches/jami-diag-gate.patch` (guard `SK-DIAGGATE` in `daemon/src/manager.cpp`, defines `sk_diag_on()` reading `<data dir>/sk-diag`) plus one gate patch LAST in each contrib chain: `patches/opendht-diag-gate.patch`, `patches/dhtnet-diag-gate.patch`, `patches/pjproject-diag-gate.patch` (guard `SK-DIAGGATE`; they only rewrite the SK_* macro definitions, with a weak always-off `sk_diag_on`) — and `patches/jami-loadhistory-diag.patch` (guard `SK-LOADDIAG` in `daemon/src/jamidht/conversation.cpp`, after absent-devices), then `patches/jami-swarmsync-diag.patch` (guard `SK-SWARMSYNC`, same file, after loadhistory-diag). Every SK diagnostic is OFF unless switched on in Settings → Diagnostics (2026-11-01), `patches/jami-audio-rtp-diag.patch`, `patches/jami-capture-silence-fallback.patch` and `patches/jami-outgoing-transfer-progress.patch` (guard `SK-OUTPROGRESS` in `daemon/src/data_transfer.cpp`, daemon's own source; the sent-file bubble's live byte count depends on it — without it `FileHandover` simply never shows progress), `patches/jami-fetch-retry.patch` (guard `SK-FETCHRETRY` in `daemon/src/jamidht/conversation_module.cpp`, daemon's own source; retries once a fetch that failed on a dead git channel — without it a message announced by a peer whose process was just restarted can sit until the next unrelated notification) and `patches/jami-channel-diag.patch` (guard `SK-CHANDIAG` in `daemon/src/jamidht/jamiaccount.cpp`, also `swarm/swarm_channel_handler.cpp`; apply after `jami-dht-client-mode.patch`), and the late-answer redial pair — `patches/dhtnet-late-answer-redial.patch` (guard `SK-LATEANSWER` in the extracted `src/connectionmanager.cpp`; in the dhtnet chain BEFORE `dhtnet-diag-gate.patch`, which stays last; adds `ConnectionManager::onLateAnswer`) and `patches/jami-late-answer-redial.patch` (guard `SK-LATEANSWER` in `daemon/src/jamidht/jamiaccount.cpp`, daemon's own source, after `jami-channel-diag.patch`; the two go together — the daemon half does not compile without the dhtnet half. A peer in doze answers a connection request after dhtnet's 30 s wait; the answer used to be dropped and nothing dialled again until an unrelated trigger, 2026-11-26), and `patches/jami-read-receipt-retry.patch` (guard `SK-READRETRY` in `daemon/src/jamidht/jamiaccount.cpp`, also `jamiaccount.h` and `im/message_engine.cpp`, daemon's own source, after `jami-late-answer-redial.patch`; a read receipt is queued in the message engine instead of being dropped when no channel is open at that instant — filed upstream as Gerrit 37384, drop the patch when it lands), and `patches/jami-alive-ping.patch` (guard `SK-ALIVE` in `daemon/src/im/message_engine.cpp`, daemon's own source, after `jami-read-receipt-retry.patch`, whose `isSilent()` it extends — when 37384 lands and the receipt patch is dropped, REGENERATE this one against the new file; it keeps only the newest undelivered `application/x-sk-alive` account message per peer, which is what `bridge_ping` sends); stage them when they change.
- **No verdict may depend on a diagnostics switch (白い熊, 2026-11-27: “Diags should just be diags, not determinants of functionality”).** The watchdog's proxy acquittal used to parse the `SK-PROXYDIAG` tick out of logcat; once the switches arrived (all off by default) it went blind and painted every quiet account 受信不能. It now asks the daemon: `patches/opendht-proxy-rx-stats.patch` (guard `SK-PROXYRX` in the extracted `src/dht_proxy_client.cpp`; in the opendht chain BEFORE `opendht-diag-gate.patch`, which stays last; adds `dht::skProxyRxStats(pushClientId)`, a registry of live proxy clients keyed by the account id) and `patches/jami-proxy-rx-stats.patch` (guard `SK-PROXYRX` in `daemon/src/client/configurationmanager.cpp`, also `configurationmanager_interface.h` and `bin/jni/configurationmanager.i` — so it goes AFTER `jami-swig-import-apis.patch` and BEFORE the SWIG step; adds `libjami::getProxyRxStats`). Both committable; the daemon half does not compile without the opendht half. App side: `AccountService.proxyRxStats()`. Anything the app needs from the daemon to DECIDE gets a call like this, never a log line.
- **A full-DHT phone must stay present while the system lets it sleep (白い熊, 2026-11-27: “a serious error on our side and must be fixed”).** A Slave on a charger was missing from its own presence key on the DHT while its account said “registered”: OpenDHT's timers run on a clock that stands still during CPU suspend, the announcement is refreshed only 10 s before the storing nodes drop it, and a phone suspends even when plugged in once the battery sits at its protection limit. Four parts, all committable, and they go together:
  - `patches/opendht-suspend-aware-clock.patch` (guard `SK-BOOTCLOCK` in the extracted `include/opendht/utils.h`; in the opendht chain BEFORE `opendht-diag-gate.patch`, which stays last) makes `dht::clock` `CLOCK_BOOTTIME` and has `DhtRunner` look at its scheduler at least once a minute. It changes the TYPE behind `dht::time_point`, so **dhtnet must be rebuilt whenever opendht is re-extracted** — `sk_gate` drops dhtnet's stamp for that.
  - `patches/jami-reannounce-presence.patch` (guard `SK-REANNOUNCE` in `daemon/src/client/configurationmanager.cpp`; daemon's own source and `bin/jni/configurationmanager.i`, so BEFORE the SWIG step and LAST of the daemon patches — it was generated on top of all of them) adds `libjami::reannouncePresence(accountId)`: cancel the permanent put, put again. A plain second `put()` is a no-op while OpenDHT believes the value is announced.
  - `patches/jami-presence-reset.patch` (guard `SK-PRESRESET` in `daemon/src/jamidht/presence_manager.cpp`, which no other patch touches) reports a buddy offline when nobody listens for it any more and when the DHT is restarted. Without it the account's presence cache keeps “online” for good and answers the next subscription from it — a blue dot for a peer that left.
  - App side: `cx/ring/utils/FullDhtKeepAlive.kt` (started from `JamiApplication.bootstrapDaemon`) holds a partial wake lock while a full-DHT account exists and the phone is **plugged in** (not “charging” — at the protection limit it is plugged in and not charging), and on battery arms an 8-minute wake-up timer (`service/FullDhtKeepAliveReceiver`) that calls `AccountService.reannouncePresence`. Off entirely when every account is on a proxy, which is the Master's resting state.
- **A full-DHT sender cannot make its wake-up push carry a type — no wake may depend on `pt` (measured 2026-11-28).** The same connection request was served by the public DHT both with `pt='application/x-sk-alive'` and without the field (219 against 377 samples of the Master's request key, same value id, every proxy port flipping between the two); the proxy pushes whichever copy reaches it first, and the Master dropped it as noise inside the cooldown — one Slave's alive ping failed 23 times out of 23 overnight. Two parts, committable, independent of each other:
  - `patches/jami-redial-undelivered.patch` (guard `SK-REDIAL` in `daemon/src/im/message_engine.cpp`, also `message_engine.h`, `sip/sipaccountbase.h`, `jamidht/jamiaccount.h`; daemon's own source, LAST of the daemon patches, after `jami-reannounce-presence.patch`): while a message waits undelivered, an account on the FULL DHT asks for the channel again every 3 minutes. A proxy account does not (`JamiAccount::redialsUndelivered`). A redial does not count against `MAX_RETRIES`. The same patch carries `SK-NOTE`: `application/x-sk-note` (`bridge_ping` with `kind=note`, `Bridge.MIME_NOTE`) is silent like the alive ping but is not among the pings of which only the newest is kept — a “tunnel off” note had replaced a waiting life sign.
  - App side, `SK-DEFERWAKE` in `JamiApplication.kt` (`armDeferredWake`, `onDeferredWake`, `service/DeferredWakeReceiver`): the first noise push dropped inside a cooldown buys one wake at the cooldown's end. Still at most one restore per `NONCALL_RESTORE_COOLDOWN_MS`.
- **A sleeping peer must not make a call look dead, nor a dot say nothing (白い熊, 2026-11-29).** A stock phone in doze answered a channel request after 41 s; the call screen showed an empty status line meanwhile and 白い熊 hung up 11 s before it would have rung. Two daemon patches, committable, LAST of the daemon patches and in this order (both touch `jamiaccount.cpp/.h`):
  - `patches/jami-call-wait-for-device.patch` (guard `SK-CALLWAIT` in `daemon/src/jamidht/jamiaccount.cpp`, also `jamiaccount.h`; after `jami-redial-undelivered.patch`): `requestSIPConnection` asks a device up to `SK_CALL_DIAL_ATTEMPTS` = 3 times while the call is still `TRYING`, instead of failing it after dhtnet's first 30 s.
  - `patches/jami-dial-peer.patch` (guard `SK-DIALPEER` in `daemon/src/client/configurationmanager.cpp`, also `configurationmanager_interface.h`, `bin/jni/configurationmanager.i`, `jamiaccount.cpp/.h` — so BEFORE the SWIG step): `libjami::dialPeer(accountId, peerUri)` asks every device of a contact for the message channel and sends nothing.
  - App side: `CallFragment.updateCallStatus` shows `sk_call_waiting_device` for the state `NONE` (an outgoing call whose channel is not open yet — the daemon reports nothing until it is); `ConversationPresenter.dialBluePeerOnce` dials a one-to-one contact whose dot has stayed blue for 2 s while the conversation is on screen, through `AccountService.dialPeer` (at most once a minute per contact — it wakes a sleeping phone). Never for a group, a red dot or a yellow one.
- **No account may stay on a DHT proxy that does not serve it, and no remedy may need a proxy off/on by hand (白い熊, 2026-12-05: “it must be treated robustly”).** In Bali two of four accounts were offline for hours: both had drawn `dhtproxy1.jami.net`, which answered every TCP port with a reset to the hotel's address (and served everybody else — probed from home at the same minute), and the daemon keeps the proxy it drew for 14 days through every re-registration. Two parts, committable:
  - `patches/jami-proxy-switch.patch` (guard `SK-PROXYSWITCH` in `daemon/src/client/configurationmanager.cpp`, also `configurationmanager_interface.h`, `bin/jni/configurationmanager.i`, `jamiaccount.cpp/.h` — so BEFORE the SWIG step, and LAST of the daemon patches, after `jami-dial-peer.patch`): `libjami::switchProxyServer(accountId, proxy)` replaces the cached proxy (empty = draw again) and returns the old one. It changes the cache only; the app re-registers.
  - App side: `cx/ring/utils/ProxyGuard.kt`, ticked from `ConnectionWatchdog.tick`. An enabled proxy account that is not registered gets its proxy probed over HTTP; two failures 20 s apart (refused, reset, time-out, name not resolved, HTTP 5xx), or three minutes unregistered on a proxy that answers, and it is moved to another HOST that has just answered a probe (`AccountService.switchProxyServer`). A failed host is avoided for the current network only — the marks go at every network change and after two hours. When no proxy answers nothing is switched and the guard backs off (1 → 30 min); at most three switches per account in 15 minutes. The watchdog's verified wedge (registered, delivering nothing) calls `ProxyGuard.switchNow` in place of the old proxy off/on cycle, which remains its fallback. The dashboard shows each account's proxy, its last result and the last switch; every switch is a `proxy switch acct …` line in the history with its reason. The guard also writes a `dns:` line (the name servers the system hands the app, and how Jami's names resolve) at each network change and hourly.
- **An undelivered message is retried, and a stuck message never switches off a dial (2026-12-05).** A message sat 47 minutes without one dial: a proxy account does not redial (SK-REDIAL is full-DHT only) and the watchdog's red dot for “message stuck” disabled `dialBluePeerOnce`. Now `ConnectionWatchdog.redialStuck` asks the recipient's devices again through `AccountService.dialPeer` after 2, 5 and 10 minutes, then every 15 (proxy accounts only; each dial is also the push that wakes a sleeping phone), `dialBluePeerOnce` also fires for a dot that is red only because of the stuck message, and the dashboard line says when the devices were last asked and when they will be asked next (`conn_peer_dialling` / `conn_peer_redial*`) instead of “opening a channel”.
- **A second without Wi-Fi must not re-register every account (2026-12-05).** The watchdog's “startup stall” check measured from the process start with no end; 14 minutes into a process it fired three seconds after the Wi-Fi had been left and rejoined (the connection panel's band switch does that by design) and re-registered all four accounts. It now applies only in the first 10 minutes of a process (`STARTUP_STALL_WINDOW_MS`), only to a state that has itself stood for the grace, and neither it nor the all-unregistered rescue acts within 60 s of a network change (`lastNetChangeMs`). A single offline account later on is `ProxyGuard`'s business.
- **`patches/dhtnet-turn-skip-ipv6-lookup.patch`** (guard `SK-TURNV6` in the extracted `src/turn/turn_cache.cpp`, which no other patch touches; in the dhtnet chain BEFORE `dhtnet-diag-gate.patch`, which stays last; committable): the TURN cache asks for the server's IPv6 address only when an IPv6 destination can be routed. On an IPv4-only network that question went unanswered at every refresh of every account and fed Huawei's per-app count of failed DNS queries (`hw.wifipro.uid_dns_fail_count`), which counts single unanswered queries — most of them look-ups made in the instant a network is gone.
- **A network change must not strand an undelivered message (2026-12-06).** A file to a Slave waited four minutes although the Slave answered in 2 s: the Master's Wi-Fi was left and rejoined during the first connection, the daemon dialled again 0.3 s before the new network was up, and the paced retry began only 2 min after the message had been found stuck. Now `ConnectionWatchdog.dialAfterNetworkChange` (called from `DRingService.onNetworkSettled`) asks the devices of every recipient of an undelivered message 6 s and 20 s after a network change, whatever the message's age; `redialStuck` makes its first request the moment a message is found stuck (then 2, 5, 10 min, then every 15); both pass `force = true` to `AccountService.dialPeer`, whose one-minute interval is for the on-screen dial only; and the wedge detector ignores a stuck message for 90 s after a request for it (`dialUnderWay`) — the channel the request opens shows the peer CONNECTED seconds before the message is acknowledged.
- **The watchdog's network check asks for one IPv4 address and keeps it (2026-12-06).** `NetProbe` resolved `turn.jami.net` three times per check through the system, each an A and an AAAA question; on a network without IPv6 the second has no answer and Huawei counts it against the app. It now asks `DnsResolver` for `TYPE_A` only and keeps the answer 30 min; a network change or a failed TCP probe drops it.
- **A “network down” verdict needs two looks (2026-12-06).** `ConnectionWatchdog.ensureNetVerdict` ran in the second of a Wi-Fi drop, read DOWN and re-registered two accounts. A failed check is now repeated after `NET_DOWN_CONFIRM_MS` (8 s); only two failures are an outage, and the log line says which it was.
- **The first request for the push token is retried (`SK-TOKENRETRY`, 2026-12-06).** `JamiApplicationUnifiedPush.onCreate` asked Firebase once and only logged a failure; two starts in a row fell into a one-second Wi-Fi drop and left the process without a token for its whole life — the watchdog's `NO_TOKEN` fault ten minutes later, and “NO restore: token=false” on every push, i.e. a sleeping account that nothing wakes. A failed or empty first answer now enters the rotation's retry chain (`scheduleFcmRefetch`), and a network change asks again at once when no token is held (`retryPushTokenIfMissing`, called from `ConnectionWatchdog.onNetworkChanged`). Neither path can touch a token that exists.
- **The watchdog posts on two notification channels, and 自由作業盤 filters them by id (2026-12-06).** `shiroikuma_watchdog` (recovery notices) and `shiroikuma_pushwarn` (the “no push token” warning). The Master's task 「通知明滅点灯」 plays the message sound for every other notification of this app; the push warning once passed as a message because only the first channel was excluded. A third channel, or a renamed one, must be reported to the 自由作業盤 chat in the same change.
- **A push acquits nothing in a process that holds no token (2026-12-06).** `ConnectionWatchdog.holdsPushToken()` gates the uniform-silence acquittal (“a real push landed — receive path alive”) and the authorisation of background sleep. A process whose token request failed still sees the pushes of its predecessor's registration, but its daemon is not in push mode; all four accounts sat deaf for minutes, every contact red, while that branch stood the watchdog down.
- **Never keep a date formatter in a field (2026-12-05).** A `SimpleDateFormat` keeps the time zone it was created in; after a journey the recovery log carried CET and WITA lines side by side, and its day (made per line) ran a day ahead of its time. Every formatter is made per use (`val x get() = SimpleDateFormat(…)`). Durations and decisions already use `System.currentTimeMillis()` — keep it so; wall-clock text is for reading only.
- **`patches/jami-namedirectory-reresolve.patch` is GONE (2026-11-22) — never re-add it.** It was 白い熊's Gerrit 36883 and landed upstream in the 20261106-01 daemon (`ab2dd626d`); re-applying it rejects 5 of 6 hunks. Same story as the capture-format half below.
- **NDK is 30.0.16248370 since the 20261106-01 sync** (upstream `3963910b8`). The pjproject cross-env in the build block must name the same NDK as `ndkVersion` in `app/build.gradle.kts`; the contrib packages that did not move in that sync were still built with NDK 29 and have not been rebuilt.
- **Upstream tracking: `git`** — the fork versionName pins the upstream base:
  `<upstream>+<base commit date>.<HH-MM>.g<8-char sha>+<BUILD_NUMBER, 3 digits>`, e.g.
  `20260807-01+2026-08-07.20-26.g46f48193+009`. The `HH-MM` and the `+` grouping arrived
  2026-08-12; this repo was already rendering the timestamp in UTC. See the global
  **`git-versioning`** skill. Switched from
  release-tracking on 2026-08-06 at 白い熊's explicit instruction — note that the skill's own gate
  reads this repo as release-tracking, because upstream tags every release (`android/release_502`)
  and our bases have historically landed exactly on those tags, so `20260731-01` *did* already pin
  the base. The pin is therefore currently redundant and becomes meaningful only once a sync lands
  on a plain commit rather than a tag. Do not "correct" this back without asking.
- **Do NOT reset the build counter when only the PIN moves.** The counter resets on a change of
  `upstreamVersionName` and nothing else. Under git-tracking a sync can move the base while
  `upstreamVersionCode` stays put, and `versionCode = upstreamVersionCode * 10000 + N` would then go
  BACKWARDS if N reset — a downgrade Android refuses to install. The pin orders the name; the
  counter guarantees the code. Keep them independent.
- **Rust/cargo is pinned to 1.97.1 for this repo via a `rustup` directory override** (set 2026-08-06,
  ahead of the daemon bump that adds the `yffi` / Y-CRDT contrib package — without a toolchain the
  contrib build dies with `yffi: cargo not found`). Matches upstream's own Dockerfile pin. The
  override lives in `~/.rustup/settings.toml`, NOT in the repo, so it is invisible here and will not
  survive a new machine — re-create with `cd ~/git/shiroikuma-jami && rustup override set 1.97.1`
  plus `rustup target add aarch64-linux-android --toolchain 1.97.1`. The host default stays
  `stable` for every other project. It works because `/usr/bin/cargo` is a rustup shim, so the
  override applies however cargo is reached; `~/.cargo/bin` is not on PATH here. Escape hatch if a
  build ever picks up the wrong one: the contrib honours `CARGO=/path/to/cargo`.
- **Method rules for measurement and diagnosis** (earned 2026-07-30/31, each one cost a wrong
  conclusion): **check a symbolic constant against its header before interpreting any logged
  number** — reading `pj_ice_strans_state` one slot off inverted a whole diagnosis; **two
  independent windows before calling anything a steady state** — a single 30-minute bucket read as
  "90 MiB/h idle" was 15 MiB/h in the very next one; **name the confound and let it stand** — WiFi
  returning mid-window was flagged and then argued past because the result was attractive; **a
  launch is the only proof the app starts** — dex-string and symbol checks show code is present,
  never that it runs, and two crash-on-start builds reached the phone.
- **Never log an enum as a bare integer — log its NAME.** The `pj_ice_strans_state` rule above was
  written after that constant was misread once; it then happened AGAIN, because the wrong legend
  (`4=RUNNING 5=FAILED`, omitting `READY`) had been written into a patch comment and was reused as
  if it were the header. The 2026-07-30 census "410 of 418 spinning transports are FAILED" was
  really 410 in **RUNNING**, so `SK-ICEREAP` was gated on `_isFailed()` and never fired once while a
  RUNNING transport burned a whole core for 24.8 h. A checked constant protects one reading; a name
  in the log protects every future one. Rendering helper: `skIceStateName()` in `ice_transport.cpp`.
- **Guard contrib packages by PATCH-SET CHECKSUM, not by marker (`SK-PATCHSUM`).** The rule below
  is the lesson; this is the cure, and it supersedes chasing a fresh marker each time. `sk_gate`
  in the canonical block md5s each package's `patches/<pkg>-*.patch` and force-re-extracts when it
  changes; stamps (`.sk-patchsum-<pkg>`) are written ONLY after a fully successful build, so a
  failed build re-extracts next time instead of recording "up to date" for code that never
  compiled. The marker approach failed twice in two days (dhtnet 08-05, pjproject 08-06).
  **The sum MUST also cover the package's own `*_VERSION :=` line (added 2026-08-08).** Hashing only
  our patch files says nothing about which upstream tarball is extracted: the `20260807-01` daemon
  bumped opendht 4.2.0 → 4.3.1 and dhtnet to a new commit, our patches were untouched, the gate
  passed, and both OLD trees survived with valid stamps — one build away from linking a two-day-old
  `libdhtnet.a` built against the previous opendht. Tell-tale: one of `lib{dhtnet,opendht}.a` fresh
  and the other days old. The stamp writer at the end of the block must use the IDENTICAL formula,
  or every build re-extracts all of contrib.
- **A re-extract is NOT enough — PURGE THE INSTALL PREFIX too (`sk_purge_prefix`, 2026-09-06).**
  Every contrib compile line puts `-I<prefix>/include` **before** the package's own `-I../include`,
  so a bumped package compiles against its own **stale installed headers** and fails on symbols its
  new source introduced. The `20260904-01` sync moved pjproject to `3a92a7ee`, which added
  TCP-keepalive tuning to `sock_bsd.c`; the `PJ_TCP_KEEPALIVE_*` macros are in the new `config.h`
  but not in the month-old copy sitting in the prefix → "use of undeclared identifier
  PJ_TCP_KEEPALIVE_IDLE", four errors, contrib dead. **It reads exactly like a broken patch and is
  not one** — tell-tale: the prefix header's mtime predates the tarball. `sk_gate` now purges the
  re-extracted package's installed headers/libs. Purge ONLY the three packages we patch; never the
  whole prefix, which rebuilds ffmpeg, gnutls and ~35 others for hours.
- **A guard on a patch that CREATES a file must check the FILE, not just the marker (2026-09-06,
  cost two builds).** `jami-audio-rtp-diag.patch` is the only one of ours that adds a new file
  (`daemon/src/media/audio/sk_audio_diag.h`), and that file is **untracked** in the submodule, so
  its two halves drift apart in either direction and a marker-only guard is blind to both. An
  upstream sync needs `git reset --hard` in `daemon/` for the submodule to advance: that reverts the
  nine tracked files and leaves the header → the patch rejects with "which already exists!". Delete
  the header alone and the mirror image happens: the marker survives in `audio_rtp_session.cpp`, the
  guard skips the patch, and the native build dies four times with "'sk_audio_diag.h' file not
  found". The guard now tests **both** halves and reverts the tracked nine before re-applying.
- **EVERY patched contrib package is set up BEFORE anything that depends on it.** dhtnet depends on
  both `pjproject` and `opendht`, so `make .dhtnet` will pull either in as a dependency — and a
  dependency-triggered build uses whatever `rules.mak` and environment exist AT THAT MOMENT, not
  what a later section of the block would have set up. Order: pjproject → opendht → dhtnet. Both
  instances cost a build: **pjproject 2026-08-06** (autoconf ran without the exported NDK cross env
  → "C compiler cannot create executables"), and **opendht 2026-08-08** (extracted while its
  `rules.mak` still had no `$(APPLY)` lines → a pristine tree, onto which the later direct guards
  applied 2 of 5 patches out of order, double-applying one and breaking the compile). This was
  written as a fact about pjproject when it is really a fact about dependency order.
- **Patch failures in the build block are NOT fatal, and it cannot take `set -e`** (many guards
  legitimately return non-zero). A failed hunk and a failed `make` both scroll past into gradle.
  The **contrib sanity gate** before the SWIG step asserts no `*.rej` anywhere and a build stamp per
  package, and exits non-zero otherwise — do not remove it. When driving a build from a monitor,
  also grep the log for `Hunk #… FAILED|saving rejects|make.*(Error|エラー)`.
- **A guard marker must be unique to the version it guards.** The per-build re-apply guards grep for
  a marker; when a patch is REGENERATED, any marker the old version also contained still satisfies
  the guard, so the step is skipped and the stale code ships silently — the +163 stale-libdhtnet
  failure in a new disguise. On regenerating a patch, either move the guard to a string only the new
  version has, or force a re-extract (`rm -rf` the package dir **and** its `.<pkg>`/`.dep-<pkg>`
  stamps). Likewise a rebuild trigger must name **every** file the patch set touches.
- **A `$(APPLY)` line in `rules.mak` and a direct-patch guard are not interchangeable.** The guards
  grep the *extracted* source, which does not exist on a fresh contrib extract — so a patch carried
  only by a guard is silently dropped on a clean tree. On 2026-08-05 `dhtnet/rules.mak` had 4
  `$(APPLY)` lines for 9 applied patches. Every contrib patch needs both.
- **`find`'s `-o` binds looser than its implicit AND — parenthesise it.**
  `find src -name "*.cpp" -o -name "*.h" -newer stamp` parses as
  `(-name "*.cpp") OR (-name "*.h" AND -newer stamp)`, so every `.cpp` matches unconditionally and
  the `-newer` test is silently confined to headers. The dhtnet rebuild guard — the very line added
  to stop `+163`'s stale-libdhtnet failure — carried this from 2026-07-30 to 2026-08-05 and rebuilt
  dhtnet on every build while appearing to test the stamp. It fails SAFE (over-builds, never
  under-builds), which is why it hid: the only symptom is wasted time. Write
  `find src \( -name "*.cpp" -o -name "*.h" \) -newer stamp`. Same family as the `pgrep` trap below.
- **`pgrep -f <pattern>` matches its own command line.** `pgrep -f "jami-build"` reports a running
  build that is only itself, and `grep -v pgrep` then filters out the real match too. This produced
  both a false "build running" and a false "NOT RUNNING" in one session, and is the same self-match
  that once made `pkill -f "sleep 900"` kill its own shell. Match on something the checking command
  does not contain, or check the log's progress instead.
- **Never hand-edit a `.patch` file's body.** Adding or removing lines invalidates the hunk header's
  line counts and `patch` then fails on a malformed hunk. Regenerate the patch instead: apply the
  existing patches into a scratch tree, edit the SOURCE, and `diff -u` (or `git diff` for
  daemon-own-source patches) — then dry-run it back. This bit twice on 2026-07-31.
- **A stamp file is not proof a contrib package is patched.** `daemon/contrib/build-*/.opendht`
  existed while the tree carried 3 rejected hunks and a header hunk applied SIX times; the build
  guard greps for the same marker the damage left behind, so it kept reporting "already applied".
  When a contrib package misbehaves, check for `*.rej`/`*.orig` and count marker occurrences against
  what one application adds. Fix by `rm -rf`-ing the package dir AND its `.<pkg>`/`.dep-<pkg>` stamps.
- **The background deactivation duty cycle is only safe because of `SK-ANNOUNCE-ID`.** That marker lives
  *inside* `patches/jami-publish-current-crl-only.patch` (`daemon/src/jamidht/account_manager.cpp`) and
  gives the DeviceAnnouncement a **stable** value id. Every restore re-puts that announcement; with
  upstream's random value id each cycle would leave another copy the proxy keeps alive for
  `OP_TIMEOUT` = 24 h — a self-inflicted landfill on our *own* account key, proportional to the cycle
  rate (measured ~5-6 restores/h). So dropping or carelessly regenerating that patch does not merely
  lose the CRL fix: it turns `BACKGROUND_DEACTIVATION_ENABLED` (`JamiApplication.kt`) into an active
  data leak. If that patch ever goes, turn the flag off in the same change.
- **Every daemon-own-source patch needs a guard line in the canonical block.** They survive between
  builds only because the `daemon/` working tree persists; a fresh clone silently drops any patch
  without one. `jami-trust-request-confirm-once.patch` had no guard until 2026-07-31.
- **ConstraintLayout edits to `res/layout/*.xml` can't be previewed in this environment — change ONE constraint at a time and verify on-device.** Stacking blind constraint changes regressed the outgoing file card twice in a row before the one-line fix landed.
- **`gradlew` needs prerequisites every build.** Re-apply the gnutls sed (idempotent guard on the combined `--without-idn --without-brotli` string), re-apply the dhtnet LAN-interface patch (`patches/dhtnet-prefer-lan-interface.patch`, guards: patch name in `rules.mak` / `lanCapable` in the extracted source), re-apply the pjproject stuck-epoll-eviction patch (`patches/pjproject-evict-stuck-epoll-sockets.patch`, guards: patch name in `rules.mak` / `ioqueue_note_unhandled` in the extracted source; its direct contrib rebuild needs the exported NDK cross env — see the skill), re-apply the dhtnet UPnP circuit-breaker patch (`patches/dhtnet-upnp-circuit-breaker.patch`, guards: patch name in `rules.mak` / `upnpBreakerFails` in the extracted source), re-apply the pjnath erroring-STUN-socket rate-limit patch (`patches/pjproject-throttle-erroring-stun-socket.patch`, guards: patch name in `rules.mak` / `SK_RX_ERR_LOG_EVERY` in the extracted source; same pjproject contrib rebuild and NDK cross env as the eviction patch, and the rebuild trigger must name **both** `ioqueue_epoll.c` and `pjnath/src/pjnath/stun_sock.c` or a stun_sock-only change ships stale), re-apply the dhtnet IceTransport diag + spin-throttle patches (`patches/dhtnet-ice-transport-diag.patch` then `patches/dhtnet-throttle-failed-ice-transports.patch` — **in that order**, the throttle's diff context includes diag lines; guards: `skIceStateName` / `SK_ICE_SPIN_TRIP` in the extracted source — **NOT** the old `skIceCreated` / `SK_ICE_FAILED_POLL_MS`, which are present in the superseded versions too and would mask a stale tree; the canonical block carries a one-time heal that force-re-extracts dhtnet in exactly that case), re-apply the four SK-ICEDIAG dhtnet patches in order (`dhtnet-ice-churn-diag`, `dhtnet-ice-reason-diag`, `dhtnet-shutdown-reason-diag`, `dhtnet-peer-account-diag`; guards `SK_CM` / `SK_CM("request` / `mxshutdown` / `SK_CM("established`), re-apply the opendht proxy-connect-resilience patch (`patches/opendht-proxy-connect-resilience.patch`, guards: patch name in `rules.mak` / `connectDeadlineFired` in the extracted source), re-apply the opendht proxy subscription-refresh patch (`patches/opendht-proxy-subscription-refresh.patch`, guards: patch name in `rules.mak` / `SK-SUBREFRESH` in the extracted source), re-apply the pjsip-log-level patch (`patches/jami-sip-log-errors-by-default.patch`, guard: `SK-SIPLOG` in `daemon/src/manager.cpp` — **the daemon's OWN source**, so no `rules.mak` line and no contrib rebuild, but drop the cached `libjami-core-jni.so`. `setSipLogLevel()` defaulted to 0, which does not mean minimum logging but NO logging: the `pj_log_set_log_func` installed on the next line was never invoked, so every pjsip/pjnath diagnostic was discarded and the Android build had no way to raise it. That is why a 100%-CPU pjnath spin stayed invisible for 24 h and had to be found with a profiler. Raising it is nearly free — `pj_perror_imp()` formats via `pj_ansi_vsnprintf`+`pj_strerror` and only THEN calls `invoke_log()`, where the level is checked, so the cost was already being paid and thrown away), re-apply the current-CRL-only patch (`patches/jami-publish-current-crl-only.patch`, guard: `SK-CRL-CURRENT` in `daemon/src/jamidht/account_manager.cpp` — **this one patches the daemon's OWN source, not a contrib package**, so there is no `rules.mak` `$(APPLY)` line and no contrib rebuild; gradle/CMake compiles it directly), re-apply the trust-request confirm-once patch (`patches/jami-trust-request-confirm-once.patch`, guard: `SK-TRUSTCONFIRM` in `daemon/src/jamidht/contact_list.cpp` — **also the daemon's OWN source**, so no `rules.mak` line and no contrib rebuild, but drop the cached `libjami-core-jni.so` so CMake relinks), re-apply the opendht push-refetch hardening patch (`patches/opendht-push-refetch-hardening.patch`, guards: patch name in `rules.mak` / `SK-PUSHGET` in the extracted source — it must be applied **after** `opendht-proxy-subscription-diag.patch`, whose diff context it shares), re-apply the absent-device de-listing patch (`patches/jami-delist-absent-devices.patch`, guard `SK-ABSENTNODE` in `daemon/src/jamidht/conversation.cpp` — it **must be applied after** `jami-swarm-redial-backoff.patch`, since it now adds `SwarmManager::setNodeAbsent` to the same two swarm files and its hunks were generated on top of the backoff's), the DHT client-mode patch (`patches/jami-dht-client-mode.patch`, guard `SK-CLIENTMODE` in `daemon/src/jamidht/jamiaccount.cpp`) — both **daemon's OWN source**, so no `rules.mak` line and no contrib rebuild, but drop the cached `libjami-core-jni.so` — re-apply the dhtnet local-rendezvous patch (`patches/dhtnet-local-sibling-rendezvous.patch`, guards: patch name in `rules.mak` / `SK-LOCALRDV` in the extracted source), re-apply the audio-path diagnostics patch (`patches/jami-audio-rtp-diag.patch`, guard: `SK-AUDIODIAG` in `daemon/src/media/audio/audio_rtp_session.cpp` — **the daemon's OWN source**, so no `rules.mak` line and no contrib rebuild, but drop the cached `libjami-core-jni.so`), re-apply the capture-silence-fallback patch (`patches/jami-capture-silence-fallback.patch`, guard: `SK-CAPTUREZERO` in `daemon/src/media/audio/aaudio/aaudiolayer.cpp` — **the daemon's OWN source**, so no `rules.mak` line and no contrib rebuild, but drop the cached `libjami-core-jni.so`. It **used** to be `jami-honour-capture-format.patch` guarded on `SK-CAPTUREFMT`; that half was 白い熊's Gerrit 35396/35397 and **landed upstream** in the 20260731-01 daemon (`a8f6aa1f6`, `a676e1b1b`), so re-applying it rejected two hunks and fuzz-inserted a duplicate `const bool isFloat` — a compile error. What remains ours is the SK-CAPTUREZERO silence fallback plus the raw-capture peak feeding it; never re-add the format half), re-apply the swarm redial-backoff patch (`patches/jami-swarm-redial-backoff.patch`, guard: `SK-SWARMBACKOFF` in `daemon/src/jamidht/swarm/swarm_manager.cpp` — **the daemon's OWN source**, so no `rules.mak` line and no contrib rebuild, but drop the cached `libjami-core-jni.so`), re-apply the SWIG import-API patch (`patches/jami-swig-import-apis.patch`, guards: `const std::string& accountId` on the `addAccount` line of `daemon/bin/jni/configurationmanager.i` / `reloadConversationsAndRequests` in `daemon/bin/jni/conversation.i` — it exposes two daemon APIs the backup importer needs, and it **must be applied before** the SWIG step since it changes that step's inputs), then `( cd daemon/bin/jni && PACKAGEDIR=... ./make-swig.sh )` to regenerate the SWIG Java bindings. All are in the canonical block — do not skip them.

## State at handoff to Claude Code

Handoff is at commit **`d142957`** on `origin/custom` — **31 commits** over upstream, daemon gitlink pinned. To see anything that has landed since this CLAUDE.md was written, run `git log d142957..origin/custom --oneline`.

Stage B is complete: the UI fonts & colors system, the RGBA-slider colour picker, the AGP-9 built-in-Kotlin build-config migration + libjamiclient warning suppression, runtime fill+border on bubbles / link-preview card / file card / account badge, runtime tints for status-icon / online-offline-icon / unread-row border.

Two recent fixes — **already shipped, do not re-implement**:

- **File-card overflow when the filename is long** (commit `dddd66a`). The outgoing file card's `fileInfoLayout` had its `Start` anchored to `file_download_button`, which is `GONE` on a sent file — so `constrainedWidth` had no firm left bound and long filenames overflowed. Fix: a single-line change anchoring `Start_toStartOf="parent"` in `item_conv_file_me.xml`. The tick stays exactly where upstream puts it (below the card); a previous attempt to move the tick beside / re-anchor both ends caused regressions and was reverted — **do not reintroduce that approach**.
- **Online/offline menu icon stuck on the filled shape** (commit `d142957`). The previous tint code did `mi.icon = mutate()+tint`, and that drawable reassignment interfered with the SearchBar's resource-based shape swap. Fix: `MenuItemCompat.setIconTintList(mi, …)` in `HomeFragment` — tints the icon *without* replacing the drawable, so `setIcon(online/offline)` is free to swap filled↔hollow. Still `isSet`-gated.

## Skills loaded for this repo

- `.claude/skills/jami-build/` — the project skill. Always read.

## Reasonable next steps after handoff

- Run `git fetch origin && git log origin/custom..HEAD` to confirm you're at the pushed tip with nothing local-only lurking.
- Confirm the daemon gitlink: `[ "$(git ls-tree origin/custom daemon | awk '{print $3}')" = "$(git ls-tree upstream/master daemon | awk '{print $3}')" ] && echo OK`.
- If there's an unbuilt patch sitting in `~/tmp/` from the previous session, look at it before assuming the tree is clean — apply it (or discard it deliberately) before starting new work.

## The black-yellow theme (`cx.ring.sk`, 2026-11-22) — what a rebase must keep

The whole look is the global **black-yellow-theme** skill, applied the **mixed way** (白い熊, 2026-11-22):
upstream's layouts are NOT edited for colour; roles are laid over colour resources at run time.

- **Role table:** `cx/ring/sk/SkRoles.kt` (`SkRole`, by `SkSection`). `res/values/sk_roles.xml` is GENERATED
  from it (one `sk_role_<name>` per role, the computed default) — a new role needs a line there.
- **Loader:** `SkPalette.kt` feeds every `sk_role_*` resource AND upstream's own colour names (table
  `UPSTREAM`, by name through `getIdentifier`, so a name upstream drops does not break the build) through
  `com/google/android/material/color/SkColorLoaderBridge.java`. Android 11+ only.
- **`res/values-night/colors.xml` is DELETED on purpose** and its values are folded into `values/colors.xml`:
  a night-qualified copy of a colour beats the loader. On a rebase, re-delete it and fold any new night
  value in. Never add a `sk_role_*` colour to a qualified `values-*/`.
- **Theme overlay:** `res/values/sk_theme.xml` (`ThemeOverlay.Sk`), applied to every non-TV activity by
  `SkTheme.onActivityPreCreated` (registered in `JamiApplication`). It names `viewInflaterClass =
  cx.ring.sk.SkViewInflater` (pills, floating rings, switches, selection marks).
- **Menus:** `res/layout/abc_popup_menu_item_layout.xml` and `abc_cascading_menu_item_layout.xml` are
  verbatim copies of **AppCompat 1.8.0** with the root swapped for `cx.ring.sk.SkPillMenuItemView`. When
  `appcompat` in `gradle/libs.versions.toml` moves, diff them against the new library copies. A new menu
  item gets a line in `SkMenuPills.ROWS`. `androidx/appcompat/view/menu/SkMenuAccess.kt` lives in
  AppCompat's package to read a package-visible field.
- **The fork's own shape drawables are colourless stubs** (`<drawable class="cx.ring.sk.SkShape" …/>`,
  ten of them: `dialog_black_yellow`, `bottomsheet_black_yellow`, `badge_black_yellow`,
  `background_item_smartlist_unread`, `compose_input_border`, `call_duration_bg`, `dot_alarm_ring`,
  `shiroikuma_call_{accept,decline,silence}_bg`). `SkShape.kt` builds them in code from the roles their
  attributes name. A new fork shape is a new stub, never a `<shape>` with a colour. Upstream's own shape
  files may keep naming a role resource — that is the mixed way.
- **Fork layouts and shapes name role resources, never literals.** A new `#RRGGBB` in XML or a colour
  literal in fork Kotlin is a defect: use `@color/sk_role_*` / `skColor(SkRole.X)`.
- **The welcome wallpaper is pinned to the starry dark-blue sky** (白い熊, 2026-11-22): `res/drawable/background_welcome_jami.webp` and `res/drawable-night/background_welcome_jami.webp` are the pre-`fdfd29f51` files. Upstream swaps this image with each release name (the “Tim Berners-Lee” release brought grey-mauve waves); when a sync changes either file, restore ours.
- **TV screens (`cx.ring.tv`) are out of scope** (白い熊, 2026-11-22).

## Commit convention — no Claude attribution

Do **not** add any `Co-Authored-By: Claude …` trailer — nor a "🤖 Generated with Claude Code" / Anthropic-attribution line — to commit messages or PR bodies in this repo. 白い熊 does not want Claude attribution in the history; this **overrides** the harness's default to append such a trailer. End commit messages at the last line of the body. (The existing history was scrubbed of these trailers on 2026-06-08; the global rule lives in `~/.claude/CLAUDE.md`.)

## Translations (2026-11-23) — what a rebase must keep

Every user-visible string exists in English, Japanese and Czech (白い熊: “we need full Japanese translation”).

- **The fork's own strings** live in `res/values{,-ja,-cs}/strings_shiroikuma.xml`, `shiroikuma_*.xml` and
  `sk_strings_{settings,conn,misc,left}.xml`. A new string gets all three languages in the same change.
- **Upstream's gaps are filled in files of our own**, never in upstream's: `res/values-ja/sk_ja_fill.xml`
  (upstream's Japanese lacks about a third) and `res/values-cs/sk_cs_fill_{1,2,3}.xml` (upstream has no Czech at
  all). When a sync brings one of those keys into upstream's own file, the build reports a duplicate resource:
  delete OUR entry. When a sync adds new English strings, add them to the fill files.
- **Three Japanese terms are unified across the app, upstream's files included** (白い熊, 2026-11-23): proxy =
  「代理」 (not プロキシ), device = 「端末」 (not デバイス), appearance = 「外観」 (not 着せかえ). Upstream's
  `values-ja/strings*.xml` were edited for this; after a sync that touches them, re-run
  `sed -i 's/ソースデバイス/元の端末/g; s/アカウントデバイス/アカウントの端末/g; s/デバイス/端末/g; s/プロキシ/代理/g; s/着せかえ/外観/g' res/values-ja/*.xml`.
- **Two arrays are copied whole into the fill files** (`swarm_one_to_one_actions`, `video_bitrateStrings`) and
  must keep the item count and order of the default.
- **Not translated, on purpose:** lines written to diagnostic files or logcat, tag and file names, and the
  bridge / automation replies (`ERROR:…`, method help) — other programs read those.
- **`res/xml/locales_config.xml` is cut to the short list on purpose** (白い熊, 2026-11-27): 11 tags — `ja-JP`,
  `en-US` and the languages translated to four fifths of upstream's strings, one row per language (two only where
  the script differs: `zh-CN`, `zh-TW`). It is upstream's file, so a sync that touches it conflicts: keep ours. The
  language dialog (`showLanguageDialog` in `FontsSettingsFragment.kt`) reads it; a tag added there needs a flag PNG
  in `res/drawable-nodpi/sk_flag_<cc>.png` (Noto Color Emoji) and a line in `flagOf()`.
- **Check before a build is called done:** every translatable key in `res/values/*.xml` exists in `values-ja`
  and `values-cs` (arrays of references or machine values excepted).
