# QA pass — v1.1.1

Sepehr reported v1.1.0 "has some bugs" and asked Muse to install/test it
itself instead of enumerating them. No emulator/KVM and no invocable phone
in this VM, so the app was tested with a real Android runtime on the JVM:

- **Harness:** Robolectric (native graphics mode) in
  `~/workspace/prism-android/qa-harness/` (separate from the app, not in the
  APK). Rerun: `bash ~/workspace/prism-android/qa-harness/run-qa.sh`.
- **Screenshots:** `~/workspace/prism-android/qa-1.1.1/` — main empty/seeded/
  trash, drawer, add-URL/video dialogs, settings (3 scroll positions),
  details, add-all-links preview (23 parts), batch, grabber, tools, HF, send,
  scheduler, light theme, font scale 1.3, Persian RTL, landscape, delete
  dialog, 23-parts flow, restart recovery. Viewed by eye.
- **Flows simulated:** launch, chips, search, bottom nav, drawer, add URL
  (invalid/valid/multi-link), all-links paste+preview+add, settings
  toggles/accent/language, details, pause/resume/delete, rotation/recreate,
  process-death restore, permission-denied, empty/error states.
- **Code audit:** read-only crash/data-loss audit of Manager/Db/Storage/
  DownloadService/Scheduler/DownloadEngine/SendEngine/Video.
- **JVM tests:** `bash tests/run-tests.sh` (all suites pass; new
  `tests/QaTest.java`).

## The 23 paused parts (Sepehr's screenshot)

Root causes found in code, all fixed:

1. **Unlimited admission.** Defaults were `maxSimultaneous=0` (unlimited) and
   Main queue unlimited, so adding 23 parts started all 23 engines at once
   (~184 sockets) — an invitation for the process to be killed. On relaunch,
   interrupted downloads recover as *paused* and stay paused. Fix: default
   `maxSimultaneous=3` (user can still set 0=unlimited in settings); parts
   now start 3 at a time, oldest/part order first.
2. **Queued leftovers never re-admitted.** `Manager.recover()` only pumped
   the queue when "continue on start" was on, so start-now downloads left
   queued by process death/app update sat forever. Fix: always pump after
   recovery.
3. **`autoStart` invisible trap.** Every explicit "Download"/"Start" button
   was gated by a hidden `downloads.autoStart` setting with no UI toggle; if
   it was ever false (e.g. settings import), "Download" silently meant
   "Later". Fix: explicit start always wins.
4. **Resume could silently do nothing** if the queue was stopped. Fix:
   Resume/Start-all also un-stop the queue. The main screen now shows
   "N Paused · ▶ Start all" on the stat card (tap to start all) when
   downloads are paused and none are active.
5. **Foreground service contract.** `startForeground()` was only called when
   a download was already active; a service started with only queued/paused
   work could crash with `ForegroundServiceDidNotStartInTimeException`.
   Fix: placeholder foreground notification immediately in `onCreate`,
   restriction exceptions caught, same for Prism Send's service. Added a
   CPU wake lock while downloads run (screen-off stalls).
6. **Part order.** A part series displayed part23→part1 (newest-first).
   Fix: same-batch part series sort ascending (part01 first); name sort is
   natural (part2 before part10).

## Visual bugs (screenshot + harness screenshots)

7. Stat cards unequal heights, "TOTAL SPEED" showing a bare dash. Fix: equal
   fixed-height cards, `0 B/s`, content fits at font scale 1.3 (the
   "N Paused · Start all" line was clipped).
8. Filename truncation `Arma.3.Ulti...ir.part23.rar` / `Movie......`. Fix:
   `Format.displayName` keeps head + part marker + extension, cuts at
   separator boundaries, single ellipsis.
9. Download cards touched each other (ListView ignores child margins) and
   slid under the floating bottom nav. Fix: 14dp divider spacing, 132dp
   bottom padding, scrollbar hidden.
