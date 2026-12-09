#!/usr/bin/env bash
# build-shiroikuma.sh — the one build of 白い熊 GNU Jami (shiroikuma.jami), arm64-v8a, signed.
#
#   ./build-shiroikuma.sh            the app       → ~/tmp/shiroikuma-jami_<version>_arm64-v8a.apk
#   TWIN=1 ./build-shiroikuma.sh     the test twin → ~/tmp/shiroikuma-jami-test_<version>_arm64-v8a.apk
#                                    (shiroikuma.jami.test, 「白い熊 GNU Jami 試験」; it consumes a build
#                                    number and a version code too, so none is ever reused)
#
# Moved here verbatim from the retired jami-build skill (2026-12-08), except: no y/n gate, no
# counter commit-and-push (the raised numbers are committed with the next commit, “/c”), an
# existing file of the same name in ~/tmp is refused, and the version code is the tracked plain
# FORK_VERSION_CODE in jami-android/shiroikuma-build.txt, raised by one on every build.
#
# Counter (jami-android/shiroikuma-build.txt): BUILD_BASE = the 8-char upstream base the last build
# sat on, BUILD_NUMBER = its counter, FORK_VERSION_CODE = its version code. A build on the same base
# takes BUILD_NUMBER+1; a build on a new base takes +000. FORK_VERSION_CODE only ever rises.
#
# Run it detached and watch the log (a tool call dies at its time-out long before contrib finishes):
#   setsid nohup ./build-shiroikuma.sh > .scratch/jami-build-<NNN>.txt 2>&1 &
# then grep the log for `Hunk #… FAILED|saving rejects|make.*(Error|エラー)` and `BUILD SUCCESSFUL`.
#
# ── One-time toolchain preflight (host deps, SDK beta packages, the stable keystore) ──────────────
#   sudo apt-get update
#   sudo apt-get install -y build-essential autoconf automake autogen autopoint libtool m4 nasm yasm \
#     ninja-build pkg-config gettext bison bc bzip2 curl unzip zip python-is-python3 cmake swig \
#     libpcre2-dev libpcre3-dev
#   swig -version                          # must be >= 4.2
#   command -v meson >/dev/null || pipx install meson     # >= 0.63 (webrtc-audio-processing 2.x)
#   SDKMANAGER=$(find ~/android-sdk/cmdline-tools -name sdkmanager -type f | head -1)
#   yes | "$SDKMANAGER" --channel=1 --licenses
#   "$SDKMANAGER" --channel=1 "ndk;30.0.16248370" "cmake;4.1.2" "build-tools;36.1.0" "platforms;android-36"
#   rustup override set 1.97.1 && rustup target add aarch64-linux-android --toolchain 1.97.1   # in this repo
#   echo "sdk.dir=$HOME/android-sdk" > jami-android/local.properties                          # gitignored
#   The keystore cannot be recreated: a new key would not update the installed app. If
#   ~/.android-keystores/jami-custom.jks is missing, restore it from backup.
#   Signing reads keystore.properties at the repository root (gitignored, mode 600: storeFile,
#   storePassword, keyAlias, keyPassword). The password is in the registry
#   ~/〇/[666] 私資料/[666][27] 暗号/android-keystores.org; never write it anywhere else.
#
# ── First-time clone ──────────────────────────────────────────────────────────────────────────────
#   cd ~/git && git clone git@github.com:ShiroiKuma0/shiroikuma-jami.git shiroikuma-jami
#   cd shiroikuma-jami
#   git remote add upstream https://github.com/savoirfairelinux/jami-client-android.git
#   git remote set-url --push upstream DISABLED
#   git fetch upstream && git checkout custom
#   git submodule update --init --recursive      # daemon from review.jami.net, large
#
# The daemon and all contrib compile from source on the first build (tens of minutes, a few hundred
# MB); later builds reuse the cache and take minutes. assembleWithUnifiedPushRelease triggers the
# CMake daemon build itself; SWIG is the only separate step.