10. Search pill icon tiny/faint glyph. Fix: real vector search icon, 22dp.
11. Chips row cut at edge with no affordance. Fix: horizontal fading edge.
12. Pause button rendered a coloured emoji. Fix: monochrome ❚❚ glyph.
13. Meta line showed `· — · —` dashes at zero speed. Fix: omitted.
14. Details: raw English status, `DownloadQueue:` label, `Size: 0 B / 0 B`,
    `Resumable: Resumable`, Open enabled for incomplete files. Fix:
    localized status, `Queue`, unknown size omitted, Yes/No, Open disabled
    until completed.
15. "Paused · 0.0%" when size unknown; percent could exceed 100%. Fix:
    percent omitted when unknown, clamped 0–100.
16. "Today/Yesterday" hardcoded English. Fix: localized (fa: امروز/دیروز).

## Crash / data-loss fixes (audit)

17. Pause/trash/delete during "connecting" (before the engine exists) was
    lost and the download resurrected. Fix: async start re-checks DB status;
    completion/failure callbacks don't resurrect trashed items.
18. Resume into a recreated target (file deleted externally / SAF revoked)
    resumed segments into sparse zeros = silent corruption. Fix: recreated
    target clears segments/downloaded.
19. Work-stealing race: read could write/count past a shrunk segment end,
    double-counting and passing 100%. Fix: clamp to current remaining,
    `want<=0` guard, HTTP 416 counts bytes, trickle-then-drop no longer
    resets retries forever, ENOSPC is fatal with a clear message, probe
    `Content-Range`/`Content-Length` parsing can't throw NumberFormat.
20. Scheduler: stale stop alarm never cancelled (queue paused unexpectedly
    later); alarm receiver was exported (any app could fire queues). Fix:
    cancel both alarms, split exported BootReceiver from non-exported alarm
    receiver, boot catch-up starts queues whose window is currently active
    (not only missed-by-<30-min).
21. DB: downgrade crashed; `ADD COLUMN` without existence check could
    crash-loop on a partially-applied schema; NULL status/url/category/
    setting values NPE'd. Fix: `onDowngrade` no-op, idempotent column adds
    (PRAGMA check), null-coalescing reads. v0.1.0 (schema v1) → v4 upgrade
    remains additive and preserves rows/settings.
22. Filename >255 bytes (long video titles) failed creation forever. Fix:
    `sanitize` caps at 200 bytes preserving extension.
23. Import trust: imported list could set unknown `kind`, orphan queueId,
    unclamped connections/totalSize. Fix: kind derived from URL, queue must
    exist, connections clamped 1..max, size clamped. Batch connections
    clamped too.
24. Async completion dialogs could show after activity destroy
    (`BadTokenException`). Fix: `isFinishing/isDestroyed` guards in
    Main/Tools completion callbacks.