export ANDROID_HOME="$HOME/android-sdk" ANDROID_SDK_ROOT="$HOME/android-sdk"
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
# THE SUM COVERS UPSTREAM'S WHOLE PACKAGE DIRECTORY (2026-12-09), not only its version lines. The
# 20261208-01 daemon added contrib/src/pjproject/0005-sdp-limits.patch and one $(APPLY) line and
# moved no *_VERSION: the version-line hash passed, and pjproject would have stayed a tree without
# upstream's new patch. `git rev-parse HEAD:contrib/src/<pkg>` is the hash of the COMMITTED
# directory — rules.mak, upstream's patches, the checksums — and is blind to what this block
# appends to the working tree, which is why the whole rules.mak could not be hashed as a file.
sk_ver() { git -C daemon rev-parse "HEAD:contrib/src/$1" 2>/dev/null; }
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
    # The same holds for pjproject, whose pjnath headers and config dhtnet compiles against.
    [ "$pkg" = pjproject ] && rm -f "$d/.dhtnet"
  fi
}
# THE PACKAGES WE DO NOT PATCH (2026-12-09). Contrib rebuilds a package when its tarball changes,
# never when its rules.mak does. The 20261208-01 daemon added --enable-dtls-srtp-support to gnutls
# without a new version, and the daemon's DTLS-SRTP code needs it: a gnutls built in June would
# have stayed. .sk-contrib-trees records the committed tree of every contrib/src/<pkg> at the last
# successful build; a package whose tree moved since loses its build directory and stamp and is
# built again below, in the cross environment. No record (a fresh clone) changes nothing.
SK_OTHERS=""
sk_gate_others() {
  local d=daemon/contrib/build-aarch64-linux-android pkg old now
  [ -f "$d/.sk-contrib-trees" ] || return 0
  while read -r pkg old; do
    case "$pkg" in dhtnet|pjproject|opendht|"") continue ;; esac
    now=$(sk_ver "$pkg")
    [ -n "$now" ] && [ "$now" != "$old" ] && [ -f "$d/.$pkg" ] || continue
    echo ">>> contrib $pkg changed upstream — forcing its rebuild"
    rm -rf "$d/$pkg" "$d/lib$pkg" "$d/.$pkg" "$d/.dep-$pkg"
    SK_OTHERS="$SK_OTHERS $pkg"
  done < "$d/.sk-contrib-trees"
  export SK_OTHERS
}
sk_gate_others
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
# Unpatched packages whose rules moved (sk_gate_others), before anything that depends on them.
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; [ -n "$SK_OTHERS" ] || exit 0
  export ANDROID_NDK="$HOME/android-sdk/ndk/30.0.16248370" TARGET=aarch64-linux-android API=26
  export TOOLCHAIN="$ANDROID_NDK/toolchains/llvm/prebuilt/linux-x86_64"
  export CC="$TOOLCHAIN/bin/${TARGET}${API}-clang" CXX="$TOOLCHAIN/bin/${TARGET}${API}-clang++"
  export AS="$CC -c" AR="$TOOLCHAIN/bin/llvm-ar" RANLIB="$TOOLCHAIN/bin/llvm-ranlib" STRIP="$TOOLCHAIN/bin/llvm-strip" LD="$TOOLCHAIN/bin/ld"
  for pkg in $SK_OTHERS; do echo ">>> rebuilding contrib $pkg"; make -C "$d" ".$pkg" || echo ">>> contrib $pkg FAILED"; done'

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
  for pkg in pjproject opendht dhtnet $SK_OTHERS; do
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