25. Notification action PendingIntent request codes could collide across
    downloads (Pause carrying another item's id). Fix: per-action slots.
    Service tick no longer keeps the process alive for queued items in a
    stopped queue.

26. **Settings recreate loop (found by flow tests).** Changing language or
    accent could loop `recreate()` until `StackOverflowError`: Spinner
    fires `onItemSelected` for the initial selection (sometimes twice), and
    the handler recreated unconditionally. Fix: spinner rows ignore
    no-change selections; accent swatch ignores re-tapping the current
    accent.
27. **Queue stall after start failure (found by flow tests).** If engine
    start threw (e.g. target creation failed), the item failed but `pump()`
    was never called, so queued downloads behind it stalled forever. Fix:
    pump after start-failure and proto/media failure callbacks.

28. **HF model screen blank (harness screenshot).** A weighted spacer with
    WRAP_CONTENT height measured full-screen, pushing all content off-screen
    (only back button + truncated title visible). Fix: spacer keeps its own
    1px height; title gets the full bar width. Verified by re-screenshot.
29. **Garbage URL accepted** in Add URL (row created, failed later). Fix:
    scheme validation (http/https/ftp/ftps/magnet or HF repo) with inline
    error, dialog stays open.
30. **AllLinks count invisible** ("23 of 23" squeezed to zero width by the
    three buttons). Fix: count on its own line, buttons equal weight.
31. **"DownloadQueue" label** in English UI (en.json value was the key).
    Fix: "Queue" everywhere.
32. **Search field grabbed focus on launch** (keyboard pop). Fix: root
    takes initial focus. Pause/trash of a queued item now also pumps.

Flow-test evidence after fixes (`qa.FlowsTest`, rerun on final source):
61 PASS, 0 FAIL, 0 exceptions, JUnit OK (10 tests). Key lines: adding 23
parts via Download → `{connecting=3, queued=20}`, none paused; Later →
`{paused=23}`; restart recovery → interrupted become paused, queued item
re-admitted; chips/search/drawer/bottom-nav/details/delete/add-URL routing/
rotation/recreate all pass.

## Regression tests

`tests/QaTest.java` (17 checks): speed-or-zero, displayName part-tail/
extension/null, sanitize byte cap + extension + null, schedule window
(inside/outside/overnight), part series ascending order, percent clamp.
Full suite: all phase suites + AllLinks + QaTest pass.

## Still unverified (honest)

- Real-device behaviour: MediaStore/SAF on Sepehr's Redmi, Xiaomi battery
  optimisation killing the foreground service, notification permission UX,
  exact-alarm grant flow, SD-card folder.
- Robolectric has no MediaStore provider, so engine file creation there
  fails with "No content provider" — download admission/queueing is proven,
  actual byte transfer is covered by the JVM engine tests, not by a real
  network download on a phone.
- Torrent peers/DHT, yt-dlp/ffmpeg execution, LocalSend interop, HF network:
  unchanged from v1.1.0, still need on-device confirmation.
- Known remaining audit items not fixed in this pass: whole-row stale
  updates from engine checkpoints, main-thread DB in refresh/pump,
  torrent no-peers state, HLS/DASH segment memory, Send partial-failure
  target deletion, MediaStore uniquified-name recording, `allowBackup`.

## v1.1.2 follow-up — pause→resume + SVG icons

Sepehr on device: pause then resume would not download again; also asked for real SVG icons from icon sites.

Root causes: (1) Resume tap dropped while old run winding down (workers/backoff/probe up to 30s) — download stayed paused forever. (2) Resume during connecting spawned a second engine; stale callbacks removed the new engine and overwrote DB status. (3) Empty-string ETag from Db round-trip sent `If-Range: ""` → strict servers 200 → silent restart from zero. (4) Pause during connecting wiped checkpoint. (5) RateLimiter deadlock when limit < 16KiB slice; pause didn't interrupt blocked reads/throttle/backoff. (6) Proto sink leaks, Storage.setLength zeroing last byte, pump over-admission, FGS stopping during connecting.

Fix: `service/ResumeControl.java` remembers resume intent + claims async starts; identity-checked terminal handlers, fresh-row merges; engine pause closes in-flight responses, pause-aware throttle/backoff, validator normalization, checkpoint fallback; stop-aware rate limiter; proto sinks closed on stop.

Evidence: new `tests/PauseResumeTest.java` — 8 failures before fix, all 20 checks pass after (pause-mid→resume byte-identical, rapid cycles, no-Range, ETag change, resume serves only remaining bytes, blocked-read interrupt 49ms). Full `tests/run-tests.sh` pass; Robolectric FlowsTest OK.

Icons: Lucide lucide-static v1.97.0 (ISC/MIT, THIRD_PARTY.md), 94 SVG icons converted to vector drawables, replacing every glyph/emoji icon in ui/ (grep audit zero hits); tinted from Theme, autoMirrored directional icons, ≥48dp targets.

## v1.2.0 follow-up — download notifications + HyperIsland

Report (Sepehr, real Redmi Note 14): "the download notification doesn't
work at all, it isn't in sync with the app" + request for Xiaomi
HyperIsland.

Diagnosis: (1) the notification channel was created once with
IMPORTANCE_LOW; Android forbids raising channel importance later, so on
HyperOS the notification stayed silent/minimized. (2) The notification
read DB rows while progress callbacks only update the captured item, so
percent/bytes/speed lagged the UI. (3) Pause and Resume actions were
both always shown. (4) Permission denial was silent (no banner, request
fired on every launch).

Fix: versioned channels (downloads_v2/completed_v2/alerts_v2, silent
DEFAULT, lockscreen public, legacy channel deleted); Manager.liveItems()
single source of truth for UI + notifications; 1s tick + 250ms coalesced
reconcile with signature dedupe; state-correct actions; summary +
grouped per-download notifications; paused notifications persist with
Resume (service stops); completion tap opens file, error Retry/details;
delete/trash cancels notifications; permission banner + request at first
download; monochrome stat icon, lime color. HyperIsland focus payload
(core/HyperIslandPayload, <3072B) + pics/actions bundles on Xiaomi
devices, canShowFocus status + deep links in Settings, Android 16 Live
Update attributes via reflection.

Evidence: tests/NotificationTest.java 18 PASS; Robolectric
qa.NotificationTest 3 tests OK (channel importance/legacy deletion,
summary+children progress/actions/group, pause action syncs DB and
notification, completion cancels child + posts completed, error Retry,
HyperIsland extras on Xiaomi, denied-permission banner). Full JVM suite
pass. Unverified on device: actual island rendering (Xiaomi focus
permission/whitelist), MIUI shade behaviour, Live Updates capsule.

## v1.2.1 follow-up — notification spam/cancel, stuck pause, emulator

Device reports: notifications arriving back-to-back and staying after
cancel; in-app Pause stranding the download paused. Root causes:
(1) notification signature contained raw bytes/speed, so the
skip-identical check never skipped at 250ms progress cadence;
(2) after Cancel, onStartCommand re-posted a placeholder foreground
notification and reconcile cleared the dismissal for still-active
items, resurrecting it; (3) pause was only recorded in the terminal
callback, so a runner stuck winding down left the row "downloading",
the card showing Resume, and Resume taps accumulating in
pendingResume with nothing to consume them.

Fixes: quantized signatures + 1 update/sec cap per notification
(state transitions immediate); cancel suppresses until explicit
resume, removes child+summary, deleteIntent wired, FGS contract
satisfied without leaving a placeholder; pause recorded immediately
plus a 4s watchdog detaching a stuck runner (late callbacks ignored
by strict identity claim). Regression: qa.PauseCancelNotificationTest
(Robolectric) — spam cap, cancel dismissal, no resurrection, stuck
runner watchdog. Maestro flows (.maestro/) + GitHub Actions emulator
workflow (.github/workflows/android-test.yml, KVM runners) added;
workflow file must be added once via GitHub web UI.

### Emulator run (v1.2.1, actually booted here)

No KVM in this VM and modern emulator refuses x86_64 without accel and
arm64 on x86_64 host; ARM TCG images stalled in DisplayManager. What
worked: emulator 30.5.3, API 29 x86_64 default image, -no-accel,
swiftshader_indirect, headless, x86_64 test-variant APK
(PRISM_TEST_X86=1, shipped APK stays arm64). Booted to
sys.boot_completed=1, installed, launched, and drove real flows
against a throttled local HTTP server (Range/ETag): add download,
progress + grouped notification in dumpsys/shade, in-app Pause/Resume,
completion dialog, details screen, Settings. Screenshots in
qa-1.2.1-emu/ (outside repo). Two extra bugs found and fixed from the
emulator: (1) Add-dialog "Start download" pill squeezed to "S..." —
primary button now full-width with Cancel/Later below; (2) list
rebound ~3x/second on progress ticks, eating taps and blocking scroll
(Pause/card taps lost — part of the stuck-pause report) — rebind now
signature-gated, card click bound directly. Logcat: no FATAL
EXCEPTION from the app during the run.

## v1.3.0 follow-up — one HyperIsland, calmer notifications, selective hardening

Device report (Redmi Note 14, HyperOS): notifications back-to-back
and/or staying after cancel; two HyperIsland islands, one unopenable.
Root causes found in code: (1) the summary signature had no
state/content split, so the whole string counted as a state change
and the summary bypassed the 1-update/sec cap, re-posting on every
250ms reconcile; (2) paused-only children were grouped with no
summary present, so HyperOS synthesized an auto-summary (the second,
unopenable island), and every child also requested promoted-ongoing
Live Update; (3) `Manager.stopAll()` never recorded active rows as
paused, so after Cancel all reconcile treated them as a fresh run,
cleared the dismissal and resurrected the notifications (found by a
new Robolectric test, then fixed: stopAll now pauses exactly like
pause(id), immediate row + watchdog).

Fixes: `core/NotificationPolicy` (pure, JVM-tested 0/1/many) — exactly
one island owner (single active = that notification; otherwise only
the summary, with working contentIntent and Pause all/Cancel all;
children plain), grouping only beside a real summary, grouped/primary
in the signature state so losing the summary re-posts plain instead of
leaving a grouped orphan, 1 update/sec cap + identical-content skip
(island payload quantized into the signature), onlyAlertOnce, cancel
removes child + summary + FGS with no resurrection. Summary gained
Cancel all.

Selective cherry-picks from the reviewed AI Studio upload (based on
v1.1.2; verdict was cherry-pick, never replace — see
`review-upload/REVIEW-fa.md` outside the repo): cross-host redirect
Authorization/Cookie stripping (engine/Grabber/Proto, incl. custom
headers), zip-slip canonical/symlink guard in Tools, Bencode depth
cap 64, exact large-integer Json (NaN/Inf -> null), HTTP 416 no
longer fake-completes a segment, Db WAL + indexes + partial writes +
transactions, synchronous checkpoint merge, late error cannot fail a
paused download with pendingResume priority, scheduler goAsync off
the main thread (boot and alarm receivers), cookies.txt deleted in
finally after video errors, import size caps (1/16 MiB), UI
lifecycle/generation guards, per-host proxy auth, sink/mux cleanup.
Regressions kept out: System language (I18n untouched), LocalSend
fingerprint pinning (unpinned SSLSocketFactory cache rejected),
applicationId `com.sepehr.prism`, targetSdk 34, native yt-dlp/ffmpeg
libs, v1.2.1 pause/claimTerminal/notification behaviour; FTP errors
are not hidden as paused, TorrentEngine has no shared 8-thread pool,
HLS/DASH range slicing kept the pre-upload behaviour.

Tests actually run here:
- JVM: full `tests/run-tests.sh` PASS, incl. new `tests/V130Test.java`
  45 checks (NotificationPolicy 0/1/many + cap/identical-skip,
  cross-host redirect stripping and 416 via injected transport,
  Bencode/Json/torrent/archive/Grabber credentials).
- Robolectric: full harness PASS once (22 tests, 129 QA checks,
  screenshots in `qa-1.3.0/` outside the repo) before the stopAll
  fix; after it, `qa.NotificationTest` + `qa.PauseCancelNotificationTest`
  PASS (7 tests, 59 checks, incl. new one-island-owner, Cancel all,
  paused-only ungrouped/no-island). Later full/batch re-runs were
  killed by host memory in this VM (reproduced with stopAll reverted,
  so not a code regression); Flows/Screenshots after stopAll are
  therefore not re-verified here.
- Emulator (emulator 30.5.3, API 29 x86_64, `-no-accel`,
  swiftshader_indirect, `PRISM_TEST_X86=1` variant; shipped APK stays
  arm64), throttled local HTTP server, screenshots/dumpsys in
  `qa-1.3.0-emu/` outside the repo: install v1.3.0/code 12, add
  download, single active = exactly 1 notification record (id 1001,
  no group, Pause/Cancel in shade), Pause from shade = 1 paused
  record (Resume/Cancel, no summary), Resume from shade, Cancel from
  shade = 0 records and no resurrection after waiting, two active =
  summary + 2 grouped children (3 records), one completing =
  completed record + single ungrouped active (no stale children).
  Notification post count (`post_frequency`) stayed well under
  1/sec average over the download. No `FATAL EXCEPTION` from
  `com.sepehr.prism` in logcat (one boot-time system media-process
  fatal, unrelated). Cancel all was verified in Robolectric, not
  driven in the emulator (summary had already collapsed to single).

Still unverified on a real device: actual HyperIsland rendering and
MIUI/HyperOS shade behaviour on the Redmi Note 14 (focus permission,
auto-summary synthesis, island tap), Live Updates capsule, and the
cherry-picked hardening paths that need real servers/peers (FTP,
torrent metadata, HLS/DASH range, LocalSend fingerprint against a
second device).


## v1.3.1 follow-up — exactly one notification, island does not re-expand

Sepehr's on-device reports (Redmi Note 14, v1.3.0): every second a
notification post and HyperIsland expanded each time; then, for ONE
download, ~20 notifications arrived. Root causes found in code:
(1) the island payload set `enableFloat: true` — per Xiaomi's
focus-notification protocol that means "expand the island on every
update" (default false); (2) per-download child notifications: with
23 paused part files in the list, starting one download posted
summary + itself + one notification per paused part. Same-id reuse,
onlyAlertOnce and the silent channel were already correct; there was
no id/tag churn in the single-download path itself.

Fix: exactly one ongoing download notification for the whole app
(fixed id 1001, updated in place, no group/children; single download
shows its name, several show aggregate count/percent/speed with
Pause all / Resume all / Cancel all; paused-only keeps the same
single plain notification). Completion/error are single in-place
one-offs. Payload: `enableFloat: false`, `updatable: true`,
`islandFirstFloat: true` (floats only on first appearance).
Progress posts only on integer-percent change, at most every 5s;
speed/ETA never force a post; state changes immediate.

Tests actually run here:
- JVM: full `tests/run-tests.sh` PASS (NotificationTest 21 incl.
  enableFloat/updatable checks; V130Test 47 incl. 5s/percent-only
  throttle checks).
- Robolectric: `qa.NotificationTest` + `qa.PauseCancelNotificationTest`
  OK (8 tests), incl. new 20 paused + 1 active = exactly 1
  notification, aggregate progress/actions, paused-only single
  Resume-all, cancel-all removes it, no resurrection. Two real bugs
  found and fixed by these tests: paused-only notification was
  cancelled by the FGS-contract path, and cancel-all left the
  notification behind.
- Emulator (30.5.3, API 29 x86_64, -no-accel, PRISM_TEST_X86=1):
  single 64MB download sampled every ~5s for ~40s — exactly 1 Prism
  notification, id 1001, at every sample; shade screenshot shows one
  entry (test.bin, Pause/Cancel). Pause from shade -> same single
  notification, Paused + Resume/Cancel; Resume from shade works;
  Cancel from shade -> ongoing notification gone, still gone after
  waiting, no FATAL EXCEPTION. A mistyped second URL produced the
  single error one-off (id 200000) beside the ongoing one. Post
  stats over the session: 66 enqueued / 61 updates for ~8 minutes of
  downloading (percent-driven), not 1/sec. Screenshots/dumpsys in
  `qa-1.3.1-emu/` outside the repo. Multi-download aggregate was
  verified in Robolectric, not driven in the emulator.

Still unverified on a real device: actual HyperIsland expansion
behaviour with enableFloat=false on HyperOS, and the single
notification with his 23 paused parts on the Redmi Note 14.