# Version: <upstreamVersionName><pin>+<NNN>, version code = FORK_VERSION_CODE + 1 (RULES 3).
VG="$HOME/git/shiroikuma-jami/jami-android/app/build.gradle.kts"
counter="$HOME/git/shiroikuma-jami/jami-android/shiroikuma-build.txt"
base_vn=$(grep -oP 'upstreamVersionName = "\K[^"]+' "$VG" | head -1)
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
  # one commit. This block and build.gradle.kts MUST be changed together.
  pin_stamp=$(date -u -d @"$(git -C ~/git/shiroikuma-jami show -s --format=%ct "$pin_sha" 2>/dev/null)" +%Y-%m-%d.%H-%M 2>/dev/null)
  if [ ${#pin_stamp} -eq 16 ]; then pin="+$pin_stamp.g$pin_sha"; else pin="+g$pin_sha"; fi
fi
sk_key() { grep -oP "^$1=\K.*" "$counter" 2>/dev/null; }
stored_base=$(sk_key BUILD_BASE); stored_n=$(sk_key BUILD_NUMBER); stored_code=$(sk_key FORK_VERSION_CODE)
if ! [[ "$stored_code" =~ ^[0-9]+$ ]]; then
  echo -e "\033[1;31m>>> $counter has no FORK_VERSION_CODE — refusing to guess a version code.\033[0m"; exit 1
fi
if [ "$stored_base" = "$pin_sha" ] && [[ "$stored_n" =~ ^[0-9]+$ ]]; then N=$((stored_n + 1)); else N=0; fi
CODE=$((stored_code + 1))
versionName=$(printf "%s%s+%03d" "$base_vn" "$pin" "$N")
if [ -n "${TWIN:-}" ]; then
  apk_name="shiroikuma-jami-test_${versionName}_arm64-v8a.apk"; twin_arg=-PshiroikumaTwin
else
  apk_name="shiroikuma-jami_${versionName}_arm64-v8a.apk"; twin_arg=
fi
if [ -e ~/tmp/"$apk_name" ]; then
  echo -e "\033[1;31m>>> ~/tmp/$apk_name already exists — a build never overwrites an older one. Stopping.\033[0m"; exit 1
fi
if [ ! -r "$HOME/git/shiroikuma-jami/keystore.properties" ]; then
  echo -e "\033[1;31m>>> keystore.properties is missing — create it from the registry before building.\033[0m"; exit 1
fi
echo -e "\033[1;36m>>> Will produce: $apk_name (versionCode $CODE)\033[0m"

cd ~/git/shiroikuma-jami/jami-android
build_ok=0
r ./gradlew -Parchs=arm64-v8a -PshiroikumaBuild="$N" -PforkVersionCode="$CODE" $twin_arg assembleWithUnifiedPushRelease && build_ok=1

if [ "$build_ok" != 1 ]; then
  # Only sign on success — a failed Gradle run leaves a stale APK in the output dir that ls would happily pick up and sign.
  echo -e '\033[1;31m>>> Gradle FAILED — NO APK signed. Paste What went wrong / Caused by. Do NOT install any leftover APK.\033[0m'
  exit 1
fi
# Consume the numbers only on success; they are committed with the next commit (“/c”).
printf 'BUILD_BASE=%s\nBUILD_NUMBER=%s\nFORK_VERSION_CODE=%s\n' "$pin_sha" "$N" "$CODE" > "$counter"
unsigned_apk=$(ls -t app/build/outputs/apk/withUnifiedPush/release/*.apk 2>/dev/null | head -1)
r ls -lh "$unsigned_apk"
r zipalign -p -f 4 "$unsigned_apk" /tmp/jami-aligned.apk
ksp="$HOME/git/shiroikuma-jami/keystore.properties"
ksv() { grep -m1 "^$1=" "$ksp" | cut -d= -f2-; }
SK_KS_FILE=$(ksv storeFile) SK_KS_ALIAS=$(ksv keyAlias)
export SK_KS_PASS=$(ksv storePassword) SK_KEY_PASS=$(ksv keyPassword)
r apksigner sign --ks "$SK_KS_FILE" --ks-key-alias "$SK_KS_ALIAS" --ks-pass env:SK_KS_PASS --key-pass env:SK_KEY_PASS --out /tmp/jami-signed.apk /tmp/jami-aligned.apk
unset SK_KS_PASS SK_KEY_PASS
r apksigner verify --verbose /tmp/jami-signed.apk || { echo -e '\033[1;31m>>> signature does not verify — nothing copied.\033[0m'; exit 1; }

# SK-PATCHSUM stamps — written ONLY here, after a fully successful build. Writing them at gate
# time would record "up to date" for code that never compiled, so a failed build would not
# re-extract on the next run. That is the whole point of the gate.
#
# The formula MUST match sk_gate exactly — upstream's package tree first, then the patch files. If the
# two ever drift apart the stamp never matches and every build re-extracts all of contrib.
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; cd ~/git/shiroikuma-jami; for pkg in dhtnet pjproject opendht; do { git -C daemon rev-parse "HEAD:contrib/src/$pkg" 2>/dev/null; cat patches/$pkg-*.patch 2>/dev/null; } | md5sum | cut -d" " -f1 > "$d/.sk-patchsum-$pkg"; done'
# The record sk_gate_others compares against — every package, written only here.
r bash -c 'd=daemon/contrib/build-aarch64-linux-android; cd ~/git/shiroikuma-jami; for s in daemon/contrib/src/*/; do pkg=$(basename "$s"); echo "$pkg $(git -C daemon rev-parse "HEAD:contrib/src/$pkg" 2>/dev/null)"; done > "$d/.sk-contrib-trees"'

r bash -c "mkdir -p ~/tmp && cp -n /tmp/jami-signed.apk ~/tmp/\"$apk_name\""
r ls -lh ~/tmp/"$apk_name"
echo -e "\033[1;33m>>> Built & signed: ~/tmp/$apk_name (versionCode $CODE)\033[0m"
echo -e "\033[1;36m>>> Deliver it with /after-build (push to the phone; 白い熊 installs by hand).\033[0m"
